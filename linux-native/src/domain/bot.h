#pragma once
#include <QJsonObject>

namespace echo::bot {
constexpr qsizetype DirectoryLimit = 100000;
QString domain(const QString &operatorName);
QJsonObject info(const QJsonValue &credential, const QByteArray &fingerprint);
QString checkDirectory(const QByteArray &document, const QString &fingerprint);
} // namespace echo::bot
