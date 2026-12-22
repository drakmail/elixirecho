#include "actions.h"
#include "domain/posts.h"
#include "protocol/control.h"
#include "protocol/crypto.h"
#include "protocol/nostr.h"
#include <QJsonDocument>
#include <QSet>

namespace echo {
void Account::remember(const QString &id) {
    seen.append(id);
    if (seen.size() > 5000)
        seen.removeFirst();
}

void Account::queue(const QString &id, const QJsonObject &event) {
    ensure(outbox.size() < 2000, "queue");
    QJsonObject entry{{"chat", id}, {"event", event}};
    // Device notifications can outlive their link. Keep their route locally,
    // outside the signed event. Chat events always follow the owning chat.
    if (!chats.contains(id))
        entry["net"] = networkName(usesTor());
    outbox.append(entry);
    remember(event["id"].toString());
}

bool Account::canPublish(const QJsonValue &entry) const {
    const auto it = chats.constFind(entry["chat"].toString());
    if (it != chats.cend())
        return onNetwork(*it);
    return matchesNetwork(entry["net"]);
}

void Account::acknowledge(const QString &eventId) {
    for (int i = 0; i < outbox.size(); ++i) {
        const auto item = outbox.at(i);
        if (item["event"]["id"] != eventId || !canPublish(item))
            continue;
        const auto id = item["chat"].toString();
        if (chats.contains(id))
            chat(id).history.markSent(eventId, now());
        outbox.removeAt(i);
        break;
    }
}

QStringList Account::subscriptions() const {
    QStringList tags;
    for (const auto &d : devices)
        tags << d.channel.tag(true) << d.channel.tag(true, true);
    if (preview && preview->viaTor == usesTor())
        tags.append(crypto::tag(preview->invite.secret, "hello"));
    for (const auto &o : offers) {
        if (!onNetwork(o.chat))
            continue;
        if (o.outgoing) {
            tags.append(crypto::tag(o.invite.secret, "join"));
        } else {
            tags.append(crypto::tag(o.invite.secret, "welcome"));
            if (o.keys)
                tags.append(crypto::tag(o.invite.secret, "hello"));
        }
    }
    for (const auto &c : chats) {
        if (!onNetwork(c) || !c.mls || c.prefs["removed"].toBool())
            continue;
        tags.append(c.tag);
        if (c.isAdmin() || !c.renewals.isEmpty())
            tags.append(control::tag(c.tag));
        if (!c.rejoin.isEmpty())
            tags.append(c.rejoin["wt"].toString());
    }
    tags.removeDuplicates();
    return tags;
}

bool Account::incoming(const QJsonObject &event, const QByteArray &unpacked) {
    const auto tag = nostr::destination(event);
    const auto eventId = event["id"].toString();
    const auto kind = event["kind"].toInt();
    const auto created = event["created_at"].toInteger();
    const auto time = now();
    if (tag.isEmpty() || seen.contains(eventId) || (kind != nostr::Stored && kind != nostr::Ephemeral) ||
        created > time / 1000 + 300 || created < (time - Day * 31) / 1000 || !nostr::verify(event))
        return false;
    const auto inlineBody = event["content"].toString().toLatin1();
    if (inlineBody.startsWith("~blob ") != !unpacked.isEmpty())
        return false;
    const auto &body = unpacked.isEmpty() ? inlineBody : unpacked;
    if (preview && preview->viaTor == usesTor() && crypto::tag(preview->invite.secret, "hello") == tag) {
        // Peeking must be repeatable after the dialog is closed.
        preview->hello = readHello(preview->invite, body);
        return true;
    }
    for (auto &c : chats) {
        if (!onNetwork(c))
            continue;
        if (c.mls && kind == nostr::Stored && c.canReceive() &&
            (control::tag(c.tag) == tag || c.rejoin.value("wt") == tag)) {
            readUpdate(c, body, c.rejoin.value("wt") == tag);
            remember(eventId);
            return true;
        }
        if (c.tag == tag && c.mls && !c.prefs.value("removed").toBool()) {
            receive(c, QByteArray::fromBase64(body, QByteArray::AbortOnBase64DecodingErrors));
            remember(eventId);
            return true;
        }
    }
    if (kind != nostr::Stored)
        return false;
    if (devicePacket(tag, body)) {
        remember(eventId);
        return true;
    }
    for (auto &o : offers) {
        if (!onNetwork(o.chat))
            continue;
        const auto &secret = o.invite.secret;
        if (o.outgoing && tag == crypto::tag(secret, "join")) {
            acceptJoin(o, crypto::unseal(secret, "join", body));
        } else if (!o.outgoing && tag == crypto::tag(secret, "welcome")) {
            acceptWelcome(o, crypto::unseal(secret, "welcome", body));
        } else if (!o.outgoing && o.keys && tag == crypto::tag(secret, "hello")) {
            const auto h = readHello(o.invite, body);
            o.first = h.message;
            auto &c = chat(o.chat);
            c.name = h.groupName.isEmpty() ? h.name : h.groupName;
            c.avatar = cleanAvatar(h.avatar);
            c.group = !h.groupName.isEmpty();
            c.prefs["approval"] = h.approval;
        } else {
            continue;
        }
        remember(eventId);
        return true;
    }
    return false;
}

void Account::receive(Conversation &c, const QByteArray &message) {
    const auto epoch = MlsGroup::messageEpoch(message, c.mls->id());
    if (epoch > c.mls->epoch()) {
        // A relay may answer a query newest first. Store only bounded, same-group
        // ciphertext. Authentication happens after its preceding commit arrives.
        if (epoch - c.mls->epoch() <= 200 && message.size() <= 131072) {
            const auto encoded = to64(message);
            for (const auto entry : std::as_const(c.buffered))
                if (entry.toObject()["body"] == encoded)
                    return;
            if (c.buffered.size() >= 100)
                c.buffered.removeFirst();
            c.buffered.append(QJsonObject{{"epoch", qint64(epoch)}, {"body", encoded}});
            if (!c.prefs.contains("behind"))
                c.prefs["behind"] = now();
        }
        return;
    }
    auto next = *c.mls;
    Received r;
    if (epoch < c.mls->epoch()) {
        if (!c.receivers.contains(epoch))
            return;
        r = c.mls->readDelayed(c.receivers[epoch], message);
        if (r.isCommit)
            return;
    } else {
        r = next.receive(message, c.admin);
    }
    if (r.removed) {
        if (r.readmitted && (!c.renewals.isEmpty() || !c.rejoin.isEmpty()))
            return;
        c.prefs["removed"] = true;
        c.mls.reset();
        c.roster = {};
        c.receivers.clear();
        c.buffered = {};
        c.scheduled = {};
        c.outbound = {};
        c.renewals = {};
        c.rejoin = {};
        c.tag.clear();
        return;
    }
    if (!r.isCommit) {
        c.mls = std::move(next);
        if (c.canReceive()) {
            const auto sender = c.roster.at(r.sender);
            receivePayload(c, sender, QJsonDocument::fromJson(r.plaintext).object());
        }
        return;
    }
    QJsonObject cert;
    if (c.group && !r.authenticatedData.isEmpty())
        cert = control::checkHandOver(*c.mls, next, c.roster.at(c.admin).signingKey, r.authenticatedData);
    c.installRotation(std::move(next), cert.isEmpty() ? c.admin : cert.value("l").toInt());
    if (!cert.isEmpty())
        control::appendCertificate(c.adminCerts, cert);
    afterRotation(c);
    drain(c);
}

void Account::drain(Conversation &c) {
    for (int i = 0; i < c.buffered.size() && c.mls;) {
        if (quint64(c.buffered.at(i)["epoch"].toInteger()) > c.mls->epoch()) {
            ++i;
            continue;
        }
        const auto entry = c.buffered.takeAt(i);
        try {
            receive(c, from64(entry["body"]));
        } catch (const std::exception &) {
            // One invalid buffered packet must not prevent the commit.
        }
    }
    if (c.buffered.isEmpty())
        c.prefs.remove("behind");
}

bool Account::maintain(qint64 time) {
    bool dirty = false;
    for (const auto &id : devices.keys()) {
        auto &d = device(id);
        if (!d.confirmed && time - d.created > 10 * 60000) {
            unlinkDevice(id, false);
            dirty = true;
        } else if (d.confirmed) {
            dirty |= shareConversations(d);
        }
    }
    for (int i = outbox.size() - 1; i >= 0; --i) {
        const auto entry = outbox.at(i);
        const auto event = entry["event"];
        const auto age = time - event["created_at"].toInteger() * 1000;
        qint64 limit = event["kind"].toInt() == nostr::Ephemeral ? 20000 : Day * 30;
        for (const auto tag : event["tags"].toArray()) {
            const auto values = tag.toArray();
            if (values.size() == 2 && values.at(0) == "expiration")
                limit = (values.at(1).toString().toLongLong() - event["created_at"].toInteger()) * 1000;
        }
        if (age > limit) {
            const auto id = entry["chat"].toString();
            if (chats.contains(id))
                for (auto &m : chat(id).history.items)
                    if (m.value("event") == event["id"]) {
                        m.remove("event");
                        m["status"] = "failed";
                    }
            outbox.removeAt(i);
            dirty = true;
        }
    }
    dirty |= offers.removeIf([&](auto it) {
        const auto &o = it.value();
        return !o.used.isEmpty() && time - o.created > 7 * Day;
    }) > 0;
    for (auto &c : chats) {
        QJsonArray gone;
        QSet<QString> expired;
        for (int i = 0; i < c.history.items.size(); ++i) {
            const auto &m = c.history.items.at(i);
            const bool timed = History::expired(m, time);
            if (timed || (m["type"] == "post" && time - m["ts"].toInteger() > posts::Lifetime)) {
                const auto uid = m["uid"].toString();
                if (timed)
                    gone.append(History::ref(uid));
                expired.insert(uid);
                c.files.remove(uid);
                if (m["unread"].toBool())
                    --c.history.unread;
                dirty = true;
            } else if (History::isTemporary(m) && m["mine"].toBool() && m["status"] == "sent" &&
                       m["delivery"].toString().isEmpty() &&
                       time - m["sentAt"].toInteger(m["receivedAt"].toInteger()) >= 20000) {
                auto &outgoing = c.history.items[i];
                outgoing["status"] = "undelivered";
                outgoing.remove("sentAt");
                dirty = true;
            }
        }
        if (!expired.isEmpty())
            c.history.items.removeIf([&](const auto &m) { return expired.contains(m["uid"].toString()); });
        if (!c.canReceive())
            continue;
        if (!gone.isEmpty()) {
            if (onNetwork(c) && c.canSend())
                transmitReferences(c, {{"t", "gone"}}, gone);
            c.receivers.clear();
            c.rotated = 1;
        }
        // Local expiry still applies to paused chats. Key rotations, profile
        // updates and scheduled messages wait for the original network.
        if (!onNetwork(c))
            continue;
        dirty |= publishProfile(c);
        if (!c.isAdmin() && !c.buffered.isEmpty() && time - c.prefs.value("behind").toInteger() >= 120000 &&
            time - c.rejoin.value("at").toInteger() >= 600000) {
            refreshLeaf(c, time, true);
            dirty = true;
        } else if (!c.isAdmin() && time - c.rotated > Day &&
                   (c.renewals.isEmpty() ||
                    time - c.renewals.at(c.renewals.size() - 1)["at"].toInteger() > Day)) {
            refreshLeaf(c, time);
            dirty = true;
        } else if (c.isAdmin() && c.roster.leaves.size() > 1 && time - c.rotated > Day) {
            c.retainReceiver();
            const auto update = c.mls->commit({});
            c.rotated = time;
            c.updateRoster();
            queue(c.id, nostr::packet(c.tag, update.commit.toBase64()));
            dirty = true;
        }
        if (!c.canSend())
            continue;
        for (int i = 0; i < c.scheduled.size();) {
            if (c.scheduled.at(i)["at"].toInteger() > time) {
                ++i;
                continue;
            }
            const auto pending = c.scheduled.takeAt(i);
            transmit(c, {{"text", pending["text"]}}, true);
            dirty = true;
        }
    }
    return dirty;
}
} // namespace echo
