// ML-DSA-65 signature provider for Echo's private-use MLS suite 0xf017.
// All key and signature operations are performed by OpenSSL's provider.
#include <hpke/signature.h>
#include <hpke/random.h>
#include <openssl/core_names.h>
#include <openssl/evp.h>
#include <openssl/params.h>
#include <stdexcept>

namespace MLS_NAMESPACE::hpke {
namespace {
using Key = std::unique_ptr<EVP_PKEY, decltype(&EVP_PKEY_free)>;
using KeyCtx = std::unique_ptr<EVP_PKEY_CTX, decltype(&EVP_PKEY_CTX_free)>;
using MdCtx = std::unique_ptr<EVP_MD_CTX, decltype(&EVP_MD_CTX_free)>;
constexpr auto name = "ML-DSA-65";

void require(bool ok) {
    if (!ok)
        throw std::runtime_error("ML-DSA-65 operation failed");
}

class Mldsa final : public Signature {
    struct Public final : PublicKey {
        explicit Public(bytes encoded) : data(std::move(encoded)) { require(data.size() == 1952); }
        bytes data;

        Key key() const {
            Key result(EVP_PKEY_new_raw_public_key_ex(nullptr, name, nullptr, data.data(), data.size()), EVP_PKEY_free);
            require(bool(result));
            return result;
        }
    };

    struct Private final : PrivateKey {
        explicit Private(bytes value) : data(std::move(value)) {
            require(data.size() == 32 || data.size() == 4032);
        }
        bytes data;

        Key key() const {
            KeyCtx ctx(EVP_PKEY_CTX_new_from_name(nullptr, name, nullptr), EVP_PKEY_CTX_free);
            require(ctx && EVP_PKEY_fromdata_init(ctx.get()) == 1);
            OSSL_PARAM params[] = {
                OSSL_PARAM_construct_octet_string(data.size() == 32 ? OSSL_PKEY_PARAM_ML_DSA_SEED : OSSL_PKEY_PARAM_PRIV_KEY,
                                                   const_cast<uint8_t*>(data.data()), data.size()),
                OSSL_PARAM_construct_end()
            };
            EVP_PKEY* p = nullptr;
            require(EVP_PKEY_fromdata(ctx.get(), &p, EVP_PKEY_KEYPAIR, params) == 1);
            return Key(p, EVP_PKEY_free);
        }

        std::unique_ptr<PublicKey> public_key() const override {
            bytes raw(1952);
            size_t len = raw.size();
            require(EVP_PKEY_get_raw_public_key(key().get(), raw.data(), &len) == 1 && len == raw.size());
            return std::make_unique<Public>(std::move(raw));
        }
    };
public:
    Mldsa() : Signature(ID::MLDSA65) {}
    std::unique_ptr<PrivateKey> generate_key_pair() const override {
        // ts-mls's private KeyPackage codec uses the full FIPS 204 key.
        // Older encrypted profiles containing the seed remain readable.
        const auto key = Private(random_bytes(32)).key();
        bytes encoded(4032);
        size_t n = encoded.size();
        require(EVP_PKEY_get_raw_private_key(key.get(), encoded.data(), &n) == 1 && n == encoded.size());
        return std::make_unique<Private>(std::move(encoded));
    }
    std::unique_ptr<PrivateKey> derive_key_pair(const bytes&) const override {
        throw std::logic_error("ML-DSA-65 signing keys require a fresh seed");
    }
    bytes serialize(const PublicKey& k) const override { return dynamic_cast<const Public&>(k).data; }
    bytes serialize_private(const PrivateKey& k) const override { return dynamic_cast<const Private&>(k).data; }
    std::unique_ptr<PublicKey> deserialize(const bytes& data) const override {
        return std::make_unique<Public>(data);
    }
    std::unique_ptr<PrivateKey> deserialize_private(const bytes& data) const override {
        return std::make_unique<Private>(data);
    }
    bytes sign(const bytes& data, const PrivateKey& sk) const override {
        const auto key = dynamic_cast<const Private&>(sk).key();
        MdCtx ctx(EVP_MD_CTX_new(), EVP_MD_CTX_free);
        require(ctx && EVP_DigestSignInit(ctx.get(), nullptr, nullptr, nullptr, key.get()) == 1);
        bytes sig(3309);
        size_t len = sig.size();
        require(EVP_DigestSign(ctx.get(), sig.data(), &len, data.data(), data.size()) == 1 && len == sig.size());
        return sig;
    }
    bool verify(const bytes& data, const bytes& sig, const PublicKey& pk) const override {
        if (sig.size() != 3309)
            return false;
        const auto key = dynamic_cast<const Public&>(pk).key();
        MdCtx ctx(EVP_MD_CTX_new(), EVP_MD_CTX_free);
        require(ctx && EVP_DigestVerifyInit(ctx.get(), nullptr, nullptr, nullptr, key.get()) == 1);
        return EVP_DigestVerify(ctx.get(), sig.data(), sig.size(), data.data(), data.size()) == 1;
    }
    std::unique_ptr<PrivateKey> import_jwk_private(const std::string&) const override { throw std::logic_error("No JWK"); }
    std::unique_ptr<PublicKey> import_jwk(const std::string&) const override { throw std::logic_error("No JWK"); }
    std::string export_jwk_private(const PrivateKey&) const override { throw std::logic_error("No JWK"); }
    std::string export_jwk(const PublicKey&) const override { throw std::logic_error("No JWK"); }
};
}

template<> const Signature& Signature::get<Signature::ID::MLDSA65>() {
    static const Mldsa signature;
    return signature;
}
}
