#pragma once
#include <QJsonArray>
#include <QJsonObject>

namespace echo::nostr {
inline constexpr int Stored = 445;
inline constexpr int Ephemeral = 21445;
inline constexpr int MaxEvent = 131072;
QJsonObject sign(int kind, QJsonArray tags, const QString &content, qint64 ttl = 30 * 86400);
QJsonObject packet(const QString &tag, const QByteArray &body, int kind = Stored, qint64 ttl = 30 * 86400);
bool verify(const QJsonObject &event);
QString destination(const QJsonObject &event);
} // namespace echo::nostr
