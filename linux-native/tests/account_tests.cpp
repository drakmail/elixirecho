#include "application/actions.h"
#include "application/commands.h"
#include "protocol/control.h"
#include "protocol/crypto.h"
#include "protocol/nostr.h"
#include "protocol/attachment.h"
#include "domain/vcard.h"
#include "domain/posts.h"
#include "callstub.h"
#include <QtEndian>
#include <QtTest>

using namespace echo;

namespace {
Account user(const QString &name, bool pq = true) {
    Account a;
    a.setProfile(name, name == "Ada" ? "🐙" : "🦊");
    a.preferences["pq"] = pq;
    return a;
}

QJsonArray take(Account &a) {
    QJsonArray events;
    const auto pending = a.outbox;
    for (const QJsonValue entry : pending) {
        if (!a.canPublish(entry))
            continue;
        const auto e = entry["event"].toObject();
        events.append(e);
        a.acknowledge(e["id"].toString());
    }
    return events;
}

void deliver(const QJsonArray &events, Account &to) {
    for (const auto value : events) {
        const auto e = value.toObject();
        if (to.subscriptions().contains(nostr::destination(e)))
            to.incoming(e);
    }
}

void restart(Account &a) {
    auto data = QJsonDocument::fromJson(json(a.serialize())).object();
    a = Account::load(data);
}

QString url(const Account &a) {
    return a.view()["chats"].toArray().first().toObject()["invite"].toString();
}

// What anyone who watches a relay can do: reuse the public header of a real
// packet, claim any epoch and change the end of the ciphertext.
QJsonObject forge(const QJsonObject &packet, quint64 epoch, quint32 nonce = 0, int kind = nostr::Stored) {
    auto raw = QByteArray::fromBase64(packet["content"].toString().toLatin1());
    qToBigEndian(epoch, raw.data() + 21);
    auto *end = raw.data() + raw.size() - 4;
    qToBigEndian(qFromBigEndian<quint32>(end) ^ (nonce + 1), end);
    return nostr::packet(nostr::destination(packet), raw.toBase64(), kind);
}

struct Room {
    QString admin, member;
};

Room join(Account &a, Account &b, const QString &name) {
    Room room{a.createGroup(name, {}), {}};
    b.inspect(a.groupInvite(room.admin, true));
    deliver(take(a), b);
    room.member = b.accept();
    deliver(take(b), a);
    deliver(take(a), b);
    take(b);
    return room;
}

QJsonObject message(Account &a, const Room &room, const QString &text) {
    a.send(room.admin, text);
    return take(a).last().toObject();
}

// The administrator's daily key rotation.
QJsonObject rotate(Account &a, const Room &room) {
    a.chat(room.admin).rotated = 0;
    a.maintain(Account::now());
    return take(a).last().toObject();
}

qsizetype waiting(const Conversation &c) {
    qsizetype bytes = 0;
    for (const auto entry : c.buffered)
        bytes += entry.toObject()["body"].toString().size();
    return bytes;
}

QStringList texts(const Conversation &c) {
    QStringList list;
    for (const auto &m : c.history.items)
        list.append(m["text"].toString());
    return list;
}
} // namespace

class AccountTest : public QObject {
    Q_OBJECT
private slots:

    void legacyChatNetworks() {
        auto a = user("Ada");
        a.preferences["torOnly"] = true;
        const auto direct = a.invite("Bob", "before the update");
        const auto group = a.createGroup("Class", {});
        a.groupInvite(group, true);
        auto old = a.serialize();
        auto chats = old.value("chats").toObject();
        for (const auto &id : chats.keys()) {
            auto entry = chats.value(id).toObject();
            entry.remove("net");
            chats[id] = entry;
        }
        old["chats"] = chats;
        a = Account::load(old);
        QVERIFY(a.usesTor());
        QVERIFY(!a.chat(direct).viaTor && !a.chat(group).viaTor);
        QVERIFY(a.subscriptions().isEmpty());
        QVERIFY(take(a).isEmpty());
        QCOMPARE(a.outbox.size(), 2);
        QCOMPARE(a.view().value("pending").toInt(), 0);
        const auto items = a.view().value("chats").toArray();
        QCOMPARE(items.size(), 2);
        for (const QJsonValue c : items) {
            QCOMPARE(c["net"].toString(), "clear");
            QVERIFY(c["paused"].toBool());
            QVERIFY(!c["writable"].toBool() && c["invite"].isUndefined());
        }
        restart(a);
        a.preferences["torOnly"] = false;
        QVERIFY(a.subscriptions().contains(a.chat(group).tag));
        QCOMPARE(take(a).size(), 2);
        QCOMPARE(a.chat(direct).history.items.first().value("text").toString(), "before the update");
        auto malformed = a.chat(group).serialize();
        malformed["net"] = "unknown";
        QVERIFY_THROWS_EXCEPTION(std::invalid_argument, Conversation::load(malformed));
    }

    void chatNetworks_data() {
        QTest::addColumn<bool>("tor");
        QTest::newRow("Tor invites regular") << true;
        QTest::newRow("Regular invites Tor") << false;
    }

    void chatNetworks() {
        QFETCH(bool, tor);
        auto a = user("Ada"), b = user("Bob");
        a.preferences["torOnly"] = tor;
        b.preferences["torOnly"] = !tor;
        const auto id = a.invite("Bob", "Hello");
        const auto link = url(a);
        const auto inv = Invitation::parse(link);
        const auto packets = take(a);
        b.inspect(link);
        deliver(packets, b);
        QVERIFY(b.preview && b.preview->hello);
        perform(b, "pref", {{"key", "torOnly"}, {"value", tor}});
        QVERIFY(!b.preview && b.subscriptions().isEmpty());
        QVERIFY_THROWS_EXCEPTION(ActionError, b.accept());
        b.preferences["torOnly"] = !tor;
        b.inspect(link);
        const auto other = b.accept();
        const auto join = take(b);
        a.preferences["torOnly"] = !tor;
        restart(a);
        QVERIFY(!a.subscriptions().contains(crypto::tag(inv.secret, "join")));
        QVERIFY(!a.incoming(join.first().toObject()));
        QVERIFY(!a.chat(id).mls);
        QVERIFY_THROWS_EXCEPTION(ActionError, a.send(id, "paused invitation"));
        a.preferences["torOnly"] = tor;
        deliver(join, a);
        const auto welcome = take(a);
        b.preferences["torOnly"] = tor;
        restart(b);
        QVERIFY(b.subscriptions().isEmpty());
        QVERIFY(!b.incoming(packets.first().toObject()));
        QVERIFY(!b.incoming(welcome.first().toObject()));
        b.preferences["torOnly"] = !tor;
        deliver(packets, b);
        deliver(welcome, b);
        QVERIFY(a.chat(id).canSend() && b.chat(other).canSend());
        QCOMPARE(a.chat(id).viaTor, tor);
        QCOMPARE(b.chat(other).viaTor, !tor);
        QCOMPARE(a.chat(id).tag, b.chat(other).tag);
        b.send(other, "first");
        deliver(take(b), a);
        deliver(take(a), b);
        const auto uid = a.chat(id).history.items.last().value("uid").toString();
        const auto tag = a.chat(id).tag;
        QVERIFY(a.subscriptions().contains(control::tag(tag)));
        const auto due = Account::now() + 60000;
        a.schedule(id, "scheduled", due);
        a.send(id, "waiting in the outbox");
        const auto queued = a.outbox;
        a.preferences["torOnly"] = !tor;
        const auto group = a.createGroup("Other network", {});
        restart(a);
        QVERIFY(a.subscriptions().contains(a.chat(group).tag));
        QVERIFY(!a.subscriptions().contains(tag));
        QVERIFY(!a.subscriptions().contains(control::tag(tag)));
        QVERIFY(!a.subscriptions().contains(crypto::tag(inv.secret, "join")));
        a.markRead(id);
        QVERIFY_THROWS_EXCEPTION(ActionError, a.send(id, "blocked"));
        QVERIFY_THROWS_EXCEPTION(ActionError, a.control(id, uid, "react", "❤️"));
        QVERIFY_THROWS_EXCEPTION(ActionError, a.setStrict(id, true));
        QVERIFY_THROWS_EXCEPTION(ActionError, a.schedule(id, "blocked", due));
        QVERIFY_THROWS_EXCEPTION(ActionError,
                                 a.cancelScheduled(id, a.chat(id).scheduled.at(0)["id"].toString(), true));
        QVERIFY_THROWS_EXCEPTION(ActionError,
                                 perform(a, "forward", {{"chat", id}, {"uid", uid}, {"target", group}}));
        QVERIFY_THROWS_EXCEPTION(ActionError, a.createGroup("Blocked", {}, {id}));
        QCOMPARE(a.chats.size(), 2);
        a.setProfile("Ada", "🐻");
        b.send(other, "while paused");
        const auto delayed = take(b);
        QVERIFY(!a.incoming(delayed.first().toObject()));
        a.maintain(due + 1000);
        QVERIFY(take(a).isEmpty());
        QCOMPARE(a.outbox, queued);
        QCOMPARE(a.chat(id).scheduled.size(), 1);
        a.preferences["torOnly"] = tor;
        restart(a);
        QVERIFY(!a.subscriptions().contains(a.chat(group).tag));
        QVERIFY(a.incoming(delayed.first().toObject()));
        QCOMPARE(a.chat(id).history.items.last().value("text").toString(), "while paused");
        QVERIFY(a.maintain(due + 1000));
        QVERIFY(a.chat(id).scheduled.isEmpty());
        deliver(take(a), b);
        QCOMPARE(b.chat(other).avatar, "🐻");
        QCOMPARE(b.chat(other).history.items.last().value("text").toString(), "scheduled");
        QVERIFY(a.outbox.isEmpty());
    }

    void pausedGroupMaintenance() {
        auto a = user("Ada");
        a.preferences["torOnly"] = true;
        const auto id = a.createGroup("Readers", {});
        a.groupInvite(id, true);
        a.send(id, "keep");
        take(a);
        const auto time = Account::now();
        auto &group = a.chat(id);
        const auto author = group.roster.self().author;
        QVERIFY(group.history.apply(
            {{"id", Account::randomId()}, {"ts", time}, {"text", "expire"}, {"x", 60}}, author, time, true));
        group.rejoin = {{"wt", QString(32, 'b')}, {"at", time}};
        const auto epoch = group.mls->epoch();
        QVERIFY(a.subscriptions().contains(group.rejoin.value("wt").toString()));
        a.preferences["torOnly"] = false;
        QVERIFY(a.subscriptions().isEmpty());
        QVERIFY_THROWS_EXCEPTION(ActionError, a.rename(id, "changed"));
        QVERIFY_THROWS_EXCEPTION(ActionError, a.groupInvite(id, false));
        QVERIFY_THROWS_EXCEPTION(ActionError, perform(a, "resetLink", {{"chat", id}}));
        QVERIFY_THROWS_EXCEPTION(ActionError, a.sendPayload(id, {{"t", "post"}, {"text", "paused"}}));
        QVERIFY(a.maintain(time + Day + 1000));
        QCOMPARE(a.chat(id).history.items.size(), 1);
        QCOMPARE(a.chat(id).history.items.first().value("text").toString(), "keep");
        QCOMPARE(a.chat(id).mls->epoch(), epoch);
        QVERIFY(a.outbox.isEmpty());
        QCOMPARE(a.offers.size(), 1);
    }

    void contactCards() {
        const auto values = readContactCards(
            "BEGIN:VCARD\r\nVERSION:2.1\r\n"
            "FN;CHARSET=UTF-8;ENCODING=QUOTED-PRINTABLE:Zo=C3=AB=\r\n Test\r\n"
            "item1.TEL;TYPE=HOME:tel:+1 (555) 010-0000\r\nEMAIL:mailto:z@example.org\r\nEND:VCARD\r\n"
            "BEGIN:VCARD\nN:Petrov;Ivan;;;\nEMAIL:bad\nEND:VCARD\nBEGIN:VCARD\nFN:incomplete");
        QCOMPARE(values.size(), 2);
        QCOMPARE(values.at(0)["name"].toString(), "Zoë Test");
        QCOMPARE(values.at(0)["phone"].toString(), "+15550100000");
        QCOMPARE(values.at(0)["email"].toString(), "z@example.org");
        QCOMPARE(values.at(1)["name"].toString(), "Ivan Petrov");
        QVERIFY(values.at(1)["email"].toString().isEmpty());
        QVERIFY(readContactCards(QByteArray(1000001, 'x')).isEmpty());
        QCOMPARE(readContactCards(QByteArray("BEGIN:VCARD\nFN:abc\nEND:VCARD\n").repeated(100)).size(), 50);
    }

    void direct_data() {
        QTest::addColumn<bool>("immediate");
        QTest::addColumn<bool>("pq");
        for (bool zero : {true, false})
            for (bool pq : {true, false})
                QTest::addRow("%s-%s", zero ? "zero" : "classic", pq ? "pq" : "ed") << zero << pq;
    }

    void directRejectsThirdPerson() {
        auto a = user("Ada"), b = user("Bob");
        const auto id = a.invite("Bob", "Hello");
        b.inspect(url(a));
        const auto other = b.accept();
        deliver(take(b), a);
        deliver(take(a), b);
        auto &chat = b.chat(other);
        QVERIFY(chat.mls && !chat.group && !chat.prefs.value("verified").toBool());
        const auto before = chat.serialize();
        auto admin = *a.chat(id).mls;
        const auto stranger = Identity::generate(admin.suite(), {{"n", "Eve"}});
        const auto change = admin.commit({stranger.package});
        const auto event = nostr::packet(chat.tag, change.commit.toBase64());
        QVERIFY_THROWS_EXCEPTION(ActionError, b.incoming(event));
        QCOMPARE(chat.serialize(), before);

        auto valid = *a.chat(id).mls;
        const auto device = valid.device("Tablet");
        QVERIFY(b.incoming(nostr::packet(chat.tag, valid.commit({device.package}).commit.toBase64())));
        QCOMPARE(chat.roster.leaves.size(), 3);
        QCOMPARE(chat.roster.people().size(), 2);
    }

    void direct() {
        QFETCH(bool, immediate);
        QFETCH(bool, pq);
        auto a = user("Ada", pq), b = user("Bob");
        const auto chatA = a.invite("B", "Hello");
        const auto link = url(a);
        QVERIFY(!link.isEmpty());
        a.send(chatA, "pending");
        restart(a);
        QVERIFY_THROWS_EXCEPTION(ActionError, a.inspect(link));
        QVERIFY(b.inspect(link).isEmpty());
        const auto hello = take(a);
        if (immediate) {
            deliver(hello, b);
            QCOMPARE(b.preview->hello->message.value("text").toString(), "Hello");
        }
        const auto chatB = b.accept("reply");
        if (!immediate)
            deliver(hello, b);
        restart(b);
        const auto join = take(b);
        deliver(join, a);
        restart(a);
        deliver(take(a), b);
        deliver(take(b), a);
        deliver(take(a), b);
        QCOMPARE(a.chat(chatA).roster.safetyNumber, b.chat(chatB).roster.safetyNumber);
        QCOMPARE(a.chat(chatA).roster.safetyEmoji, b.chat(chatB).roster.safetyEmoji);
        QCOMPARE(a.chat(chatA).tag, b.chat(chatB).tag);
        QCOMPARE(a.chat(chatA).history.items.size(), 3);
        QCOMPARE(b.chat(chatB).history.items.size(), 3);
        QCOMPARE(a.chat(chatA).history.unread, 1);
        QCOMPARE(b.chat(chatB).history.unread, 2);
        QCOMPARE(b.inspect(link), chatB);
        QVERIFY(!a.incoming(join.first().toObject()));
        b.markRead(chatB);
        deliver(take(b), a);
        auto first = a.chat(chatA).history.items.first()["uid"].toString();
        QCOMPARE(a.chat(chatA).history.find(first)["delivery"].toString(), "r");
        b.control(chatB, first, "react", "❤️");
        deliver(take(b), a);
        QCOMPARE(a.chat(chatA).history.find(first)["reactions"].toObject().size(), 1);
        QVERIFY_THROWS_EXCEPTION(ActionError, b.control(chatB, first, "edit", "forged"));
        a.control(chatA, first, "edit", "Hola");
        deliver(take(a), b);
        QCOMPARE(b.chat(chatB).history.find(first)["text"].toString(), "Hola");
        a.control(chatA, first, "del");
        deliver(take(a), b);
        QVERIFY(b.chat(chatB).history.find(first)["deleted"].toBool());
        const auto projected = json(a.view());
        QVERIFY(!projected.contains("\"privateKeys\":"));
        QVERIFY(!projected.contains("\"Hello\""));
        QVERIFY(!projected.contains("\"state\":"));
        auto replay = user("Chloé");
        replay.inspect(link);
        deliver(hello, replay);
        const auto other = replay.accept();
        deliver(take(replay), a);
        deliver(take(a), replay);
        QVERIFY(replay.chat(other).prefs["refused"].toBool());
        QVERIFY(!replay.chat(other).canSend());
    }

    void group() {
        auto admin = user("Ada"), guest = user("Bob"), third = user("Chloé");
        const auto group = admin.createGroup("Study", "🐝");
        const auto link = admin.groupInvite(group, true, true);
        guest.inspect(link);
        third.inspect(link);
        const auto hello = take(admin);
        deliver(hello, guest);
        deliver(hello, third);
        QVERIFY(guest.preview->hello->approval);
        const auto id = guest.accept();
        const auto id3 = third.accept();
        deliver(take(guest), admin);
        deliver(take(third), admin);
        restart(admin);
        QCOMPARE(admin.offers.first().requests.size(), 2);
        auto approve = [&] {
            const auto hash = admin.offers.first().requests.at(0)["hash"].toString();
            admin.answerRequest(group, hash, true);
            const auto events = take(admin);
            deliver(events, guest);
            deliver(events, third);
        };
        approve();
        QVERIFY(guest.chat(id).canSend());
        QVERIFY(!third.chat(id3).canSend());
        guest.chat(id).prefs["verified"] = true;
        approve();
        QCOMPARE(guest.chat(id).roster.people().size(), 3);
        QCOMPARE(third.chat(id3).roster.safetyNumber, admin.chat(group).roster.safetyNumber);
        QCOMPARE(guest.chat(id).avatar, "🐝");
        QVERIFY(!guest.chat(id).prefs["verified"].toBool());
        admin.rename(group, "Reading");
        deliver(take(admin), guest);
        QCOMPARE(guest.chat(id).name, "Reading");
        QVERIFY_THROWS_EXCEPTION(ActionError, guest.rename(id, "Not allowed"));
        guest.sendPayload(id, {{"t", "poll"}, {"q", "Which?"}, {"opts", QJsonArray{"A", "B"}}});
        deliver(take(guest), admin);
        auto uid = admin.chat(group).history.items.last()["uid"].toString();
        admin.control(group, uid, "vote", QJsonArray{1});
        deliver(take(admin), guest);
        QCOMPARE(guest.chat(id).history.find(uid)["votes"].toObject().size(), 1);
        guest.control(id, uid, "poll-close");
        deliver(take(guest), admin);
        QVERIFY(admin.chat(group).history.find(uid)["closed"].toBool());
        admin.sendPayload(group, {{"t", "post"}, {"p", "news"}, {"text", "Updates"}});
        deliver(take(admin), guest);
        QCOMPARE(guest.chat(id).view()["posts"].toArray().size(), 1);
        admin.removeMember(group, third.chat(id3).roster.self().author.person);
        const auto removal = take(admin);
        deliver(removal, guest);
        deliver(removal, third);
        QVERIFY(!third.chat(id3).canSend());
        QCOMPARE(guest.chat(id).roster.people().size(), 2);
        restart(admin);
        guest.send(id, "still here");
        deliver(take(guest), admin);
        QCOMPARE(admin.chat(group).history.items.last()["text"].toString(), "still here");
    }

    void postsRecoverOutOfOrderControls() {
        const auto now = Account::now();
        History log;
        const Author writer{"1111111111111111", "1111111111111111", "Writer"};
        const Author reader{"2222222222222222", "2222222222222222", "Reader"};
        const Author moderator{"3333333333333333", "3333333333333333", "Moderator", false, true};
        const QJsonObject target{{"k", writer.key}, {"i", "a1"}}, reply{{"k", reader.key}, {"i", "aa"}};
        log.apply({{"t", "post-del"}, {"to", reply}, {"id", "ba"}, {"ts", now + 7}}, moderator, now);
        const QJsonObject r{
            {"t", "post-reply"}, {"to", target}, {"text", "A reply"}, {"id", "aa"}, {"ts", now + 6}};
        log.apply(r, reader, now);
        log.apply({{"t", "post-take"}, {"to", target}, {"e", "useful"}, {"id", "ab"}, {"ts", now + 3}},
                  reader, now);
        QVERIFY(
            log.apply({{"t", "post"}, {"p", "question"}, {"text", "Question?"}, {"id", "a1"}}, writer, now));
        QVERIFY(log.deferred.isEmpty());
        const auto key = History::uid(target);
        auto post = log.find(key);
        QVERIFY(post.value("replies").toArray().isEmpty());
        QCOMPARE(post.value("takes")[reader.person].toString(), "useful");
        log.apply(
            {{"t", "post-take"}, {"to", target}, {"e", QJsonValue::Null}, {"id", "ac"}, {"ts", now + 8}},
            reader, now);
        log.apply({{"t", "post-take"}, {"to", target}, {"e", "funny"}, {"id", "ad"}, {"ts", now + 4}}, reader,
                  now);
        QVERIFY(log.find(key)["takes"].toObject().isEmpty());
        log.apply({{"t", "post-take"}, {"to", target}, {"e", "dubious"}, {"id", "ae"}}, moderator, now);
        QCOMPARE(posts::folded(log.find(key), moderator.person), "dubious");
        QVERIFY(!log.apply({{"t", "post"}, {"id", "be"}, {"text", ""}}, writer, now));
        QVERIFY(!log.apply(
            {{"t", "post"}, {"id", "bf"}, {"text", "bad"}, {"sh", QJsonObject{{"h", 4}, {"n", "N"}}}}, writer,
            now));
        QVERIFY(
            !log.apply({{"t", "post"}, {"id", "c0"}, {"text", "old"}, {"ts", now - 31 * Day}}, writer, now));
        for (int h = 1; h <= 3; ++h) {
            post["share"] = QJsonObject{{"n", "N"}, {"h", h}};
            post["shareable"] = true;
            QCOMPARE(posts::canShare(post), h < 3);
            QCOMPARE(posts::visibleAt(post), now + (h == 3 ? 10800000 : h == 2 ? 3600000 : 0));
        }
    }

    void privateReportsAndSharedPosts() {
        auto admin = user("Ada"), guest = user("Bob"), third = user("Chloé");
        const auto group = admin.createGroup("Study", {});
        const auto link = admin.groupInvite(group, true);
        guest.inspect(link);
        third.inspect(link);
        const auto hello = take(admin);
        deliver(hello, guest);
        deliver(hello, third);
        const auto bob = guest.accept();
        const auto carol = third.accept();
        deliver(take(guest), admin);
        deliver(take(third), admin);
        const auto joined = take(admin);
        deliver(joined, guest);
        deliver(joined, third);
        const auto club = guest.createGroup("Club", {});
        third.sendPayload(carol, {{"t", "post"}, {"text", "Group only"}});
        third.sendPayload(carol, {{"t", "post"}, {"text", "Notice"}, {"os", true}});
        const auto privateId = third.chat(carol).history.items.first().value("uid").toString();
        const auto uid = third.chat(carol).history.items.last().value("uid").toString();
        const auto updates = take(third);
        deliver(updates, guest);
        QVERIFY_THROWS_EXCEPTION(ActionError, guest.sharePost(bob, privateId, club));
        guest.sharePost(bob, uid, club);
        QVERIFY_THROWS_EXCEPTION(ActionError, guest.sharePost(bob, uid, club));
        const auto shared = guest.chat(club).view()["posts"].toArray().at(0).toObject();
        QCOMPARE(shared["share"]["h"].toInt(), 1);
        QCOMPARE(shared["share"]["n"].toString(), "Chloé");
        QVERIFY(!shared.contains("source"));
        QVERIFY_THROWS_EXCEPTION(ActionError, guest.control(bob, uid, "post-del"));
        guest.control(bob, uid, "post-report", "harassment");
        QCOMPARE(guest.chat(bob).view()["posts"].toArray().size(), 1);
        const auto reports = take(guest);
        deliver(reports, admin); // the report can precede the post
        deliver(reports, third);
        QVERIFY(!json(third.view()).contains("harassment"));
        restart(admin);
        deliver(updates, admin);
        const auto reported = admin.chat(group).history.find(uid);
        QCOMPARE(reported["reports"].toArray().size(), 1);
        QCOMPARE(reported["reports"].toArray().at(0)["r"].toString(), "harassment");
        admin.control(group, uid, "dismissReports");
        QVERIFY(!json(admin.view()).contains("harassment"));
        admin.control(group, uid, "post-del");
        restart(guest);
        deliver(take(admin), guest);
        QVERIFY(guest.chat(club).view()["posts"].toArray().isEmpty());
        QVERIFY(guest.chat(bob).history.find(uid)["deleted"].toBool());
    }

    void privateGroupInvitation() {
        auto admin = user("Ada"), guest = user("Bob"), third = user("Chloé");
        const auto group = admin.createGroup("Study", {});
        const auto link = admin.groupInvite(group, true);
        guest.inspect(link);
        third.inspect(link);
        const auto hello = take(admin);
        deliver(hello, guest);
        deliver(hello, third);
        const auto bob = guest.accept();
        const auto target = third.accept();
        deliver(take(guest), admin);
        deliver(take(third), admin);
        const auto joined = take(admin);
        deliver(joined, guest);
        deliver(joined, third);
        const auto person = third.chat(target).roster.self().author.person;
        QVERIFY_THROWS_EXCEPTION(ActionError, third.privateInvite(target, person));
        const auto direct = guest.privateInvite(bob, person);
        const auto packets = take(guest);
        restart(guest);
        restart(third);
        deliver(packets, admin);
        QVERIFY(admin.chat(group).history.items.isEmpty());
        QVERIFY(admin.outbox.isEmpty());
        deliver(packets, third);
        QCOMPARE(third.chat(target).history.items.size(), 1);
        const auto msg = third.chat(target).history.items.first();
        QCOMPARE(msg["type"].toString(), "dm-invite");
        QCOMPARE(msg["sender"].toString(), "Bob");
        third.inspect(msg["invite"].toString());
        deliver(packets, third);
        const auto other = third.accept();
        deliver(take(third), guest);
        deliver(take(guest), third);
        QCOMPARE(third.chat(other).roster.safetyNumber, guest.chat(direct).roster.safetyNumber);
        third.send(other, "Private text");
        const auto text = take(third);
        deliver(text, admin);
        deliver(text, guest);
        QCOMPARE(guest.chat(direct).history.items.last().value("text").toString(), "Private text");
        QVERIFY(admin.chat(group).history.items.isEmpty());
    }

    void calls_data() {
        QTest::addColumn<bool>("group");
        QTest::addRow("direct") << false;
        QTest::addRow("group") << true;
    }

    void calls() {
        QFETCH(bool, group);
        auto a = user("Ada"), b = user("Bob");
        const auto aid = group ? a.createGroup("Readers", {}) : a.invite("Bob", {});
        b.inspect(group ? a.groupInvite(aid, true) : url(a));
        deliver(take(a), b);
        const auto bid = b.accept();
        deliver(take(b), a);
        deliver(take(a), b);
        take(b);
        auto *alice = new CallStub, *bob = new CallStub;
        Calls caller{std::unique_ptr<CallPort>(alice)}, callee{std::unique_ptr<CallPort>(bob)};
        connect(&caller, &Calls::send, this, [&](const QString &id, const QJsonObject &s) { a.call(id, s); });
        connect(&callee, &Calls::send, this, [&](const QString &id, const QJsonObject &s) { b.call(id, s); });
        const auto transfer = [](Account &from, Account &to, Calls &phone) {
            deliver(take(from), to);
            const auto messages = std::exchange(to.callSignals, {});
            for (const auto item : messages)
                phone.incoming(to.chats.first().view().toVariantMap(), item.toObject(), true);
        };
        caller.dial(a.chat(aid).view().toVariantMap(), true);
        QVERIFY(alice->captured);
        QCOMPARE(a.outbox.at(0)["event"]["kind"].toInt(), nostr::Stored);
        transfer(a, b, callee);
        QVERIFY(bob->ringing);
        QVERIFY(!bob->captured);
        QCOMPARE(callee.info()["status"].toString(), "incoming");
        QVERIFY(!json(b.serialize()).contains("v=0 offer"));
        callee.accept();
        QVERIFY(bob->captured);
        transfer(b, a, caller);
        if (group) {
            transfer(a, b, callee);
            transfer(b, a, caller);
        }
        QCOMPARE(callee.info()["status"].toString(), "connected");
        QCOMPARE(caller.info()["status"].toString(), "connected");
        callee.toggleMute();
        callee.toggleCamera();
        QVERIFY(bob->muted && !bob->cameraOn);
        caller.hangup();
        transfer(a, b, callee);
        transfer(b, a, caller);
        QVERIFY(caller.ongoing().isEmpty());
        QVERIFY(!alice->captured && !bob->captured);
        QVERIFY(a.chat(aid).history.items.isEmpty());
        QVERIFY(b.chat(bid).history.items.isEmpty());
        caller.dial(a.chat(aid).view().toVariantMap(), false);
        transfer(a, b, callee);
        callee.accept();
        transfer(b, a, caller);
        if (group) {
            transfer(a, b, callee);
            transfer(b, a, caller);
        }
        QVERIFY(alice->captured && bob->captured);
        // The conversation can stay callable after one device is revoked.
        auto view = a.chat(aid).view().toVariantMap();
        auto leaves = view["leaves"].toStringList();
        QCOMPARE(leaves.removeAll(b.chat(bid).roster.self().author.key), 1);
        view["leaves"] = leaves;
        caller.refresh(view);
        QVERIFY(!alice->captured);
        QVERIFY(!caller.active());
        callee.reset();
        QVERIFY(!bob->captured);
    }

    void normalMessagesSurviveReceiptsAndMaintenance() {
        auto a = user("Ada"), b = user("Bob");
        const auto aid = a.invite("Bob", {});
        b.inspect(url(a));
        take(a);
        const auto bid = b.accept();
        deliver(take(b), a);
        deliver(take(a), b);
        a.send(aid, "Keep this message");
        deliver(take(a), b);
        deliver(take(b), a); // delivered
        b.markRead(bid);
        deliver(take(b), a); // read
        QVERIFY(!a.chat(aid).history.items.first().contains("expiresIn"));
        QVERIFY(!b.chat(bid).history.items.first().contains("expiresIn"));
        // Profiles saved by the affected pre-release before the next sweep.
        a.chat(aid).history.items.first()["expiresIn"] = QJsonValue::Null;
        b.chat(bid).history.items.first()["expiresIn"] = QJsonValue::Null;
        restart(a);
        restart(b);
        const auto deadline = Account::now() + 2600;
        a.maintain(deadline);
        b.maintain(deadline);
        QCOMPARE(a.chat(aid).history.items.size(), 1);
        QCOMPARE(b.chat(bid).history.items.size(), 1);
        QCOMPARE(a.chat(aid).history.items.first().value("delivery").toString(), "r");
        QVERIFY(!a.chat(aid).history.items.first().contains("expiresIn"));
        QVERIFY(!b.chat(bid).history.items.first().contains("expiresIn"));
        QVERIFY(a.outbox.isEmpty());
        QVERIFY(b.outbox.isEmpty());
    }

    void strictRetryKeepsOriginalIdentityAndPrivacy() {
        auto a = user("Ada"), b = user("Bob");
        const auto aid = a.invite("Bob", {});
        b.inspect(url(a));
        take(a);
        const auto bid = b.accept();
        deliver(take(b), a);
        deliver(take(a), b);
        a.send(aid, "ordinary");
        take(a);
        a.setStrict(aid, true, 60);
        deliver(take(a), b);
        b.setStrict(bid, true, 60);
        deliver(take(b), a);
        a.send(aid, "online only");
        const auto first = take(a);
        restart(a);
        QVERIFY(a.maintain(Account::now() + 21000));
        const auto &history = a.chat(aid).history;
        QCOMPARE(history.items.at(0).value("status").toString(), "sent");
        QCOMPARE(history.items.at(1).value("status").toString(), "undelivered");
        const auto uid = history.items.at(1).value("uid").toString();
        a.control(aid, uid, "resend");
        QCOMPARE(history.items.size(), 2);
        QCOMPARE(history.items.at(1).value("status").toString(), "queued");
        QVERIFY_THROWS_EXCEPTION(ActionError, a.control(aid, uid, "resend"));
        const auto retry = take(a);
        QCOMPARE(retry.size(), 1);
        QCOMPARE(retry.at(0)["kind"].toInt(), nostr::Ephemeral);
        deliver(retry, b);
        deliver(first, b);
        QCOMPARE(b.chat(bid).history.items.size(), 1);
        QCOMPARE(b.chat(bid).history.items.first().value("uid").toString(), uid);
        QVERIFY(History::isTemporary(b.chat(bid).history.items.first()));
        QVERIFY(a.maintain(Account::now() + 21000));
        deliver(take(b), a);
        QCOMPARE(history.items.at(1).value("status").toString(), "sent");
        QCOMPARE(history.items.at(1).value("delivery").toString(), "d");
        QVERIFY_THROWS_EXCEPTION(ActionError, a.control(aid, uid, "resend"));
        a.send(aid, "do not downgrade");
        const auto timed = history.items.last().value("uid").toString();
        take(a);
        QVERIFY(a.maintain(Account::now() + 21000));
        a.setStrict(aid, false);
        deliver(take(a), b);
        b.setStrict(bid, false);
        deliver(take(b), a);
        QVERIFY_THROWS_EXCEPTION(ActionError, a.control(aid, timed, "resend"));
        QVERIFY(a.outbox.isEmpty());
    }

    void largeReadAndExpiryBatchesPreserveOrdinaryMessages() {
        auto a = user("Ada"), b = user("Bob");
        const auto aid = a.invite("Bob", {});
        b.inspect(url(a));
        take(a);
        const auto bid = b.accept();
        deliver(take(b), a);
        deliver(take(a), b);
        const auto time = Account::now();
        auto &from = a.chat(aid);
        auto &to = b.chat(bid);
        const auto sender = from.roster.self().author;
        for (int i = 0; i < 405; ++i) {
            QJsonObject p{{"id", Account::randomId()}, {"ts", time + i}, {"text", QString::number(i)}};
            if (i % 200 != 0)
                p["x"] = 60;
            QVERIFY(from.history.apply(p, sender, time, true));
            // A stale device can ask us to purge a normal message. Only our
            // own validated timer is allowed to authorize its removal.
            if (i == 200)
                p["x"] = 60;
            QVERIFY(to.history.apply(p, to.roster.at(from.mls->index()).author, time));
        }
        b.markRead(bid);
        const auto reads = take(b);
        QCOMPARE(reads.size(), 3);
        deliver(reads, a);
        for (const auto &m : std::as_const(from.history.items))
            QCOMPARE(m.value("delivery").toString(), "r");
        QVERIFY(b.maintain(Account::now() + 61000));
        const auto gone = take(b);
        QVERIFY(gone.size() >= 3);
        deliver(gone, a);
        restart(a);
        QCOMPARE(a.chat(aid).history.items.size(), 3);
        for (int i = 0; i < 3; ++i) {
            const auto &m = a.chat(aid).history.items.at(i);
            QCOMPARE(m["text"].toString(), QString::number(i * 200));
            QVERIFY(!History::isTemporary(m));
        }
        QCOMPARE(to.history.unread, 0);
        QCOMPARE(to.history.items.size(), 2);
    }

    void malformedExpiryCannotEraseHistory() {
        const auto now = Account::now();
        for (const auto ttl : QJsonArray{QJsonValue::Null, 0, -1, 1, 123, "60", true}) {
            const QJsonObject m{{"expiresIn", ttl}, {"receivedAt", now - 2 * Day}, {"seenAt", now - Day}};
            QVERIFY(!History::isTemporary(m));
            QVERIFY(!History::expired(m, now));
            const auto loaded = History::load({{"items", QJsonArray{m}}});
            QCOMPARE(loaded.items.size(), 1);
            QVERIFY(!loaded.items.first().contains("expiresIn"));
        }
        QVERIFY(!History::expired({{"expiresIn", 60}}, now));
        for (const auto ttl : {60, 300, 600}) {
            const QJsonObject m{{"expiresIn", ttl}, {"receivedAt", now}, {"seenAt", now + 1000}};
            QVERIFY(!History::expired(m, now + 1000 + ttl * 1000));
            QVERIFY(History::expired(m, now + 1001 + ttl * 1000));
        }
    }

    void archiveIgnoresEmptyTimer() {
        const auto now = Account::now();
        const auto key = QStringLiteral("1234567890abcdef");
        const QJsonObject ordinary{{"uid", key + ":01"},
                                   {"ts", now - 2 * Day},
                                   {"text", "Retain"},
                                   {"eph", QJsonValue::Null},
                                   {"kind", QJsonValue::Null}};
        auto timed = ordinary;
        timed["uid"] = key + ":02";
        timed["eph"] = QJsonObject{{"ttl", 60}, {"at", now}};
        auto invitation = ordinary;
        invitation["uid"] = key + ":03";
        invitation["kind"] = "invite";
        Conversation c;
        restoreArchive(c, {{"messages", QJsonArray{ordinary, timed, invitation}}}, now);
        QCOMPARE(c.history.items.size(), 1);
        QCOMPARE(c.history.items.first().value("text").toString(), "Retain");
        QVERIFY(!History::isTemporary(c.history.items.first()));
        QCOMPARE(c.history.unread, 0);
    }

    void devices_data() { direct_data(); }

    void devices() {
        QFETCH(bool, pq);
        QFETCH(bool, immediate);
        auto a = user("Ada", pq), b = user("Bob");
        Account other;
        const auto aid = a.invite("Bob", "Old history");
        b.inspect(url(a));
        const auto events = take(a);
        if (immediate)
            deliver(events, b);
        const auto bid = b.accept();
        deliver(take(b), a);
        deliver(take(a), b);
        deliver(take(b), a);
        const auto code = a.chat(aid).roster.safetyNumber;
        const auto oid = other.linkDevice("Laptop");
        restart(other);
        auto offer = other.devices[oid].channel.offer;
        QVERIFY(offer.startsWith("https://elixirecho.org/app/#l="));
        const auto peer = a.linkDevice("Primary", offer);
        const auto hello = take(a);
        a.confirmDevice(peer, true);
        restart(a);
        auto packets = take(a);
        if (immediate) {
            deliver(packets, b);
            packets = take(b);
            deliver(packets, a);
        } else
            deliver(packets, b);
        // Relays keep the Welcome until this device is confirmed.
        const auto welcomes = packets;
        deliver(welcomes, other);
        QVERIFY(other.devices[oid].welcomes.isEmpty());
        QCOMPARE(a.chat(aid).roster.leaves.size(), 3);
        QCOMPARE(a.chat(aid).roster.people().size(), 2);
        QCOMPARE(a.chat(aid).roster.safetyNumber, code);
        const auto jobs = a.devices[peer].jobs;
        QCOMPARE(jobs.size(), 1);
        const auto key = jobs.keys().first();
        const auto data = jobs.value(key)["put"].toObject();
        const auto encrypted = attachment::pack(json(data), {{"name", "archive"}});
        a.completeJob(peer, key, encrypted.info);
        deliver(take(a), other);
        restart(other);
        QVERIFY(other.devices[oid].jobs.isEmpty());
        deliver(hello, other);
        QCOMPARE(other.devices[oid].channel.code(), a.devices[peer].channel.code());
        const auto job = other.devices[oid].jobs.keys().first();
        QVERIFY_THROWS_EXCEPTION(ActionError, other.completeJob(oid, job, data));
        QVERIFY(other.name.isEmpty());
        other.confirmDevice(oid, true);
        QCOMPARE(other.name, a.name);
        deliver(welcomes, other);
        QCOMPARE(other.devices[oid].welcomes.size(), 1);
        const auto clear = attachment::unpack(encrypted.info, encrypted.data);
        other.completeJob(oid, job, QJsonDocument::fromJson(clear).object());
        restart(other);
        QCOMPARE(other.chats.size(), 1);
        QCOMPARE(other.chats.first().roster.safetyNumber, code);
        QCOMPARE(other.chats.first().history.items.first().value("text").toString(), "Old history");
        QVERIFY(!json(other.view()).contains("priv"));
        const auto id = other.chats.firstKey();
        other.send(id, "From laptop");
        const auto sent = take(other);
        deliver(sent, a);
        deliver(sent, b);
        QCOMPARE(b.chat(bid).history.items.last().value("text").toString(), "From laptop");
        QVERIFY(a.chat(aid).history.items.last().value("mine").toBool());
        deliver(take(b), a);
        a.unlinkDevice(peer);
        packets = take(a);
        deliver(packets, b);
        deliver(packets, other);
        deliver(take(b), a);
        QVERIFY(other.devices.isEmpty());
        QVERIFY(!other.chat(id).canSend());
        QCOMPARE(a.chat(aid).roster.leaves.size(), 2);
        QCOMPARE(b.chat(bid).roster.leaves.size(), 2);
    }

    // Every member of a chat can read the key of the Welcomes for a new device.
    void linkedDeviceFlood_data() {
        QTest::addColumn<bool>("early");
        QTest::newRow("before the Welcome") << true;
        QTest::newRow("after the Welcome") << false;
    }

    void linkedDeviceFlood() {
        QFETCH(bool, early);
        auto a = user("Ada"), b = user("Bob");
        Account other;
        const auto room = join(a, b, "Readers");
        const auto laptop = other.linkDevice("Laptop");
        const auto source = b.linkDevice("Primary", other.devices[laptop].channel.offer);
        deliver(take(b), other);
        b.confirmDevice(source, true);
        deliver(take(b), a);
        const auto added = take(a);
        const auto &waiting = other.devices[laptop].welcomes;
        const auto tag = other.devices[laptop].channel.tag(true, true);
        const auto key = b.devices[source].channel.welcomeKey(false);
        const auto send = [&](const QByteArray &body) {
            if (body.size() > attachment::InlineLimit)
                return other.incoming(nostr::packet(tag, "~blob {}"), body);
            return other.incoming(nostr::packet(tag, body));
        };
        const auto junk = [&](int size) {
            return crypto::seal(key, "device-welcome", {{"x", QString(size, 'x')}});
        };
        const auto bytes = [&] {
            qsizetype total = 0;
            for (const auto item : waiting)
                total += item.toString().size();
            return total;
        };
        QVERIFY(!other.subscriptions().contains(tag));
        QVERIFY(!send(junk(40)));
        QVERIFY(waiting.isEmpty());

        other.confirmDevice(laptop, true);
        QVERIFY(other.subscriptions().contains(tag));
        if (!early) {
            deliver(added, other);
            QCOMPARE(waiting.size(), 1);
        }
        const auto kept = waiting;
        // Without the key nobody can take any space, even with a copy.
        QVERIFY_THROWS_EXCEPTION(std::exception, send(crypto::random(500).toBase64()));
        for (const auto item : kept)
            QVERIFY(!send(item.toString().toLatin1()));
        QCOMPARE(waiting, kept);
        for (int size : {1500000, 70000, 40})
            for (int i = 0; send(junk(size)); ++i)
                QVERIFY(i < 100);
        QCOMPARE(waiting.size(), 100);
        QVERIFY(bytes() > 5 * 1024 * 1024 && bytes() <= 6 * 1024 * 1024);
        if (early) {
            deliver(added, other);
            for (const auto event : added)
                QVERIFY(!other.known(event.toObject()["id"].toString()));
        } else {
            QCOMPARE(waiting.first(), kept.first());
        }

        const auto job = b.devices[source].jobs.keys().first();
        const auto archive = b.devices[source].jobs.value(job)["put"].toObject();
        b.completeJob(source, job, attachment::pack(json(archive), {{"name", "archive"}}).info);
        deliver(take(b), other);
        other.completeJob(laptop, other.devices[laptop].jobs.keys().first(), archive);
        QCOMPARE(other.chats.size(), early ? 0 : 1);
        // The next subscription returns every packet that was refused.
        deliver(added, other);
        QCOMPARE(other.chats.size(), 1);
        QCOMPARE(other.chats.first().roster.safetyNumber, a.chat(room.admin).roster.safetyNumber);
    }

    // Anyone can publish an old envelope again under a new event ID.
    void linkedDeviceReplay() {
        auto a = user("Ada");
        Account other;
        a.createGroup("Garden", {});
        const auto laptop = other.linkDevice("Laptop");
        const auto source = a.linkDevice("Primary", other.devices[laptop].channel.offer);
        deliver(take(a), other);
        other.confirmDevice(laptop, true);
        a.confirmDevice(source, true);
        QJsonArray sent;
        const auto replay = [&] {
            for (const auto event : std::as_const(sent)) {
                const auto e = event.toObject();
                QVERIFY(!other.incoming(
                    nostr::packet(nostr::destination(e), e["content"].toString().toLatin1())));
            }
        };
        const auto transfer = [&] {
            const auto key = a.devices[source].jobs.keys().first();
            const auto data = a.devices[source].jobs.value(key)["put"].toObject();
            a.completeJob(source, key, attachment::pack(json(data), {{"name", "archive"}}).info);
            const auto events = take(a);
            deliver(events, other);
            for (const auto event : events)
                if (nostr::destination(event.toObject()) == other.devices[laptop].channel.tag(true))
                    sent.append(event);
            QCOMPARE(other.devices[laptop].jobs.size(), 1);
            replay();
            QCOMPARE(other.devices[laptop].jobs.size(), 1);
            other.completeJob(laptop, other.devices[laptop].jobs.keys().first(), data);
            restart(other);
        };
        transfer();
        for (const auto &name : {"Eve", "Zoe"}) {
            a.contacts = {QJsonObject{{"id", name}, {"name", name}, {"phone", "+1555"}, {"email", ""}}};
            a.shareContacts(source);
            transfer();
            QCOMPARE(other.devices[laptop].contacts.size(), 1);
        }
        QCOMPARE(sent.size(), 3);
        replay();
        QVERIFY(other.devices[laptop].jobs.isEmpty());
        QCOMPARE(other.devices[laptop].contacts.first()["name"].toString(), "Zoe");
    }

    void earlyLinkPackets() {
        auto a = user("Ada");
        Account other;
        const auto laptop = other.linkDevice("Laptop");
        const auto &channel = other.devices[laptop].channel;
        const auto send = [&](int size) {
            const QJsonObject body{{"b", QString(size, 'A')}};
            return other.incoming(nostr::packet(channel.tag(true), json(body)));
        };
        QVERIFY(!send(20000));
        for (int i = 0; i < 60; ++i)
            QVERIFY(send(1000));
        QCOMPARE(other.devices[laptop].buffered.size(), 50);
        a.linkDevice("Primary", channel.offer);
        deliver(take(a), other);
        QVERIFY(other.devices[laptop].buffered.isEmpty());
        QVERIFY(!channel.code().isEmpty());
    }

    void leaveFromLinkedDevice() {
        auto a = user("Ada"), b = user("Bob");
        Account other;
        const auto room = join(a, b, "Readers");
        const auto laptop = other.linkDevice("Laptop");
        const auto source = b.linkDevice("Primary", other.devices[laptop].channel.offer);
        deliver(take(b), other);
        other.confirmDevice(laptop, true);
        b.confirmDevice(source, true);
        deliver(take(b), a);
        const auto added = take(a);
        deliver(added, b);
        const auto key = b.devices[source].jobs.keys().first();
        const auto archive = b.devices[source].jobs.value(key)["put"].toObject();
        b.completeJob(source, key, attachment::pack(json(archive), {{"name", "archive"}}).info);
        deliver(take(b), other);
        other.completeJob(laptop, other.devices[laptop].jobs.keys().first(), archive);
        deliver(added, other);
        QCOMPARE(other.chats.size(), 1);
        const auto id = other.chats.firstKey();
        const auto self = other.chat(id).roster.self().author;
        QVERIFY(self.key != self.person);
        const auto &roster = a.chat(room.admin).roster;
        QCOMPARE(roster.leaves.size(), 3);
        QCOMPARE(roster.people().size(), 2);

        // Only the main device may choose which device to remove.
        const auto target = QString::fromLatin1(b.chat(room.member).mls->signingKey().toHex());
        const auto request =
            control::sign(*other.chat(id).mls, {{"type", "device-remove"}, {"target", target}});
        QVERIFY_THROWS_EXCEPTION(std::invalid_argument,
                                 control::validate(*a.chat(room.admin).mls, roster, request, false));

        // Any device may leave, and takes the whole person with it. This is
        // how somebody who lost the main device removes it from a group.
        other.leaveGroup(id);
        QVERIFY(!other.chat(id).canSend());
        deliver(take(other), a);
        const auto removal = take(a);
        deliver(removal, b);
        deliver(removal, other);
        QCOMPARE(roster.leaves.size(), 1);
        QVERIFY(!b.chat(room.member).mls);
        QVERIFY(!other.chat(id).mls);
    }

    void linkedChatNetworks() {
        auto a = user("Ada");
        Account other;
        const auto regular = a.createGroup("Garden", {});
        a.preferences["torOnly"] = true;
        const auto hidden = a.createGroup("Library", {});
        const auto laptop = other.linkDevice("Laptop");
        const auto source = a.linkDevice("Primary", other.devices[laptop].channel.offer);
        deliver(take(a), other);
        other.confirmDevice(laptop, true);
        a.confirmDevice(source, true);
        for (bool tor : {true, false}) {
            const auto id = tor ? hidden : regular;
            a.preferences["torOnly"] = tor;
            a.maintain(Account::now());
            const auto jobs = a.devices[source].jobs;
            QCOMPARE(jobs.size(), 1);
            const auto key = jobs.keys().first();
            const auto archive = jobs.value(key)["put"].toObject();
            QCOMPARE(archive["convs"].toArray().size(), 1);
            QCOMPARE(archive["convs"].toArray().first()["net"].toString(), networkName(tor));
            QCOMPARE(archive["convs"].toArray().first()["tag"].toString(), a.chat(id).tag);
            const auto blob = attachment::pack(json(archive), {{"name", "archive"}});
            a.preferences["torOnly"] = !tor;
            QVERIFY_THROWS_EXCEPTION(ActionError, a.completeJob(source, key, blob.info));
            QVERIFY(take(a).isEmpty());
            a.preferences["torOnly"] = tor;
            a.completeJob(source, key, blob.info);
            deliver(take(a), other);
            restart(other);
            QCOMPARE(other.devices[laptop].jobs.size(), 1);
            const auto download = other.devices[laptop].jobs.keys().first();
            QVERIFY(other.view()["devices"].toArray().first()["paused"].toBool());
            QVERIFY_THROWS_EXCEPTION(ActionError, other.completeJob(laptop, download, archive));
            other.preferences["torOnly"] = tor;
            QVERIFY(!other.view()["devices"].toArray().first()["paused"].toBool());
            other.completeJob(laptop, download, archive);
            restart(other);
            QVERIFY(other.subscriptions().contains(a.chat(id).tag));
            QVERIFY(!other.subscriptions().contains(a.chat(tor ? regular : hidden).tag));
        }
        QCOMPARE(other.chats.size(), 2);
        for (const auto &c : std::as_const(other.chats))
            QCOMPARE(c.viaTor, c.tag == a.chat(hidden).tag);
    }

    void unlinkBeforeDeviceCommit() {
        auto a = user("Ada"), b = user("Bob");
        Account other;
        const auto aid = a.invite("Bob", "Old history");
        b.inspect(url(a));
        deliver(take(a), b);
        const auto bid = b.accept();
        deliver(take(b), a);
        deliver(take(a), b);
        deliver(take(b), a);
        QVERIFY(!a.chat(aid).isAdmin());
        const auto oid = other.linkDevice("Laptop");
        const auto peer = a.linkDevice("Primary", other.devices[oid].channel.offer);
        take(a);
        a.confirmDevice(peer, true);
        deliver(take(a), b);
        const auto late = take(b);
        QCOMPARE(b.chat(bid).roster.leaves.size(), 3);
        QCOMPARE(a.chat(aid).roster.leaves.size(), 2);
        const auto deadline = Account::now() + 60000;
        a.schedule(aid, "Scheduled", deadline);
        a.unlinkDevice(peer);
        take(a);
        restart(a);
        deliver(late, a);
        QCOMPARE(a.chat(aid).roster.leaves.size(), 3);
        QVERIFY(!a.chat(aid).view()["writable"].toBool());
        QVERIFY_THROWS_EXCEPTION(ActionError, a.send(aid, "Must not reach the laptop"));
        a.maintain(deadline + 1);
        QCOMPARE(a.chat(aid).scheduled.size(), 1);
        b.send(bid, "Still receiving");
        deliver(take(b), a);
        QCOMPARE(a.chat(aid).history.items.last().value("text").toString(), "Still receiving");
        restart(a);
        deliver(take(a), b);
        deliver(take(b), a);
        QCOMPARE(a.chat(aid).roster.leaves.size(), 2);
        QCOMPARE(b.chat(bid).roster.leaves.size(), 2);
        QVERIFY(a.chat(aid).canSend());
        QCOMPARE(a.chat(aid).history.items.first().value("text").toString(), "Old history");
        QVERIFY(a.maintain(deadline + 2));
        deliver(take(a), b);
        QCOMPARE(b.chat(bid).history.items.last().value("text").toString(), "Scheduled");
        a.send(aid, "After removal");
        deliver(take(a), b);
        QCOMPARE(b.chat(bid).history.items.last().value("text").toString(), "After removal");
    }

    void cancelUnpublishedDeviceRequest() {
        auto a = user("Ada"), b = user("Bob");
        Account other;
        const auto aid = a.invite("Bob", {});
        b.inspect(url(a));
        deliver(take(a), b);
        const auto bid = b.accept();
        deliver(take(b), a);
        deliver(take(a), b);
        deliver(take(b), a);
        const auto oid = other.linkDevice("Laptop");
        const auto peer = a.linkDevice("Primary", other.devices[oid].channel.offer);
        take(a);
        a.confirmDevice(peer, false);
        a.send(aid, "Keep queued message");
        restart(a);
        a.unlinkDevice(peer);
        deliver(take(a), b);
        QCOMPARE(b.chat(bid).roster.leaves.size(), 2);
        QCOMPARE(b.chat(bid).history.items.last().value("text").toString(), "Keep queued message");
        QVERIFY(a.chat(aid).canSend());
        QVERIFY(b.maintain(Account::now() + Day + 1000));
        deliver(take(b), a);
        QVERIFY(a.chat(aid).outbound.isEmpty());
        QVERIFY(a.chat(aid).canSend());
    }

    void refresh_data() { direct_data(); }

    void refresh() {
        QFETCH(bool, pq);
        QFETCH(bool, immediate);
        auto a = user("Ada", pq), b = user("Bob");
        const auto id = a.invite("Bob", {});
        b.inspect(url(a));
        take(a);
        const auto other = b.accept();
        deliver(take(b), a);
        deliver(take(a), b);
        const auto code = b.chat(other).roster.safetyNumber;
        const auto epoch = b.chat(other).mls->epoch();
        QVERIFY(b.maintain(Account::now() + Day + 1));
        restart(b);
        deliver(take(b), a);
        const auto change = take(a);
        QCOMPARE(change.size(), 2);
        deliver({change.at(immediate ? 0 : 1)}, b);
        restart(b);
        deliver({change.at(immediate ? 1 : 0)}, b);
        QVERIFY(b.chat(other).mls);
        QCOMPARE(b.chat(other).mls->epoch(), epoch + 1);
        QCOMPARE(b.chat(other).roster.safetyNumber, code);
        b.send(other, "after renewal");
        deliver(take(b), a);
        QCOMPARE(a.chat(id).history.items.last()["text"].toString(), "after renewal");
        take(a);
        a.maintain(Account::now() + Day + 1);
        take(a); // drop a commit altogether
        a.send(id, "missed epoch");
        deliver(take(a), b);
        QVERIFY(b.maintain(Account::now() + 121000));
        restart(b);
        deliver(take(b), a);
        deliver(take(a), b);
        QCOMPARE(b.chat(other).mls->epoch(), epoch + 3);
        QCOMPARE(b.chat(other).roster.safetyNumber, code);
        a.send(id, "recovered");
        deliver(take(a), b);
        QCOMPARE(b.chat(other).history.items.last()["text"].toString(), "recovered");
    }

    void handOver() {
        auto a = user("Ada"), b = user("Bob");
        const auto id = a.createGroup("Readers", {});
        b.inspect(a.groupInvite(id, true));
        deliver(take(a), b);
        const auto other = b.accept();
        deliver(take(b), a);
        deliver(take(a), b);
        a.handOver(id, b.chat(other).roster.self().author.person, false);
        deliver(take(a), b);
        restart(b);
        QVERIFY(b.chat(other).isAdmin());
        QVERIFY(!a.chat(id).isAdmin());
        QVERIFY(a.offers.isEmpty());
        b.rename(other, "New admin");
        deliver(take(b), a);
        QCOMPARE(a.chat(id).name, "New admin");
        a.leaveGroup(id);
        deliver(take(a), b);
        deliver(take(b), a);
        QCOMPARE(b.chat(other).roster.people().size(), 1);
        QVERIFY(!a.chat(id).mls);
    }

    void epochs() {
        auto a = user("Ada"), b = user("Bob");
        const auto id = a.invite("Bob", {});
        b.inspect(url(a));
        take(a);
        const auto other = b.accept();
        deliver(take(b), a);
        deliver(take(a), b);
        a.send(id, "late");
        const auto past = take(a);
        const auto time = Account::now();
        a.schedule(id, "next", time + 30000);
        QVERIFY(a.maintain(time + Day + 1000));
        const auto events = take(a);
        QCOMPARE(events.size(), 2);
        deliver({events.at(1)}, b);
        QCOMPARE(b.chat(other).buffered.size(), 1);
        restart(b);
        deliver({events.at(0)}, b);
        QCOMPARE(b.chat(other).buffered.size(), 0);
        restart(b);
        deliver(past, b);
        QCOMPARE(b.chat(other).history.items.size(), 2);
        QCOMPARE(b.chat(other).history.items.first()["text"].toString(), "late");
        deliver(take(b), a);
        restart(a);
        a.setStrict(id, true, 60);
        deliver(take(a), b);
        b.setStrict(other, true, 60);
        deliver(take(b), a);
        QVERIFY(a.chat(id).prefs.value("strict")["active"].toBool());
        a.send(id, "temporary");
        const auto ephemeral = take(a);
        QCOMPARE(ephemeral.at(0)["kind"].toInt(), nostr::Ephemeral);
        deliver(ephemeral, b);
        b.markRead(other);
        deliver(take(b), a);
        QVERIFY(b.maintain(time + 70000));
        deliver(take(b), a);
        QVERIFY(!json(a.view()).contains("temporary"));
        QVERIFY(!json(b.view()).contains("temporary"));
    }

    void forgedEpochHasNoLastingEffect() {
        auto a = user("Ada", false), b = user("Bob", false);
        const auto room = join(a, b, "Readers");
        auto &chat = b.chat(room.member);
        const auto sample = message(a, room, "sample");
        const auto epoch = chat.mls->epoch();
        const auto before = b.serialize();
        const auto adminBefore = a.serialize();
        for (const auto &event : {forge(sample, epoch + 1, 0, nostr::Ephemeral), forge(sample, epoch + 201),
                                  forge(sample, ~0ull)}) {
            QVERIFY(!b.incoming(event));
            QVERIFY(!b.known(event["id"].toString()));
        }
        QCOMPARE(b.serialize(), before);
        // The administrator makes every commit and cannot be behind.
        QVERIFY(!a.incoming(forge(sample, epoch + 1)));
        QCOMPARE(a.serialize(), adminBefore);

        const auto forged = forge(sample, epoch + 100);
        QVERIFY(b.incoming(forged));
        QVERIFY(b.known(forged["id"].toString()) && !b.seen.contains(forged["id"].toString()));
        QVERIFY(!b.incoming(forged));
        QVERIFY(b.maintain(Account::now() + 121000));
        QVERIFY(!chat.rejoin.isEmpty() && chat.canSend());
        b.send(room.member, "sending works");
        deliver(take(b), a);
        QCOMPARE(texts(a.chat(room.admin)).last(), "sending works");
        // The answer proves that the claimed epoch did not exist.
        deliver(take(a), b);
        QVERIFY(chat.mls->epoch() > epoch);
        QVERIFY(chat.buffered.isEmpty() && chat.rejoin.isEmpty() && !chat.prefs.contains("behind"));
        b.maintain(Account::now() + 800000);
        QVERIFY(chat.rejoin.isEmpty());
    }

    void forgedFloodCannotStarveOtherChats() {
        constexpr qsizetype limit = 6 * 1024 * 1024;
        auto a = user("Ada", false), b = user("Bob", false);
        const QList<Room> rooms{join(a, b, "One"), join(a, b, "Two"), join(a, b, "Three")};
        for (int i = 0; i < 2; ++i) {
            const auto &chat = b.chat(rooms[i].member);
            a.sendPayload(rooms[i].admin, {{"text", "sample"}, {"extra", QString(80000, 'x')}});
            const auto sample = take(a).last().toObject();
            const int count = int(limit / sample["content"].toString().size()) + 6;
            const auto seen = b.seen;
            for (int nonce = 0; nonce < count; ++nonce)
                QVERIFY(b.incoming(forge(sample, chat.mls->epoch() + 1, nonce)));
            QVERIFY(waiting(chat) <= limit && waiting(chat) > limit / 2);
            QVERIFY(chat.evicted.size() >= 6 && chat.evicted.size() <= 512);
            QCOMPARE(b.seen, seen);
            for (const auto entry : chat.evicted)
                QVERIFY(!b.known(entry.toObject()["event"].toString()));
        }
        // A chat that is not flooded keeps every packet.
        const auto &quiet = b.chat(rooms[2].member);
        const auto commit = rotate(a, rooms[2]);
        QStringList expected;
        for (int i = 0; i < 10; ++i) {
            expected.append(QString::number(i));
            a.sendPayload(rooms[2].admin, {{"text", expected.last()}, {"extra", QString(60000, 'x')}});
            QVERIFY(b.incoming(take(a).last().toObject()));
        }
        QCOMPARE(quiet.buffered.size(), 10);
        QVERIFY(quiet.evicted.isEmpty());
        qsizetype total = 0;
        for (const auto &c : std::as_const(b.chats))
            total += waiting(c);
        QVERIFY(total <= 2 * limit);
        restart(b);
        QVERIFY(b.incoming(commit));
        QCOMPARE(texts(b.chat(rooms[2].member)), expected);
        // The real commit throws the forged packets of its epoch away.
        const auto &flooded = b.chat(rooms[0].member);
        QVERIFY(b.incoming(rotate(a, rooms[0])));
        QVERIFY(flooded.buffered.isEmpty() && !flooded.prefs.contains("behind"));
        QVERIFY(b.incoming(message(a, rooms[0], "after the flood")));
        QCOMPARE(texts(flooded).last(), "after the flood");
    }

    void evictedPacketsAreRequestedAgain() {
        auto a = user("Ada", false), b = user("Bob", false);
        const auto room = join(a, b, "Readers");
        const auto commit = rotate(a, room);
        QList<QJsonObject> packets;
        QStringList expected;
        for (int i = 0; i < 520; ++i) {
            expected.append(QString::number(i));
            packets.append(message(a, room, expected.last()));
            QVERIFY(b.incoming(packets.last()));
        }
        QCOMPARE(b.chat(room.member).buffered.size(), 512);
        // Nothing can be read before the commit, so there is no point in asking.
        QVERIFY(b.missing().isEmpty());
        restart(b);
        QVERIFY(b.incoming(commit));
        QCOMPARE(texts(b.chat(room.member)), expected.first(512));
        QStringList ids;
        for (const auto &packet : packets.last(8))
            ids.append(packet["id"].toString());
        QCOMPARE(b.missing(), ids);
        for (const auto &packet : packets.last(8))
            QVERIFY(b.incoming(packet));
        QCOMPARE(texts(b.chat(room.member)), expected);
        QVERIFY(b.missing().isEmpty());
        for (const auto &packet : packets)
            QVERIFY(!b.incoming(packet));
    }

    void largeEventWaitsForItsCommit() {
        auto a = user("Ada"), b = user("Bob");
        const auto room = join(a, b, "Readers");
        const auto &chat = b.chat(room.member);
        const auto epoch = chat.mls->epoch();
        const auto commit = rotate(a, room);
        // Adding many people at once makes a commit that relays only carry as
        // a reference to an encrypted file. Such a file may have up to 4 MB.
        auto admin = *a.chat(room.admin).mls;
        QList<QByteArray> packages;
        for (qsizetype size = 0; size <= 1024 * 1024; size += packages.last().size())
            packages.append(
                Identity::generate(admin.suite(), {{"n", QString::number(packages.size())}}).package);
        const auto large = admin.commit(packages).commit;
        QVERIFY(large.size() > 1024 * 1024 && large.toBase64().size() < attachment::MaxEventBytes);
        const auto event = nostr::packet(chat.tag, "~blob {}");
        QVERIFY(b.incoming(event, large.toBase64()));
        QCOMPARE(chat.buffered.size(), 1);
        restart(b);
        QVERIFY(b.incoming(commit));
        QCOMPARE(b.chat(room.member).mls->epoch(), epoch + 2);
        QCOMPARE(b.chat(room.member).roster.leaves.size(), packages.size() + 2);
        QVERIFY(b.seen.contains(event["id"].toString()));
    }
};
QTEST_GUILESS_MAIN(AccountTest)
#include "account_tests.moc"
