#pragma once
#include <QJsonObject>
#include <QByteArray>

namespace echo {
// Echo #l pairing. Only an unconfirmed new installation needs an ephemeral
// private key. Erase it from the persisted state as soon as the hello verifies.
struct LinkChannel {
    QByteArray salt;
    QByteArray key;
    QByteArray ephemeral;
    QString offer;
    QString label;
    QString name;
    bool newDevice = true;

    ~LinkChannel();
    static LinkChannel start(const QString &localLabel);
    static LinkChannel accept(const QString &url, const QString &localLabel, const QString &name,
                              QByteArray &hello);
    static LinkChannel load(const QJsonObject &object);
    QJsonObject serialize() const;

    QByteArray seal(const QJsonObject &payload, const QByteArray &publicKey = {}) const;
    QJsonObject open(const QByteArray &envelope);
    QString code() const;
    QString tag(bool incoming, bool welcome = false) const;
    QByteArray welcomeKey(bool incoming) const;
};
} // namespace echo
