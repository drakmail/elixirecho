#pragma once
#include "roster.h"

namespace echo::control {
QString tag(const QString &conversationTag);
QByteArray secret(const MlsGroup &state);

struct Request {
    QList<quint32> remove;
    QByteArray package;
    QString replyTag;
    QByteArray replyKey;
    QByteArray label;
};

// Every request is bound to the group and the sender's own leaf. The
// authenticated application channel additionally binds a rejoin to a sender.
QJsonObject sign(const MlsGroup &state, QJsonObject request);
Request validate(const MlsGroup &state, const Roster &roster, const QJsonObject &body,
                 bool fromLocalAdmin = false, std::optional<quint32> rejoinSender = {});

QJsonObject handOver(const MlsGroup &state, const Participant &target);
QJsonObject checkHandOver(const MlsGroup &before, const MlsGroup &after, const QByteArray &oldAdmin,
                          const QByteArray &authenticatedData);
void appendCertificate(QJsonArray &chain, const QJsonObject &certificate);
QJsonObject welcome(const MlsGroup &before, const QByteArray &welcome, const QJsonArray &certs);

struct Joined {
    MlsGroup state;
    quint32 admin;
    QJsonArray followed;
};

Joined join(const Identity &keys, const QByteArray &groupId, const QByteArray &adminKey,
            const QJsonObject &welcome);
} // namespace echo::control
