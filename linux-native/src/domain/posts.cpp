#include "posts.h"
#include "history.h"
#include "invitation.h"

namespace echo::posts {
namespace {
constexpr int MaxReplies = 500;
constexpr int MaxHops = 3;
constexpr qint64 Hour = 3600000;
} // namespace

bool validTake(const QString &word) {
    static const QStringList words{"insightful", "funny", "touching", "useful", "aggressive", "dubious"};
    return words.contains(word);
}

bool validReason(const QString &reason) {
    static const QStringList reasons{"minors",     "prostitution", "weapons", "fraud",
                                     "harassment", "spam",         "other"};
    return reasons.contains(reason);
}

bool populate(QJsonObject &m, const QJsonObject &p, qint64 now) {
    static const QStringList types{"news", "opinion", "humour", "photo", "question", "good", "help"};
    if (now - m.value("ts").toInteger() > Lifetime)
        return false;
    const auto text = p["text"].toString().left(4000).trimmed();
    if (text.isEmpty() && !m.contains("file"))
        return false;
    if (p.contains("sh") && !p["sh"].isNull()) {
        const auto label = cleanName(p["sh"]["n"].toString(), 40);
        const auto hops = p["sh"]["h"].toInt();
        if (label.isEmpty() || hops < 1 || hops > MaxHops)
            return false;
        m["share"] = QJsonObject{{"n", label}, {"h", hops}};
    }
    const auto type = p["p"].toString();
    m["category"] = types.contains(type) ? type : QStringLiteral("news");
    m["shareable"] = p["os"].toBool();
    m["text"] = text;
    m["replies"] = QJsonArray{};
    m["arrived"] = now;
    return true;
}

bool change(QJsonObject &m, const QJsonObject &p, const Author &a, qint64 ts) {
    const auto type = p["t"].toString();
    if (type == "post-reply") {
        const auto text = p["text"].toString().left(2000).trimmed();
        if (text.isEmpty())
            return false;
        const QJsonObject ref{{"k", a.key}, {"i", p["id"]}};
        const auto uid = History::uid(ref);
        auto replies = m.value("replies").toArray();
        int position = 0;
        for (const QJsonValue value : std::as_const(replies)) {
            if (History::uid(value["ref"].toObject()) == uid)
                return false;
            if (value["ts"].toInteger() <= ts)
                ++position;
        }
        replies.insert(position, QJsonObject{{"id", uid},
                                             {"sender", a.name},
                                             {"ts", ts},
                                             {"by", a.person},
                                             {"ref", ref},
                                             {"name", a.name},
                                             {"mine", a.mine},
                                             {"text", text}});
        while (replies.size() > MaxReplies)
            replies.removeFirst();
        m["replies"] = replies;
        return true;
    }
    if (type == "post-take" && m.value("author") != a.person) {
        auto takes = m.value("takes").toObject();
        auto versions = m.value("takeHistory").toObject();
        // A withdrawn take still needs a timestamp. Older events may arrive
        // after newer ones through another relay.
        if (versions.value(a.person)["ts"].toInteger() >= ts)
            return false;
        const auto word = p["e"].toString();
        if (validTake(word))
            takes[a.person] = word;
        else
            takes.remove(a.person);
        versions[a.person] = QJsonObject{{"ts", ts}, {"name", a.name}};
        m["takes"] = takes;
        m["takeHistory"] = versions;
        return true;
    }
    if (type == "post-report" && !a.mine && validReason(p["r"].toString())) {
        auto reports = m.value("reports").toArray();
        for (const QJsonValue report : std::as_const(reports))
            if (report["by"] == a.person)
                return false;
        reports.append(QJsonObject{{"by", a.person}, {"name", a.name}, {"r", p["r"]}});
        if (reports.size() > 100)
            reports.removeFirst();
        m["reports"] = reports;
        return true;
    }
    return false;
}

bool removeReply(QJsonObject &post, const QString &uid, const Author &a) {
    auto replies = post.value("replies").toArray();
    for (int i = 0; i < replies.size(); ++i) {
        const auto reply = replies.at(i);
        if (History::uid(reply["ref"].toObject()) != uid)
            continue;
        if (reply["by"] != a.person && !a.admin)
            return false;
        replies.removeAt(i);
        post["replies"] = replies;
        return true;
    }
    return false;
}

bool canShare(const QJsonObject &p) {
    return p["type"] == "post" && !p["deleted"].toBool() &&
           (p["shareable"].toBool() || (p["mine"].toBool() && !p.contains("share"))) &&
           p["share"]["h"].toInt() < MaxHops;
}

qint64 visibleAt(const QJsonObject &p) {
    const auto hops = p["mine"].toBool() ? 0 : p["share"]["h"].toInt();
    return p["ts"].toInteger() + (hops == 3 ? 3 * Hour : hops == 2 ? Hour : 0);
}

QString folded(const QJsonObject &p, const QString &admin) {
    if (p["mine"].toBool())
        return {};
    int aggressive = 0, dubious = 0;
    const auto takes = p["takes"].toObject();
    for (const auto &[who, word] : takes.asKeyValueRange()) {
        if (word == "aggressive")
            ++aggressive;
        else if (word == "dubious")
            ++dubious;
        else
            continue;
        if (who == admin)
            return word.toString();
    }
    const auto negative = aggressive + dubious;
    if (negative < 3 || 2 * negative <= takes.size())
        return {};
    return dubious > aggressive ? "dubious" : "aggressive";
}
} // namespace echo::posts
