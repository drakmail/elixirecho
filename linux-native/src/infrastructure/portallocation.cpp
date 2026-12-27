#include "portallocation.h"
#include <QDBusConnection>
#include <QDBusMessage>
#include <QDBusPendingCallWatcher>
#include <QDBusPendingReply>
#include <QRandomGenerator>

namespace echo {
namespace {
constexpr auto service = "org.freedesktop.portal.Desktop";
constexpr auto root = "/org/freedesktop/portal/desktop";
constexpr auto locations = "org.freedesktop.portal.Location";
constexpr auto requests = "org.freedesktop.portal.Request";
constexpr auto sessions = "org.freedesktop.portal.Session";

QString token() {
    return "echo_" + QString::number(QRandomGenerator::global()->generate64(), 16);
}

QDBusMessage call(const QString &method) {
    return QDBusMessage::createMethodCall(service, root, locations, method);
}

void closePath(const QString &path, const QString &interface) {
    if (!path.isEmpty())
        QDBusConnection::sessionBus().send(QDBusMessage::createMethodCall(service, path, interface, "Close"));
}
} // namespace

PortalLocation::~PortalLocation() {
    stop();
}

void PortalLocation::disconnectRequest() {
    if (request.isEmpty())
        return;
    QDBusConnection::sessionBus().disconnect(service, request, requests, "Response", this,
                                             SLOT(response(uint, QVariantMap)));
    request.clear();
}

void PortalLocation::stop() {
    ++generation;
    approved = false;
    first = {};
    closePath(request, requests);
    disconnectRequest();
    if (!session.isEmpty()) {
        auto bus = QDBusConnection::sessionBus();
        bus.disconnect(service, root, locations, "LocationUpdated", this,
                       SLOT(updated(QDBusObjectPath, QVariantMap)));
        bus.disconnect(service, session, sessions, "Closed", this, SLOT(closed(QVariantMap)));
        closePath(session, sessions);
        session.clear();
    }
}

void PortalLocation::start() {
    stop();
    auto bus = QDBusConnection::sessionBus();
    if (!bus.isConnected()) {
        emit failed();
        return;
    }
    auto create = call("CreateSession");
    create << QVariantMap{{"session_handle_token", token()}, {"accuracy", 5u}, {"time-threshold", 20u}};
    auto *watcher = new QDBusPendingCallWatcher(bus.asyncCall(create), this);
    connect(watcher, &QDBusPendingCallWatcher::finished, this, [this, attempt = generation](auto *w) {
        QDBusPendingReply<QDBusObjectPath> reply = *w;
        w->deleteLater();
        if (generation != attempt) {
            if (!reply.isError())
                closePath(reply.value().path(), sessions);
            return;
        }
        if (reply.isError()) {
            emit failed();
            return;
        }
        session = reply.value().path();
        startSession(attempt);
    });
}

void PortalLocation::startSession(int attempt) {
    auto bus = QDBusConnection::sessionBus();
    const auto handle = token();
    const auto sender = bus.baseService().mid(1).replace('.', '_');
    request = QString(root) + "/request/" + sender + "/" + handle;
    // Subscribe before Start. The portal can signal the approval and its
    // first fix before the asynchronous method reply has been delivered.
    if (!bus.connect(service, request, requests, "Response", this, SLOT(response(uint, QVariantMap))) ||
        !bus.connect(service, session, sessions, "Closed", this, SLOT(closed(QVariantMap))) ||
        !bus.connect(service, root, locations, "LocationUpdated", this,
                     SLOT(updated(QDBusObjectPath, QVariantMap)))) {
        emit failed();
        return;
    }
    auto start = call("Start");
    start << QVariant::fromValue(QDBusObjectPath(session)) << QString{}
          << QVariantMap{{"handle_token", handle}};
    auto *watcher = new QDBusPendingCallWatcher(bus.asyncCall(start), this);
    connect(watcher, &QDBusPendingCallWatcher::finished, this, [this, attempt](auto *w) {
        QDBusPendingReply<QDBusObjectPath> reply = *w;
        w->deleteLater();
        if (attempt != generation || request.isEmpty())
            return;
        if (reply.isError()) {
            emit failed();
            return;
        }
        const auto actual = reply.value().path();
        if (actual == request)
            return;
        disconnectRequest();
        request = actual;
        if (!QDBusConnection::sessionBus().connect(service, request, requests, "Response", this,
                                                   SLOT(response(uint, QVariantMap))))
            emit failed();
    });
}

void PortalLocation::response(uint code, const QVariantMap &) {
    if (request.isEmpty())
        return;
    disconnectRequest();
    if (code != 0) {
        emit failed();
        return;
    }
    approved = true;
    if (!first.isEmpty())
        emit coordinates(std::exchange(first, {}));
}

void PortalLocation::updated(const QDBusObjectPath &handle, const QVariantMap &location) {
    if (session.isEmpty() || handle.path() != session)
        return;
    auto field = [&](const QString &key) {
        return QJsonValue::fromVariant(location.value(key));
    };
    const QJsonObject point{
        {"lat", field("Latitude")}, {"lon", field("Longitude")}, {"acc", field("Accuracy")}};
    if (approved)
        emit coordinates(point);
    else
        first = point;
}

void PortalLocation::closed(const QVariantMap &) {
    if (!session.isEmpty())
        emit failed();
}
} // namespace echo
