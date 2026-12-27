#pragma once
#include "domain/history.h"
#include "mls.h"
#include <QMap>

namespace echo {
QString cleanAvatar(const QString &text);

struct Participant {
    Author author;
    quint32 index;
    QByteArray signingKey;
    QString avatar;
    QString device;
    bool bot;
    QString photo;
    QJsonObject botInfo;
};

struct Roster {
    QMap<quint32, Participant> leaves;
    quint32 me = 0;
    QByteArray digest;
    QString safetyNumber;
    QStringList safetyEmoji;

    static Roster read(const MlsGroup &group, quint32 admin);
    QJsonArray people() const;
    const Participant &at(quint32 index) const;

    const Participant &self() const { return at(me); }
};
} // namespace echo
