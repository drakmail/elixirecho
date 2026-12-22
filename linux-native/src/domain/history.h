#pragma once
#include <QJsonArray>
#include <QJsonObject>
#include <QList>
#include <QStringList>

namespace echo {

struct Author {
    QString key;
    QString person;
    QString name;
    bool mine = false;
    bool admin = false;
};

struct History {
    // Entries contain only fields accepted by apply(). A sender can choose an
    // id but never a local author, outgoing status, or another user's vote.
    QList<QJsonObject> items;
    QJsonArray deferred;
    int unread = 0;

    bool apply(const QJsonObject &payload, const Author &author, qint64 now, bool local = false,
               bool deferControls = true);
    QJsonArray markRead(qint64 now);
    void markSent(const QString &eventId, qint64 now);
    void remove(const QString &uid);
    QJsonObject find(const QString &uid) const;
    QJsonObject serialize() const;
    static History load(const QJsonObject &object);
    static QString uid(const QJsonObject &ref);
    static QJsonObject ref(const QString &uid);
    static QStringList reactions();
    static bool isTemporary(const QJsonObject &message);
    static bool expired(const QJsonObject &message, qint64 now);

private:
    void replay(const QString &uid);
    bool change(const QJsonObject &payload, const Author &author, qint64 ts, bool defer);
};
} // namespace echo
