#include "history.h"
#include "content.h"
#include "invitation.h"
#include "posts.h"
#include <QJsonDocument>
#include <QSet>
#include <QRegularExpression>
#include <algorithm>

namespace echo {
namespace {
bool validId(const QString &id) {
    return !id.isEmpty() && id.size() <= 32 && isHex(id, id.size());
}

QJsonArray cleanButtons(const QJsonArray &input) {
    QJsonArray result;
    for (qsizetype i = 0; i < input.size() && i < 12; ++i) {
        const auto pair = input.at(i).toArray();
        if (pair.size() != 2)
            continue;
        const auto label = cleanName(pair.at(0).toString(), 40);
        const auto value = pair.at(1).toString().left(64);
        if (!label.isEmpty() && !value.isEmpty())
            result.append(QJsonArray{label, value});
    }
    return result;
}

qint64 when(const QJsonObject &payload, qint64 now) {
    const auto ts = payload["ts"].toInteger();
    return ts > 1700000000000 && ts <= now + 300000 ? ts : now;
}
} // namespace

QStringList History::reactions() {
    return {"❤️", "👍", "😂", "😮", "😢", "🙏"};
}

bool History::isTemporary(const QJsonObject &message) {
    // A mutable QJsonObject subscript inserts a null field on a read miss.
    // Never infer a timer from field presence, including in older profiles.
    const auto seconds = message.value("expiresIn").toInt();
    return (seconds == 60 || seconds == 300 || seconds == 600) && message.value("receivedAt").toInteger() > 0;
}

bool History::expired(const QJsonObject &message, qint64 now) {
    if (!isTemporary(message))
        return false;
    const auto seen = message.value("seenAt").toInteger();
    if (seen > 0)
        return now - seen > 1000LL * message.value("expiresIn").toInt();
    return now - message.value("receivedAt").toInteger() > 86400000LL;
}

QString History::uid(const QJsonObject &r) {
    const auto k = r["k"].toString(), i = r["i"].toString();
    return isHex(k, 16) && validId(i) ? k + ':' + i : QString();
}

QJsonObject History::ref(const QString &uid) {
    const auto k = uid.left(16), id = uid.mid(17);
    if (uid.size() < 18 || uid[16] != ':' || !isHex(k, 16) || !validId(id))
        return {};
    return {{"k", k}, {"i", id}};
}

QJsonObject History::find(const QString &uid) const {
    for (const auto &m : items)
        if (m["uid"] == uid)
            return m;
    return {};
}

void History::remove(const QString &uid) {
    items.removeIf([&](const QJsonObject &m) {
        if (m["uid"] != uid)
            return false;
        if (m["unread"].toBool())
            --unread;
        return true;
    });
}

void History::markSent(const QString &eventId, qint64 now) {
    for (auto &m : items)
        if (m.value("event") == eventId) {
            m["status"] = "sent";
            m.remove("event");
            if (isTemporary(m) && !m.contains("delivery"))
                m["sentAt"] = now;
            return;
        }
}

QJsonArray History::markRead(qint64 now) {
    QJsonArray refs;
    for (auto &m : items) {
        if (!m.value("unread").toBool())
            continue;
        m.remove("unread");
        const auto reference = ref(m.value("uid").toString());
        if (!reference.isEmpty() && !m.value("deleted").toBool() && m.value("type") != "dm-invite" &&
            m.value("type") != "group-invite")
            refs.append(reference);
        if (isTemporary(m))
            m["seenAt"] = now;
    }
    unread = 0;
    return refs;
}

bool History::apply(const QJsonObject &p, const Author &a, qint64 now, bool local, bool deferControls) {
    const auto id = p["id"].toString();
    if (!validId(id) || !isHex(a.key, 16) || !isHex(a.person, 16))
        return false;
    const auto type = p["t"].toString();
    const auto ts = when(p, now);
    if (type == "rcpt") {
        if (a.mine || !(p["s"] == "d" || p["s"] == "r"))
            return false;
        QSet<QString> ids;
        for (const auto target : p["to"].toArray())
            ids.insert(uid(target.toObject()));
        for (auto &m : items) {
            if (m.value("mine").toBool() && ids.contains(m.value("uid").toString()) &&
                m.value("delivery") != "r") {
                m["delivery"] = p["s"];
                m["status"] = "sent";
                m.remove("sentAt");
                m.remove("event");
                if (isTemporary(m) && p["s"] == "r")
                    m["seenAt"] = now;
            }
        }
        return false;
    }
    if (type == "react" || type == "edit" || type == "del" || type == "vote" || type == "poll-close" ||
        type == "paid" || type == "pay-close" || type == "loc-update" || type == "post-del" ||
        type == "post-reply" || type == "post-take" || type == "post-report") {
        if (change(p, a, ts, deferControls) && type == "post-reply")
            replay(a.key + ':' + id);
        return false;
    }

    const QString identifier = a.key + ':' + id;
    if (!find(identifier).isEmpty())
        return false;
    QJsonObject m{
        {"uid", identifier}, {"id", id}, {"author", a.person}, {"sender", a.name},
        {"mine", a.mine},    {"ts", ts}, {"type", type},       {"text", p["text"].toString().left(10000)}};
    if (type == "loc") {
        auto loc = content::position(p);
        if (loc.isEmpty())
            return false;
        const auto until = p["until"].toInteger();
        if (until > ts && until <= ts + 8 * 3600000)
            loc["until"] = until;
        m["loc"] = loc;
        m["text"] = "";
    } else if (type == "pay") {
        auto pay = content::payment(p);
        if (pay.isEmpty())
            return false;
        pay["paid"] = QJsonObject{};
        pay["pp"] = a.person;
        if (!a.mine) {
            for (auto it = items.crbegin(); it != items.crend(); ++it) {
                if (it->value("author") != a.person || !it->value("pay").isObject() ||
                    it->value("ts").toInteger() > ts)
                    continue;
                const auto previous = it->value("pay")["iban"].toString();
                if (previous != pay.value("iban"))
                    pay["changed"] = previous.right(4);
                break;
            }
        }
        m["pay"] = pay;
        m["text"] = "";
    } else if (type == "poll") {
        const auto question = p["q"].toString().trimmed().left(300);
        QJsonArray choices;
        for (const auto choice : p["opts"].toArray()) {
            const auto text = choice.toString().trimmed().left(80);
            if (!text.isEmpty())
                choices.append(text);
            if (choices.size() == 10)
                break;
        }
        if (question.isEmpty() || choices.size() < 2)
            return false;
        m["text"] = question;
        m["options"] = choices;
        m["multi"] = p["multi"].toBool();
        m["votes"] = QJsonObject{};
    } else if (type == "file" || (type == "post" && p["file"].isObject())) {
        const auto f = p["file"].toObject();
        if (type == "post" && !f["mime"].toString().startsWith("image/"))
            return false;
        if (!isHex(f["x"].toString(), 64) || f["size"].toInteger(-1) < 0 ||
            f["size"].toInteger() > 20 * 1024 * 1024)
            return false;
        static const QRegularExpression jpeg(R"(^data:image/jpeg;base64,[a-zA-Z0-9+/=]+$)");
        const auto thumb = f["thumb"].toString();
        if (thumb.size() < 60000 && jpeg.match(thumb).hasMatch())
            m["thumb"] = thumb;
        m["file"] = QJsonObject{{"x", f["x"]},
                                {"name", cleanName(f["name"].toString(), 200)},
                                {"size", f["size"]},
                                {"mime", cleanName(f["mime"].toString(), 64)},
                                {"voice", f["voice"].toBool()},
                                {"dur", f["dur"].toInt()}};
    } else if (type == "group-invite" || type == "dm-invite") {
        try {
            m["invite"] = Invitation::fromJson(p["inv"].toObject()).url();
        } catch (const std::invalid_argument &) {
            return false;
        }
        m["text"] = type == "dm-invite" ? QString{} : cleanName(p["g"].toString(), 60);
    } else if (type == "card") {
        const auto buttons = cleanButtons(p["buttons"].toArray());
        if (buttons.isEmpty() || !p["text"].isString())
            return false;
        m["buttons"] = buttons;
    } else if (type != "post" && (!type.isEmpty() || !p["text"].isString())) {
        return false;
    } else if (type.isEmpty()) {
        const auto targets = content::mentions(p["mn"].toArray());
        if (!targets.isEmpty())
            m["mn"] = targets;
    }

    if (type == "post" && !posts::populate(m, p, now))
        return false;
    const auto reply = uid(p["re"].toObject());
    if (!reply.isEmpty())
        m["reply"] = reply;
    if (p["fw"].toBool())
        m["forwarded"] = true;
    const int ttl = p["x"].toInt();
    if ((ttl == 60 || ttl == 300 || ttl == 600) && type != "post" && type != "group-invite" &&
        type != "dm-invite") {
        if (now - ts > 140000)
            return false;
        m["expiresIn"] = ttl;
        m["receivedAt"] = now;
    }
    if (!a.mine && type != "post") {
        ++unread;
        m["unread"] = true;
    }
    if (local)
        m["status"] = "queued";
    const auto pos =
        std::upper_bound(items.cbegin(), items.cend(), ts,
                         [](qint64 t, const QJsonObject &other) { return t < other["ts"].toInteger(); });
    items.insert(pos - items.cbegin(), m);
    replay(identifier);
    return !find(identifier)["deleted"].toBool();
}

void History::replay(const QString &identifier) {
    if (deferred.isEmpty())
        return;
    QJsonArray matching;
    for (int i = 0; i < deferred.size();) {
        if (uid(deferred.at(i)["payload"]["to"].toObject()) == identifier)
            matching.append(deferred.takeAt(i));
        else
            ++i;
    }
    for (const QJsonValue entry : std::as_const(matching)) {
        const auto payload = entry["payload"].toObject();
        const Author by{entry["key"].toString(), entry["person"].toString(), entry["name"].toString(),
                        entry["mine"].toBool(), entry["admin"].toBool()};
        if (change(payload, by, entry["ts"].toInteger(), false) && payload["t"] == "post-reply")
            replay(by.key + ':' + payload["id"].toString());
    }
}

bool History::change(const QJsonObject &p, const Author &a, qint64 ts, bool defer) {
    const auto target = uid(p["to"].toObject());
    if (target.isEmpty())
        return false;
    const auto type = p["t"].toString();
    auto it =
        std::find_if(items.begin(), items.end(), [&](const QJsonObject &m) { return m["uid"] == target; });
    if (it == items.end()) {
        if (type == "post-del") {
            for (auto &item : items)
                if (item.value("type") == "post" && posts::removeReply(item, target, a))
                    return true;
        }
        if (defer && QJsonDocument(p).toJson(QJsonDocument::Compact).size() <= 12000) {
            if (deferred.size() >= 100)
                deferred.removeFirst();
            qsizetype pos = deferred.size();
            while (pos && deferred.at(pos - 1)["ts"].toInteger() > ts)
                --pos;
            deferred.insert(pos, QJsonObject{{"payload", p},
                                             {"key", a.key},
                                             {"person", a.person},
                                             {"name", a.name},
                                             {"mine", a.mine},
                                             {"admin", a.admin},
                                             {"ts", ts}});
        }
        return false;
    }
    auto &m = *it;
    if (m.value("deleted").toBool() || m.value("type") == "dm-invite")
        return false;
    const bool owner = m["author"] == a.person;
    const bool sameDevice = target.left(16) == a.key;
    const bool post = m["type"] == "post";
    if ((type == "del" && owner && !post) || (type == "post-del" && post && (owner || a.admin))) {
        if (m.value("unread").toBool())
            --unread;
        m = {{"uid", target},         {"id", m["id"]},     {"author", m["author"]},
             {"sender", m["sender"]}, {"mine", m["mine"]}, {"ts", m["ts"]},
             {"deleted", true},       {"type", m["type"]}, {"text", ""}};
    } else if (post) {
        return posts::change(m, p, a, ts);
    } else if (type == "edit" && owner && !post && p["text"].isString() &&
               (m["type"] == "" || m["type"] == "card") && ts >= m["editedAt"].toInteger()) {
        m["text"] = p["text"].toString().left(4000);
        m["editedAt"] = ts;
        if (m["type"] == "card") {
            m.remove("pressed");
            m["buttons"] = cleanButtons(p["buttons"].toArray());
        }
    } else if (type == "react" && !post) {
        auto reactionsByPerson = m["reactions"].toObject();
        if (reactions().contains(p["e"].toString()))
            reactionsByPerson[a.person] = p["e"];
        else
            reactionsByPerson.remove(a.person);
        m["reactions"] = reactionsByPerson;
    } else if (type == "vote" && m["type"] == "poll" && !m["closed"].toBool()) {
        QJsonArray choices;
        for (const auto n : p["c"].toArray()) {
            const int index = n.toInt(-1);
            if (index >= 0 && index < m["options"].toArray().size() && !choices.contains(index))
                choices.append(index);
            if (!m["multi"].toBool() && !choices.isEmpty())
                break;
        }
        auto votes = m["votes"].toObject();
        if (choices.isEmpty())
            votes.remove(a.person);
        else
            votes[a.person] = choices;
        m["votes"] = votes;
    } else if (type == "poll-close" && sameDevice && m["type"] == "poll") {
        m["closed"] = true;
    } else if (type == "paid" && !owner && m.value("type") == "pay" && p["on"].isBool()) {
        auto pay = m.value("pay").toObject();
        if (pay.contains("st"))
            return false;
        auto paid = pay.value("paid").toObject();
        if (p["on"].toBool())
            paid[a.person] = ts;
        else
            paid.remove(a.person);
        pay["paid"] = paid;
        m["pay"] = pay;
    } else if (type == "pay-close" && sameDevice && m.value("type") == "pay" &&
               (p["st"] == "done" || p["st"] == "cancel")) {
        auto pay = m.value("pay").toObject();
        if (pay.contains("st"))
            return false;
        pay["st"] = p["st"];
        m["pay"] = pay;
    } else if (type == "loc-update" && sameDevice && m.value("type") == "loc") {
        auto previous = m.value("loc").toObject();
        const auto until = previous.value("until").toInteger();
        if (!until || ts < m.value("ts").toInteger() || previous.value("stopped").toBool())
            return false;
        if (p["stop"].toBool()) {
            previous["until"] = std::min(until, ts);
            previous["stopped"] = true;
            m["loc"] = previous;
        } else {
            auto next = content::position(p);
            if (next.isEmpty() || ts >= until || ts < previous.value("updated").toInteger())
                return false;
            next["updated"] = ts;
            next["until"] = until;
            m["loc"] = next;
        }

    } else {
        return false;
    }
    return true;
}

QJsonObject History::serialize() const {
    QJsonArray list;
    for (const auto &m : items)
        list.append(m);
    return {{"items", list}, {"deferred", deferred}};
}

History History::load(const QJsonObject &object) {
    History log;
    log.deferred = object["deferred"].toArray();
    for (const auto item : object["items"].toArray()) {
        auto m = item.toObject();
        if (!isTemporary(m))
            m.remove("expiresIn");
        if (m.value("unread").toBool())
            ++log.unread;
        log.items.append(std::move(m));
    }
    return log;
}
} // namespace echo
