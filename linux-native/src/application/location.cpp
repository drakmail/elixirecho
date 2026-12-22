#include "location.h"
#include "account.h"
#include "domain/content.h"

namespace echo {
Location::Location(std::unique_ptr<LocationPort> source) : port(std::move(source)) {
    timer.setSingleShot(true);
    connect(&timer, &QTimer::timeout, this, [this] {
        if (acquiring)
            fail();
        else
            clear();
    });
    if (port) {
        connect(port.get(), &LocationPort::coordinates, this, &Location::received);
        connect(port.get(), &LocationPort::failed, this, &Location::fail);
    }
}

Location::~Location() {
    if (port)
        port->stop();
}

void Location::clear() {
    timer.stop();
    acquiring = false;
    position = {};
    target.clear();
    uid.clear();
    pending.clear();
    until = lastSent = 0;
    if (port)
        port->stop();
    emit changed();
}

void Location::locate() {
    if (!port) {
        emit unavailable();
        return;
    }
    if (!target.isEmpty() || !pending.isEmpty() || acquiring)
        return;
    acquiring = true;
    position = {};
    timer.start(30000);
    emit changed();
    port->start();
}

void Location::received(const QJsonObject &raw) {
    const auto point = content::position(raw);
    if (point.isEmpty())
        return;
    const auto now = Account::now();
    if (!target.isEmpty()) {
        if (now >= until) {
            clear();
            return;
        }
        if (now - lastSent < 20000 || point == position)
            return;
        lastSent = now;
        position = point;
        emit transmit("locationUpdate", {{"chat", target}, {"uid", uid}, {"value", point.toVariantMap()}});
    } else if (acquiring) {
        acquiring = false;
        timer.stop();
        position = point;
        emit changed();
    }
}

void Location::sendPoint(const QString &chat, int seconds) {
    if (acquiring || chat.isEmpty() || position.isEmpty() || !pending.isEmpty() || !target.isEmpty() ||
        seconds < 0 || seconds > 8 * 3600)
        return;
    auto fields = position.toVariantMap();
    fields["seconds"] = seconds;
    fields["chat"] = chat;
    pending = chat;
    lastSent = Account::now();
    until = lastSent + seconds * 1000LL;
    emit transmit("location", fields);
}

void Location::sent(const QString &message) {
    if (pending.isEmpty())
        return;
    const auto remaining = until - Account::now();
    if (message.isEmpty() || remaining <= 0) {
        clear();
        return;
    }
    target = std::exchange(pending, {});
    uid = message;
    timer.start(int(remaining));
    emit changed();
}

void Location::cancel() {
    if (target.isEmpty() && pending.isEmpty())
        clear();
}

void Location::stop() {
    const auto chat = target, id = uid;
    clear();
    if (!chat.isEmpty() && !id.isEmpty())
        emit transmit("locationUpdate",
                      {{"chat", chat}, {"uid", id}, {"value", QVariantMap{{"stop", true}}}});
}

void Location::fail() {
    stop();
    emit unavailable();
}

void Location::refresh(const QJsonObject &chat) {
    if (target.isEmpty())
        return;
    if (chat["id"] == target && chat["writable"].toBool()) {
        for (const auto entry : chat["items"].toArray()) {
            const auto item = entry.toObject();
            if (item["uid"] != uid || !item["mine"].toBool() || !item["loc"].isObject())
                continue;
            if (item["loc"]["until"].toInteger() <= Account::now())
                break;
            if (chat["prefs"]["strict"]["active"].toBool())
                stop();
            return;
        }
    }
    clear();
}
} // namespace echo
