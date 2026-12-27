#include "actions.h"
#include "domain/content.h"
#include "domain/posts.h"
#include <QSet>
#include <algorithm>
#include <stdexcept>

namespace echo {
namespace {
QJsonObject fields(const QJsonObject &source, std::initializer_list<const char *> keys) {
    QJsonObject result;
    for (auto key : keys)
        if (source.contains(key))
            result.insert(key, source[key]);
    return result;
}
} // namespace

bool Conversation::canReceive() const {
    return mls && !prefs["blocked"].toBool() && !prefs["removed"].toBool() && !prefs["left"].toBool() &&
           !prefs["refused"].toBool();
}

bool Conversation::revoking() const {
    for (const auto value : outbound) {
        const auto request = value.toObject();
        if (request["type"] != "device-remove")
            continue;
        const auto target = QByteArray::fromHex(request["target"].toString().toLatin1());
        for (const auto &member : roster.leaves)
            if (member.signingKey == target)
                return true;
    }
    return false;
}

bool Conversation::canForward(const QJsonObject &m) const {
    if (m.isEmpty() || m["deleted"].toBool() || History::isTemporary(m) || prefs["strict"]["active"].toBool())
        return false;
    if (m["mine"].toBool() && (m["status"] == "queued" || m["status"] == "failed"))
        return false;
    if (m["type"] == "file")
        return files.contains(m["uid"].toString());
    return m["type"] == "loc" || (m["type"] == "" && !m["text"].toString().trimmed().isEmpty());
}

void Conversation::installRotation(MlsGroup next, quint32 nextAdmin) {
    auto nextRoster = Roster::read(next, nextAdmin);
    // The safety digest covers full signing keys of people, folding in certified devices.
    ensure(group || nextRoster.digest == roster.digest);
    retainReceiver();
    mls = std::move(next);
    admin = nextAdmin;
    rotated = Account::now();
    updateRoster(std::move(nextRoster));
}

void Conversation::updateRoster(Roster next) {
    if (next.digest != roster.digest)
        prefs.remove("verified");
    roster = std::move(next);
    for (auto &m : roster.leaves) {
        const auto profile = prefs.value("profiles")[m.author.person].toObject();
        if (!profile.isEmpty()) {
            m.avatar = cleanAvatar(profile["a"].toString());
            m.photo = content::photo(profile["d"]);
        }
        if (!group && !m.author.mine) {
            avatar = m.avatar;
            if (m.photo.isEmpty())
                prefs.remove("photo");
            else
                prefs["photo"] = m.photo;
            name = m.author.name;
        }
    }
}

void Conversation::retainReceiver() {
    if (prefs.value("strict")["active"].toBool() || mls->epoch() == 0) {
        receivers.clear();
        return;
    }
    receivers[mls->epoch()] = mls->readerSnapshot();
    while (receivers.size() > 4)
        receivers.erase(receivers.begin());
}

QJsonObject Conversation::serialize() const {
    QJsonObject obj{{"id", id},
                    {"name", name},
                    {"avatar", avatar},
                    {"tag", tag},
                    {"created", created},
                    {"rotated", rotated},
                    {"group", group},
                    {"net", networkName(viaTor)},
                    {"admin", qint64(admin)},
                    {"prefs", prefs},
                    {"adminCerts", adminCerts},
                    {"renewals", renewals},
                    {"outbound", outbound},
                    {"rejoin", rejoin},
                    {"files", files},
                    {"scheduled", scheduled},
                    {"buffered", buffered},
                    {"evicted", evicted},
                    {"history", history.serialize()}};
    if (mls)
        obj["state"] = to64(mls->snapshot());
    QJsonObject past;
    for (const auto &[epoch, data] : receivers.asKeyValueRange())
        past[QString::number(epoch)] = to64(data);
    obj["receivers"] = past;
    return obj;
}

Conversation Conversation::load(const QJsonObject &obj) {
    Conversation c;
    c.id = obj["id"].toString();
    c.name = obj["name"].toString();
    c.avatar = obj["avatar"].toString();
    c.tag = obj["tag"].toString();
    c.created = obj["created"].toInteger();
    c.rotated = obj["rotated"].toInteger();
    c.group = obj["group"].toBool();
    // Treat every unmarked chat as direct, regardless of the saved connection mode.
    if (!validOptionalNetwork(obj["net"]))
        throw std::invalid_argument("Invalid conversation network");
    c.viaTor = obj["net"] == "tor";
    c.admin = quint32(obj["admin"].toInt());
    c.prefs = obj["prefs"].toObject();
    c.files = obj["files"].toObject();
    c.scheduled = obj["scheduled"].toArray();
    c.buffered = obj["buffered"].toArray();
    c.evicted = obj["evicted"].toArray();
    c.adminCerts = obj["adminCerts"].toArray();
    c.renewals = obj["renewals"].toArray();
    c.outbound = obj["outbound"].toArray();
    c.rejoin = obj["rejoin"].toObject();
    const auto past = obj["receivers"].toObject();
    for (auto it = past.begin(); it != past.end(); ++it)
        c.receivers[it.key().toULongLong()] = from64(it.value());
    c.history = History::load(obj["history"].toObject());
    if (obj.contains("state")) {
        c.mls = MlsGroup::restore(from64(obj["state"]));
        if (!isHex(c.tag, 32))
            throw std::invalid_argument("Missing conversation tag");
        c.roster = Roster::read(*c.mls, c.admin);
        c.updateRoster();
    }
    return c;
}

QJsonObject Conversation::view(bool paused) const {
    auto label = prefs["label"].toString();
    QJsonObject result{
        {"id", id},
        {"name", label.isEmpty() ? name : label},
        {"peerName", name},
        {"avatar", avatar},
        {"photo", prefs["photo"]},
        {"created", created},
        {"group", group},
        {"net", networkName(viaTor)},
        {"paused", paused},
        {"admin", isAdmin()},
        {"active", bool(mls)},
        {"revoking", revoking()},
        {"writable", !paused && canSend()},
        {"unread", history.unread},
        {"scheduled", scheduled},
        {"prefs", fields(prefs, {"label", "verified", "blocked", "removed", "left", "refused", "declined",
                                 "approval", "muted", "archived", "pinned", "phone", "email", "theme",
                                 "strict", "draft", "outgoing", "starred", "privateInvite"})}};
    quint32 seed = 0;
    for (auto ch : tag.isEmpty() ? id : tag)
        seed = 31 * seed + ch.unicode();
    result["hue"] = prefs["hue"].toInt(int(seed % 6));
    if (mls) {
        result["pq"] = mls->suite() == Suite::PostQuantum;
        const auto people = roster.people();
        result["people"] = people;
        QJsonArray commands;
        for (const auto entry : people) {
            const auto p = entry.toObject();
            if (!p["bot"].toBool() || p["mine"].toBool())
                continue;
            if (!group) {
                result["bot"] = true;
                result["botInfo"] = p["botInfo"];
            }
            for (const auto cmd : p["botInfo"]["commands"].toArray()) {
                auto row = cmd.toObject();
                row["name"] = p["name"];
                commands.append(row);
            }
        }
        if (!commands.isEmpty())
            result["commands"] = commands;
        result["code"] = roster.safetyNumber;
        result["emoji"] = QJsonArray::fromStringList(roster.safetyEmoji);
        result["me"] = roster.self().author.person;
        result["creator"] = roster.at(admin).author.person;
        result["leaf"] = roster.self().author.key;
        QJsonArray members;
        for (const auto &member : roster.leaves)
            members.append(member.author.key);
        result["leaves"] = members;
        result["callable"] = !paused && canSend() && people.size() >= 2 && people.size() <= 8 &&
                             std::none_of(roster.leaves.cbegin(), roster.leaves.cend(),
                                          [](const Participant &p) { return p.bot; });
    }
    QJsonArray list, posts;
    int mentions = 0;
    qint64 latest = created;
    for (const auto &item : history.items) {
        auto m = item;
        m.remove("event");
        if (item["type"] == "post") {
            if (mls && group && !item["deleted"].toBool() && !item["hidden"].toBool()) {
                m["chat"] = id;
                m["groupName"] = name;
                const auto creator = roster.at(admin).author;
                m["canShare"] = echo::posts::canShare(item);
                m["visibleAt"] = echo::posts::visibleAt(item);
                m["folded"] = echo::posts::folded(item, creator.person);
                m.remove("reported");
                m.remove("source");
                if (!creator.mine)
                    m.remove("reports");
                posts.append(m);
            }
        } else {
            if (!paused && canForward(item))
                m["forwardable"] = true;
            if (group && m.value("unread").toBool() && m.value("mn").toArray().contains(result.value("me")))
                ++mentions;
            list.append(m);
            latest = std::max(latest, m["ts"].toInteger());
        }
    }
    result["items"] = list;
    result["mentions"] = mentions;
    result["posts"] = posts;
    result["latest"] = latest;
    return result;
}

QJsonObject Offer::serialize() const {
    QJsonObject obj{{"invite", invite.json()},
                    {"chat", chat},
                    {"outgoing", outgoing},
                    {"created", created},
                    {"used", used},
                    {"approve", approve},
                    {"usedPackages", QJsonArray::fromStringList(usedPackages)},
                    {"requests", requests},
                    {"first", first}};
    if (!dm.isEmpty())
        obj["dm"] = dm;
    if (keys) {
        obj["package"] = to64(keys->package);
        obj["privateKeys"] = to64(keys->privateKeys);
        obj["signingKey"] = to64(keys->signingKey);
    }
    return obj;
}

Offer Offer::load(const QJsonObject &obj) {
    Offer offer;
    offer.invite = Invitation::fromJson(obj["invite"].toObject());
    offer.chat = obj["chat"].toString();
    offer.outgoing = obj["outgoing"].toBool();
    offer.created = obj["created"].toInteger();
    offer.used = obj["used"].toString();
    offer.approve = obj["approve"].toBool();
    offer.usedPackages = obj["usedPackages"].toVariant().toStringList();
    offer.requests = obj["requests"].toArray();
    offer.first = obj["first"].toObject();
    offer.dm = obj["dm"].toObject();
    if (obj.contains("package"))
        offer.keys = Identity{offer.invite.suite, from64(obj["package"]), from64(obj["privateKeys"]),
                              from64(obj["signingKey"])};
    return offer;
}

QJsonObject Account::serialize() const {
    QJsonObject conversations, invitations, linked;
    for (const auto &[id, d] : devices.asKeyValueRange())
        linked.insert(id, d.serialize());
    for (const auto &[id, c] : chats.asKeyValueRange())
        conversations.insert(id, c.serialize());
    for (const auto &[id, o] : offers.asKeyValueRange())
        invitations.insert(id, o.serialize());
    return {{"format", 1},           {"name", name},
            {"avatar", avatar},      {"preferences", preferences},
            {"contacts", contacts},  {"chats", conversations},
            {"offers", invitations}, {"devices", linked},
            {"outbox", outbox},      {"seen", QJsonArray::fromStringList(seen)}};
}

Account Account::load(const QJsonObject &data) {
    if (data["format"].toInt() != 1)
        throw std::invalid_argument("Unsupported profile format");
    Account a;
    a.name = data["name"].toString();
    a.avatar = data["avatar"].toString();
    a.preferences = data["preferences"].toObject();
    if (a.preferences.contains("torOnly") && !a.preferences.value("torOnly").isBool())
        throw std::invalid_argument("Invalid network preference");
    a.contacts = data["contacts"].toArray();
    const auto linked = data["devices"].toObject();
    for (const auto &[id, d] : linked.asKeyValueRange())
        a.devices.insert(id.toString(), Device::load(d.toObject()));
    a.outbox = data["outbox"].toArray();
    a.seen = data["seen"].toVariant().toStringList();
    const auto conversations = data["chats"].toObject();
    const auto invitations = data["offers"].toObject();
    for (auto it = conversations.begin(); it != conversations.end(); ++it) {
        auto c = Conversation::load(it.value().toObject());
        if (c.id != it.key())
            throw std::invalid_argument("Inconsistent conversation");
        a.chats.insert(it.key(), std::move(c));
    }
    for (auto it = invitations.begin(); it != invitations.end(); ++it) {
        auto o = Offer::load(it.value().toObject());
        if (!a.chats.contains(o.chat))
            throw std::invalid_argument("Orphan invitation");
        a.offers.insert(it.key(), std::move(o));
    }
    return a;
}

QJsonObject Account::view() const {
    QList<QJsonObject> sorted;
    for (const auto &c : chats) {
        auto v = c.view(!onNetwork(c));
        for (const auto &o : offers) {
            if (!c.mls && o.chat == c.id && !o.outgoing && o.invite.bot)
                v["bot"] = true;
            if (o.chat != c.id || !o.outgoing || !o.used.isEmpty() || !onNetwork(c))
                continue;
            if (!c.group || o.invite.shared) {
                v["invite"] = o.invite.url();
                v["approve"] = o.approve;
                QJsonArray requests;
                for (const auto req : o.requests)
                    requests.append(fields(req.toObject(), {"hash", "n", "ts"}));
                v["requests"] = requests;
            }
        }
        sorted.append(v);
    }
    std::stable_sort(sorted.begin(), sorted.end(), [](const QJsonObject &a, const QJsonObject &b) {
        if (a["prefs"]["pinned"].toBool() != b["prefs"]["pinned"].toBool())
            return a["prefs"]["pinned"].toBool();
        return a["latest"].toInteger() > b["latest"].toInteger();
    });
    QJsonArray list;
    for (const auto &c : sorted)
        list.append(c);
    QJsonArray linked, book = contacts;
    for (const auto &[id, d] : devices.asKeyValueRange()) {
        auto link = d.view(id);
        link["paused"] = !d.jobs.isEmpty() &&
                         std::none_of(d.jobs.begin(), d.jobs.end(),
                                      [this](const QJsonValue &job) { return matchesNetwork(job["net"]); });
        linked.append(link);
        for (const auto entry : d.contacts)
            book.append(entry);
    }
    QJsonObject result{{"name", name},
                       {"avatar", avatar},
                       {"photo", preferences["photo"]},
                       {"preferences", preferences},
                       {"chats", list},
                       {"contacts", book},
                       {"devices", linked},
                       {"pending", std::count_if(outbox.cbegin(), outbox.cend(),
                                                 [this](const auto &entry) { return canPublish(entry); })}};
    if (preview && preview->viaTor == usesTor()) {
        const auto &inv = preview->invite;
        QJsonObject peek{{"name", inv.name}, {"bot", inv.bot}, {"pq", inv.suite == Suite::PostQuantum}};
        if (preview->hello) {
            const auto &h = *preview->hello;
            peek["verified"] = true;
            if (!h.botInfo.isEmpty()) {
                peek["bot"] = true;
                peek["botInfo"] = h.botInfo;
            }
            peek["name"] = h.name;
            peek["avatar"] = cleanAvatar(h.avatar);
            peek["message"] = h.message["text"].toString();
            peek["group"] = h.groupName;
            peek["approval"] = h.approval;
        }
        result["preview"] = peek;
    }
    return result;
}
} // namespace echo
