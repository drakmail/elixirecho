#include "codec.h"
#include <openssl/crypto.h>
#include <openssl/rand.h>
#include <openssl/sha.h>
#include <secp256k1_schnorrsig.h>
#include <array>
#include <memory>
#include <string_view>
#include <utility>

namespace mobile {
namespace {
constexpr int MARK_BITS = 12;

const secp256k1_context *context() {
    static const auto value = [] {
        const auto destroy = [](secp256k1_context *c) {
            secp256k1_context_destroy(c);
        };
        std::unique_ptr<secp256k1_context, decltype(destroy)> c(
            secp256k1_context_create(SECP256K1_CONTEXT_NONE), destroy);
        unsigned char seed[32];
        check(c && RAND_priv_bytes(seed, 32) == 1 && secp256k1_context_randomize(c.get(), seed));
        OPENSSL_cleanse(seed, sizeof(seed));
        return c;
    }();
    return value.get();
}

Bytes unhex(const std::string &s, size_t n) {
    check(s.size() == 2 * n);
    auto digit = [](char c) {
        if (c >= '0' && c <= '9')
            return c - '0';
        check(c >= 'a' && c <= 'f');
        return c - 'a' + 10;
    };
    Bytes b(n);
    for (size_t i = 0; i < n; ++i)
        b[i] = uint8_t(16 * digit(s[2 * i]) + digit(s[2 * i + 1]));
    return b;
}

Bytes digest(const Json &e) {
    check(e.at("pubkey").is_string() && e.at("created_at").is_number_unsigned() &&
          e.at("kind").is_number_unsigned() && e.at("tags").is_array() && e.at("tags").size() <= 64 &&
          e.at("content").is_string());
    for (const auto &tag : e.at("tags")) {
        check(tag.is_array() && !tag.empty() && tag.size() <= 32);
        for (const auto &s : tag)
            check(s.is_string());
    }
    auto canonical =
        Json::array({0, e.at("pubkey"), e.at("created_at"), e.at("kind"), e.at("tags"), e.at("content")})
            .dump();
    Bytes hash(32);
    check(SHA256(reinterpret_cast<const unsigned char *>(canonical.data()), canonical.size(), hash.data()) !=
          nullptr);
    return hash;
}

struct Ephemeral {
    secp256k1_keypair key;
    unsigned char seed[32], aux[32];

    ~Ephemeral() { OPENSSL_cleanse(this, sizeof *this); }
};

// HMAC-SHA256 with a fixed key, prepared once for many short messages.
class Hmac {
    using Context = std::unique_ptr<EVP_MD_CTX, decltype(&EVP_MD_CTX_free)>;
    Context inner{EVP_MD_CTX_new(), EVP_MD_CTX_free};
    Context outer{EVP_MD_CTX_new(), EVP_MD_CTX_free};
    Context work{EVP_MD_CTX_new(), EVP_MD_CTX_free};

public:
    Hmac(const Bytes &key, std::string_view prefix) {
        check(key.size() <= 64 && inner && outer && work);
        for (auto [ctx, pad] : {std::pair{inner.get(), 0x36}, std::pair{outer.get(), 0x5c}}) {
            unsigned char block[64];
            for (size_t i = 0; i < 64; ++i)
                block[i] = uint8_t((i < key.size() ? key[i] : 0) ^ pad);
            const bool ok = EVP_DigestInit_ex(ctx, EVP_sha256(), nullptr) && EVP_DigestUpdate(ctx, block, 64);
            OPENSSL_cleanse(block, sizeof(block));
            check(ok);
        }
        check(EVP_DigestUpdate(inner.get(), prefix.data(), prefix.size()));
    }

    void operator()(const unsigned char *data, size_t size, unsigned char *out) {
        check(EVP_MD_CTX_copy_ex(work.get(), inner.get()) && EVP_DigestUpdate(work.get(), data, size) &&
              EVP_DigestFinal_ex(work.get(), out, nullptr) &&
              EVP_MD_CTX_copy_ex(work.get(), outer.get()) && EVP_DigestUpdate(work.get(), out, 32) &&
              EVP_DigestFinal_ex(work.get(), out, nullptr));
    }
};

// Choose the one-time key so that members and their Watchers recognise the
// event. For everyone else it is an ordinary random key. See services/push.
void mark(const secp256k1_context *ctx, Ephemeral &sk, const Bytes &wake, bool quiet) {
    check(wake.size() == 32);
    Hmac hmac(wake, quiet ? "echo/quiet/v1|" : "echo/wake/v1|");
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

Json nostrRequest(const Json &req) {
    auto e = req.at("event");
    auto *ctx = context();
    secp256k1_xonly_pubkey pub;
    if (req.at("op") == "nostrSign") {
        Ephemeral sk;
        std::array<unsigned char, 32> encoded;
        std::array<unsigned char, 64> signature;
        check(RAND_priv_bytes(sk.seed, 32) == 1 && RAND_priv_bytes(sk.aux, 32) == 1);
        if (req.contains("wake"))
            mark(ctx, sk, field(req, "wake"), req.value("quiet", false));
        check(secp256k1_keypair_create(ctx, &sk.key, sk.seed) &&
              secp256k1_keypair_xonly_pub(ctx, &pub, nullptr, &sk.key) &&
              secp256k1_xonly_pubkey_serialize(ctx, encoded.data(), &pub));
        e["pubkey"] = hex(encoded);
        auto hash = digest(e);
        check(secp256k1_schnorrsig_sign32(ctx, signature.data(), hash.data(), &sk.key, sk.aux));
        e["id"] = hex(hash);
        e["sig"] = hex(signature);
        return e;
    }
    check(req.at("op") == "nostrVerify");
    auto hash = digest(e);
    check(e.at("id") == hex(hash) &&
          secp256k1_xonly_pubkey_parse(ctx, &pub, unhex(e.at("pubkey"), 32).data()) &&
          secp256k1_schnorrsig_verify(ctx, unhex(e.at("sig"), 64).data(), hash.data(), 32, &pub));
    return {{"ok", true}};
}
} // namespace mobile
