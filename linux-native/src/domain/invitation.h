#pragma once
#include <QByteArray>
#include <QJsonObject>
#include <QStringList>

namespace echo {
enum class Suite : quint16 { Classic = 0xf013, PostQuantum = 0xf017 };

QString cleanName(QString text, int limit = 40);
QStringList relayHosts();
QByteArray base64Url(const QByteArray &data);
QByteArray fromBase64Url(const QString &encoded);
bool isHex(const QString &s, int size);

struct Invitation {
    Suite suite = Suite::PostQuantum;
    QString name;
    QByteArray secret;
    QByteArray fingerprint;
    bool bot = false;
    bool shared = false;
    quint8 relayMask = 0xe7;

    static Invitation fromJson(const QJsonObject &object);
    static Invitation parse(const QString &link);
    QJsonObject json() const;
    QString fragment() const;
    QString url() const;

    bool needsTor() const { return (relayMask & 0xe7) == 0; }
};
} // namespace echo
