#pragma once
#include <QJsonObject>
#include <QStringList>

namespace echo::attachment {
constexpr int MaxBytes = 20 * 1024 * 1024;
constexpr int MaxEventBytes = 4 * 1024 * 1024;
constexpr int InlineLimit = 100000;

struct Encrypted {
    QJsonObject info;
    QByteArray data;
};

QStringList servers();
QStringList sources(const QJsonObject &info);
Encrypted pack(const QByteArray &bytes, const QJsonObject &attributes);
QByteArray unpack(const QJsonObject &info, const QByteArray &data);
bool valid(const QJsonObject &info, int max = MaxBytes);
QByteArray authorization(const QString &digest);
} // namespace echo::attachment
