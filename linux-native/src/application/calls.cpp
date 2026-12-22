#include "calls.h"
#include "account.h"

namespace echo {
Calls::Calls(std::unique_ptr<CallPort> media) : port(std::move(media)) {
    timer.setInterval(1000);
    connect(&timer, &QTimer::timeout, this, &Calls::tick);
    if (!port)
        return;
    connect(port.get(), &CallPort::description, this, [this](const QString &key, const QString &sdp) {
        if (!active() || !peers.contains(key))
            return;
        const bool mine = peers[key].offered;
        if (!group && mine)
            phase = "ringing";
        signalPeer(mine ? "offer" : "answer", group ? key : QString{}, sdp);
        emit changed();
    });
    connect(port.get(), &CallPort::connected, this, [this](const QString &key) {
        if (!active() || !peers.contains(key))
            return;
        peers[key].connected = true;
        phase = "connected";
        if (!connectedAt)
            connectedAt = Account::now();
        emit changed();
    });
    connect(port.get(), &CallPort::failed, this, [this](const QString &key) {
        if (group)
            drop(key);
        else if (active() && peers.contains(key))
            finish("failed", true);
    });
    connect(port.get(), &CallPort::mediaFailed, this, [this] { finish("media", true); });
}

Calls::~Calls() {
    if (port)
        port->stop();
}

QVariantMap Calls::info() const {
    if (!active())
        return {};
    QVariantList participants;
    for (const auto &[key, p] : peers.asKeyValueRange())
        participants << QVariantMap{{"key", key}, {"name", p.name}, {"connected", p.connected}};
    const auto duration = connectedAt ? qMax<qint64>(0, (Account::now() - connectedAt) / 1000) : 0;
    const auto clock = QStringLiteral("%1:%2").arg(duration / 60).arg(duration % 60, 2, 10, QLatin1Char('0'));
    return {{"chat", chat},
            {"name", name},
            {"caller", caller},
            {"video", video},
            {"camera", cameraOn},
            {"group", group},
            {"participants", participants},
            {"muted", muted},
            {"status", phase},
            {"time", clock}};
}

QVariantMap Calls::ongoing() const {
    QVariantMap map;
    for (const auto &[id, c] : live.asKeyValueRange())
        if (!c.participants.isEmpty())
            map.insert(id, QVariantMap{{"video", c.video}, {"count", c.participants.size()}});
    return map;
}

void Calls::prepare(const QVariantMap &c, bool withVideo, const QString &callId, bool initiator) {
    chat = c["id"].toString();
    self = c["leaf"].toString();
    name = c["name"].toString();
    group = c["group"].toBool();
    video = withVideo;
    cameraOn = withVideo;
    cid = callId;
    started = Account::now();
    lastAnnouncement = started;
    phase = initiator ? "starting" : "incoming";
    outgoing = initiator;
    timer.start();
}

void Calls::dial(const QVariantMap &conversation, bool withVideo) {
    if (!port || active() || !conversation["callable"].toBool())
        return;
    const auto current = live.value(conversation["id"].toString());
    const bool join = conversation["group"].toBool() && !current.participants.isEmpty();
    prepare(conversation, join ? current.video : withVideo, join ? current.id : Account::randomId(), !join);
    begin();
}

void Calls::begin() {
    phase = "connecting";
    if (!port->start(video, group)) {
        finish("media", false);
        return;
    }
    if (group) {
        phase = outgoing ? "ringing" : "connecting";
        signalPeer(outgoing ? "ring" : "join");
    } else {
        connectTo("direct", name, offer);
    }
    emit changed();
}

void Calls::signalPeer(const QString &kind, const QString &to, const QString &sdp) {
    QJsonObject packet{{"k", kind}, {"cid", cid}, {"video", video}};
    if (!to.isEmpty())
        packet["to"] = to;
    if (!sdp.isEmpty())
        packet["sdp"] = sdp;
    emit send(chat, packet);
}

void Calls::connectTo(const QString &key, const QString &label, const QString &sdp, qint64 remoteTs) {
    if (peers.contains(key))
        port->drop(key);
    else if (peers.size() >= 7)
        return;
    peers.insert(key, Peer{label, Account::now(), sdp.isEmpty(), remoteTs});
    try {
        port->connectTo(key, sdp);
    } catch (const std::exception &) {
        if (group)
            drop(key);
        else
            finish("failed", true);
    }
    emit changed();
}

void Calls::drop(const QString &key) {
    if (!peers.remove(key))
        return;
    port->drop(key);
    if (connectedAt && peers.isEmpty())
        finish("hangup", true);
    else
        emit changed();
}

void Calls::accept() {
    if (phase != "incoming")
        return;
    port->ring(false);
    if (group)
        remoteKey.clear();
    begin();
}

void Calls::hangup() {
    finish(phase == "incoming" ? "declined" : connectedAt ? "hangup" : "cancelled", true);
}

void Calls::toggleMute() {
    if (!active() || phase == "incoming")
        return;
    muted = !muted;
    port->mute(muted);
    emit changed();
}

void Calls::toggleCamera() {
    if (!active() || !video || phase == "incoming")
        return;
    cameraOn = !cameraOn;
    port->camera(cameraOn);
    emit changed();
}

void Calls::display(const QString &key, QObject *sink) {
    if (port && active())
        port->display(key, sink);
}

void Calls::finish(const QString &reason, bool notify) {
    if (!active())
        return;
    if (notify && (!group || phase != "incoming")) {
        QJsonObject end{{"k", group ? "leave" : "end"}, {"cid", cid}};
        if (!group)
            end["r"] = reason;
        emit send(chat, end);
    }
    if (port) {
        port->ring(false);
        port->stop();
    }
    chat.clear();
    cid.clear();
    self.clear();
    caller.clear();
    remoteKey.clear();
    name.clear();
    offer.clear();
    peers.clear();
    phase.clear();
    muted = cameraOn = outgoing = video = group = false;
    started = connectedAt = lastAnnouncement = 0;
    if (live.isEmpty())
        timer.stop();
    emit changed();
    emit ended(reason);
}

void Calls::reset() {
    live.clear();
    emit ongoingChanged();
    finish("closed", false);
    timer.stop();
}

void Calls::refresh(const QVariantMap &conversation) {
    if (!active())
        return;
    const auto members = conversation["leaves"].toStringList();
    if (!conversation["callable"].toBool() || conversation["id"] != chat || conversation["leaf"] != self ||
        (!remoteKey.isEmpty() && !members.contains(remoteKey))) {
        live.remove(chat);
        emit ongoingChanged();
        finish("closed", false);
        return;
    }
    // The WebRTC connection outlives an MLS commit. Revoke media access
    // immediately when a member or one of their linked devices leaves.
    if (!group)
        return;
    if (live.contains(chat)) {
        auto &people = live[chat].participants;
        const bool changed = people.removeIf([&](auto it) { return !members.contains(it.key()); }) > 0;
        if (people.isEmpty())
            live.remove(chat);
        if (changed)
            emit ongoingChanged();
    }
    for (const auto &key : peers.keys())
        if (!members.contains(key))
            drop(key);
}

void Calls::missedSignal() {
    finish("failed", false);
}

void Calls::incoming(const QVariantMap &conv, const QJsonObject &packet, bool audible) {
    if (!port || !conv["callable"].toBool())
        return;
    const auto id = conv["id"].toString();
    const auto data = packet["data"].toObject();
    const auto key = packet["sender"].toString(), label = packet["name"].toString();
    const auto kind = data["k"].toString(), remote = data["cid"].toString();
    const auto sdp = data["sdp"].toString();
    const bool mine = packet["mine"].toBool(), isGroup = conv["group"].toBool();
    const auto ts = packet["ts"].toInteger(), age = Account::now() - ts;
    if (age > 90000 || age < -30000 || !isHex(remote, 16) || !conv["leaves"].toStringList().contains(key))
        return;
    if (isGroup && !mine && (kind == "join" || kind == "ring" || kind == "here" || kind == "leave")) {
        if (kind == "leave") {
            if (live.contains(id) && live[id].id == remote) {
                live[id].participants.remove(key);
                if (live[id].participants.isEmpty())
                    live.remove(id);
            }
        } else {
            auto &seen = live[id];
            if (seen.id != remote)
                seen = Live{remote, data["video"].toBool(), {}};
            seen.participants.insert(key, Account::now());
            if (!timer.isActive())
                timer.start();
        }
        emit ongoingChanged();
    }
    if (kind == (isGroup ? "ring" : "offer")) {
        if (mine || age > 60000)
            return;
        if (active()) {
            if (!isGroup && (remote != cid || chat != id))
                emit send(id, {{"k", "end"}, {"cid", remote}, {"r", "busy"}});
            return;
        }
        prepare(conv, data["video"].toBool(), remote, false);
        remoteKey = key;
        offer = sdp;
        caller = label;
        if (audible)
            port->ring(true);
        emit changed();
        emit ringing(chat, name);
        return;
    }
    if (!active() || chat != id || remote != cid || group != isGroup)
        return;
    if (mine) {
        if (phase == "incoming" && (kind == "answer" || kind == "join" || kind == "end"))
            finish("elsewhere", false);
        return;
    }
    if (kind == "end" && !group) {
        const auto reason = data["r"].toString();
        finish(reason == "declined" || reason == "busy" ? reason : "hangup", false);
    } else if (kind == "leave" && group) {
        if (phase == "incoming" && !live.contains(id))
            finish("cancelled", false);
        else
            drop(key);
    } else if (phase == "incoming") {
        return;
    } else if (kind == "join" && group) {
        if (peers.contains(key) && peers[key].remoteTs >= ts)
            return;
        connectTo(key, label, {}, ts);
    } else if (kind == "offer" && group && data["to"] == self) {
        if (peers.contains(key) && peers[key].offered && !peers[key].answered && self < key)
            return;
        connectTo(key, label, sdp, ts);
    } else if (kind == "answer" && (!group || data["to"] == self)) {
        const auto k = group ? key : QStringLiteral("direct");
        if (!peers.contains(k) || !peers[k].offered || peers[k].answered)
            return;
        peers[k].answered = true;
        if (!group)
            remoteKey = key;
        if (!connectedAt)
            phase = "connecting";
        try {
            port->answer(k, sdp);
        } catch (const std::exception &) {
            if (group)
                drop(k);
            else
                finish("failed", true);
        }
        emit changed();
    }
}

void Calls::tick() {
    const auto time = Account::now();
    bool dirty = false;
    for (auto &entry : live)
        dirty |= entry.participants.removeIf([time](auto it) { return time - it.value() > 90000; }) > 0;
    live.removeIf([](auto it) { return it.value().participants.isEmpty(); });
    if (dirty)
        emit ongoingChanged();
    if (!active()) {
        if (live.isEmpty())
            timer.stop();
        return;
    }
    if (!connectedAt && time - started >= 45000) {
        finish("noAnswer", phase != "incoming");
        return;
    }
    if (group && phase != "incoming" && time - lastAnnouncement >= 40000) {
        lastAnnouncement = time;
        signalPeer("here");
    }
    if (connectedAt)
        emit changed();
}
} // namespace echo
