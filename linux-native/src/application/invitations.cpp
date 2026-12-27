#include "actions.h"
#include "protocol/crypto.h"
#include "protocol/nostr.h"
#include <QDateTime>

namespace echo {
namespace {
QJsonObject sendTo(const Invitation &inv, const QByteArray &channel, const QByteArray &content) {
    return nostr::packet(crypto::tag(inv.secret, channel), content);
}
} // namespace

qint64 Account::now() {
    return QDateTime::currentMSecsSinceEpoch();
}

QString Account::randomId() {
    return QString::fromLatin1(crypto::random(8).toHex());
}

Conversation &Account::chat(const QString &id) {
    const auto it = chats.find(id);
    ensure(it != chats.end(), "missing");
    return it.value();
}

bool Account::onNetwork(const QString &id) const {
    const auto it = chats.constFind(id);
    return it != chats.cend() && onNetwork(*it);
}

Conversation &Account::chatOnNetwork(const QString &id) {
    auto &c = chat(id);
    ensure(onNetwork(c), "paused");
    return c;
}

Conversation &Account::newChat(const QString &title, bool group) {
    Conversation c;
    c.id = randomId();
    c.created = now();
    c.name = cleanName(title, 60);
    c.group = group;
    c.viaTor = usesTor();
    return chats.insert(c.id, c).value();
}

Identity Account::generate(Suite suite) const {
    ensure(!name.isEmpty(), "name");
    QJsonObject credential{{"n", name}, {"d", randomId()}};
    if (!avatar.isEmpty())
        credential["a"] = avatar;
    return Identity::generate(suite, credential);
}

QString Account::invite(const QString &contact, const QString &text, const QString &phone,
                        const QString &email) {
    ensure(text.size() <= 10000, "length");
    auto &c = newChat(contact, false);
    c.prefs = {{"label", c.name},
               {"phone", cleanName(phone, 40)},
               {"email", cleanName(email, 250)},
               {"outgoing", true}};
    Offer o;
    o.keys = generate(preferences["pq"].toBool(true) ? Suite::PostQuantum : Suite::Classic);
    o.invite = newInvitation(name, o.keys->signingKey, o.keys->suite);
    o.outgoing = true;
    o.chat = c.id;
    o.created = now();
    c.prefs["key"] = keyId(o.keys->signingKey);
    if (!text.trimmed().isEmpty()) {
        o.first = {{"text", text}, {"id", randomId()}, {"ts", o.created}};
        c.history.apply(o.first, pendingAuthor(c, name), o.created, true);
        c.history.items.last()["status"] = "link";
    }
    queue(c.id, sendTo(o.invite, "hello", helloPacket(o.invite, *o.keys, avatar, o.first)));
    offers.insert(randomId(), o);
    return c.id;
}

QString Account::inspect(const QString &url) {
    Invitation inv;
    try {
        inv = Invitation::parse(url);
    } catch (const std::invalid_argument &) {
        throw ActionError("invitation");
    }
    ensure(!inv.needsTor(), "tor");
    preview.reset();
    for (const auto &o : std::as_const(offers))
        if (o.invite.secret == inv.secret) {
            ensure(!o.outgoing, "own");
            return o.chat;
        }
    const auto digest = shaHex(inv.secret);
    for (const auto &c : std::as_const(chats))
        if (c.prefs["source"] == digest)
            return c.id;
    preview = Preview{inv, {}, usesTor()};
    return {};
}

QString Account::accept(const QString &reply) {
    ensure(preview && preview->viaTor == usesTor(), "invitation");
    auto inv = preview->invite;
    const auto &h = preview->hello;
    auto own = generate(inv.suite);
    auto &c = newChat(h && !h->name.isEmpty() ? h->name : inv.name, false);
    c.prefs = {{"key", keyId(own.signingKey)}, {"source", shaHex(inv.secret)}, {"outgoing", false}};
    Offer o;
    o.chat = c.id;
    o.created = now();
    o.invite = inv;
    if (h) {
        c.avatar = cleanAvatar(h->avatar);
        c.prefs["approval"] = h->approval;
        o.first = h->message;
        if (!h->groupName.isEmpty()) {
            c.group = true;
            c.name = h->groupName;
        }
    }
    if (h && !h->package.isEmpty()) {
        auto group = MlsGroup::create(own);
        const auto change = group.commit({h->package});
        o.used = shaHex(change.welcome);
        queue(c.id, sendTo(inv, "join", welcomeBackPacket(inv, group, change.welcome, name)));
        activate(c, std::move(group), {});
        addFirst(c, o.first);
        o.first = {};
    } else {
        queue(c.id, sendTo(inv, "join", joinPacket(inv, own, name)));
        o.keys = std::move(own);
    }
    preview.reset();
    offers.insert(randomId(), o);
    if (!reply.trimmed().isEmpty())
        send(c.id, reply);
    return c.id;
}

void Account::activate(Conversation &c, MlsGroup group, const QString &tag, quint32 admin) {
    c.tag = tag.isEmpty() ? QString::fromLatin1(group.exportSecret("oc/v1/nostr-tag", 16).toHex()) : tag;
    for (const auto &other : std::as_const(chats))
        ensure(other.id == c.id || other.tag != c.tag, "duplicate");
    c.admin = admin;
    c.rotated = now();
    c.mls = std::move(group);
    c.updateRoster();
    c.prefs.remove("approval");
    c.prefs.remove("key");
    flushQueue(c);
    publishProfile(c);
}

void Account::addFirst(Conversation &c, const QJsonObject &message) {
    if (message.isEmpty() || c.group)
        return;
    for (const auto &p : std::as_const(c.roster.leaves)) {
        if (!p.author.mine) {
            c.history.apply(message, p.author, now());
            return;
        }
    }
}

QString Account::createGroup(const QString &title, const QString &icon, const QStringList &people) {
    const auto clean = cleanName(title, 60);
    ensure(!clean.isEmpty(), "name");
    for (const auto &id : people) {
        const auto &person = chatOnNetwork(id);
        ensure(!person.group && person.canSend());
    }
    auto &c = newChat(clean, true);
    c.avatar = cleanAvatar(icon);
    const auto own = generate(preferences["pqGroup"].toBool(true) ? Suite::PostQuantum : Suite::Classic);
    activate(c, MlsGroup::create(own), QString::fromLatin1(crypto::random(16).toHex()));
    const auto id = c.id;
    for (const auto &person : people) {
        const auto inv = Invitation::parse(groupInvite(id, false));
        sendPayload(person, {{"t", "group-invite"}, {"g", clean}, {"inv", inv.json()}});
    }
    return id;
}

QJsonArray Conversation::sealFor(const QString &person, const QByteArray &label,
                                 const QJsonObject &body) const {
    ensure(group && canSend());
    QJsonArray result;
    for (const auto &leaf : roster.leaves) {
        if (leaf.author.person == person)
            result.append(mls->sealFor(leaf.index, label, body));
        if (result.size() == 10)
            break;
    }
    ensure(!result.isEmpty(), "missing");
    return result;
}

QJsonObject Conversation::openFrom(const Participant &sender, const QByteArray &label,
                                   const QJsonArray &boxes) const {
    if (!mls || !group)
        return {};
    for (int i = 0; i < boxes.size() && i < 10; ++i) {
        const auto box = boxes.at(i).toObject();
        if (box["l"].toInteger(-1) == mls->index())
            return mls->openFrom(sender.index, label, box);
    }
    return {};
}

QString Account::privateInvite(const QString &id, const QString &person) {
    const auto &group = chatOnNetwork(id);
    ensure(group.group && group.canSend());
    QString recipient;
    for (const auto &leaf : group.roster.leaves)
        if (leaf.author.person == person && !leaf.bot && !leaf.author.mine)
            recipient = leaf.author.name;
    ensure(!recipient.isEmpty(), "missing");
    const auto direct = invite(recipient, {});
    chat(direct).prefs["privateInvite"] = true;
    for (auto &o : offers) {
        if (o.chat != direct)
            continue;
        o.dm = {{"group", id}, {"person", person}, {"i", randomId().left(12)}, {"tries", 0}};
        publishPrivateInvite(chat(id), o);
        return direct;
    }
    throw ActionError("missing");
}

void Account::publishPrivateInvite(Conversation &group, const Offer &o) {
    const auto to = o.dm["person"].toString();
    const auto boxes = group.sealFor(to, "dm-invite", {{"inv", o.invite.json()}});
    transmit(group, {{"t", "dm-invite"}, {"to", to}, {"i", o.dm["i"]}, {"b", boxes}}, false);
}

void Account::receivePrivateInvite(Conversation &group, const Participant &sender, const QJsonObject &p) {
    const auto ticket = p["i"].toString();
    if (!isHex(ticket, 12) || p["to"] != group.roster.self().author.person)
        return;
    if (p["t"] == "dm-stale") {
        if (!group.canSend())
            return;
        for (auto &o : offers) {
            const auto request = o.dm;
            if (o.outgoing && o.used.isEmpty() && request["group"] == group.id &&
                request["person"] == sender.author.person && request["i"] == ticket &&
                request["tries"].toInt() < 3) {
                o.dm["tries"] = request["tries"].toInt() + 1;
                publishPrivateInvite(group, o);
                return;
            }
        }
        return;
    }
    const auto uid = sender.author.key + ':' + ticket;
    const auto boxes = p["b"].toArray();
    if (boxes.isEmpty() || !group.history.find(uid).isEmpty())
        return;
    const auto inner = group.openFrom(sender, "dm-invite", boxes);
    try {
        const auto inv = Invitation::fromJson(inner["inv"].toObject());
        if (!inv.shared && !inv.needsTor())
            group.history.apply({{"id", ticket}, {"t", "dm-invite"}, {"ts", p["ts"]}, {"inv", inv.json()}},
                                sender.author, now());
    } catch (const std::invalid_argument &) {
        // A rekey may have overtaken the invitation. Ask for a fresh box
        // once per ticket without exposing the private invitation to peers.
        auto asked = group.prefs.value("dmAsked").toArray();
        if (asked.contains(uid) || !group.canSend())
            return;
        asked.append(uid);
        while (asked.size() > 50)
            asked.removeFirst();
        group.prefs["dmAsked"] = asked;
        transmit(group, {{"t", "dm-stale"}, {"i", ticket}, {"to", sender.author.person}}, false);
    }
}

QString Account::groupInvite(const QString &id, bool shared, bool approve) {
    auto &c = chatOnNetwork(id);
    ensure(c.group && c.isAdmin() && c.canSend());
    if (shared)
        for (auto &o : offers)
            if (o.chat == id && o.invite.shared && o.outgoing) {
                if (o.approve != approve) {
                    o.approve = approve;
                    queue(id, sendTo(o.invite, "hello",
                                     groupHelloPacket(o.invite, *c.mls, avatar, c.name, approve)));
                }
                return o.invite.url();
            }
    Offer o;
    o.outgoing = true;
    o.chat = id;
    o.created = now();
    o.approve = approve;
    o.invite = newInvitation(name, c.mls->signingKey(), c.mls->suite());
    o.invite.shared = shared;
    queue(id, sendTo(o.invite, "hello", groupHelloPacket(o.invite, *c.mls, avatar, c.name, approve)));
    offers.insert(randomId(), o);
    return o.invite.url();
}

void Account::acceptJoin(Offer &o, const QJsonObject &body, bool approved) {
    auto &c = chat(o.chat);
    auto &inv = o.invite;
    const bool immediate = body["z"].toInt() == 1;
    const auto data = from64(body[immediate ? "w" : "kp"]);
    ensure(!data.isEmpty() && !(immediate && c.group));
    const auto hash = shaHex(data);
    if (!approved && (o.usedPackages.contains(hash) || o.used == hash))
        return;
    if (!o.used.isEmpty()) {
        if (c.mls && c.canSend() && o.usedPackages.size() < 100) {
            queue(c.id, sendTo(inv, "welcome", refusalPacket(inv, *c.mls, hash, false)));
            o.usedPackages.append(hash);
        }
        return;
    }
    if (immediate) {
        ensure(o.keys.has_value());
        activate(c, readWelcomeBack(inv, *o.keys, body), {});
    } else {
        Identity::validate(inv.suite, data);
        if (inv.shared && !approved) {
            o.usedPackages.append(hash);
            if (o.usedPackages.size() > 5000)
                o.usedPackages.removeFirst();
            if (o.approve) {
                ensure(o.requests.size() < 50);
                const auto label = cleanName(body["n"].toString());
                o.requests.append(
                    QJsonObject{{"hash", hash}, {"kp", body["kp"]}, {"n", label}, {"ts", now()}});
                return;
            }
        }
        ensure(c.group ? c.isAdmin() && c.canSend() : bool(o.keys));
        auto group = c.group ? *c.mls : MlsGroup::create(*o.keys);
        const auto change = group.commit({data});
        const auto welcome = welcomePacket(inv, group, change.welcome, hash, name,
                                           c.group ? c.name : QString{}, c.group ? c.tag : QString{});
        queue(c.id, sendTo(inv, "welcome", welcome));
        if (c.group) {
            queue(c.id, nostr::packet(c.tag, change.commit.toBase64()));
            c.retainReceiver();
            c.mls = std::move(group);
            c.rotated = now();
            c.updateRoster();
            publishProfile(c);
            if (!c.avatar.isEmpty() || !c.prefs.value("photo").toString().isEmpty())
                transmit(c,
                         {{"t", "gpic"},
                          {"a", c.avatar},
                          {"d", c.prefs.value("photo")},
                          {"v", c.prefs.value("picVersion").toInteger(c.created)}},
                         false);
        } else {
            activate(c, std::move(group), {});
        }
    }
    if (!inv.shared) {
        o.used = hash;
        o.keys.reset();
        o.first = {};
        o.created = now();
    }
}

void Account::answerRequest(const QString &id, const QString &hash, bool allow) {
    auto &c = chatOnNetwork(id);
    ensure(c.group && c.isAdmin() && c.canSend());
    for (auto &o : offers) {
        if (o.chat != id || !o.outgoing || !o.invite.shared)
            continue;
        for (int i = 0; i < o.requests.size(); ++i) {
            if (o.requests.at(i)["hash"] != hash)
                continue;
            const auto req = o.requests.takeAt(i).toObject();
            if (allow)
                acceptJoin(o, req, true);
            else
                queue(id, sendTo(o.invite, "welcome", refusalPacket(o.invite, *c.mls, hash, true)));
            return;
        }
    }
    throw ActionError("missing");
}

void Account::acceptWelcome(Offer &o, const QJsonObject &body) {
    auto &c = chat(o.chat);
    const auto hash = o.keys ? shaHex(o.keys->package) : o.used;
    if (hash.isEmpty() || body["kpHash"] != hash)
        return;
    if (isRefused(o.invite, hash, body)) {
        c.prefs["refused"] = true;
        c.prefs["declined"] = body["refused"] == "declined";
        c.mls.reset();
        c.tag.clear();
        o.used = hash;
        o.keys.reset();
        return;
    }
    if (!o.keys)
        return;
    auto welcome = readWelcome(o.invite, *o.keys, body);
    c.group = !welcome.groupTag.isEmpty();
    c.name = c.group ? welcome.groupName : welcome.name;
    activate(c, std::move(welcome.group), welcome.groupTag, welcome.admin);
    addFirst(c, o.first);
    o.used = hash;
    o.keys.reset();
    o.first = {};
}
} // namespace echo
