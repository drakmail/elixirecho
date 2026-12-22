#include "attachment.h"
#include "crypto.h"
#include "handshake.h"
#include "nostr.h"
#include <QDateTime>
#include <QUrl>

namespace echo::attachment {
QStringList servers() {
    return {"https://nostr.download", "https://blossom.yakihonne.com"};
}

bool valid(const QJsonObject &info, int max) {
    return isHex(info["x"].toString(), 64) && from64(info["k"]).size() == 32 &&
           from64(info["iv"]).size() == 12 && info["size"].toInteger(-1) >= 0 &&
           info["size"].toInteger() <= max;
}

// Resolve by the ciphertext hash. A sender can suggest an order but cannot
// introduce an extra host, path, query, port or credentials.
QStringList sources(const QJsonObject &info) {
    if (!valid(info))
        return {};
    QStringList result;
    for (const auto &server : servers())
        result.append(server + "/" + info["x"].toString());
    for (const auto &url : info["urls"].toArray()) {
        const auto index = result.indexOf(url.toString());
        if (index >= 0) {
            result.move(index, 0);
            break;
        }
    }
    return result;
}

Encrypted pack(const QByteArray &bytes, const QJsonObject &attributes) {
    if (bytes.size() > MaxBytes)
        throw std::invalid_argument("Attachment exceeds 20 MiB");
    const auto k = crypto::random(32), iv = crypto::random(12);
    auto data = crypto::encrypt(k, iv, bytes);
    QJsonObject info = attributes;
    info["size"] = bytes.size();
    info["x"] = shaHex(data);
    info["k"] = to64(k);
    info["iv"] = to64(iv);
    return {info, std::move(data)};
}

QByteArray unpack(const QJsonObject &info, const QByteArray &data) {
    if (!valid(info) || data.size() != info["size"].toInteger() + 16 || shaHex(data) != info["x"].toString())
        throw std::invalid_argument("Invalid Echo attachment");
    return crypto::decrypt(from64(info["k"]), from64(info["iv"]), data);
}

QByteArray authorization(const QString &digest) {
    if (!isHex(digest, 64))
        throw std::invalid_argument("Invalid blob hash");
    auto event =
        nostr::sign(24242,
                    {QJsonArray{"t", "upload"}, QJsonArray{"x", digest},
                     QJsonArray{"expiration", QString::number(QDateTime::currentSecsSinceEpoch() + 600)}},
                    "Upload");
    return "Nostr " + json(event).toBase64();
}
} // namespace echo::attachment
