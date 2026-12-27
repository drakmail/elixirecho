#include "crypto.h"
#include "core/wipe.h"
#include <QCryptographicHash>
#include <QJsonDocument>
#include <openssl/evp.h>
#include <openssl/kdf.h>
#include <openssl/rand.h>
#include <memory>
#include <stdexcept>

namespace echo::crypto {
namespace {
const unsigned char *ptr(const QByteArray &v) {
    return reinterpret_cast<const unsigned char *>(v.constData());
}

unsigned char *out(QByteArray &v) {
    return reinterpret_cast<unsigned char *>(v.data());
}

void check(bool ok) {
    if (!ok)
        throw std::runtime_error("Cryptographic operation failed");
}
} // namespace

QByteArray random(int size) {
    check(size > 0 && size <= 65536);
    QByteArray data(size, Qt::Uninitialized);
    check(RAND_priv_bytes(out(data), size) == 1);
    return data;
}

QByteArray sha256(const QByteArray &data) {
    return QCryptographicHash::hash(data, QCryptographicHash::Sha256);
}

QByteArray derive(const QByteArray &secret, const QByteArray &label, int size) {
    check(!secret.isEmpty() && size > 0 && size <= 64);
    const QByteArray info = "oc/v1/" + label;
    const QByteArray salt(32, 0);
    std::unique_ptr<EVP_PKEY_CTX, decltype(&EVP_PKEY_CTX_free)> ctx(
        EVP_PKEY_CTX_new_id(EVP_PKEY_HKDF, nullptr), EVP_PKEY_CTX_free);
    check(ctx && EVP_PKEY_derive_init(ctx.get()) > 0 &&
          EVP_PKEY_CTX_set_hkdf_md(ctx.get(), EVP_sha256()) > 0 &&
          EVP_PKEY_CTX_set1_hkdf_salt(ctx.get(), ptr(salt), salt.size()) > 0 &&
          EVP_PKEY_CTX_set1_hkdf_key(ctx.get(), ptr(secret), secret.size()) > 0 &&
          EVP_PKEY_CTX_add1_hkdf_info(ctx.get(), ptr(info), info.size()) > 0);
    QByteArray result(size, Qt::Uninitialized);
    size_t length = size;
    check(EVP_PKEY_derive(ctx.get(), out(result), &length) > 0 && int(length) == size);
    return result;
}

QByteArray passKey(const QByteArray &passphrase, const QByteArray &salt) {
    check(!passphrase.isEmpty() && salt.size() == 16);
    QByteArray key(32, Qt::Uninitialized);
    check(PKCS5_PBKDF2_HMAC(passphrase.constData(), passphrase.size(), ptr(salt), salt.size(), 600000,
                            EVP_sha256(), key.size(), out(key)) == 1);
    return key;
}

QByteArray encrypt(const QByteArray &key, const QByteArray &iv, const QByteArray &clear,
                   const QByteArray &aad) {
    check(key.size() == 32 && iv.size() == 12 && clear.size() < INT_MAX - 16 && aad.size() <= INT_MAX);
    std::unique_ptr<EVP_CIPHER_CTX, decltype(&EVP_CIPHER_CTX_free)> ctx(EVP_CIPHER_CTX_new(),
                                                                        EVP_CIPHER_CTX_free);
    QByteArray cipher(clear.size() + 16, Qt::Uninitialized);
    int n = 0, tail = 0;
    check(ctx && EVP_EncryptInit_ex(ctx.get(), EVP_aes_256_gcm(), nullptr, ptr(key), ptr(iv)) == 1);
    if (!aad.isEmpty())
        check(EVP_EncryptUpdate(ctx.get(), nullptr, &n, ptr(aad), aad.size()) == 1);
    check(EVP_EncryptUpdate(ctx.get(), out(cipher), &n, ptr(clear), clear.size()) == 1 &&
          EVP_EncryptFinal_ex(ctx.get(), out(cipher) + n, &tail) == 1 && n + tail == clear.size() &&
          EVP_CIPHER_CTX_ctrl(ctx.get(), EVP_CTRL_GCM_GET_TAG, 16, out(cipher) + clear.size()) == 1);
    return cipher;
}

QByteArray decrypt(const QByteArray &key, const QByteArray &iv, const QByteArray &cipher,
                   const QByteArray &aad) {
    check(key.size() == 32 && iv.size() == 12 && cipher.size() >= 16 && cipher.size() <= INT_MAX &&
          aad.size() <= INT_MAX);
    std::unique_ptr<EVP_CIPHER_CTX, decltype(&EVP_CIPHER_CTX_free)> ctx(EVP_CIPHER_CTX_new(),
                                                                        EVP_CIPHER_CTX_free);
    QByteArray clear(cipher.size(), Qt::Uninitialized);
    int n = 0, tail = 0;
    auto tag = cipher.right(16);
    check(ctx && EVP_DecryptInit_ex(ctx.get(), EVP_aes_256_gcm(), nullptr, ptr(key), ptr(iv)) == 1);
    if (!aad.isEmpty())
        check(EVP_DecryptUpdate(ctx.get(), nullptr, &n, ptr(aad), aad.size()) == 1);
    check(EVP_DecryptUpdate(ctx.get(), out(clear), &n, ptr(cipher), cipher.size() - 16) == 1 &&
          EVP_CIPHER_CTX_ctrl(ctx.get(), EVP_CTRL_GCM_SET_TAG, 16, tag.data()) == 1);
    if (EVP_DecryptFinal_ex(ctx.get(), out(clear) + n, &tail) != 1) {
        OPENSSL_cleanse(clear.data(), clear.size());
        throw std::runtime_error("Authentication failed");
    }
    clear.truncate(n + tail);
    return clear;
}

QByteArray seal(const QByteArray &secret, const QByteArray &label, const QJsonObject &object) {
    const auto iv = random(12);
    auto key = derive(secret, "key/" + label);
    const Wipe wipeKey(key);
    auto clear = QJsonDocument(object).toJson(QJsonDocument::Compact);
    const Wipe wipeClear(clear);
    return (iv + encrypt(key, iv, clear)).toBase64();
}

QJsonObject unseal(const QByteArray &secret, const QByteArray &label, const QByteArray &envelope) {
    const auto bytes = QByteArray::fromBase64(envelope, QByteArray::AbortOnBase64DecodingErrors);
    check(bytes.size() >= 28);
    auto key = derive(secret, "key/" + label);
    const Wipe wipeKey(key);
    auto clear = decrypt(key, bytes.first(12), bytes.sliced(12));
    const Wipe wipeClear(clear);
    const auto doc = QJsonDocument::fromJson(clear);
    check(doc.isObject());
    return doc.object();
}

QString tag(const QByteArray &secret, const QByteArray &label) {
    return QString::fromLatin1(derive(secret, "tag/" + label, 16).toHex());
}
} // namespace echo::crypto
