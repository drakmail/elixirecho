#pragma once
#include "mls.h"

namespace echo {
struct Hello {
    QString name;
    QString avatar;
    QJsonObject message;
    QJsonObject botInfo;
    QString groupName;
    QByteArray package;
    bool approval = false;
};

struct Welcome {
    MlsGroup group;
    QString name;
    QString groupName;
    QString groupTag;
    quint32 admin = 0;
};

Invitation newInvitation(const QString &name, const QByteArray &signingKey, Suite suite);
QByteArray helloPacket(const Invitation &invite, const Identity &id, const QString &avatar,
                       const QJsonObject &message);
QByteArray groupHelloPacket(const Invitation &invite, const MlsGroup &group, const QString &avatar,
                            const QString &groupName, bool approval);
Hello readHello(const Invitation &invite, const QByteArray &body);
QByteArray joinPacket(const Invitation &invite, const Identity &id, const QString &name);
QByteArray welcomeBackPacket(const Invitation &invite, const MlsGroup &group, const QByteArray &welcome,
                             const QString &name);
MlsGroup readWelcomeBack(const Invitation &invite, const Identity &id, const QJsonObject &body);
QByteArray welcomePacket(const Invitation &invite, const MlsGroup &group, const QByteArray &welcome,
                         const QString &packageHash, const QString &name, const QString &groupName = {},
                         const QString &groupTag = {});
Welcome readWelcome(const Invitation &invite, const Identity &id, const QJsonObject &body);
QByteArray refusalPacket(const Invitation &invite, const MlsGroup &group, const QString &hash, bool declined);
bool isRefused(const Invitation &invite, const QString &hash, const QJsonObject &body);
QString shaHex(const QByteArray &value);
QByteArray from64(const QJsonValue &value);
QString to64(const QByteArray &value);
QByteArray json(const QJsonObject &object);
} // namespace echo
