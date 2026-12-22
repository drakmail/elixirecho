#pragma once

#include "domain/invitation.h"
#include <QByteArray>
#include <QJsonObject>
#include <QList>
#include <memory>

namespace mls {
class State;
}

namespace echo {

struct Identity {
    Suite suite;
    QByteArray package;
    QByteArray privateKeys;
    QByteArray signingKey;

    static Identity generate(Suite suite, const QJsonObject &credential);
    static Identity fromDevice(const QByteArray &keyPackage, const QByteArray &secrets);
    static QByteArray credential(Suite suite, const QByteArray &package);
    static QByteArray validate(Suite suite, const QByteArray &package);
    QByteArray sign(const QByteArray &message) const;
};

bool verifySignature(Suite suite, const QByteArray &publicKey, const QByteArray &message,
                     const QByteArray &signature);

struct Member {
    quint32 index;
    QByteArray signingKey;
    QJsonObject credential;
    QByteArray rawCredential;
};

struct Change {
    QByteArray commit;
    QByteArray welcome;
};

struct Received {
    quint32 sender;
    QByteArray plaintext;
    QByteArray authenticatedData;
    bool isCommit;
    bool removed = false;
    bool readmitted = false;
};

// Value semantics allow a whole incoming event to be validated and persisted
// before replacing the live session or sending any resulting packets.
class MlsGroup {
public:
    static MlsGroup create(const Identity &identity);
    static MlsGroup join(const Identity &identity, const QByteArray &welcome);
    static MlsGroup restore(const QByteArray &snapshot);
    QByteArray snapshot() const;
    QByteArray readerSnapshot() const;
    Received readDelayed(QByteArray &snapshot, const QByteArray &message) const;

    Suite suite() const;
    quint64 epoch() const;
    QByteArray id() const;
    quint32 index() const;
    QList<Member> members() const;
    QByteArray signingKey() const;
    QByteArray sign(const QByteArray &message) const;
    QByteArray exportSecret(const QByteArray &label, int size) const;
    QJsonObject sealFor(quint32 recipient, const QByteArray &label, const QJsonObject &body) const;
    QJsonObject openFrom(quint32 sender, const QByteArray &label, const QJsonObject &box) const;
    Identity renew() const;
    Identity device(const QString &label) const;

    Change commit(const QList<QByteArray> &packages, const QList<quint32> &remove = {},
                  const QByteArray &authenticatedData = {});
    QByteArray protect(const QByteArray &plaintext);
    static quint64 messageEpoch(const QByteArray &message, const QByteArray &groupId = {});
    Received receive(const QByteArray &message, quint32 adminIndex = 0);

private:
    explicit MlsGroup(mls::State state);
    std::shared_ptr<mls::State> state_;
};

} // namespace echo
