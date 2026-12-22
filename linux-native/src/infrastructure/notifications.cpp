#include "notifications.h"
#include <QDBusConnection>
#include <QDBusMessage>
#include <QDBusPendingCallWatcher>
#include <QDBusPendingReply>

namespace echo {
namespace {
constexpr auto service = "org.freedesktop.Notifications";
constexpr auto path = "/org/freedesktop/Notifications";

QDBusMessage method(const QString &name) {
    return QDBusMessage::createMethodCall(service, path, service, name);
}

void closeNotification(uint id) {
    if (!id)
        return;
    auto msg = method("CloseNotification");
    msg << id;
    QDBusConnection::sessionBus().send(msg);
}
} // namespace

Notifications::Notifications(QObject *parent) : QObject(parent) {
    auto bus = QDBusConnection::sessionBus();
    bus.connect(service, path, service, "ActionInvoked", this, SLOT(action(uint, QString)));
    bus.connect(service, path, service, "NotificationClosed", this, SLOT(closed(uint, uint)));
}

Notifications::~Notifications() {
    clear();
}

void Notifications::clear() {
    pending.clear();
    for (const auto id : std::as_const(ids))
        closeNotification(id);
    ids.clear();
}

void Notifications::dismiss(const QString &chat) {
    pending.remove(chat);
    closeNotification(ids.take(chat));
}

void Notifications::show(const QString &chat, const QString &title, const QString &preview) {
    auto bus = QDBusConnection::sessionBus();
    if (!bus.isConnected())
        return;
    const auto request = ++next;
    pending[chat] = request;
    auto msg = method("Notify");
    const auto body = preview.isEmpty() ? tr("New message") : preview;
    const QVariantMap hints{{"desktop-entry", "echolinux"}, {"category", "im.received"}, {"transient", true}};
    msg << QStringLiteral("Echo") << ids.value(chat) << QStringLiteral("echolinux") << title.toHtmlEscaped()
        << body.toHtmlEscaped() << QStringList{"default", tr("Open chat")} << hints << 6000;
    auto *watcher = new QDBusPendingCallWatcher(bus.asyncCall(msg, 3000), this);
    connect(watcher, &QDBusPendingCallWatcher::finished, this, [this, watcher, chat, request] {
        watcher->deleteLater();
        QDBusPendingReply<uint> reply = *watcher;
        if (reply.isError())
            return;
        if (pending.value(chat) != request) {
            if (ids.value(chat) != reply.value())
                closeNotification(reply.value());
            return;
        }
        pending.remove(chat);
        ids[chat] = reply.value();
    });
}

void Notifications::action(uint id, const QString &name) {
    const auto chat = ids.key(id);
    if (chat.isEmpty() || name != "default")
        return;
    dismiss(chat);
    emit opened(chat);
}

void Notifications::closed(uint id, uint) {
    ids.remove(ids.key(id));
}
} // namespace echo
