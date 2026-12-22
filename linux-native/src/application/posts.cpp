#include "actions.h"
#include "domain/posts.h"
#include "protocol/attachment.h"

namespace echo {
namespace {
QJsonObject &postAt(Conversation &chat, const QString &uid) {
    for (auto &post : chat.history.items)
        if (post.value("uid") == uid && post.value("type") == "post" && !post.value("deleted").toBool())
            return post;
    throw ActionError("missing");
}

bool isCreator(const Conversation &chat, const Author &author) {
    return chat.roster.at(chat.admin).author.person == author.person;
}
} // namespace

void Account::prunePosts(Conversation &c) {
    int count = 0;
    for (int i = c.history.items.size() - 1; i >= 0; --i) {
        const auto &m = c.history.items.at(i);
        if (m["type"] != "post" || ++count <= posts::MaxPosts)
            continue;
        c.files.remove(m["uid"].toString());
        c.history.items.removeAt(i);
    }
}

void Account::sharePost(const QString &source, const QString &uid, const QString &target) {
    auto &from = chatOnNetwork(source);
    auto &to = chatOnNetwork(target);
    const auto post = from.history.find(uid);
    ensure(source != target && from.group && from.canSend() && to.group && to.canSend());
    ensure(posts::canShare(post) && posts::visibleAt(post) <= now());
    const QJsonObject origin{{"chat", source}, {"uid", uid}};
    for (const auto &item : std::as_const(to.history.items))
        ensure(item["source"] != origin, "shared");
    const auto label = post["share"]["n"].toString(post["sender"].toString(name));
    const auto hops = post["share"]["h"].toInt() + 1;
    const auto id = randomId();
    QJsonObject payload{{"t", "post"},
                        {"p", post["category"]},
                        {"text", post["text"]},
                        {"id", id},
                        {"sh", QJsonObject{{"n", label}, {"h", hops}}},
                        {"os", post["shareable"]}};
    if (post.contains("file")) {
        ensure(from.files.contains(uid), "file");
        payload["file"] = from.files.value(uid);
    }
    sendPayload(target, payload);
    postAt(to, to.roster.self().author.key + ':' + id)["source"] = origin;
}

void Account::forgetCopies(const QString &chatId, const QString &uid) {
    // Only copies we shared ourselves are linked. Local chat identifiers
    // never travel with a post to a different group.
    QList<QPair<QString, QString>> pending{{chatId, uid}};
    while (!pending.isEmpty()) {
        const auto [id, ref] = pending.takeFirst();
        const QJsonObject origin{{"chat", id}, {"uid", ref}};
        for (auto &other : chats) {
            if (!onNetwork(other) || !other.group || !other.canSend())
                continue;
            QStringList copies;
            for (const auto &item : std::as_const(other.history.items))
                if (item["source"] == origin && item["mine"].toBool() && item["type"] == "post")
                    copies.append(item["uid"].toString());
            for (const auto &copy : copies) {
                const QJsonObject control{{"t", "post-del"}, {"id", randomId()}, {"to", History::ref(copy)}};
                other.history.apply(control, other.roster.self().author, now());
                other.files.remove(copy);
                transmit(other, control, false);
                pending.append({other.id, copy});
            }
        }
    }
}

void Account::postReport(Conversation &c, const QJsonObject &post, const QString &id, const QString &reason) {
    auto ref = History::ref(post["uid"].toString());
    const auto admin = c.roster.at(c.admin).author.person;
    const auto boxes =
        c.sealFor(admin, "post-report", {{"r", reason}, {"k", ref.value("k")}, {"i", ref.value("i")}});
    transmit(c, {{"t", "post-report"}, {"id", id}, {"to", ref}, {"b", boxes}}, false);
}

void Account::postAction(Conversation &c, const QString &uid, const QString &kind, const QJsonValue &value) {
    ensure(c.group && c.canSend());
    auto &post = postAt(c, uid);
    auto by = c.roster.self().author;
    by.admin = isCreator(c, by);
    if (kind == "hide") {
        post["hidden"] = true;
        return;
    }
    if (kind == "dismissReports") {
        ensure(by.admin);
        post.remove("reports");
        return;
    }
    const auto id = randomId();
    if (kind == "post-report") {
        const auto reason = value.toString();
        ensure(posts::validReason(reason) && !by.admin && !post.value("mine").toBool());
        postReport(c, post, id, reason);
        post["reported"] = QJsonObject{{"id", id}, {"r", reason}, {"tries", 0}};
        post["hidden"] = true;
        return;
    }
    QJsonObject p{{"t", kind}, {"id", id}, {"ts", now()}, {"to", History::ref(uid)}};
    if (kind == "post-take") {
        ensure(!post.value("mine").toBool() && (value.isNull() || posts::validTake(value.toString())));
        p["e"] = value;
        p["ts"] = std::max(now(), post.value("takeHistory")[by.person]["ts"].toInteger() + 1);
    } else if (kind == "post-reply") {
        const auto text = value.toString().trimmed();
        ensure(!text.isEmpty() && text.size() <= 2000, "length");
        p["text"] = text;
    } else if (kind == "post-del") {
        if (value.toString().isEmpty()) {
            ensure(post.value("mine").toBool() || by.admin);
        } else {
            const auto target = History::ref(value.toString());
            bool allowed = false;
            for (const QJsonValue r : post.value("replies").toArray())
                if (r["ref"] == target && (r["by"] == by.person || by.admin))
                    allowed = true;
            ensure(allowed && !target.isEmpty());
            p["to"] = target;
        }
    } else {
        throw ActionError("content");
    }
    c.history.apply(p, by, now());
    transmit(c, p, false);
    if (kind == "post-del" && value.toString().isEmpty()) {
        c.files.remove(uid);
        forgetCopies(c.id, uid);
    }
}

void Account::receivePost(Conversation &c, const Participant &sender, const QJsonObject &p) {
    auto by = sender.author;
    by.admin = isCreator(c, by);
    const auto kind = p["t"].toString();
    const auto uid = History::uid(p["to"].toObject());
    if (kind == "post-restale") {
        if (!c.canSend() || by.mine || !by.admin || p["to"] != c.roster.self().author.person ||
            !p["r"].isString())
            return;
        for (auto &post : c.history.items) {
            auto report = post.value("reported").toObject();
            if (report.value("id") != p["r"] || report.value("tries").toInt() >= 3)
                continue;
            postReport(c, post, p["r"].toString(), report.value("r").toString());
            report["tries"] = report.value("tries").toInt() + 1;
            post["reported"] = report;
            return;
        }
        return;
    }
    if (kind == "post-report") {
        if (by.mine || uid.isEmpty() || !c.roster.at(c.admin).author.mine || !p["b"].isArray())
            return;
        const auto report = c.openFrom(sender, "post-report", p["b"].toArray());
        if (report.isEmpty()) {
            if (c.isAdmin())
                transmit(c, {{"t", "post-restale"}, {"to", by.person}, {"r", p["id"]}}, false);
            return;
        }
        if (History::uid(report) != uid || !posts::validReason(report["r"].toString()))
            return;
        // Only this authenticated inner reason may enter the moderation queue.
        c.history.apply({{"t", kind}, {"id", p["id"]}, {"to", p["to"]}, {"ts", p["ts"]}, {"r", report["r"]}},
                        by, now());
        return;
    }
    if (kind != "post" && kind != "post-take" && kind != "post-reply" && kind != "post-del")
        return;
    if (kind == "post" && p["file"].isObject() && !attachment::valid(p["file"].toObject()))
        return;
    const bool added = c.history.apply(p, by, now());
    if (kind == "post" && added) {
        if (p["file"].isObject())
            c.files[by.key + ':' + p["id"].toString()] = p["file"];
        prunePosts(c);
    } else if (kind == "post-del" && !uid.isEmpty()) {
        const auto item = c.history.find(uid);
        if (item["type"] == "post" && item["deleted"].toBool()) {
            c.files.remove(uid);
            forgetCopies(c.id, uid);
        }
    }
}
} // namespace echo
