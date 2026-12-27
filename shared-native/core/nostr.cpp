#include "nostr.h"
#include <nlohmann/json.hpp>
#include <openssl/evp.h>
#include <openssl/rand.h>
#include <secp256k1_schnorrsig.h>
#include <algorithm>
#include <charconv>
#include <memory>
#include <utility>

namespace echo::core::nostr {
namespace {
constexpr int MARK_BITS = 12;

const secp256k1_context *context() {
    static const auto value = [] {
        const auto destroy = [](secp256k1_context *c) {
            secp256k1_context_destroy(c);
        };
        std::unique_ptr<secp256k1_context, decltype(destroy)> c(
            secp256k1_context_create(SECP256K1_CONTEXT_NONE), destroy);
        Secret seed(32);
        check(c && RAND_priv_bytes(seed.data(), 32) == 1 &&
              secp256k1_context_randomize(c.get(), seed.data()));
        return c;
    }();
    return value.get();
}

bool isHex(std::string_view s, size_t size) {
    return s.size() == size &&
           std::ranges::all_of(s, [](char c) { return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'); });
}

// Only for text that passed isHex().
Bytes unhex(std::string_view s) {
    const auto digit = [](char c) {
        return c <= '9' ? c - '0' : c - 'a' + 10;
    };
    Bytes b(s.size() / 2);
    for (size_t i = 0; i < b.size(); ++i)
        b[i] = uint8_t(16 * digit(s[2 * i]) + digit(s[2 * i + 1]));
    return b;
}

bool wellFormed(const Event &e) {
    return e.createdAt >= 0 && e.kind >= 0 && e.content.size() <= 1000000 && e.tags.size() <= 64 &&
           std::ranges::all_of(e.tags, [](const auto &tag) { return !tag.empty() && tag.size() <= 32; });
}

Bytes digest(const Event &e) {
    const auto canonical =
        nlohmann::json::array({0, e.pubkey, e.createdAt, e.kind, e.tags, e.content}).dump();
    return sha256(view(canonical));
}

// A number without a sign, spaces or leading zeros, as clients write it.
bool isLater(const std::string &text, int64_t now) {
    int64_t time = 0;
    const auto [end, error] = std::from_chars(text.data(), text.data() + text.size(), time);
    return error == std::errc() && std::to_string(time) == text && time >= 0 && time >= now;
}

struct OneTimeKey {
    secp256k1_keypair key;
    unsigned char seed[32], aux[32];

    ~OneTimeKey() { OPENSSL_cleanse(this, sizeof *this); }
};

// HMAC-SHA256 with a fixed key, prepared once for many short messages.
class Hmac {
    using Context = std::unique_ptr<EVP_MD_CTX, decltype(&EVP_MD_CTX_free)>;
    Context inner{EVP_MD_CTX_new(), EVP_MD_CTX_free};
    Context outer{EVP_MD_CTX_new(), EVP_MD_CTX_free};
    Context work{EVP_MD_CTX_new(), EVP_MD_CTX_free};

public:
    Hmac(View key, std::string_view prefix) {
        check(key.size() <= 64 && inner && outer && work);
        for (auto [ctx, pad] : {std::pair{inner.get(), 0x36}, std::pair{outer.get(), 0x5c}}) {
            Secret block(64);
            for (size_t i = 0; i < 64; ++i)
                block[i] = uint8_t((i < key.size() ? key[i] : 0) ^ pad);
            check(EVP_DigestInit_ex(ctx, EVP_sha256(), nullptr) && EVP_DigestUpdate(ctx, block.data(), 64));
        }
        check(EVP_DigestUpdate(inner.get(), prefix.data(), prefix.size()));
    }

    void operator()(const unsigned char *data, size_t size, unsigned char *out) {
        check(EVP_MD_CTX_copy_ex(work.get(), inner.get()) && EVP_DigestUpdate(work.get(), data, size) &&
              EVP_DigestFinal_ex(work.get(), out, nullptr) && EVP_MD_CTX_copy_ex(work.get(), outer.get()) &&
              EVP_DigestUpdate(work.get(), out, 32) && EVP_DigestFinal_ex(work.get(), out, nullptr));
    }
};

// Choose the one-time key so that members and their Watchers recognise the event.
void choose(OneTimeKey &sk, const Mark &mark) {
    check(mark.wake.size() == 32);
    const auto *ctx = context();
    Hmac hmac(mark.wake, mark.quiet ? "echo/quiet/v1|" : "echo/wake/v1|");
    unsigned char scalar[32] = {}, encoded[33], mac[32];
    scalar[31] = 1;
    secp256k1_pubkey one, point, sum;
    check(secp256k1_ec_pubkey_create(ctx, &one, scalar) && secp256k1_ec_pubkey_create(ctx, &point, sk.seed));
    // Adding one to the key is much cheaper than starting from a new one.
    for (uint32_t step = 0; step < 1 << 20; ++step) {
        size_t size = sizeof(encoded);
        check(secp256k1_ec_pubkey_serialize(ctx, encoded, &size, &point, SECP256K1_EC_COMPRESSED));
        hmac(encoded + 1, 32, mac);
        if (mac[0] == 0 && mac[1] < 1 << (16 - MARK_BITS)) {
            for (int i = 0; i < 4; ++i)
                scalar[31 - i] = uint8_t(step >> (8 * i));
            check(!step || secp256k1_ec_seckey_tweak_add(ctx, sk.seed, scalar));
            return;
        }
        const secp256k1_pubkey *parts[] = {&point, &one};
        check(secp256k1_ec_pubkey_combine(ctx, &sum, parts, 2));
        point = sum;
    }
    check(false);
}
} // namespace

void sign(Event &event, const std::optional<Mark> &mark) {
    check(wellFormed(event));
    const auto *ctx = context();
    OneTimeKey sk;
    secp256k1_xonly_pubkey pub;
    Bytes encoded(32), signature(64);
    check(RAND_priv_bytes(sk.seed, 32) == 1 && RAND_priv_bytes(sk.aux, 32) == 1);
    if (mark)
        choose(sk, *mark);
    check(secp256k1_keypair_create(ctx, &sk.key, sk.seed) &&
          secp256k1_keypair_xonly_pub(ctx, &pub, nullptr, &sk.key) &&
          secp256k1_xonly_pubkey_serialize(ctx, encoded.data(), &pub));
    event.pubkey = hex(encoded);
    const auto id = digest(event);
    check(secp256k1_schnorrsig_sign32(ctx, signature.data(), id.data(), &sk.key, sk.aux));
    event.id = hex(id);
    event.sig = hex(signature);
}

bool verify(const Event &event, int64_t now) {
    if (!wellFormed(event) || !isHex(event.pubkey, 64) || !isHex(event.sig, 128) || !isHex(event.id, 64))
        return false;
    bool addressed = false;
    for (const auto &tag : event.tags) {
        if (tag[0] == "h") {
            if (addressed || tag.size() < 2 || !isHex(tag[1], 32))
                return false;
            addressed = true;
        } else if (tag[0] == "expiration" && (tag.size() < 2 || !isLater(tag[1], now)))
            return false;
    }
    try {
        const auto id = digest(event);
        secp256k1_xonly_pubkey pub;
        return event.id == hex(id) &&
               secp256k1_xonly_pubkey_parse(context(), &pub, unhex(event.pubkey).data()) &&
               secp256k1_schnorrsig_verify(context(), unhex(event.sig).data(), id.data(), id.size(), &pub);
    } catch (const std::exception &) {
        // The text is not UTF-8.
        return false;
    }
}

std::string destination(const Event &event) {
    std::string result;
    for (const auto &tag : event.tags) {
        if (tag.empty() || tag[0] != "h")
            continue;
        if (!result.empty() || tag.size() < 2 || !isHex(tag[1], 32))
            return {};
        result = tag[1];
    }
    return result;
}
} // namespace echo::core::nostr
