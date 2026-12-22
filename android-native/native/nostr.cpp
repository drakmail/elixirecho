#include "codec.h"
#include <openssl/crypto.h>
#include <openssl/rand.h>
#include <openssl/sha.h>
#include <secp256k1_schnorrsig.h>
#include <array>
#include <memory>

namespace mobile {
namespace {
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
} // namespace

Json nostrRequest(const Json &req) {
    auto e = req.at("event");
    auto *ctx = context();
    secp256k1_xonly_pubkey pub;
    if (req.at("op") == "nostrSign") {
        Ephemeral sk;
        std::array<unsigned char, 32> encoded;
        std::array<unsigned char, 64> signature;
        check(RAND_priv_bytes(sk.seed, 32) == 1 && RAND_priv_bytes(sk.aux, 32) == 1 &&
              secp256k1_keypair_create(ctx, &sk.key, sk.seed) &&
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
