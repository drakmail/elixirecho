#include "commands.h"
#include "actions.h"
#include "domain/content.h"
#include <QRegularExpression>

namespace echo {
namespace {
void preference(Account &a, const QString &key, const QJsonValue &value) {
    static const QStringList flags{"notifications", "preview", "receipts", "pq",          "pqGroup",
                                   "plain",         "audio",   "torOnly",  "askAtStartup"};
    static const QMap<QString, QStringList> choices{
        {"mode", {"system", "light", "dark"}},
        {"theme", {"prairie", "pop", "jardin", "terrasse"}},
        {"wall",
         {"auto", "prairie", "lagon", "abricot", "lavande", "aube", "ocean", "sable", "menthe", "none"}},
        {"size", {"s", "m", "l", "xl"}},
        {"accent",
         {"auto", "bleuet", "ocean", "lagon", "prairie", "moutarde", "abricot", "coquelicot", "framboise",
          "lavande", "ardoise"}}};
    ensure((flags.contains(key) && value.isBool()) || choices.value(key).contains(value.toString()));
    a.preferences.insert(key, value);
    if (a.preview && a.preview->viaTor != a.usesTor())
        a.preview.reset();
}

void chatPreference(Conversation &c, const QString &key, const QJsonValue &value) {
    static const QStringList flags{"pinned", "archived", "blocked", "verified"};
    if (flags.contains(key)) {
        ensure(value.isBool());
        ensure(key != "verified" || c.mls.has_value());
        c.prefs[key] = value;
    } else if (key == "muted") {
        c.prefs[key] = value.toInteger();
    } else if (key == "hue" && value.toInt(-1) >= 0 && value.toInt() < 6) {
        c.prefs[key] = value.toInt();
    } else if (key == "draft") {
        if (value.toString().isEmpty() || c.prefs.value("strict")["active"].toBool())
            c.prefs.remove(key);
        else
            c.prefs[key] = value.toString().left(10000);
    } else {
        throw ActionError("unavailable");
    }
}

void contact(Account &a, const QJsonObject &input, bool remove) {
    auto id = input["contact"].toString();
    int position = -1;
    for (int i = 0; i < a.contacts.size(); ++i)
        if (a.contacts.at(i)["id"] == id) {
            position = i;
            break;
        }
    if (remove) {
        if (position >= 0)
            a.contacts.removeAt(position);
        return;
    }
    auto label = cleanName(input["name"].toString());
    auto number = cleanName(input["phone"].toString(), 40);
    auto email = cleanName(input["email"].toString(), 250);
    ensure(!label.isEmpty(), "name");
    if (id.isEmpty())
        id = Account::randomId();
    put(a.contacts, position, {{"id", id}, {"name", label}, {"phone", number}, {"email", email}});
}
} // namespace

QString perform(Account &a, const QString &operation, const QJsonObject &input) {
    const auto id = input["chat"].toString(), text = input["text"].toString(),
               name = input["name"].toString();
    const auto icon = input["avatar"].toString(), uid = input["uid"].toString();
    const auto value = input["value"];
    if (operation == "profile")
        a.setProfile(name, icon, input["photo"].toString());
    else if (operation == "groupPicture")
        a.setGroupPicture(id, icon, input["photo"].toString());
    else if (operation == "link")
        return a.linkDevice(name, text);
    else if (operation == "confirmDevice")
        a.confirmDevice(input["device"].toString(), value.toBool());
    else if (operation == "unlink")
        a.unlinkDevice(input["device"].toString());
    else if (operation == "shareContacts")
        a.shareContacts(input["device"].toString());
    else if (operation == "pref")
        preference(a, input["key"].toString(), value);
    else if (operation == "postsSeen")
        a.preferences[a.usesTor() ? "torPostsSeen" : "postsSeen"] = Account::now();
    else if (operation == "postFilter") {
        const auto group = input["key"].toString();
        const bool person = group == "postsMuted";
        ensure(person || group == "postsHiddenTypes");
        const auto item = person ? id + ':' + uid : uid;
        if (person)
            ensure(a.chat(id).group && isHex(uid, 16));
        else
            ensure(
                QStringList{"news", "opinion", "humour", "photo", "question", "good", "help"}.contains(uid));
        auto list = a.preferences.value(group).toArray();
        for (int i = list.size() - 1; i >= 0; --i)
            if (list.at(i) == item)
                list.removeAt(i);
        if (value.toBool())
            list.append(item);
        a.preferences[group] = list;
    } else if (operation == "chatPref")
        chatPreference(a.chat(id), input["key"].toString(), value);
    else if (operation == "invite")
        return a.invite(name, text, input["phone"].toString(), input["email"].toString());
    else if (operation == "inspect")
        return a.inspect(text);
    else if (operation == "dismiss")
        a.preview.reset();
    else if (operation == "accept")
        return a.accept(text);
    else if (operation == "send")
        a.send(id, text, uid, false, input["mentions"].toArray());
    else if (operation == "pay") {
        auto pay = content::payment({{"amt", content::cents(input["amount"].toString())},
                                     {"cur", "EUR"},
                                     {"iban", input["iban"]},
                                     {"name", name},
                                     {"why", input["why"]}});
        ensure(!pay.isEmpty(), "payment");
        pay["t"] = "pay";
        a.sendPayload(id, pay);
    } else if (operation == "location") {
        auto point = content::position(input);
        ensure(!point.isEmpty(), "position");
        const auto seconds = input["seconds"].toInt();
        const auto &chat = a.chatOnNetwork(id);
        ensure(chat.canSend());
        if (seconds > 0) {
            ensure(seconds <= 8 * 3600 && !chat.prefs["strict"]["active"].toBool());
            point["until"] = Account::now() + seconds * 1000LL;
        }
        const auto key = Account::randomId();
        point["t"] = "loc";
        point["id"] = key;
        a.sendPayload(id, point);
        return chat.roster.self().author.key + ':' + key;
    } else if (operation == "locationUpdate")
        a.control(id, uid, "loc-update", value);
    else if (operation == "call")
        a.call(id, input["signal"].toObject());
    else if (operation == "poll")
        a.sendPayload(id, {{"t", "poll"},
                           {"q", text},
                           {"opts", input["options"].toArray()},
                           {"multi", input["multi"].toBool()}});
    else if (operation == "post")
        a.sendPayload(id, {{"t", "post"},
                           {"p", input["category"].toString()},
                           {"text", text},
                           {"os", input["shareable"].toBool()}});
    else if (operation == "sharePost")
        a.sharePost(id, uid, input["target"].toString());
    else if (operation == "forward") {
        const auto &from = a.chatOnNetwork(id);
        const auto m = from.history.find(uid);
        ensure(from.canForward(m) && m["type"] != "file");
        const auto target = input["target"].toString();
        ensure(id != target && a.chatOnNetwork(target).canSend());
        if (m["type"] == "loc") {
            auto location = content::position(m["loc"].toObject());
            ensure(!location.isEmpty(), "position");
            location["fw"] = true;
            location["t"] = "loc";
            a.sendPayload(target, location);
        } else {
            a.send(target, m["text"].toString(), {}, true);
        }
        return target;
    } else if (operation == "control")
        a.control(id, uid, input["kind"].toString(), value);
    else if (operation == "read")
        a.markRead(id);
    else if (operation == "strict")
        a.setStrict(id, value.toBool(), input["ttl"].toInt(300));
    else if (operation == "schedule")
        a.schedule(id, text, input["at"].toInteger());
    else if (operation == "cancelSchedule")
        a.cancelScheduled(id, uid, value.toBool());
    else if (operation == "group") {
        const auto group = a.createGroup(name, icon, input["people"].toVariant().toStringList());
        if (!input["photo"].toString().isEmpty())
            a.setGroupPicture(group, icon, input["photo"].toString());
        return group;
    } else if (operation == "groupLink")
        return a.groupInvite(id, true, input["approve"].toBool());
    else if (operation == "privateInvite")
        return a.privateInvite(id, input["person"].toString());
    else if (operation == "resetLink") {
        ensure(a.chatOnNetwork(id).isAdmin());
        a.offers.removeIf([&](auto it) {
            return it.value().chat == id && it.value().outgoing && it.value().invite.shared;
        });
        if (value.toBool())
            return a.groupInvite(id, true, input["approve"].toBool());
    } else if (operation == "inviteToGroup") {
        const auto target = input["target"].toString();
        ensure(!a.chatOnNetwork(target).group);
        const auto inv = Invitation::parse(a.groupInvite(id, false));
        a.sendPayload(target, {{"t", "group-invite"}, {"inv", inv.json()}, {"g", a.chat(id).name}});
    } else if (operation == "approval")
        a.answerRequest(id, input["hash"].toString(), value.toBool());
    else if (operation == "removeMember")
        a.removeMember(id, input["person"].toString());
    else if (operation == "handOver")
        a.handOver(id, input["person"].toString(), value.toBool());
    else if (operation == "leaveGroup")
        a.leaveGroup(id);
    else if (operation == "rename")
        a.rename(id, name);
    else if (operation == "forget")
        a.forget(id);
    else if (operation == "contact" || operation == "deleteContact")
        contact(a, input, operation == "deleteContact");
    else
        throw ActionError("unavailable");
    return {};
}
} // namespace echo
