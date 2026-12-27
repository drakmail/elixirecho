#include "actions.h"
#include "protocol/attachment.h"
#include "protocol/control.h"
#include "protocol/crypto.h"
#include "protocol/nostr.h"
#include <QJsonDocument>

namespace echo {
namespace {
// Welcomes that wait for the archive with their keys, for each linked device.
// Same limits as on Android.
constexpr int WelcomeLimit = 100;
constexpr qsizetype WelcomeBytes = 6 * 1024 * 1024;
constexpr int ArchiveLimit = 1000;

// Anyone who sees the relay traffic can send packets before the hello. Archives
// themselves are uploaded separately, so an honest packet here is short.
constexpr int EarlyLimit = 50;
constexpr qsizetype EarlyBytes = 16 * 1024;

bool holdDownload(Device &d, const QJsonObject &body, bool viaTor) {
    const auto type = body["t"].toString();
    if ((type != "share" && type != "book") || d.jobs.size() >= 100)
        return false;
    const auto meta = body["a"].toObject();
    if (!attachment::valid(meta) || !validOptionalNetwork(body["net"]))
        return false;
    // Anyone can publish the same envelope again under a new event ID.
    if (d.received.contains(meta["x"]))
        return false;
    d.received.append(meta["x"]);
    if (d.received.size() > ArchiveLimit)
        d.received.removeFirst();
    // Older peers only supply the network inside the encrypted archive.
    const auto net = body.value("net").toString(networkName(viaTor));
    d.jobs.insert(Account::randomId(), QJsonObject{{"type", type}, {"meta", meta}, {"net", net}});
    return true;
}

QString first(const QJsonValue &v, int limit) {
    const auto list = v.toArray();
    return list.isEmpty() ? QString{} : cleanName(list.at(0).toString(), limit);
}
} // namespace

QJsonObject Device::view(const QString &id) const {
    return {{"id", id},
            {"label", channel.label},
            {"name", channel.name},
            {"offer", channel.offer},
            {"code", confirmed ? QString{} : channel.code()},
            {"newDevice", channel.newDevice},
            {"created", created},
            {"confirmed", confirmed},
            {"shared", keys.size()},
            {"history", history},
            {"waiting", jobs.size() + pending.size()},
            {"contacts", contacts.size()}};
}

QJsonObject Device::serialize() const {
    return {{"channel", channel.serialize()},
            {"created", created},
            {"confirmed", confirmed},
            {"history", history},
            {"keys", keys},
            {"jobs", jobs},
            {"pending", pending},
            {"buffered", buffered},
            {"welcomes", welcomes},
            {"contacts", contacts},
            {"received", received}};
}

Device Device::load(const QJsonObject &o) {
    return {LinkChannel::load(o["channel"].toObject()),
            o["created"].toInteger(),
            o["confirmed"].toBool(),
            o["history"].toBool(),
            o["keys"].toObject(),
            o["jobs"].toObject(),
            o["pending"].toObject(),
            o["buffered"].toArray(),
            o["welcomes"].toArray(),
            o["contacts"].toArray(),
            o["received"].toArray()};
}

Device &Account::device(const QString &id) {
    const auto it = devices.find(id);
    ensure(it != devices.end(), "missing");
    return it.value();
}

QString Account::linkDevice(const QString &label, const QString &url) {
    ensure(devices.size() < 4, "deviceLimit");
    const auto id = randomId();
    Device d;
    d.created = now();
    if (url.trimmed().isEmpty()) {
        d.channel = LinkChannel::start(label);
    } else {
        ensure(!name.isEmpty(), "name");
        QByteArray hello;
        try {
            d.channel = LinkChannel::accept(url, label, name, hello);
        } catch (const std::exception &) {
            throw ActionError("deviceLink");
        }
        for (const auto &[existing, other] : std::as_const(devices).asKeyValueRange()) {
            if (d.channel.salt != other.channel.salt)
                continue;
            ensure(!other.channel.newDevice, "own");
            return existing;
        }
        queue(id, nostr::packet(d.channel.tag(false), hello));
    }
    devices.insert(id, d);
    return id;
}

void Account::confirmDevice(const QString &id, bool history) {
    auto &d = device(id);
    ensure(!d.channel.key.isEmpty() && !d.confirmed && now() - d.created < 10 * 60000, "deviceLink");
    if (name.isEmpty())
        setProfile(d.channel.name, {});
    d.confirmed = true;
    d.history = history;
    shareConversations(d);
}

// The archive and each recipient's Welcome can arrive in either order.
// Outgoing archive jobs are saved locally before the blob store is contacted.
bool Account::shareConversations(Device &d) {
    if (!d.confirmed || d.jobs.size() >= 16)
        return false;
    QJsonArray entries;
    qsizetype total = 64;
    for (auto &c : chats) {
        if (!onNetwork(c) || !c.canSend() || d.keys.contains(c.id))
            continue;
        const auto &me = c.roster.self();
        if (me.author.key != me.author.person || me.bot)
            continue;
        int count = 0;
        for (const auto &p : std::as_const(c.roster.leaves))
            if (p.author.mine && p.index != me.index)
                ++count;
        if (count >= 4)
            continue;
        const auto kp = c.mls->device(d.channel.label);
        auto entry = archive(c, kp, d.history);
        auto length = json(entry).size();
        // Keep the most recent portion when a history exceeds the upstream
        // attachment limit. Never split a KeyPackage across two shares.
        while (length + 64 > attachment::MaxBytes) {
            auto messages = entry["messages"].toArray();
            if (messages.isEmpty()) {
                entry.remove("posts");
                length = json(entry).size();
                break;
            }
            const auto drop = qMax(1, messages.size() / 4);
            for (int i = 0; i < drop; i++)
                messages.removeFirst();
            entry["messages"] = messages;
            length = json(entry).size();
        }
        ensure(length + 64 <= attachment::MaxBytes, "size");
        if (total + length >= attachment::MaxBytes || entries.size() >= 100)
            break;
        total += length + 1;
        const auto key = QString::fromLatin1(kp.signingKey.toHex());
        requestChange(c, {{"type", "device-add"},
                          {"kp", to64(kp.package)},
                          {"key", key},
                          {"wt", d.channel.tag(false, true)},
                          {"wk", to64(d.channel.welcomeKey(false))}});
        d.keys.insert(c.id, key);
        entries.append(entry);
    }
    if (entries.isEmpty())
        return false;
    const QJsonObject data{{"v", 1}, {"convs", entries}};
    d.jobs.insert(randomId(), QJsonObject{{"type", "share"},
                                          {"put", data},
                                          {"count", entries.size()},
                                          {"net", networkName(usesTor())}});
    return true;
}

void Account::shareContacts(const QString &id) {
    auto &d = device(id);
    ensure(d.confirmed && d.jobs.size() < 16);
    QJsonArray book;
    for (const auto item : std::as_const(contacts)) {
        const auto c = item.toObject();
        const auto tel = c["phone"].toString(), mail = c["email"].toString();
        book.append(QJsonObject{{"name", c["name"]},
                                {"tels", tel.isEmpty() ? QJsonArray{} : QJsonArray{tel}},
                                {"emails", mail.isEmpty() ? QJsonArray{} : QJsonArray{mail}}});
    }
    const QJsonObject data{{"v", 1}, {"book", book}};
    d.jobs.insert(randomId(), QJsonObject{{"type", "book"},
                                          {"put", data},
                                          {"count", book.size()},
                                          {"net", networkName(usesTor())}});
}

bool Account::devicePacket(const QString &tag, const QByteArray &content) {
    for (const auto &id : devices.keys()) {
        auto &d = device(id);
        if (d.channel.tag(true, true) == tag)
            return receiveWelcome(id, content);
        if (d.channel.tag(true) != tag)
            continue;
        const auto body = d.channel.open(content);
        if (body.isEmpty()) {
            if (content.size() > EarlyBytes)
                return false;
            d.buffered.append(QString::fromLatin1(content));
            if (d.buffered.size() > EarlyLimit)
                d.buffered.removeFirst();
        } else if (body["t"] == "hello") {
            const auto held = std::exchange(d.buffered, {});
            for (const auto envelope : held) {
                try {
                    holdDownload(d, d.channel.open(envelope.toString().toLatin1()), usesTor());
                } catch (const std::exception &) { /* invalid before the hello */
                }
            }
        } else if (body["t"] == "unlinked") {
            unlinkDevice(id, false);
        } else {
            return holdDownload(d, body, usesTor());
        }
        return true;
    }
    return false;
}

// All members of the chats shared with this device can read the key of its
// Welcomes. Never let a new packet replace an older one. The caller does not
// remember a refused event, so relays deliver it again after the next
// subscription. By then its archive is usually here and it needs no space.
bool Account::receiveWelcome(const QString &id, const QByteArray &content) {
    auto &d = device(id);
    if (!d.confirmed)
        return false;
    if (joinWelcome(id, crypto::unseal(d.channel.welcomeKey(true), "device-welcome", content)))
        return true;
    const auto packet = QString::fromLatin1(content);
    auto bytes = packet.size();
    for (const auto item : std::as_const(d.welcomes))
        bytes += item.toString().size();
    if (d.welcomes.contains(packet) || d.welcomes.size() >= WelcomeLimit || bytes > WelcomeBytes)
        return false;
    d.welcomes.append(packet);
    return true;
}

void Account::completeJob(const QString &id, const QString &jobId, const QJsonObject &result) {
    auto &d = device(id);
    ensure(d.confirmed && d.jobs.contains(jobId));
    ensure(matchesNetwork(d.jobs.value(jobId)["net"]), "paused");
    const auto job = d.jobs.take(jobId).toObject();
    const auto type = job["type"].toString();
    if (job.contains("put")) {
        ensure(attachment::valid(result), "upload");
        QJsonObject body{{"t", type}, {"a", result}, {"n", job["count"]}};
        if (type == "share")
            body["net"] = job["net"];
        queue(id, nostr::packet(d.channel.tag(false), d.channel.seal(body)));
    } else if (type == "book" && result["book"].isArray()) {
        d.contacts = {};
        for (const auto item : result["book"].toArray()) {
            const auto c = item.toObject();
            const auto label = cleanName(c["name"].toString());
            const auto tel = first(c["tels"], 40), mail = first(c["emails"], 250);
            if (label.isEmpty() || (tel.isEmpty() && mail.isEmpty()))
                continue;
            d.contacts.append(QJsonObject{
                {"id", randomId()}, {"device", id}, {"name", label}, {"phone", tel}, {"email", mail}});
            if (d.contacts.size() == 10000)
                break;
        }
    } else if (type == "share" && result["v"].toInt() == 1) {
        for (const auto value : result["convs"].toArray()) {
            if (d.pending.size() >= 500)
                break;
            const auto e = value.toObject();
            const auto gid = e["groupId"].toString(), admin = e["creator"].toString();
            const auto tag = e["tag"].toString();
            if (!isHex(gid, 32) || !isHex(tag, 32) || d.pending.contains(gid) ||
                !(isHex(admin, 64) || isHex(admin, 3904)) || !validOptionalNetwork(e["net"]) ||
                !(e["kind"] == "direct" || e["kind"] == "group") || e["kp"].toString().size() > 90000 ||
                e["priv"].toString().size() > 12000 ||
                std::any_of(chats.cbegin(), chats.cend(),
                            [&](const Conversation &c) { return c.tag == tag; }))
                continue;
            d.pending[gid] = e;
        }
        tryWelcomes(id);
    }
}

void Account::tryWelcomes(const QString &id) {
    auto &d = device(id);
    QJsonArray waiting;
    for (const auto item : std::as_const(d.welcomes)) {
        QJsonObject body;
        try {
            body = crypto::unseal(d.channel.welcomeKey(true), "device-welcome", item.toString().toLatin1());
        } catch (const std::exception &) {
            continue;
        }
        if (!joinWelcome(id, body))
            waiting.append(item);
    }
    d.welcomes = waiting;
}

// Opens the chat of this Welcome. Returns false if its archive has not arrived yet.
bool Account::joinWelcome(const QString &id, const QJsonObject &body) {
    auto &d = device(id);
    for (const auto &gid : d.pending.keys()) {
        const auto e = d.pending.value(gid).toObject();
        std::optional<control::Joined> next;
        try {
            const auto kp = Identity::fromDevice(from64(e["kp"]), from64(e["priv"]));
            const auto creator = QByteArray::fromHex(e["creator"].toString().toLatin1());
            next = control::join(kp, QByteArray::fromHex(gid.toLatin1()), creator, body);
            const auto list = Roster::read(next->state, next->admin);
            if (list.self().author.key == list.self().author.person)
                continue;
        } catch (const std::exception &) {
            continue;
        }
        d.pending.remove(gid);
        const auto tag = e["tag"].toString();
        if (std::any_of(chats.cbegin(), chats.cend(), [&](const Conversation &c) { return c.tag == tag; }))
            return true;
        auto &c = newChat(e["name"].toString(), e["kind"] == "group");
        c.viaTor = e["net"] == "tor";
        c.prefs["viaLink"] = id;
        activate(c, std::move(next->state), tag, next->admin);
        for (const auto cert : e["certs"].toArray()) {
            const auto obj = cert.toObject();
            if (isHex(obj["k"].toString(), 2 * c.mls->signingKey().size()) &&
                obj["s"].toString().size() < 8000)
                control::appendCertificate(c.adminCerts, obj);
        }
        for (const auto cert : std::as_const(next->followed))
            control::appendCertificate(c.adminCerts, cert.toObject());
        restoreArchive(c, e, now());
        return true;
    }
    return false;
}

void Account::unlinkDevice(const QString &id, bool inform) {
    const auto d = device(id);
    for (int i = outbox.size() - 1; i >= 0; --i)
        if (outbox.at(i)["chat"] == id)
            outbox.removeAt(i);
    for (auto &c : chats) {
        if (!c.mls)
            continue;
        if (c.prefs.value("viaLink") == id) {
            c.prefs["removed"] = true;
            c.mls.reset();
            c.roster = {};
            c.receivers.clear();
            c.renewals = {};
            c.rejoin = {};
            c.outbound = {};
            c.buffered = {};
            c.evicted = {};
            c.scheduled = {};
            c.tag.clear();
            continue;
        }
        if (!d.keys.contains(c.id))
            continue;
        const auto key = d.keys[c.id].toString();
        bool pending = false;
        for (int j = c.outbound.size() - 1; j >= 0; --j)
            if (c.outbound.at(j)["type"] == "device-add" && c.outbound.at(j)["key"] == key) {
                pending = true;
                c.outbound.removeAt(j);
            }
        for (int j = outbox.size() - 1; j >= 0; --j)
            if (outbox.at(j)["chat"] == c.id && outbox.at(j)["adding"] == key)
                outbox.removeAt(j);
        const auto present =
            std::any_of(c.roster.leaves.cbegin(), c.roster.leaves.cend(),
                        [&](const Participant &p) { return p.signingKey.toHex() == key.toLatin1(); });
        if (present)
            requestChange(c, {{"type", "device-remove"}, {"target", key}});
        else if (pending)
            // The administrator may already have committed the addition.
            // The next rotation will either revoke it or invalidate the
            // old epoch's request, even if we restart in the meantime.
            c.outbound.append(QJsonObject{{"type", "device-remove"}, {"target", key}, {"at", now()}});
    }
    if (inform && !d.channel.key.isEmpty())
        queue(id, nostr::packet(d.channel.tag(false), d.channel.seal({{"t", "unlinked"}})));
    devices.remove(id);
}
} // namespace echo
