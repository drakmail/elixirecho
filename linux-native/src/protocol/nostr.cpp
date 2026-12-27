#include "nostr.h"
#include "bytes.h"
#include "core/nostr.h"
#include "domain/invitation.h"
#include <QDateTime>
#include <stdexcept>

namespace echo::nostr {
namespace {
std::string text(const QJsonValue &value) {
    core::check(value.isString());
    return value.toString().toStdString();
}

// Both functions throw if a field has another type.
auto tagsOf(const QJsonObject &event) {
    core::check(event["tags"].isArray());
    decltype(core::nostr::Event::tags) tags;
    for (const auto item : event["tags"].toArray()) {
        core::check(item.isArray());
        auto &tag = tags.emplace_back();
        for (const auto value : item.toArray())
            tag.push_back(text(value));
    }
    return tags;
}

core::nostr::Event native(const QJsonObject &event) {
    return {.createdAt = event["created_at"].toInteger(-1),
            .kind = event["kind"].toInt(-1),
            .tags = tagsOf(event),
            .content = text(event["content"])};
}
} // namespace

QJsonObject sign(int kind, QJsonArray tags, const QString &content, qint64 ttl) {
    const auto now = QDateTime::currentSecsSinceEpoch();
    if (kind == Stored)
        tags.append(QJsonArray{"expiration", QString::number(now + ttl)});
    QJsonObject event{{"created_at", now}, {"kind", kind}, {"tags", tags}, {"content", content}};
    auto e = native(event);
    core::nostr::sign(e);
    event["id"] = QString::fromStdString(e.id);
    event["pubkey"] = QString::fromStdString(e.pubkey);
    event["sig"] = QString::fromStdString(e.sig);
    return event;
}

QJsonObject packet(const QString &tag, const QByteArray &body, int kind, qint64 ttl) {
    if (!isHex(tag, 32) || (kind != Stored && kind != Ephemeral))
        throw std::invalid_argument("Invalid Nostr packet");
    return sign(kind, QJsonArray{QJsonArray{"h", tag}}, QString::fromLatin1(body), ttl);
}

bool verify(const QJsonObject &event) {
    try {
        auto e = native(event);
        e.id = text(event["id"]);
        e.pubkey = text(event["pubkey"]);
        e.sig = text(event["sig"]);
        return core::nostr::verify(e, QDateTime::currentSecsSinceEpoch());
    } catch (const std::exception &) {
        return false;
    }
}

QString destination(const QJsonObject &event) {
    try {
        return QString::fromStdString(core::nostr::destination({.tags = tagsOf(event)}));
    } catch (const std::exception &) {
        return {};
    }
}
} // namespace echo::nostr
