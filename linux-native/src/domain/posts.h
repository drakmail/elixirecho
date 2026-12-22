#pragma once
#include <QJsonArray>
#include <QJsonObject>

namespace echo {
struct Author;

namespace posts {
constexpr int MaxPosts = 500;
constexpr qint64 Lifetime = 30LL * 86400000;

bool validTake(const QString &word);
bool validReason(const QString &reason);
bool populate(QJsonObject &message, const QJsonObject &payload, qint64 now);
bool change(QJsonObject &post, const QJsonObject &payload, const Author &by, qint64 ts);
bool removeReply(QJsonObject &post, const QString &ref, const Author &by);
bool canShare(const QJsonObject &post);
qint64 visibleAt(const QJsonObject &post);
QString folded(const QJsonObject &post, const QString &admin);
} // namespace posts
} // namespace echo
