#pragma once
#include "connectionevent.h"
#include <QJsonObject>
#include <QJsonArray>
#include <QObject>
#include <QStringList>
#include <functional>
#include <optional>

namespace echo {

// Ports are owned by the session and called on its worker thread.
class Repository {
public:
    virtual ~Repository() = default;
    virtual bool exists() const = 0;
    virtual bool passphraseRequired() const = 0;
    virtual QJsonObject open(const QByteArray &passphrase) = 0;
    virtual void save(const QJsonObject &profile) = 0;
    virtual void changePassphrase(const QJsonObject &profile, const QByteArray &oldPass,
                                  const QByteArray &newPass) = 0;
    virtual void close() = 0;
};

class TorClient : public QObject {
    Q_OBJECT
public:
    using QObject::QObject;
    virtual void start() = 0;
    virtual void stop() = 0;

    // A SOCKS port is usable only after bootstrap. -1 means Tor is unavailable.
    quint16 port() const { return socksPort; }

    int progress() const { return percent; }

    ConnectionIssue issue() const { return problem; }

    int retrySeconds() const { return retry; }

signals:
    void changed();

protected:
    void setStatus(int progress, quint16 port = 0, ConnectionIssue issue = ConnectionIssue::None,
                   int retrySeconds = 0) {
        if (progress != 100)
            port = 0;
        if (percent == progress && socksPort == port && problem == issue && retry == retrySeconds)
            return;
        percent = progress;
        socksPort = port;
        problem = issue;
        retry = retrySeconds;
        emit changed();
    }

private:
    quint16 socksPort = 0;
    int percent = 0;
    ConnectionIssue problem = ConnectionIssue::None;
    int retry = 0;
};

class BlobStore : public QObject {
    Q_OBJECT
public:
    using Uploaded = std::function<void(const QJsonObject &)>;
    using Downloaded = std::function<void(const QByteArray &)>;
    using QObject::QObject;
    // Changing the route cancels outstanding requests and discards cached connections.
    virtual void setTorProxy(std::optional<quint16> port) = 0;
    virtual void upload(const QByteArray &clear, const QJsonObject &attributes, Uploaded done) = 0;
    virtual void download(const QJsonObject &info, Downloaded done) = 0;
    virtual void cancelAll() = 0;

signals:
    void connectionEvent(const echo::ConnectionEvent &event);
};

class Transport : public QObject {
    Q_OBJECT
public:
    using QObject::QObject;
    // Stops all sockets. The next sync starts only on the selected route.
    virtual void setTorProxy(std::optional<quint16> port) = 0;
    virtual void sync(const QStringList &tags, const QJsonArray &outbox) = 0;
    // Requests stored events by ID, in this order.
    virtual void recover(const QStringList &ids) = 0;
    virtual void reconnect() = 0;
    virtual void stop() = 0;

signals:
    void received(const QJsonObject &event);
    void accepted(const QString &id);
    void online(int relayCount);
    void relayActivity(int total, bool retrying);
    void connectionEvent(const echo::ConnectionEvent &event);
};
} // namespace echo
