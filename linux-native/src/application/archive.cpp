#include "account.h"
#include "domain/content.h"
#include "protocol/attachment.h"

namespace echo {
namespace {
QJsonObject messageForWeb(const Conversation &c, const QJsonObject &m) {
    const auto uid = m["uid"].toString();
    QJsonObject out{{"uid", uid},
                    {"id", uid},
                    {"ts", m["ts"]},
                    {"sender", m["sender"]},
                    {"from", m["mine"].toBool() ? "me" : "peer"},
                    {"text", m["text"]},
                    {"status", "sent"},
                    {"delivery", m["delivery"]},
                    {"edited", m.contains("editedAt")},
                    {"fw", m["forwarded"]},
                    {"buttons", m["buttons"]},
                    {"pressed", m["pressed"]},
                    {"file", c.files[uid]},
                    {"pay", m["pay"]},
                    {"loc", m["loc"]},
                    {"mn", m["mn"]}};
    if (m.contains("reply"))
        out["re"] = History::ref(m["reply"].toString());
    if (m["type"] == "poll")
        out["poll"] = QJsonObject{{"q", m["text"]},
                                  {"opts", m["options"]},
                                  {"multi", m["multi"]},
                                  {"votes", m["votes"]},
                                  {"closed", m["closed"]}};
    QJsonObject reactions;
    const auto map = m["reactions"].toObject();
    for (const auto &[who, reaction] : map.asKeyValueRange()) {
        auto people = reactions[reaction.toString()].toArray();
        people.append(who.toString());
        reactions[reaction.toString()] = people;
    }
    if (!reactions.isEmpty())
        out["reactions"] = reactions;
    return out;
}

QJsonObject postForWeb(const Conversation &c, const QJsonObject &m) {
    const auto ref = History::ref(m["uid"].toString());
    QJsonObject out{{"ref", ref},
                    {"id", m["uid"]},
                    {"type", m["category"]},
                    {"shareable", m["shareable"]},
                    {"by", m["author"]},
                    {"name", m["sender"]},
                    {"mine", m["mine"]},
                    {"ts", m["ts"]},
                    {"text", m["text"]},
                    {"share", m["share"]},
                    {"hidden", m["hidden"]},
                    {"file", c.files[m["uid"].toString()]}};
    QJsonObject takes;
    const auto map = m["takes"].toObject();
    for (const auto &[who, e] : map.asKeyValueRange()) {
        const auto history = m["takeHistory"][who.toString()];
        takes[who.toString()] = QJsonObject{
            {"e", e}, {"ts", history["ts"].toInteger(m["ts"].toInteger())}, {"n", history["name"]}};
    }
    out["takes"] = takes;
    out["replies"] = m["replies"];
    return out;
}

void restoreMessage(Conversation &c, const QJsonObject &item, bool post, qint64 now) {
    const auto present = [&](const char *key) {
        return item.contains(key) && !item[key].isNull();
    };
    if (present("eph") || present("kind") || item["deleted"].toBool() || item["deleted"].isString() ||
        !item["ts"].isDouble())
        return;
    // The web client stores incoming messages with id == uid == "leaf:id".
    // Locally authored messages can have only a bare id. The wire reference
    // always takes precedence so reactions and replies keep their target.
    const auto ref = post ? item["ref"].toObject() : History::ref(item["uid"].toString());
    const auto id = ref.isEmpty() ? item["id"].toString() : ref["i"].toString();
    const bool mine = post ? item["mine"].toBool() : item["from"] == "me";
    const auto sender = cleanName(item[post ? "name" : "sender"].toString(), 60);
    Author a{ref["k"].toString(), {}, sender, mine, false};
    if (a.key.isEmpty() && !mine && item["via"] == "link" && isHex(item["vk"].toString(), 16))
        a.key = item["vk"].toString();
    // Some web messages created before joining have no uid. Keep their
    // local direction and assign an existing primary leaf when unambiguous.
    for (const auto &member : std::as_const(c.roster.leaves)) {
        if (member.author.key == a.key ||
            (a.key.isEmpty() && mine == member.author.mine && member.author.key == member.author.person &&
             (mine || !c.group || member.author.name == sender))) {
            a = member.author;
            break;
        }
    }
    if (!isHex(a.key, 16))
        return;
    if (a.person.isEmpty())
        a.person = a.key;
    const auto poll = item["poll"].toObject();
    const auto file = item["file"].toObject();
    QJsonObject p{{"id", id},         {"ts", item["ts"]}, {"text", item["text"]},
                  {"fw", item["fw"]}, {"re", item["re"]}, {"mn", item["mn"]}};
    const auto pay = item["pay"].toObject(), loc = item["loc"].toObject();
    if (post) {
        p["t"] = "post";
        p["p"] = item["type"];
        p["os"] = item["shareable"];
        p["sh"] = item["share"];
        if (attachment::valid(file))
            p["file"] = file;
    } else if (!pay.isEmpty()) {
        p["t"] = "pay";
        for (const auto field : {"cur", "amt", "iban", "name", "why"})
            p[field] = pay[field];
    } else if (!loc.isEmpty()) {
        p["t"] = "loc";
        for (const auto field : {"lat", "lon", "acc", "until"})
            p[field] = loc[field];
    } else if (!poll.isEmpty()) {
        p["t"] = "poll";
        p["q"] = poll["q"];
        p["opts"] = poll["opts"];
        p["multi"] = poll["multi"];
    } else if (attachment::valid(file)) {
        p["t"] = "file";
        p["file"] = file;
    } else if (item["buttons"].isArray()) {
        p["t"] = "card";
        p["buttons"] = item["buttons"];
    }
    if (!c.history.apply(p, a, now))
        return;
    const auto uid = a.key + ':' + id;
    for (auto it = c.history.items.rbegin(); it != c.history.items.rend(); ++it) {
        if (it->value("uid") != uid)
            continue;
        if (item["edited"].toBool())
            it->insert("editedAt", item["ts"]);
        if (item["pressed"].isString() && it->value("type") == "card") {
            for (const auto button : it->value("buttons").toArray())
                if (button.toArray().at(1) == item["pressed"]) {
                    it->insert("pressed", item["pressed"]);
                    break;
                }
        }
        if (post && item["hidden"].toBool())
            it->insert("hidden", true);
        if (a.mine) {
            it->insert("status", "sent");
            if (item["delivery"] == "r" || item["delivery"] == "d")
                it->insert("delivery", item["delivery"]);
        }
        break;
    }
    if (attachment::valid(file))
        c.files[uid] = file;
    const auto target = History::ref(uid);
    const auto apply = [&](QString type, QString who, QJsonObject extra) {
        if (!isHex(who, 16))
            return;
        extra["t"] = type;
        extra["to"] = target;
        extra["ts"] = item["ts"];
        extra["id"] = id;
        c.history.apply(extra, {who, who, {}, false, false}, now);
    };
    if (post) {
        const auto takes = item["takes"].toObject();
        for (const auto &[who, take] : takes.asKeyValueRange()) {
            const auto person = who.toString();
            if (!isHex(person, 16))
                continue;
            const auto data = take.toObject();
            c.history.apply(
                {{"t", "post-take"}, {"to", target}, {"id", id}, {"e", data["e"]}, {"ts", data["ts"]}},
                {person, person, cleanName(data["n"].toString()), person == c.roster.self().author.person},
                now);
        }
        for (const auto value : item["replies"].toArray()) {
            const auto reply = value.toObject();
            const auto by = reply["by"].toString();
            const auto key = reply["ref"]["k"].toString();
            if (!isHex(by, 16) || !isHex(key, 16))
                continue;
            c.history.apply(
                {{"t", "post-reply"},
                 {"to", target},
                 {"id", reply["ref"]["i"]},
                 {"text", reply["text"]},
                 {"ts", reply["ts"]}},
                {key, by, cleanName(reply["name"].toString()), by == c.roster.self().author.person}, now);
        }
    } else {
        const auto votes = poll["votes"].toObject();
        for (const auto &[who, choices] : votes.asKeyValueRange())
            apply("vote", who.toString(), {{"c", choices}});
        if (poll["closed"].toBool())
            apply("poll-close", a.key, {});
        if (!pay.isEmpty()) {
            const auto paid = pay["paid"].toObject();
            int count = 0;
            for (const auto &[who, at] : paid.asKeyValueRange()) {
                if (++count > 1000)
                    break;
                if (at.isDouble())
                    apply("paid", who.toString(), {{"on", true}});
            }
            if (pay["st"].isString())
                apply("pay-close", a.key, {{"st", pay["st"]}});
        }
        const auto reactions = item["reactions"].toObject();
        for (const auto &emoji : History::reactions())
            for (const auto who : reactions[emoji].toArray())
                apply("react", who.toString(), {{"e", emoji}});
    }
}
} // namespace

QJsonObject archive(const Conversation &c, const Identity &device, bool history) {
    QJsonArray relays, messages, posts;
    for (const auto &host : relayHosts())
        relays.append("wss://" + host);
    if (history) {
        for (const auto &m : c.history.items) {
            if (History::isTemporary(m) || m["deleted"].toBool() || m["type"] == "group-invite" ||
                m["type"] == "dm-invite")
                continue;
            if (m["type"] == "post")
                posts.append(postForWeb(c, m));
            else
                messages.append(messageForWeb(c, m));
        }
    }
    QJsonObject out{{"groupId", QString::fromLatin1(c.mls->id().toHex())},
                    {"creator", QString::fromLatin1(c.roster.at(c.admin).signingKey.toHex())},
                    {"kind", c.group ? "group" : "direct"},
                    {"name", c.name},
                    {"nameV", c.prefs["nameVersion"]},
                    {"peerName", c.name},
                    {"label", c.prefs["label"]},
                    {"tag", c.tag},
                    {"relays", relays},
                    {"net", networkName(c.viaTor)},
                    {"role", "member"},
                    {"verified", c.prefs["verified"]},
                    {"code", c.roster.safetyNumber},
                    {"messages", messages},
                    {"posts", posts},
                    {"certs", c.adminCerts},
                    {"kp", to64(device.package.mid(4))},
                    {"priv", to64(device.privateKeys)}};
    if (c.group && (!c.avatar.isEmpty() || c.prefs.contains("photo")))
        out["pic"] = QJsonObject{
            {"a", c.avatar}, {"d", c.prefs["photo"]}, {"v", c.prefs["picVersion"].toInteger(c.created)}};
    return out;
}

void restoreArchive(Conversation &c, const QJsonObject &entry, qint64 now) {
    if (c.group) {
        c.avatar = cleanAvatar(entry["pic"]["a"].toString());
        c.prefs["photo"] = content::photo(entry["pic"]["d"]);
        c.prefs["nameVersion"] = entry["nameV"].toInteger();
        c.prefs["picVersion"] = entry["pic"]["v"].toInteger();
    }
    c.prefs["label"] = cleanName(entry["label"].toString(), 60);
    if (entry["verified"].toBool() && entry["code"] == c.roster.safetyNumber)
        c.prefs["verified"] = true;
    const auto messages = entry["messages"].toArray();
    for (qsizetype i = qMax(qsizetype(0), messages.size() - 10000); i < messages.size(); ++i)
        restoreMessage(c, messages.at(i).toObject(), false, now);
    if (c.group)
        for (const auto value : entry["posts"].toArray())
            restoreMessage(c, value.toObject(), true, now);
    c.history.markRead(now);
}
} // namespace echo
