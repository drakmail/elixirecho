#include "nostr.h"
#include "crypto.h"
#include "domain/invitation.h"
#include <QDateTime>
#include <QJsonDocument>
#include <openssl/crypto.h>
#include <secp256k1_schnorrsig.h>
#include <memory>
#include <stdexcept>

namespace echo::nostr {
namespace {
const unsigned char *bytes(const QByteArray &data) {
    return reinterpret_cast<const unsigned char *>(data.constData());
}

const secp256k1_context *context() {
    static const auto ctx = [] {
        const auto destroy = [](secp256k1_context *value) {
            secp256k1_context_destroy(value);
        };
        std::unique_ptr<secp256k1_context, decltype(destroy)> result(
            secp256k1_context_create(SECP256K1_CONTEXT_NONE), destroy);
        if (!result || !secp256k1_context_randomize(result.get(), bytes(crypto::random(32))))
            throw std::runtime_error("Nostr context initialization failed");
        return result;
    }();
    return ctx.get();
}

QByteArray digest(const QJsonObject &event) {
    const QJsonArray ordered{
        0, event["pubkey"], event["created_at"], event["kind"], event["tags"], event["content"]};
    return crypto::sha256(QJsonDocument(ordered).toJson(QJsonDocument::Compact));
}

struct SigningKey {
    secp256k1_keypair pair;

    ~SigningKey() { OPENSSL_cleanse(&pair, sizeof pair); }
};
} // namespace

QJsonObject sign(int kind, QJsonArray tags, const QString &content, qint64 ttl) {
    const auto *ctx = context();
    SigningKey key;
    secp256k1_xonly_pubkey pub;
    unsigned char encoded[32], signature[64];
    auto seed = crypto::random(32);
    const bool created = secp256k1_keypair_create(ctx, &key.pair, bytes(seed));
    OPENSSL_cleanse(seed.data(), seed.size());
    if (!created || !secp256k1_keypair_xonly_pub(ctx, &pub, nullptr, &key.pair) ||
        !secp256k1_xonly_pubkey_serialize(ctx, encoded, &pub))
        throw std::runtime_error("Nostr signing key generation failed");
    const auto now = QDateTime::currentSecsSinceEpoch();
    if (kind == Stored)
        tags.append(QJsonArray{"expiration", QString::number(now + ttl)});
    QJsonObject event{
        {"pubkey", QString::fromLatin1(QByteArray(reinterpret_cast<char *>(encoded), 32).toHex())},
        {"created_at", now},
        {"kind", kind},
        {"tags", tags},
        {"content", content}};
    const auto id = digest(event);
    if (!secp256k1_schnorrsig_sign32(ctx, signature, bytes(id), &key.pair, bytes(crypto::random(32))))
        throw std::runtime_error("Nostr signature failed");
    event["id"] = QString::fromLatin1(id.toHex());
    event["sig"] = QString::fromLatin1(QByteArray(reinterpret_cast<char *>(signature), 64).toHex());
    return event;
}

QJsonObject packet(const QString &tag, const QByteArray &body, int kind, qint64 ttl) {
    if (!isHex(tag, 32) || (kind != Stored && kind != Ephemeral))
        throw std::invalid_argument("Invalid Nostr packet");
    return sign(kind, QJsonArray{QJsonArray{"h", tag}}, QString::fromLatin1(body), ttl);
}

bool verify(const QJsonObject &event) {
    const auto key = event["pubkey"].toString();
    const auto sig = event["sig"].toString();
    if (!isHex(key, 64) || !isHex(sig, 128) || !isHex(event["id"].toString(), 64) ||
        event["created_at"].toInteger(-1) < 0 || event["kind"].toInt(-1) < 0 || !event["tags"].isArray() ||
        !event["content"].isString() || event["content"].toString().size() > 1000000)
        return false;
    const auto tags = event["tags"].toArray();
    if (tags.size() > 64)
        return false;
    const auto now = QDateTime::currentSecsSinceEpoch();
    bool sawH = false;
    for (const auto item : tags) {
        if (!item.isArray())
            return false;
        const auto tag = item.toArray();
        if (tag.isEmpty() || tag.size() > 32)
            return false;
        for (const auto value : tag)
            if (!value.isString())
                return false;
        const auto name = tag[0].toString();
        if (name == "h") {
            if (sawH || tag.size() < 2 || !isHex(tag[1].toString(), 32))
                return false;
            sawH = true;
        } else if (name == "expiration") {
            if (tag.size() < 2)
                return false;
            const auto raw = tag[1].toString();
            bool ok = false;
            const auto exp = raw.toLongLong(&ok);
            if (!ok || exp < 0 || exp < now || raw != QString::number(exp))
                return false;
        }
    }
    const auto hash = digest(event);
    if (event["id"].toString() != QString::fromLatin1(hash.toHex()))
        return false;
    secp256k1_xonly_pubkey pub;
    return secp256k1_xonly_pubkey_parse(context(), &pub, bytes(QByteArray::fromHex(key.toLatin1()))) &&
           secp256k1_schnorrsig_verify(context(), bytes(QByteArray::fromHex(sig.toLatin1())), bytes(hash), 32,
                                       &pub);
}

QString destination(const QJsonObject &event) {
    QString dest;
    for (const auto item : event["tags"].toArray()) {
        if (!item.isArray())
            continue;
        const auto tag = item.toArray();
        if (tag.isEmpty() || tag[0] != "h")
            continue;
        if (!dest.isEmpty() || tag.size() < 2 || !isHex(tag[1].toString(), 32))
            return {};
        dest = tag[1].toString();
    }
    return dest;
}
} // namespace echo::nostr
