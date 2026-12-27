#include "actions.h"
#include "domain/content.h"
#include "protocol/crypto.h"
#include "protocol/attachment.h"
#include "protocol/nostr.h"
#include <QJsonDocument>
#include <QSet>
#include <QRegularExpression>

namespace echo {
namespace {
QJsonObject callData(const QJsonObject &input, bool group) {
    const auto cid = input["cid"].toString(), kind = input["k"].toString(), to = input["to"].toString();
    const auto sdp = input["sdp"].toString();
    if (!isHex(cid, 16) || (!to.isEmpty() && !isHex(to, 16)))
        return {};
    QJsonObject p{{"t", "call"}, {"cid", cid}, {"k", kind}, {"video", input["video"].toBool()}};
    if (kind == "offer" || kind == "answer") {
        if (group != !to.isEmpty() || !sdp.startsWith("v=0") || sdp.size() > 30000 || sdp.contains(QChar(0)))
            return {};
        if (group)
            p["to"] = to;
        p["sdp"] = sdp;
    } else if (!group && kind == "end") {
        p["r"] = cleanName(input["r"].toString(), 20);
    } else if (!group || !(kind == "ring" || kind == "here" || kind == "join" || kind == "leave")) {
        return {};
    }
    return p;
}

void updateStrict(Conversation &c, bool local, bool on, int ttl) {
    auto s = c.prefs["strict"].toObject();
    s[local ? "me" : "peer"] = on;
    if (on)
        s["ttl"] = ttl == 60 || ttl == 600 ? ttl : 300;
    if (s["me"].toBool() == s["peer"].toBool())
        s["active"] = on;
    if (s.value("active").toBool())
        c.prefs.remove("draft");
    c.prefs["strict"] = s;
}

void storeFile(Conversation &c, const QJsonObject &p, const QString &uid) {
    if ((p["t"] == "file" || p["t"] == "post") && p["file"].isObject() &&
        !c.history.find(uid)["deleted"].toBool()) {
        const auto f = p["file"].toObject();
        if (attachment::valid(f))
            c.files.insert(uid, f);
    }
}
} // namespace

bool Account::publishProfile(Conversation &c) {
    const auto version = preferences.value("avatarVersion").toInteger();
    if (!version || !onNetwork(c) || !c.canSend() || c.roster.leaves.size() < 2)
        return false;
    const auto stamp = QString::number(version) + "/" + QString::number(c.roster.leaves.size());
    if (c.prefs.value("sentProfile") == stamp)
        return false;
    c.prefs["sentProfile"] = stamp;
    const QJsonObject profile{{"a", avatar}, {"d", preferences.value("photo")}, {"v", version}};
    auto profiles = c.prefs.value("profiles").toObject();
    profiles[c.roster.self().author.person] = profile;
    c.prefs["profiles"] = profiles;
    c.updateRoster();
    auto payload = profile;
    payload["t"] = "prof";
    transmit(c, payload, false);
    return true;
}

void Account::setGroupPicture(const QString &id, const QString &icon, const QString &picture) {
    auto &c = chatOnNetwork(id);
    ensure(c.canSend() && c.group && c.roster.at(c.admin).author.mine);
    const auto photo = content::photo(picture);
    ensure(picture.isEmpty() || !photo.isEmpty(), "content");
    c.avatar = photo.isEmpty() ? cleanAvatar(icon) : QString{};
    c.prefs["photo"] = photo;
    const auto v = std::max(now(), c.prefs.value("picVersion").toInteger() + 1);
    c.prefs["picVersion"] = v;
    if (c.roster.leaves.size() > 1)
        transmit(c, {{"t", "gpic"}, {"a", c.avatar}, {"d", photo}, {"v", v}}, false);
}

void Account::setProfile(const QString &title, const QString &icon, const QString &picture) {
    const auto n = cleanName(title);
    ensure(!n.isEmpty(), "name");
    const auto a = cleanAvatar(icon);
    const auto photo = content::photo(picture);
    ensure(picture.isEmpty() || !photo.isEmpty(), "content");
    const bool changed = (!name.isEmpty() && a != avatar) || photo != preferences.value("photo").toString();
    name = n;
    avatar = a;
    if (changed) {
        preferences["photo"] = photo;
        preferences["avatarVersion"] = std::max(now(), preferences.value("avatarVersion").toInteger() + 1);
        for (auto &c : chats)
            publishProfile(c);
    }
}

void Account::rename(const QString &id, const QString &title) {
    auto &c = chat(id);
    const auto clean = cleanName(title, 60);
    if (!c.group) {
        c.prefs["label"] = clean;
        return;
    }
    ensure(onNetwork(c), "paused");
    ensure(!clean.isEmpty(), "name");
    ensure(c.isAdmin() && c.canSend());
    c.name = clean;
    c.prefs["nameVersion"] = now();
    transmit(c, {{"t", "gname"}, {"n", c.name}, {"v", c.prefs["nameVersion"]}}, false);
    for (const auto &o : std::as_const(offers))
        if (o.chat == id && o.outgoing && o.invite.shared)
            queue(id, nostr::packet(crypto::tag(o.invite.secret, "hello"),
                                    groupHelloPacket(o.invite, *c.mls, avatar, c.name, o.approve)));
}

void Account::removeMember(const QString &id, const QString &person) {
    auto &c = chatOnNetwork(id);
    ensure(c.group && c.isAdmin() && c.canSend());
    QList<quint32> leaves;
    for (const auto &p : std::as_const(c.roster.leaves))
        if (p.author.person == person && !p.author.mine)
            leaves.append(p.index);
    ensure(!leaves.isEmpty(), "missing");
    c.retainReceiver();
    auto change = c.mls->commit({}, leaves);
    c.updateRoster();
    c.rotated = now();
    queue(id, nostr::packet(c.tag, change.commit.toBase64()));
}

void Account::forget(const QString &id) {
    chats.remove(id);
    offers.removeIf([&](auto it) { return it.value().chat == id; });
    for (int i = outbox.size() - 1; i >= 0; --i)
        if (outbox.at(i)["chat"] == id)
            outbox.removeAt(i);
}

void Account::send(const QString &id, const QString &text, const QString &replyUid, bool forwarded,
                   const QJsonArray &mentions) {
    ensure(!text.trimmed().isEmpty() && text.size() <= 10000, "length");
    auto &c = chatOnNetwork(id);
    QJsonObject p{{"id", randomId()}, {"text", text}, {"ts", now()}};
    if (!replyUid.isEmpty() && !c.history.find(replyUid).isEmpty())
        p["re"] = History::ref(replyUid);
    if (forwarded)
        p["fw"] = true;
    if (c.group && (!mentions.isEmpty() || text.contains('@'))) {
        const auto requested = content::mentions(mentions);
        QJsonArray recipients;
        for (const auto &leaf : std::as_const(c.roster.leaves)) {
            const auto &a = leaf.author;
            if (a.mine || recipients.contains(a.person))
                continue;
            const QRegularExpression mention("@" + QRegularExpression::escape(a.name) +
                                             R"((?![\p{L}\p{N}]))");
            if (requested.contains(a.person) || mention.match(text).hasMatch())
                recipients.append(a.person);
            if (recipients.size() == 50)
                break;
        }
        if (!recipients.isEmpty())
            p["mn"] = recipients;
    }
    if (!c.mls) {
        ensure(!c.prefs["refused"].toBool() && !c.prefs["removed"].toBool() && !c.prefs["blocked"].toBool());
        ensure(c.history.apply(p, pendingAuthor(c, name), now(), true));
    } else {
        transmit(c, p, true);
    }
    c.prefs.remove("draft");
}

void Account::flushQueue(Conversation &c) {
    for (auto &m : c.history.items) {
        if (m["status"] == "link") {
            m["status"] = "sent";
            m["delivery"] = "d";
        } else if (m["status"] == "queued" && m.value("event").toString().isEmpty() && m["mine"].toBool()) {
            QJsonObject p{{"id", m["id"]}, {"text", m["text"]}, {"ts", m["ts"]}};
            if (m.contains("reply"))
                p["re"] = History::ref(m["reply"].toString());
            transmit(c, p, false);
            m["event"] = outbox.last()["event"]["id"];
        }
    }
}

void Account::sendPayload(const QString &id, QJsonObject payload) {
    auto &c = chatOnNetwork(id);
    const bool post = payload.value("t") == "post";
    if (post) {
        ensure(c.group && payload.value("text").toString().size() <= 4000, "length");
        if (payload.contains("file"))
            ensure(attachment::valid(payload.value("file").toObject()), "file");
    }
    transmit(c, payload, true);
    if (post)
        prunePosts(c);
}

void Account::call(const QString &id, const QJsonObject &signal) {
    auto &c = chatOnNetwork(id);
    const auto p = callData(signal, c.group);
    ensure(!p.isEmpty() && c.canSend() && c.roster.people().size() >= 2 && c.roster.people().size() <= 8);
    for (const auto &member : std::as_const(c.roster.leaves))
        ensure(!member.bot);
    transmit(c, p, false);
}

void Account::transmit(Conversation &c, QJsonObject p, bool display) {
    ensure(onNetwork(c), "paused");
    ensure(c.canSend() || (!display && p.value("t") == "rejoin" && c.canReceive()));
    if (!p.contains("id"))
        p["id"] = randomId();
    if (!p.contains("ts"))
        p["ts"] = now();
    const bool strict = display && c.prefs.value("strict")["active"].toBool();
    if (strict)
        p["x"] = c.prefs.value("strict")["ttl"].toInt(300);
    const auto bytes = json(p);
    ensure(bytes.size() <= 93000, "length");
    int ttl = 30 * 86400;
    if (p.value("t") == "call") {
        const auto kind = p.value("k").toString();
        ttl = (kind == "offer" && !c.group) || kind == "ring" ? 90
              : kind == "join" || kind == "here"              ? 60
                                                              : 0;
    }
    const bool ephemeral = p.value("x").toInt() > 0 || !ttl;
    auto event = nostr::packet(c.tag, c.mls->protect(bytes).toBase64(),
                               ephemeral ? nostr::Ephemeral : nostr::Stored, ttl);
    if (display) {
        const auto &a = c.roster.self().author;
        ensure(c.history.apply(p, a, now(), true), "content");
        const auto uid = a.key + ':' + p["id"].toString();
        for (auto it = c.history.items.rbegin(); it != c.history.items.rend(); ++it) {
            if (it->value("uid") != uid)
                continue;
            it->insert("event", event["id"]);
            break;
        }
        storeFile(c, p, uid);
    }
    queue(c.id, event);
}

void Account::control(const QString &id, const QString &uid, const QString &type, const QJsonValue &value) {
    auto &c = chat(id);
    ensure(type == "hide" || onNetwork(c), "paused");
    const auto m = c.history.find(uid);
    ensure(!m.isEmpty() && !m["deleted"].toBool(), "missing");
    if (m["type"] == "post") {
        postAction(c, uid, type, value);
        return;
    }
    if (type == "hide") {
        c.history.remove(uid);
        c.files.remove(uid);
        return;
    }
    ensure(c.canSend() && m["type"] != "dm-invite");
    const auto &author = c.roster.self().author;
    if (type == "resend") {
        // Keep the original identity for de-duplication if the first copy
        // arrived but its receipt did not. Never change the storage policy.
        const bool temporary = History::isTemporary(m);
        ensure(m["mine"].toBool() && uid.left(16) == author.key && m["type"] == "" &&
               (m["status"] == "failed" || m["status"] == "undelivered") && !m["text"].toString().isEmpty() &&
               !m.contains("event") && temporary == c.prefs.value("strict")["active"].toBool());
        QJsonObject retry{{"id", m["id"]}, {"text", m["text"]}, {"ts", now()}};
        if (temporary)
            retry["x"] = m["expiresIn"];
        if (m.contains("reply"))
            retry["re"] = History::ref(m["reply"].toString());
        if (m.contains("mn"))
            retry["mn"] = m["mn"];
        if (m["forwarded"].toBool())
            retry["fw"] = true;
        transmit(c, retry, false);
        for (auto &entry : c.history.items) {
            if (entry.value("uid") != uid)
                continue;
            entry["event"] = outbox.last()["event"]["id"];
            entry["status"] = "queued";
            break;
        }
        return;
    }
    QJsonObject p{{"id", randomId()}, {"ts", now()}, {"t", type}, {"to", History::ref(uid)}};
    if (type == "react") {
        p["e"] = value;
    } else if (type == "edit") {
        ensure(!value.toString().trimmed().isEmpty() && value.toString().size() <= 4000, "length");
        ensure(m["mine"].toBool() && m["type"] == "");
        p["text"] = value;
    } else if (type == "paid") {
        ensure(m["type"] == "pay" && !m["mine"].toBool() && value.isBool() && m["pay"]["st"].isUndefined());
        p["on"] = value;
    } else if (type == "pay-close") {
        ensure(m["type"] == "pay" && uid.left(16) == author.key && (value == "done" || value == "cancel") &&
               m["pay"]["st"].isUndefined());
        p["st"] = value;
    } else if (type == "loc-update") {
        ensure(m["type"] == "loc" && uid.left(16) == author.key && m["loc"]["until"].toInteger() > now() &&
               !m["loc"]["stopped"].toBool());
        if (value["stop"].toBool()) {
            p["stop"] = true;
        } else {
            ensure(!c.prefs.value("strict")["active"].toBool());
            const auto point = content::position(value.toObject());
            ensure(!point.isEmpty(), "position");
            for (const auto &[k, v] : point.asKeyValueRange())
                p[k.toString()] = v;
        }
    } else if (type == "poll-close") {
        ensure(m["type"] == "poll" && uid.left(16) == author.key && !m["closed"].toBool());
    } else if (type == "del") {
        ensure(m["mine"].toBool());
    } else if (type == "vote") {
        ensure(m["type"] == "poll" && !m["closed"].toBool());
        p["c"] = value.toArray();
    } else if (type == "press") {
        const auto buttons = m["buttons"].toArray();
        ensure(m["type"] == "card" && value.isString() && !value.toString().isEmpty() &&
               std::any_of(buttons.cbegin(), buttons.cend(),
                           [&](const QJsonValue &button) { return button.toArray().at(1) == value; }));
        p["b"] = value;
        for (auto &entry : c.history.items)
            if (entry.value("uid") == uid) {
                entry["pressed"] = value;
                break;
            }
    } else {
        throw ActionError("content");
    }
    c.history.apply(p, author, now());
    if (c.history.find(uid)["deleted"].toBool())
        c.files.remove(uid);
    transmit(c, p, false);
}

void Account::setStrict(const QString &id, bool on, int ttl) {
    auto &c = chatOnNetwork(id);
    ensure(c.canSend() && !c.group);
    for (const auto &p : std::as_const(c.roster.leaves))
        ensure(!p.bot);
    updateStrict(c, true, on, ttl);
    transmit(c, {{"t", "strict"}, {"on", on}, {"ttl", c.prefs.value("strict")["ttl"].toInt(300)}}, false);
}

void Account::transmitReferences(Conversation &c, QJsonObject p, const QJsonArray &refs) {
    QJsonArray batch;
    for (int i = 0; i < refs.size(); ++i) {
        batch.append(refs.at(i));
        if (batch.size() == 200 || i + 1 == refs.size()) {
            p["to"] = batch;
            transmit(c, p, false);
            batch = {};
        }
    }
}

void Account::markRead(const QString &id) {
    auto &c = chat(id);
    auto refs = c.history.markRead(now());
    if (onNetwork(c) && c.canSend() && !c.group && !refs.isEmpty() &&
        preferences.value("receipts").toBool(true))
        transmitReferences(c, {{"t", "rcpt"}, {"s", "r"}}, refs);
}

void Account::schedule(const QString &id, const QString &text, qint64 at) {
    auto &c = chatOnNetwork(id);
    ensure(c.canSend() && !text.trimmed().isEmpty() && text.size() <= 10000 && at > now(), "schedule");
    c.scheduled.append(QJsonObject{{"id", randomId()}, {"at", at}, {"text", text}});
    c.prefs.remove("draft");
}

void Account::cancelScheduled(const QString &id, const QString &message, bool sendNow) {
    auto &c = chat(id);
    ensure(!sendNow || onNetwork(c), "paused");
    for (int i = 0; i < c.scheduled.size(); ++i) {
        if (c.scheduled.at(i)["id"] != message)
            continue;
        const auto pending = c.scheduled.takeAt(i);
        if (sendNow)
            send(id, pending["text"].toString());
        return;
    }
}

void Account::receivePayload(Conversation &c, const Participant &sender, const QJsonObject &p) {
    const auto id = p["id"].toString(), type = p["t"].toString();
    if (id.isEmpty() || id.size() > 32 || !isHex(id, id.size()))
        return;
    const auto author = sender.author;
    const auto ver = p["v"].toInteger();
    if (type == "call") {
        const auto signal = callData(p, c.group);
        const auto age = now() - p["ts"].toInteger();
        if (!c.canSend() || sender.bot || signal.isEmpty() || age > 90000 || age < -30000 ||
            (signal.contains("to") && signal["to"] != c.roster.self().author.key))
            return;
        callSignals.append(QJsonObject{{"chat", c.id},
                                       {"data", signal},
                                       {"ts", p["ts"]},
                                       {"sender", author.key},
                                       {"name", author.name},
                                       {"mine", author.mine}});
    } else if (type == "dm-invite" || type == "dm-stale") {
        if (c.group && !sender.bot && !author.mine)
            receivePrivateInvite(c, sender, p);
    } else if (type == "rejoin") {
        const auto ts = p["ts"].toInteger();
        if (c.isAdmin() && ts > now() - 7200000 && ts < now() + 300000)
            applyChange(c, p, sender.index);
    } else if (type == "prof" && ver > 0 && ver <= now() + 300000) {
        auto profiles = c.prefs["profiles"].toObject();
        if (ver > profiles.value(author.person)["v"].toInteger()) {
            profiles[author.person] =
                QJsonObject{{"v", ver}, {"a", cleanAvatar(p["a"].toString())}, {"d", content::photo(p["d"])}};
            c.prefs["profiles"] = profiles;
            c.updateRoster();
        }
    } else if (type == "gpic" || type == "gname") {
        if (!c.group || c.roster.at(c.admin).author.person != author.person)
            return;
        const auto field = type == "gpic" ? "picVersion" : "nameVersion";
        if (ver <= c.prefs.value(field).toInteger() || ver > now() + 300000)
            return;
        if (type == "gpic") {
            c.avatar = cleanAvatar(p["a"].toString());
            c.prefs["photo"] = content::photo(p["d"]);
        } else if (const auto n = cleanName(p["n"].toString(), 60); !n.isEmpty())
            c.name = n;
        c.prefs[field] = ver;
    } else if (type == "strict") {
        if (!c.group && !sender.bot && p["on"].isBool())
            updateStrict(c, author.mine, p["on"].toBool(), p["ttl"].toInt());
    } else if (type.startsWith("post")) {
        if (c.group)
            receivePost(c, sender, p);
    } else if (type == "gone") {
        for (const auto r : p["to"].toArray()) {
            const auto uid = History::uid(r.toObject());
            if (!c.group && History::isTemporary(c.history.find(uid))) {
                c.history.remove(uid);
                c.files.remove(uid);
            }
        }
    } else {
        if (type == "rcpt" && c.group)
            return;
        const auto ts = now();
        const bool added = c.history.apply(p, author, ts, false, !c.prefs.value("strict")["active"].toBool());
        if (type == "del") {
            const auto target = History::uid(p["to"].toObject());
            if (c.history.find(target)["deleted"].toBool())
                c.files.remove(target);
        }
        if (!added)
            return;
        storeFile(c, p, author.key + ':' + id);
        if (!author.mine && !c.group && type != "group-invite" && c.canSend()) {
            const QJsonObject ref{{"k", author.key}, {"i", id}};
            transmit(c, {{"t", "rcpt"}, {"s", "d"}, {"to", QJsonArray{ref}}}, false);
        }
    }
}
} // namespace echo
