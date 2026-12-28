#include "protocol/roster.h"
#include "protocol/crypto.h"
#include "protocol/attachment.h"
#include "protocol/handshake.h"
#include "protocol/nostr.h"
#include "application/actions.h"
#include "application/commands.h"
#include <QtTest>

using namespace echo;

// The web client of this repository, see shared-native/web/peer.js.
class Peer {
    QProcess process;

public:
    explicit Peer(bool tor = false) {
        process.setProcessChannelMode(QProcess::ForwardedErrorChannel);
        // Without permissions Deno refuses all files and the network.
        process.start("deno", {"run", "--no-prompt", "--no-remote", "--config=" REPOSITORY "/bots/deno.json",
                               REPOSITORY "/shared-native/web/peer.js", tor ? "tor" : "clear"});
        if (!process.waitForStarted())
            throw std::runtime_error("Cannot start the web client, install Deno");
    }

    ~Peer() {
        process.closeWriteChannel();
        process.waitForFinished(3000);
    }

    QJsonObject request(const QJsonObject &command) {
        process.write(json(command) + '\n');
        while (!process.canReadLine())
            if (!process.waitForReadyRead(10000))
                throw std::runtime_error("The web client did not reply");
        const auto result = QJsonDocument::fromJson(process.readLine()).object();
        if (result.contains("error"))
            throw std::runtime_error(result["error"].toString().toStdString());
        return result;
    }
};

// The same messages for all native clients.
QJsonValue sample(const char *name) {
    QFile file(REPOSITORY "/shared-native/web/samples.json");
    if (!file.open(QIODevice::ReadOnly))
        throw std::runtime_error("Cannot read the samples");
    return QJsonDocument::fromJson(file.readAll()).object()[name];
}

QByteArray findPacket(const QJsonObject &answer, const QString &tag) {
    for (const auto value : answer["events"].toArray()) {
        const auto event = value.toObject();
        if (nostr::destination(event) == tag && nostr::verify(event))
            return event["content"].toString().toLatin1();
    }
    throw std::runtime_error("No signed packet for this tag");
}

QJsonArray collect(Account &a) {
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

void deliver(const QJsonObject &response, Account &a) {
    for (const auto value : response["events"].toArray()) {
        const auto event = value.toObject();
        if (a.subscriptions().contains(nostr::destination(event)))
            a.incoming(event);
    }
}

class InteropTest : public QObject {
    Q_OBJECT
private slots:

    void botConversation() {
        Peer peer;
        Account a;
        a.setProfile("Alex", "🐝");
        const auto notice = peer.request({{"bot", sample("bot")}});
        const auto inv = Invitation::parse(notice["fragment"].toString());
        QVERIFY(inv.bot);
        a.inspect(inv.url());
        QVERIFY(a.view().value("preview")["bot"].toBool());
        deliver(notice, a);
        const auto preview = a.view().value("preview")["botInfo"].toObject();
        QCOMPARE(preview["domain"].toString(), "library.example.org");
        QCOMPARE(preview["fingerprint"].toString(), QString::fromLatin1(base64Url(inv.fingerprint)));
        const auto id = a.accept();
        deliver(peer.request({{"events", collect(a)}}), a);
        const auto chat = a.chat(id).view();
        QCOMPARE(chat["botInfo"].toObject(), preview);
        QVERIFY(!chat["callable"].toBool());
        QVERIFY_THROWS_EXCEPTION(ActionError, a.setStrict(id, true));
        QCOMPARE(chat["commands"].toArray().at(0)["command"].toString(), "search");
        a.send(id, "/search Dune");
        const auto answer = peer.request({{"events", collect(a)}, {"card", sample("card")}});
        QVERIFY(answer["texts"].toArray().contains("/search Dune"));
        deliver(answer, a);
        const auto card = a.chat(id).history.items.last();
        QCOMPARE(card["type"].toString(), "card");
        QVERIFY_THROWS_EXCEPTION(ActionError, a.control(id, card["uid"].toString(), "press", "unlisted"));
        a.control(id, card["uid"].toString(), "press", "book:1");
        QCOMPARE(a.chat(id).history.items.last().value("pressed").toString(), "book:1");
        QCOMPARE(peer.request({{"events", collect(a)}, {"waitPress", true}})["pressed"].toString(), "book:1");
        a = Account::load(a.serialize());
        QCOMPARE(a.chat(id).view()["botInfo"].toObject(), preview);
    }

    void attachments() {
        Peer peer;
        const auto clear = crypto::random(16384);
        const auto packed = attachment::pack(clear, {{"name", "test.bin"}});
        const auto result =
            peer.request({{"file", QJsonObject{{"meta", packed.info}, {"data", to64(packed.data)}}}});
        QCOMPARE(attachment::unpack(result["meta"].toObject(), from64(result["ciphertext"])), clear);
    }

    void privateInvite_data() {
        QTest::addColumn<bool>("pq");
        QTest::addRow("pq") << true;
        QTest::addRow("ed") << false;
    }

    void privateInvite() {
        QFETCH(bool, pq);
        Peer peer;
        Account a;
        a.setProfile("Alex", "🐝");
        a.preferences["pqGroup"] = pq;
        const auto group = a.createGroup("Readers", {});
        const auto inv = Invitation::parse(a.groupInvite(group, true));
        peer.request({{"invite", inv.fragment()}, {"events", collect(a)}});
        deliver(peer.request({{"accept", inv.fragment()}}), a);
        auto result = peer.request({{"events", collect(a)}});
        QCOMPARE(result["tag"].toString(), a.chat(group).tag);
        const auto mine = a.chat(group).roster.self().author.person;
        const auto person = a.chat(group).roster.at(1).author.person;
        const auto direct = a.privateInvite(group, person);
        result = peer.request({{"events", collect(a)}, {"privateInvite", mine}});
        QVERIFY(result["dm"].isObject());
        const auto received = Invitation::fromJson(result["dm"].toObject());
        QCOMPARE(received.name, a.name);
        for (const auto &offer : std::as_const(a.offers))
            if (offer.chat == direct)
                QCOMPARE(received.secret, offer.invite.secret);
        deliver(result, a);
        QCOMPARE(a.chat(group).history.items.size(), 1);
        const auto reply = a.chat(group).history.items.first();
        QCOMPARE(reply["type"].toString(), "dm-invite");
        QCOMPARE(Invitation::parse(reply["invite"].toString()).name, "Zoë");
    }

    void moderation_data() { privateInvite_data(); }

    void moderation() {
        QFETCH(bool, pq);
        Peer peer;
        Account admin;
        admin.setProfile("Alex", "🐝");
        admin.preferences["pqGroup"] = pq;
        const auto group = admin.createGroup("Readers", {});
        const auto inv = Invitation::parse(admin.groupInvite(group, true));
        peer.request({{"invite", inv.fragment()}, {"events", collect(admin)}});
        deliver(peer.request({{"accept", inv.fragment()}}), admin);
        peer.request({{"events", collect(admin)}});
        admin.sendPayload(group, {{"t", "post"}, {"p", "question"}, {"text", "Time?"}, {"os", true}});
        const auto uid = admin.chat(group).history.items.last().value("uid").toString();
        auto result = peer.request({{"events", collect(admin)},
                                    {"reply", QJsonObject{{"id", uid}, {"text", "Noon"}}},
                                    {"take", QJsonObject{{"id", uid}, {"word", "useful"}}},
                                    {"report", QJsonObject{{"id", uid}, {"reason", "spam"}}}});
        QCOMPARE(result["posts"].toArray().size(), 1);
        QCOMPARE(result["posts"].toArray().at(0)["id"].toString(), uid);
        QVERIFY(result["posts"].toArray().at(0)["shareable"].toBool());
        deliver(result, admin);
        const auto data = admin.chat(group).history.find(uid);
        QCOMPARE(data["reports"].toArray().at(0)["r"].toString(), "spam");
        QCOMPARE(data["takes"][admin.chat(group).roster.at(1).author.person].toString(), "useful");
        QCOMPARE(data["replies"].toArray().at(0)["text"].toString(), "Noon");
        admin.control(group, uid, "post-del", data["replies"].toArray().at(0)["id"]);
        result = peer.request({{"events", collect(admin)}});
        QVERIFY(result["posts"].toArray().at(0)["replies"].toArray().isEmpty());
    }

    void webAdminReadsReport() {
        Peer web;
        Account guest;
        guest.setProfile("Sam", "🦊");
        const auto hello = web.request({{"group", true}, {"groupLink", true}, {"pq", true}});
        guest.inspect("https://elixirecho.org/app/#i=" + hello["fragment"].toString());
        deliver(hello, guest);
        const auto group = guest.accept();
        deliver(web.request(
                    {{"events", collect(guest)}, {"post", QJsonObject{{"type", "news"}, {"text", "Today"}}}}),
                guest);
        QCOMPARE(guest.chat(group).history.items.size(), 1);
        const auto uid = guest.chat(group).history.items.first().value("uid").toString();
        guest.control(group, uid, "post-reply", "Thanks");
        guest.control(group, uid, "post-take", "touching");
        guest.control(group, uid, "post-report", "other");
        QVERIFY(guest.chat(group).view()["posts"].toArray().isEmpty());
        const auto result = web.request({{"events", collect(guest)}});
        const auto post = result["posts"].toArray().at(0).toObject();
        QCOMPARE(post["reports"].toArray().at(0)["r"].toString(), "other");
        QCOMPARE(post["replies"].toArray().at(0)["text"].toString(), "Thanks");
        QCOMPARE(post["takes"][guest.chat(group).roster.self().author.person]["e"].toString(), "touching");
    }

    void content() {
        Peer web;
        Account a;
        a.setProfile("Alex", "🐝");
        const auto group = a.createGroup("Readers", {});
        const auto inv = Invitation::parse(a.groupInvite(group, true));
        web.request({{"invite", inv.fragment()}, {"events", collect(a)}});
        deliver(web.request({{"accept", inv.fragment()}}), a);
        web.request({{"events", collect(a)}});
        const auto mine = a.chat(group).roster.self().author.person;
        const auto other = a.chat(group).roster.at(1).author.person;
        perform(a, "pay",
                {{"chat", group}, {"amount", "12,50"}, {"name", "Test"}, {"iban", "ZZ3900000000001"}});
        const auto request = a.chat(group).history.items.last().value("uid").toString();
        const auto pin =
            perform(a, "location", {{"chat", group}, {"lat", 5.1}, {"lon", 12.3456789}, {"seconds", 900}});
        a.send(group, "@Zoë");
        auto result = web.request(
            {{"events", collect(a)},
             {"paid", true},
             {"say", "@Alex"},
             {"mn", QJsonArray{mine}},
             {"loc", sample("loc")},
             {"pay", sample("pay")}});
        QCOMPARE(result["payments"].toArray().at(0)["amt"].toInt(), 1250);
        QCOMPARE(result["places"].toArray().at(0)["lon"].toDouble(), 12.345679);
        QVERIFY(result["mentions"].toArray().contains("@Zoë"));
        deliver(result, a);
        const auto &log = a.chat(group).history;
        QCOMPARE(log.items.size(), 6);
        QVERIFY(log.find(request)["pay"].toObject().value("paid").toObject().contains(other));
        QString fromWeb;
        bool mentioned = false, located = false;
        for (const auto &m : log.items) {
            if (m["mine"].toBool())
                continue;
            if (m["type"] == "pay")
                fromWeb = m["uid"].toString();
            if (m["type"] == "loc")
                located = m["loc"]["lat"] == 5.5;
            if (m["text"] == "@Alex")
                mentioned = m["mn"].toArray().contains(mine);
        }
        QVERIFY(!fromWeb.isEmpty() && located && mentioned);
        a.control(group, fromWeb, "paid", true);
        a.control(group, pin, "loc-update", QJsonObject{{"lat", 9.1}, {"lon", 4.5}});
        a.control(group, request, "pay-close", "done");
        result = web.request({{"events", collect(a)}});
        QCOMPARE(result["payments"].toArray().at(0)["st"].toString(), "done");
        QVERIFY(result["payments"].toArray().at(1)["paid"].toObject().contains(mine));
        QCOMPARE(result["places"].toArray().at(0)["lat"].toDouble(), 9.1);
    }

    void mixedNetworks_data() {
        QTest::addColumn<bool>("tor");
        QTest::newRow("Tor-to-regular") << true;
        QTest::newRow("regular-to-Tor") << false;
    }

    void mixedNetworks() {
        QFETCH(bool, tor);
        Account a;
        a.setProfile("Sam", {});
        a.preferences["torOnly"] = tor;
        Peer web(!tor);
        const auto id = a.invite("Zoë", "Hello");
        const auto fragment = a.offers.first().invite.fragment();
        web.request({{"invite", fragment}, {"events", collect(a)}});
        deliver(web.request({{"accept", fragment}}), a);
        QVERIFY(a.chat(id).canSend());
        auto response = web.request({{"events", collect(a)}});
        QCOMPARE(response["tag"].toString(), a.chat(id).tag);
        QCOMPARE(response["net"].toString(), networkName(!tor));
        QCOMPARE(a.chat(id).viaTor, tor);

        a.send(id, "Queued on Linux");
        a.preferences["torOnly"] = !tor;
        a = Account::load(a.serialize());
        QVERIFY(a.subscriptions().isEmpty());
        QVERIFY(collect(a).isEmpty());
        const auto waiting = web.request({{"say", "While paused"}});
        QVERIFY(!waiting["texts"].toArray().contains("Queued on Linux"));
        QVERIFY(!waiting["events"].toArray().isEmpty());
        for (const auto event : waiting["events"].toArray())
            QVERIFY(!a.incoming(event.toObject()));

        a.preferences["torOnly"] = tor;
        deliver(waiting, a);
        QCOMPARE(a.chat(id).history.items.last().value("text").toString(), "While paused");
        response = web.request({{"events", collect(a)}});
        QVERIFY(response["texts"].toArray().contains("Queued on Linux"));
    }

    void webArchiveWithIncomingMessages_data() {
        QTest::addColumn<bool>("tor");
        QTest::newRow("regular") << false;
        QTest::newRow("Tor") << true;
    }

    void webArchiveWithIncomingMessages() {
        QFETCH(bool, tor);
        Peer web(tor);
        Account guest, laptop;
        guest.setProfile("Sam", "🦊");
        const auto hello = web.request({{"group", true}, {"groupLink", true}, {"pq", true}});
        guest.inspect("https://elixirecho.org/app/#i=" + hello["fragment"].toString());
        deliver(hello, guest);
        const auto group = guest.accept();
        QVERIFY(!guest.chat(group).viaTor);
        deliver(web.request({{"events", collect(guest)}, {"say", "Message from the web"}}), guest);
        QVERIFY(guest.chat(group).canSend());
        guest.send(group, "A reply from Sam");
        const auto uid = guest.chat(group).history.items.last().value("uid").toString();
        const auto result = web.request({{"events", collect(guest)}});
        QVERIFY(result["texts"].toArray().contains("A reply from Sam"));
        const auto id = laptop.linkDevice("Linux");
        const auto bundle = web.request({{"oldLink", laptop.devices[id].channel.offer.section("#l=", -1)}});
        deliver(bundle, laptop);
        QCOMPARE(laptop.devices[id].channel.code(), bundle["linkCode"].toString());
        laptop.confirmDevice(id, false);
        deliver(bundle, laptop); // the new subscription returns the Welcome
        const auto jobs = laptop.devices[id].jobs;
        QCOMPARE(jobs.size(), 1);
        const auto job = jobs.keys().first();
        const auto meta = jobs.value(job)["meta"].toObject();
        const auto bytes = from64(bundle.value("blobs")[meta["x"].toString()]);
        laptop.completeJob(id, job, QJsonDocument::fromJson(attachment::unpack(meta, bytes)).object());
        QCOMPARE(laptop.chats.size(), 1);
        laptop = Account::load(laptop.serialize());
        laptop.maintain(Account::now() + 5000);
        QCOMPARE(laptop.chats.first().viaTor, tor);
        QCOMPARE(laptop.subscriptions().contains(laptop.chats.first().tag), !tor);
        laptop.preferences["torOnly"] = tor;
        QVERIFY(laptop.subscriptions().contains(laptop.chats.first().tag));
        const auto &history = laptop.chats.first().history;
        QCOMPARE(history.items.size(), 2);
        QCOMPARE(history.find(uid)["text"].toString(), "A reply from Sam");
        QVERIFY(!history.find(uid)["mine"].toBool());
        QCOMPARE(history.unread, 0);
    }

    void links_data() {
        QTest::addColumn<bool>("pq");
        QTest::addColumn<bool>("nativePrimary");
        QTest::addColumn<bool>("tor");
        for (bool pq : {true, false})
            for (bool primary : {true, false})
                QTest::addRow("%s-%s", pq ? "pq" : "ed", primary ? "export" : "import")
                    << pq << primary << false;
        QTest::newRow("Tor-export") << true << true << true;
        QTest::newRow("Tor-import") << true << false << true;
    }

    void links() {
        QFETCH(bool, pq);
        QFETCH(bool, nativePrimary);
        QFETCH(bool, tor);
        Account a;
        a.preferences["torOnly"] = tor;
        Peer peer(tor);
        QJsonObject result;
        if (nativePrimary) {
            a.setProfile("Alex", "🐝");
            a.preferences["pqGroup"] = pq;
            const auto group = a.createGroup("Readers", "🐙");
            a.send(group, "Previous");
            collect(a);
            const auto link = peer.request({{"newLink", true}});
            const auto id = a.linkDevice("Qt", link["offer"].toString());
            result = peer.request({{"events", collect(a)}});
            QCOMPARE(result["linkCode"].toString(), a.devices[id].channel.code());
            a.confirmDevice(id, true);
            const auto jobs = a.devices[id].jobs;
            QCOMPARE(jobs.size(), 1);
            const auto job = jobs.keys().first();
            const auto file =
                attachment::pack(json(jobs.value(job)["put"].toObject()), {{"name", "archive"}});
            a.completeJob(id, job, file.info);
            const QJsonObject blobs{{file.info["x"].toString(), to64(file.data)}};
            result = peer.request({{"events", collect(a)}, {"blobs", blobs}, {"confirm", true}});
            QCOMPARE(result["tag"].toString(), a.chat(group).tag);
            QVERIFY(result["texts"].toArray().contains("Previous"));
        } else {
            const auto id = a.linkDevice("Qt");
            peer.request({{"group", true}, {"pq", pq}, {"say", "Previous"}});
            result = peer.request({{"oldLink", a.devices[id].channel.offer.section("#l=", -1)}});
            deliver(result, a);
            QCOMPARE(a.devices[id].channel.code(), result["linkCode"].toString());
            a.confirmDevice(id, false);
            deliver(result, a); // the new subscription returns the Welcome
            const auto jobs = a.devices[id].jobs;
            QCOMPARE(jobs.size(), 1);
            const auto key = jobs.keys().first();
            const auto meta = jobs.value(key)["meta"].toObject();
            const auto bytes = from64(result.value("blobs")[meta["x"].toString()]);
            const auto archive = QJsonDocument::fromJson(attachment::unpack(meta, bytes)).object();
            const auto entry = archive["convs"].toArray().at(0).toObject();
            const auto keys = Identity::fromDevice(from64(entry["kp"]), from64(entry["priv"]));
            QCOMPARE(keys.suite, pq ? Suite::PostQuantum : Suite::Classic);
            a.completeJob(id, key, archive);
            QCOMPARE(a.chats.size(), 1);
            QVERIFY(!a.chats.first().history.items.isEmpty());
            QCOMPARE(a.chats.first().history.items.first().value("text").toString(), "Previous");
        }
        const auto group = a.chats.firstKey();
        QCOMPARE(a.chat(group).viaTor, tor);
        QCOMPARE(result["net"].toString(), networkName(tor));
        QVERIFY(result["active"].toBool());
        QCOMPARE(a.chat(group).roster.safetyNumber, result["code"].toString());
        a.send(group, "Linked Qt");
        result = peer.request({{"events", collect(a)}, {"say", "Linked Web"}});
        QVERIFY(result["texts"].toArray().contains("Linked Qt"));
        deliver(result, a);
        QCOMPARE(a.chat(group).history.items.last().value("text").toString(), "Linked Web");
        if (nativePrimary) {
            result = peer.request({{"renew", true}});
            deliver(result, a);
            result = peer.request({{"events", collect(a)}});
        } else {
            a.maintain(Account::now() + Day + 1);
            result = peer.request({{"events", collect(a)}, {"rotate", true}});
            deliver(result, a);
        }
        QCOMPARE(a.chat(group).mls->epoch(), quint64(2));
        QCOMPARE(result["epoch"].toInt(), 2);
        a.send(group, "Renewed");
        result = peer.request({{"events", collect(a)}});
        QVERIFY(result["texts"].toArray().contains("Renewed"));
    }

    void flow_data() {
        QTest::addColumn<bool>("pq");
        QTest::addColumn<bool>("nativeInvites");
        QTest::addColumn<bool>("zeroWait");
        for (bool pq : {true, false})
            for (bool inviter : {true, false})
                for (bool zero : {true, false})
                    QTest::addRow("%s-%s-%s", pq ? "PQ" : "Ed", inviter ? "inviter" : "invitee",
                                  zero ? "immediate" : "classic")
                        << pq << inviter << zero;
    }

    void flow() {
        QFETCH(bool, pq);
        QFETCH(bool, nativeInvites);
        QFETCH(bool, zeroWait);
        const auto suite = pq ? Suite::PostQuantum : Suite::Classic;
        Peer peer;
        const auto own = Identity::generate(suite, {{"n", "Alex"}, {"d", "0123456789abcdef"}});
        auto state = MlsGroup::create(own);
        auto inv = newInvitation("Alex", own.signingKey, suite);
        const auto tag = [&](const QByteArray &name) {
            return crypto::tag(inv.secret, name);
        };
        QJsonObject response;

        if (nativeInvites) {
            const auto first =
                QJsonObject{{"id", "1234"}, {"ts", QDateTime::currentMSecsSinceEpoch()}, {"text", "Привет!"}};
            const auto packet = nostr::packet(tag("hello"), helloPacket(inv, own, "🦊", first));
            if (zeroWait) {
                response = peer.request({{"invite", inv.fragment()}, {"events", QJsonArray{packet}}});
                QCOMPARE(response["hello"].toString(), "Привет!");
            }
            response = peer.request({{"accept", inv.fragment()}});
            const auto join = crypto::unseal(inv.secret, "join", findPacket(response, tag("join")));
            if (zeroWait) {
                QCOMPARE(join["z"].toInt(), 1);
                state = readWelcomeBack(inv, own, join);
            } else {
                const auto kp = from64(join["kp"]);
                const auto change = state.commit({kp});
                const auto welcome = welcomePacket(inv, state, change.welcome, shaHex(kp), "Alex");
                response = peer.request({{"events", QJsonArray{nostr::packet(tag("welcome"), welcome)}}});
            }
        } else {
            response = peer.request({{"create", true}, {"pq", pq}});
            inv = Invitation::parse("https://elixirecho.org/app/#i=" + response["fragment"].toString());
            QCOMPARE(inv.suite, suite);
            auto hello = readHello(inv, findPacket(response, tag("hello")));
            QCOMPARE(hello.message["text"].toString(), "Hola!");
            if (zeroWait) {
                const auto change = state.commit({hello.package});
                const auto w = welcomeBackPacket(inv, state, change.welcome, "Alex");
                response = peer.request({{"events", QJsonArray{nostr::packet(tag("join"), w)}}});
            } else {
                const auto join = joinPacket(inv, own, "Alex");
                response = peer.request({{"events", QJsonArray{nostr::packet(tag("join"), join)}}});
                const auto body = crypto::unseal(inv.secret, "welcome", findPacket(response, tag("welcome")));
                state = readWelcome(inv, own, body).group;
            }
        }
        const auto destination = QString::fromLatin1(state.exportSecret("oc/v1/nostr-tag").toHex());
        QCOMPARE(response["tag"].toString(), destination);
        const auto roster = Roster::read(state, 0);
        QCOMPARE(roster.safetyNumber, response["code"].toString());
        QCOMPARE(roster.safetyEmoji, response["emoji"].toVariant().toStringList());
        auto exchange = [&] {
            const auto clear = json({{"id", QString::fromLatin1(crypto::random(8).toHex())},
                                     {"ts", QDateTime::currentMSecsSinceEpoch()},
                                     {"text", "From Qt 🐝"}});
            const auto packet = nostr::packet(destination, state.protect(clear).toBase64());
            const auto result = peer.request({{"events", QJsonArray{packet}}, {"say", "From Echo 🐙"}});
            QVERIFY(result["texts"].toArray().contains("From Qt 🐝"));
            bool heard = false;
            for (const auto value : result["events"].toArray()) {
                auto event = value.toObject();
                if (nostr::destination(event) != destination)
                    continue;
                QVERIFY(nostr::verify(event));
                auto incoming = state.receive(from64(event["content"]));
                heard |= QJsonDocument::fromJson(incoming.plaintext).object()["text"] == "From Echo 🐙";
            }
            QVERIFY(heard);
        };
        exchange();
        state = MlsGroup::restore(state.snapshot());
        if (state.index() == 0) {
            auto packet = nostr::packet(destination, state.commit({}).commit.toBase64());
            response = peer.request({{"events", QJsonArray{packet}}});
            QCOMPARE(response["epoch"].toInteger(), qint64(state.epoch()));
        } else {
            response = peer.request({{"rotate", true}});
            QVERIFY(state.receive(QByteArray::fromBase64(findPacket(response, destination))).isCommit);
        }
        exchange();
    }
};
QTEST_GUILESS_MAIN(InteropTest)
#include "interop.moc"
