#include "infrastructure/relays.h"
#include "infrastructure/vault.h"
#include "infrastructure/operatorlookup.h"
#include "domain/bot.h"
#include "application/session.h"
#include "application/commands.h"
#include "application/actions.h"
#include "protocol/nostr.h"
#include "protocol/attachment.h"
#include "torstub.h"
#include <QtTest>
#include <rtc/websocketserver.hpp>
#include <mutex>

using namespace echo;

namespace {
class StubRelay : public Transport {
public:
    QStringList tags;
    QStringList missing;
    QJsonArray out;
    std::optional<quint16> torPort;
    QList<std::optional<quint16>> syncRoutes;

    void setTorProxy(std::optional<quint16> port) override {
        stop();
        torPort = port;
    }

    void sync(const QStringList &t, const QJsonArray &o) override {
        syncRoutes.append(torPort);
        tags = t;
        out = o;
    }

    void recover(const QStringList &ids) override { missing = ids; }

    void stop() override {
        tags.clear();
        out = {};
    }

    void reconnect() override {}
};

class FailingStore : public Repository {
public:
    bool writable = true;
    QJsonObject profile;

    bool exists() const override { return !profile.isEmpty(); }

    bool passphraseRequired() const override { return false; }

    QJsonObject open(const QByteArray &) override { return profile; }

    void close() override {}

    void save(const QJsonObject &data) override {
        ensure(writable, "storage");
        profile = data;
    }

    void changePassphrase(const QJsonObject &, const QByteArray &, const QByteArray &) override {}
};

class TestBlobs : public BlobStore {
public:
    attachment::Encrypted blob;
    Uploaded respond;
    std::optional<quint16> torPort;
    QList<std::optional<quint16>> uploadRoutes;
    QList<std::optional<quint16>> downloadRoutes;

    void setTorProxy(std::optional<quint16> port) override {
        cancelAll();
        torPort = port;
    }

    void upload(const QByteArray &clear, const QJsonObject &attributes, Uploaded done) override {
        uploadRoutes.append(torPort);
        blob = attachment::pack(clear, attributes);
        respond = std::move(done);
    }

    void download(const QJsonObject &info, Downloaded done) override {
        downloadRoutes.append(torPort);
        done(attachment::unpack(info, blob.data));
    }

    void cancelAll() override { respond = {}; }
};
} // namespace

class PlatformTest : public QObject {
    Q_OBJECT
private slots:

    void torBeforeOnboarding() {
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        const auto vault = [&] {
            return std::make_unique<Vault>(dir.filePath("data"), dir.filePath("config"));
        };
        {
            Session s(vault(), std::make_unique<StubRelay>(), nullptr, Session::Startup::Interactive);
            QSignalSpy log(&s, &Session::connectionEvent);
            s.start();
            s.execute("pref",
                      [](Account &a) { return perform(a, "pref", {{"key", "torOnly"}, {"value", true}}); });
            QCOMPARE(log.size(), 1);
            QCOMPARE(log.first().first().value<ConnectionEvent>().kind, ConnectionEvent::Offline);
            s.stop();
        }
        auto pool = std::make_unique<StubRelay>();
        auto *relay = pool.get();
        Session s(vault(), std::move(pool), nullptr, Session::Startup::Interactive,
                  std::make_unique<TorStub>());
        s.start();
        s.execute("link", [](Account &a) { return a.linkDevice("Laptop"); });
        QVERIFY(!relay->tags.isEmpty());
        QCOMPARE(relay->torPort, std::optional(TorStub::Port));
    }

    void startupConnectionChoice() {
        for (const bool useTor : {false, true}) {
            Account a;
            a.setProfile("Alice", {});
            a.preferences["torOnly"] = useTor;
            const auto id = a.invite("Bob", "queued");
            const auto large = nostr::packet(QString(32, 'a'), QByteArray(attachment::InlineLimit + 1, 'e'));
            a.outbox.append(QJsonObject{{"chat", id}, {"event", large}});
            auto repo = std::make_unique<FailingStore>();
            auto *store = repo.get();
            if (!useTor)
                a.preferences["torOnly"] = true;
            else
                a.preferences.remove("torOnly");
            store->profile = a.serialize();
            auto pool = std::make_unique<StubRelay>();
            auto *relay = pool.get();
            auto files = std::make_unique<TestBlobs>();
            auto *blobs = files.get();
            auto tor = std::make_unique<TorStub>();
            auto *client = tor.get();
            Session s(std::move(repo), std::move(pool), std::move(files), Session::Startup::Interactive,
                      std::move(tor));
            QSignalSpy snapshots(&s, &Session::snapshot), errors(&s, &Session::failed);
            QSignalSpy log(&s, &Session::connectionEvent);
            s.start();
            QCOMPARE(snapshots.size(), 1);
            const auto prompt = snapshots.first().first().toJsonObject();
            QVERIFY(prompt["chooseConnection"].toBool());
            QCOMPARE(prompt["torOnly"].toBool(), !useTor);
            QVERIFY(!prompt.contains("chats"));
            s.reconnect();
            QVERIFY(relay->syncRoutes.isEmpty() && blobs->uploadRoutes.isEmpty());
            QCOMPARE(client->starts, 0);

            // On a failed save, stay at the prompt and never send via the old route.
            store->writable = false;
            s.confirmConnection(useTor, false);
            QCOMPARE(errors.size(), 1);
            QCOMPARE(errors.last().last().toString(), "storage");
            QCOMPARE(snapshots.size(), 1);
            QCOMPARE(client->starts, 0);
            QVERIFY(relay->syncRoutes.isEmpty() && blobs->uploadRoutes.isEmpty());
            store->writable = true;
            QVERIFY(log.isEmpty());
            s.confirmConnection(useTor, false);
            QCOMPARE(log.size(), useTor ? 2 : 0);
            emit relay->connectionEvent({ConnectionEvent::RelayStart});
            emit blobs->connectionEvent({ConnectionEvent::Upload});
            QCOMPARE(log.size(), useTor ? 4 : 0);
            const auto route = useTor ? std::optional(TorStub::Port) : std::nullopt;
            QCOMPARE(client->running, useTor);
            QCOMPARE(relay->syncRoutes, QList<std::optional<quint16>>{route});
            QCOMPARE(blobs->uploadRoutes, relay->syncRoutes);
            QCOMPARE(relay->out, QJsonArray{a.outbox.first()});
            QCOMPARE(snapshots.last().first().toJsonObject()["torOnly"].toBool(), useTor);

            auto saved = std::make_unique<FailingStore>();
            saved->profile = store->profile;
            s.stop();
            QVERIFY(!client->running);
            auto restarted = std::make_unique<StubRelay>();
            auto *transport = restarted.get();
            Session next(std::move(saved), std::move(restarted), nullptr, Session::Startup::Interactive,
                         std::make_unique<TorStub>());
            next.start();
            QCOMPARE(transport->syncRoutes, QList<std::optional<quint16>>{route});
        }
    }

    void torBeforeFirstSync() {
        Account a;
        a.setProfile("Alice", {});
        a.preferences["torOnly"] = true;
        const auto id = a.invite("Bob", "queued");
        const auto large = nostr::packet(QString(32, 'a'), QByteArray(attachment::InlineLimit + 1, 'e'));
        a.outbox.append(QJsonObject{{"chat", id}, {"event", large}});
        for (bool forced : {false, true}) {
            a.preferences["torOnly"] = !forced;
            a.preferences["askAtStartup"] = forced;
            auto repo = std::make_unique<FailingStore>();
            repo->profile = a.serialize();
            auto *store = repo.get();
            auto pool = std::make_unique<StubRelay>();
            auto *relay = pool.get();
            auto files = std::make_unique<TestBlobs>();
            auto *blobs = files.get();
            const auto port = TorStub::Port;
            auto tor = std::make_unique<TorStub>();
            auto *client = tor.get();
            Session s(std::move(repo), std::move(pool), std::move(files),
                      forced ? Session::Startup::TorOnly : Session::Startup::Interactive, std::move(tor));
            QSignalSpy snapshots(&s, &Session::snapshot);
            s.start();
            QCOMPARE(snapshots.size(), 1);
            const auto view = snapshots.first().first().toJsonObject();
            QVERIFY(view["torOnly"].toBool());
            QVERIFY(client->running);
            QCOMPARE(view["torForced"].toBool(), forced);
            QCOMPARE(view["torPort"].toInt(), int(port));
            QCOMPARE(relay->syncRoutes, QList<std::optional<quint16>>{port});
            QCOMPARE(blobs->uploadRoutes, QList<std::optional<quint16>>{port});
            QCOMPARE(relay->out, QJsonArray{a.outbox.first()});
            QVERIFY(blobs->respond);
            s.execute("pref",
                      [](Account &a) { return perform(a, "pref", {{"key", "torOnly"}, {"value", false}}); });
            QCOMPARE(relay->torPort.has_value(), forced);
            QCOMPARE(blobs->torPort, relay->torPort);
            QCOMPARE(blobs->uploadRoutes, QList<std::optional<quint16>>{port});
            QCOMPARE(bool(blobs->respond), forced);
            QCOMPARE(relay->out.isEmpty(), !forced);
            QCOMPARE(relay->tags.isEmpty(), !forced);
            QCOMPARE(store->profile["outbox"].toArray(), a.outbox);
            QVERIFY(!store->profile.value("preferences")["torOnly"].toBool());
        }
    }

    void forcedTorCreatesTorChats() {
        Account a;
        a.setProfile("Ada", {});
        const auto regular = a.invite("Bob", "direct");
        const auto queued = a.outbox;
        auto repo = std::make_unique<FailingStore>();
        auto *store = repo.get();
        store->profile = a.serialize();
        auto pool = std::make_unique<StubRelay>();
        auto *relay = pool.get();
        auto tor = std::make_unique<TorStub>();
        auto *client = tor.get();
        client->immediate = false;
        Session session(std::move(repo), std::move(pool), nullptr, Session::Startup::TorOnly, std::move(tor));
        QSignalSpy errors(&session, &Session::failed);
        session.start();
        QString created;
        session.execute("invite", [&](Account &account) { return created = account.invite("Lea", "Tor"); });
        QVERIFY(errors.isEmpty());
        QVERIFY(relay->syncRoutes.isEmpty());
        client->report(100);
        QCOMPARE(relay->out.size(), 1);
        QCOMPARE(relay->out.at(0)["chat"].toString(), created);
        const auto saved = Account::load(store->profile);
        QVERIFY(!saved.usesTor());
        QVERIFY(!saved.chats[regular].viaTor);
        QVERIFY(saved.chats[created].viaTor);
        QVERIFY(!saved.preferences.contains("torOnly"));
        QCOMPARE(saved.outbox.size(), 2);
        QCOMPARE(saved.outbox.first(), queued.first());
        QVERIFY(saved.canPublish(saved.outbox.first()));
        QVERIFY(!saved.canPublish(saved.outbox.last()));
    }

    void chatNetworkRouting() {
        Account a;
        a.setProfile("Ada", {});
        const auto file = attachment::pack("test file", {{"name", "note.txt"}, {"mime", "text/plain"}});
        const auto makeChat = [&](bool tor) {
            a.preferences["torOnly"] = tor;
            const auto id = a.createGroup(tor ? "Tor" : "Regular", {});
            a.sendPayload(id, {{"t", "file"}, {"file", file.info}});
            a.acknowledge(a.outbox.last()["event"]["id"].toString());
            a.groupInvite(id, true);
            a.send(id, "queued");
            const auto large =
                nostr::packet(a.chat(id).tag, QByteArray(attachment::InlineLimit + 1, tor ? 't' : 'c'));
            a.outbox.append(QJsonObject{{"chat", id}, {"event", large}});
            return id;
        };
        const auto direct = makeChat(false);
        const auto tor = makeChat(true);
        auto repo = std::make_unique<FailingStore>();
        auto *store = repo.get();
        store->profile = a.serialize();
        auto pool = std::make_unique<StubRelay>();
        auto *relay = pool.get();
        auto files = std::make_unique<TestBlobs>();
        auto *blobs = files.get();
        Session session(std::move(repo), std::move(pool), std::move(files), Session::Startup::Automatic,
                        std::make_unique<TorStub>());
        QSignalSpy errors(&session, &Session::failed);
        QSignalSpy views(&session, &Session::snapshot);
        session.start();
        for (bool viaTor : {true, false, true}) {
            const auto selected = viaTor ? tor : direct, paused = viaTor ? direct : tor;
            const auto route = viaTor ? std::optional(TorStub::Port) : std::nullopt;
            QCOMPARE(relay->torPort, route);
            QCOMPARE(relay->tags.size(), 3); // Group, control and join.
            QVERIFY(relay->tags.contains(a.chat(selected).tag));
            QVERIFY(!relay->tags.contains(a.chat(paused).tag));
            QCOMPARE(relay->out.size(), 2);
            for (const QJsonValue entry : std::as_const(relay->out))
                QCOMPARE(entry["chat"].toString(), selected);
            QCOMPARE(views.last().first().toJsonObject()["pending"].toInt(), 3);
            QCOMPARE(blobs->uploadRoutes.size(), views.size());
            QCOMPARE(blobs->uploadRoutes.last(), route);
            QCOMPARE(attachment::unpack(blobs->blob.info, blobs->blob.data),
                     QByteArray(attachment::InlineLimit + 1, viaTor ? 't' : 'c'));
            // A delayed OK, a blob reference and a user request for a paused
            // conversation must not start work on the new route.
            const auto stale = a.outbox.at(viaTor ? 0 : 3)["event"]["id"].toString();
            emit relay->accepted(stale);
            emit relay->received(nostr::packet(a.chat(paused).tag, "~blob " + json(blobs->blob.info)));
            const auto sourceFile = a.chat(selected).files.keys().first();
            const auto pausedFile = a.chat(paused).files.keys().first();
            session.downloadFile(paused, pausedFile);
            session.uploadPost(paused, "photo", {{"t", "post"}});
            session.forward({{"chat", selected}, {"uid", sourceFile}, {"target", paused}});
            session.forward({{"chat", paused}, {"uid", pausedFile}, {"target", selected}});
            QCOMPARE(errors.size(), 4);
            while (!errors.isEmpty())
                QCOMPARE(errors.takeFirst().last().toString(), "paused");
            QVERIFY(blobs->downloadRoutes.isEmpty());
            QCOMPARE(store->profile["outbox"].toArray(), a.outbox);
            session.execute("pref", [viaTor](Account &account) {
                return perform(account, "pref", {{"key", "torOnly"}, {"value", !viaTor}});
            });
        }
        QCOMPARE(blobs->uploadRoutes.size(), 4);
        QVERIFY(errors.isEmpty());
    }

    void torSettingAndTransferCancellation() {
        Account a;
        a.setProfile("Alice", {});
        const auto id = a.createGroup("Chat", {});
        auto repo = std::make_unique<FailingStore>();
        repo->profile = a.serialize();
        auto *store = repo.get();
        auto pool = std::make_unique<StubRelay>();
        auto *relay = pool.get();
        auto files = std::make_unique<TestBlobs>();
        auto *blobs = files.get();
        auto tor = std::make_unique<TorStub>();
        auto *client = tor.get();
        Session s(std::move(repo), std::move(pool), std::move(files), Session::Startup::Automatic,
                  std::move(tor));
        QSignalSpy errors(&s, &Session::failed), busy(&s, &Session::transferring);
        s.start();
        QCOMPARE(client->starts, 0);
        QVERIFY(!relay->torPort && !blobs->torPort);
        s.uploadPost(id, "photo", {{"t", "post"}});
        QVERIFY(blobs->respond);
        const auto set = [&](QJsonValue value) {
            s.execute("pref",
                      [&](Account &a) { return perform(a, "pref", {{"key", "torOnly"}, {"value", value}}); });
        };
        set(true);
        QCOMPARE(relay->torPort, std::optional(TorStub::Port));
        QCOMPARE(blobs->torPort, relay->torPort);
        QVERIFY(!blobs->respond);
        QCOMPARE(busy.size(), 2);
        QVERIFY(!busy.last().first().toBool());
        QCOMPARE(errors.size(), 1);
        QCOMPARE(errors.last().first().toString(), "post");
        QCOMPARE(errors.last().last().toString(), "routeChanged");
        QVERIFY(Account::load(store->profile).preferences.value("torOnly").toBool());
        set("false");
        QCOMPARE(errors.size(), 2);
        store->writable = false;
        set(false);
        QCOMPARE(errors.last().last().toString(), "storage");
        QVERIFY(relay->torPort && blobs->torPort);
        store->writable = true;
        set(false);
        QVERIFY(!relay->torPort && !blobs->torPort);
        QVERIFY(!client->running);
    }

    void embeddedTorLifecycle() {
        Account a;
        a.setProfile("Alice", {});
        a.preferences["torOnly"] = true;
        const auto chat = a.createGroup("Book club", {});
        const auto invite = a.invite("Bob", "queued");
        a.preferences.remove("torOnly");
        const auto large = nostr::packet(QString(32, 'a'), QByteArray(attachment::InlineLimit + 1, 'z'));
        a.outbox.append(QJsonObject{{"chat", invite}, {"event", large}});
        auto repo = std::make_unique<FailingStore>();
        repo->profile = a.serialize();
        auto *store = repo.get();
        auto pool = std::make_unique<StubRelay>();
        auto *relay = pool.get();
        auto files = std::make_unique<TestBlobs>();
        auto *blobs = files.get();
        auto tor = std::make_unique<TorStub>();
        auto *client = tor.get();
        client->immediate = false;
        Session s(std::move(repo), std::move(pool), std::move(files), Session::Startup::TorOnly,
                  std::move(tor));
        QSignalSpy errors(&s, &Session::failed), snapshots(&s, &Session::snapshot);
        QList<ConnectionEvent> log;
        connect(&s, &Session::connectionEvent, this, [&](const auto &event) { log.append(event); });
        s.start();
        QCOMPARE(log.size(), 1);
        QCOMPARE(log.first().kind, ConnectionEvent::TorStart);
        QVERIFY(client->running);
        QVERIFY(snapshots.first().first().toJsonObject()["torForced"].toBool());
        client->report(95);
        client->report(95);
        QCOMPARE(log.size(), 2);
        QCOMPARE(log.last().percent, 95);
        client->fail(ConnectionIssue::Clock);
        client->fail(ConnectionIssue::Clock);
        QCOMPARE(log.size(), 3);
        QCOMPARE(log.last().issue, ConnectionIssue::Clock);
        QCOMPARE(log.last().retrySeconds, 0);
        QCOMPARE(client->starts, 1);
        s.uploadPost(chat, "photo", {{"t", "post"}});
        QCOMPARE(errors.last().last().toString(), "offline");
        QVERIFY(relay->syncRoutes.isEmpty() && blobs->uploadRoutes.isEmpty());
        client->report(100);
        QCOMPARE(log.last().kind, ConnectionEvent::TorReady);
        QCOMPARE(relay->syncRoutes, QList<std::optional<quint16>>{TorStub::Port});
        QCOMPARE(blobs->uploadRoutes, relay->syncRoutes);
        QVERIFY(blobs->respond);

        client->fail(ConnectionIssue::Unreachable, 2);
        QCOMPARE(log.last().kind, ConnectionEvent::TorFailure);
        QCOMPARE(log.last().retrySeconds, 2);
        QVERIFY(relay->out.isEmpty() && relay->tags.isEmpty() && !blobs->respond);
        s.execute("pref", [](Account &next) {
            return perform(next, "pref", {{"key", "torOnly"}, {"value", false}});
        });
        s.reconnect();
        QCOMPARE(log.at(log.size() - 2).kind, ConnectionEvent::Reconnect);
        QCOMPARE(log.last().kind, ConnectionEvent::TorStart);
        QCOMPARE(client->starts, 2);
        QCOMPARE(relay->syncRoutes.size(), 1);
        QCOMPARE(blobs->uploadRoutes.size(), 1);
        client->report(100, 39001);
        QCOMPARE(relay->syncRoutes.size(), 2);
        QCOMPARE(relay->syncRoutes.last(), std::optional<quint16>(39001));
        QCOMPARE(blobs->uploadRoutes, relay->syncRoutes);
        QCOMPARE(store->profile["outbox"].toArray(), a.outbox);
        s.stop();
        QVERIFY(!client->running && !blobs->respond);
        client->report(100, 39002);
        QCOMPARE(relay->syncRoutes.size(), 2);
    }

    void botOperatorLookup() {
        for (const auto invalid :
             {"", "localhost", "127.0.0.1", "https://example.org", "example.org:8080", "user@site.org",
              "abc.local", "example.onion", "another.org/file", "example.org\n", "a..org", "a-.org"})
            QVERIFY2(OperatorLookup::requestFor(invalid).url().isEmpty(), invalid);
        const auto request = OperatorLookup::requestFor("Library.Example.org");
        QCOMPARE(request.url().toString(), "https://library.example.org/.well-known/echo-bots.json");
        QVERIFY(!request.hasRawHeader("Cookie"));
        QCOMPARE(request.attribute(QNetworkRequest::RedirectPolicyAttribute).toInt(),
                 int(QNetworkRequest::ManualRedirectPolicy));
        QCOMPARE(request.attribute(QNetworkRequest::CookieLoadControlAttribute).toInt(),
                 int(QNetworkRequest::Manual));
        QCOMPARE(request.attribute(QNetworkRequest::CookieSaveControlAttribute).toInt(),
                 int(QNetworkRequest::Manual));
        const auto key = QString::fromLatin1(base64Url(QByteArray(16, 'a')));
        const auto document =
            json({{"bots", QJsonArray{QJsonObject{{"name", "Library"}, {"fingerprint", key}}}}});
        QCOMPARE(bot::checkDirectory(document, key), "listed");
        QCOMPARE(bot::checkDirectory(document, QString(22, 'x')), "missing");
        QCOMPARE(bot::checkDirectory("not JSON", key), "unavailable");
        QCOMPARE(bot::checkDirectory(document + QByteArray(bot::DirectoryLimit, ' '), key), "unavailable");
        const QJsonArray commands{QJsonObject{{"c", "info"}}, QJsonObject{{"c", "; drop"}},
                                  QJsonObject{{"c", "bad cmd"}}};
        const auto b =
            bot::info(QJsonObject{{"cmds", commands}, {"op", "library.example.org\n"}}, QByteArray(16, 'a'));
        QVERIFY(b["domain"].toString().isEmpty());
        QCOMPARE(b["commands"].toArray().size(), 1);
    }

    void forwardReencryptsAndChecksSourceAgain() {
        Account profile;
        profile.setProfile("Alice", "🐝");
        const auto from = profile.createGroup("First", {});
        const auto to = profile.createGroup("Second", {});
        const QByteArray bytes("one attachment for two conversations");
        const auto original = attachment::pack(bytes, {{"name", "message.txt"}, {"mime", "text/plain"}});
        profile.sendPayload(from, {{"t", "file"}, {"file", original.info}, {"text", "caption"}});
        const auto uid = profile.chat(from).history.items.first().value("uid").toString();
        QVERIFY(!profile.chat(from).canForward(profile.chat(from).history.find(uid)));
        profile.acknowledge(profile.outbox.last()["event"]["id"].toString());
        QVERIFY(profile.chat(from).canForward(profile.chat(from).history.find(uid)));
        const QJsonObject input{{"chat", from}, {"target", to}, {"uid", uid}};
        auto store = std::make_unique<FailingStore>();
        auto *local = store.get();
        store->profile = profile.serialize();
        auto blobs = std::make_unique<TestBlobs>();
        auto *remote = blobs.get();
        remote->blob = original;
        Session session(std::move(store), std::make_unique<StubRelay>(), std::move(blobs));
        QSignalSpy faults(&session, &Session::failed);
        session.start();
        session.forward(input);
        QVERIFY(remote->respond);
        QVERIFY(original.info["k"] != remote->blob.info["k"]);
        QVERIFY(original.info["x"] != remote->blob.info["x"]);
        QCOMPARE(attachment::unpack(remote->blob.info, remote->blob.data), bytes);
        remote->respond(remote->blob.info);
        QVERIFY(faults.isEmpty());
        const auto forwarded = Account::load(local->profile).chat(to).history.items.first();
        QVERIFY(forwarded["forwarded"].toBool());
        QCOMPARE(forwarded["text"].toString(), "caption");
        QCOMPARE(forwarded["file"]["name"].toString(), "message.txt");
        remote->blob = original;
        session.forward(input);
        session.execute("control", [&](Account &a) {
            a.control(from, uid, "hide");
            return QString{};
        });
        remote->respond(remote->blob.info);
        QCOMPARE(faults.count(), 1);
        QCOMPARE(faults.first().last().toString(), "missing");
        QCOMPARE(Account::load(local->profile).chat(to).history.items.size(), 1);
    }

    void photoPublication() {
        Account profile;
        profile.setProfile("Ada", "🐙");
        const auto id = profile.createGroup("Study", {});
        auto store = std::make_unique<FailingStore>();
        auto *local = store.get();
        store->profile = profile.serialize();
        auto blobs = std::make_unique<TestBlobs>();
        auto *remote = blobs.get();
        Session session(std::move(store), std::make_unique<StubRelay>(), std::move(blobs));
        QSignalSpy faults(&session, &Session::failed);
        QSignalSpy previews(&session, &Session::media);
        session.start();
        const QJsonObject post{{"t", "post"}, {"text", ""}, {"p", "photo"}};
        const QByteArray photo("photo data in test store");
        session.uploadPost(id, photo, post);
        QVERIFY(remote->respond);
        remote->respond(remote->blob.info);
        QCOMPARE(faults.count(), 0);
        const auto current = Account::load(local->profile);
        const auto details = current.chats.value(id).view()["posts"].toArray().at(0).toObject();
        QCOMPARE(details["file"]["mime"].toString(), "image/jpeg");
        QVERIFY(!details["file"].toObject().contains("k"));
        session.downloadFile(id, details["uid"].toString());
        QCOMPARE(previews.count(), 1);
        QCOMPARE(previews.first().first().toByteArray(), photo);
        session.uploadPost(id, photo, post);
        session.execute("group", [id](Account &a) {
            a.chat(id).roster.digest = QByteArray("a different group");
            return QString{};
        });
        remote->respond(remote->blob.info);
        QCOMPARE(faults.count(), 1);
        QCOMPARE(faults.first().last().toString(), "changed");
        QCOMPARE(Account::load(local->profile).chat(id).history.items.size(), 1);
    }

    void vault() {
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        Vault store(dir.filePath("data"), dir.filePath("config"));
        QVERIFY(!store.exists());
        QVERIFY(store.open({}).isEmpty());
        Account a;
        // A short name can occur by chance in a large, randomized ciphertext.
        const QByteArray name("Ada Example - private profile");
        const QByteArray text("Can you read this private test message?");
        a.setProfile(QString::fromUtf8(name), "🐻");
        a.invite("Bob", QString::fromUtf8(text));
        const auto data = a.serialize();
        QVERIFY(json(data).contains(name));
        QVERIFY(json(data).contains(text));
        store.save(data);
        QVERIFY(!store.passphraseRequired());
        store.close();
        QCOMPARE(store.open({}), data);
        const auto privateFile = QFile::ReadGroup | QFile::WriteGroup | QFile::ReadOther | QFile::WriteOther;
        QVERIFY(!(QFile::permissions(store.path()) & privateFile));
        const auto localKey = dir.filePath("config/local.key");
        QVERIFY(!(QFile::permissions(localKey) & privateFile));
        QFile file(store.path());
        QVERIFY(file.open(QIODevice::ReadOnly));
        const auto bytes = file.readAll();
        file.close();
        QVERIFY(!bytes.contains(text));
        QVERIFY(!bytes.contains(name));
        store.save(data);
        QVERIFY(file.open(QIODevice::ReadOnly));
        const auto rewritten = file.readAll();
        file.close();
        QCOMPARE(rewritten.size(), bytes.size());
        QVERIFY(rewritten != bytes);
        QVERIFY(!rewritten.contains(text));
        QVERIFY(!rewritten.contains(name));
        store.close();
        QCOMPARE(store.open({}), data);
        QVERIFY(QFile::exists(localKey));
        QVERIFY(QFile::copy(localKey, dir.filePath("key")));
        store.changePassphrase(data, {}, "test only");
        // The key goes only after the password has opened the profile.
        QVERIFY(QFile::exists(localKey));
        store.close();
        QVERIFY(store.passphraseRequired());
        QVERIFY_THROWS_EXCEPTION(ActionError, store.save({}));
        QVERIFY_THROWS_EXCEPTION(ActionError, store.open("incorrect"));
        QVERIFY(QFile::exists(localKey));
        QCOMPARE(store.open("test only"), data);
        QVERIFY(!QFile::exists(localKey));
        QVERIFY_THROWS_EXCEPTION(ActionError, store.changePassphrase(data, "wrong", "reset"));
        store.changePassphrase(data, "test only", {});
        QVERIFY(!store.passphraseRequired());
        store.close();
        QCOMPARE(store.open({}), data);
        QVERIFY(QFile::exists(localKey));
        store.changePassphrase(data, {}, "test only");
        store.close();
        QCOMPARE(store.open("test only"), data);
        store.close();
        // Older versions left the key next to a profile with a password.
        QVERIFY(QFile::copy(dir.filePath("key"), localKey));
        {
            Vault updated(dir.filePath("data"), dir.filePath("config"));
            // A key that can't be deleted doesn't lock the user out.
            const auto config = dir.filePath("config");
            const auto permissions = QFile::permissions(config);
            QVERIFY(QFile::setPermissions(config, QFile::ReadOwner | QFile::ExeOwner));
            const auto opened = updated.open("test only");
            QVERIFY(QFile::setPermissions(config, permissions));
            QCOMPARE(opened, data);
            updated.close();
            QCOMPARE(updated.open("test only"), data);
            QVERIFY(!QFile::exists(localKey));
            updated.save(data);
            updated.changePassphrase(data, "test only", {});
        }
        QCOMPARE(store.open({}), data);
        store.close();
        QVERIFY(file.open(QIODevice::ReadWrite));
        QVERIFY(file.seek(file.size() - 1));
        auto end = file.read(1);
        end[0] ^= 1;
        QVERIFY(file.seek(file.size() - 1));
        QCOMPARE(file.write(end), 1);
        file.close();
        QVERIFY_THROWS_EXCEPTION(ActionError, store.open({}));
        QVERIFY_THROWS_EXCEPTION(ActionError, store.save(data));
    }

    void atomicSession() {
        auto fake = std::make_unique<StubRelay>();
        auto *relay = fake.get();
        auto repo = std::make_unique<FailingStore>();
        auto *store = repo.get();
        Session s(std::move(repo), std::move(fake));
        QSignalSpy errors(&s, &Session::failed), changes(&s, &Session::snapshot);
        s.start();
        s.execute("profile", [](Account &a) {
            a.setProfile("Ada", {});
            return QString{};
        });
        store->writable = false;
        s.execute("invite", [](Account &a) { return a.invite("guest", "hello"); });
        QCOMPARE(errors.size(), 1);
        QVERIFY(relay->tags.isEmpty());
        QVERIFY(relay->out.isEmpty());
        QCOMPARE(changes.size(), 2);
        store->writable = true;
        s.execute("invite", [](Account &a) { return a.invite("Bob", "message"); });
        QCOMPARE(store->profile["outbox"].toArray(), relay->out);
        QCOMPARE(relay->out.size(), 1);
        const auto event = relay->out.at(0)["event"].toObject();
        emit relay->accepted(event["id"].toString());
        QVERIFY(relay->out.isEmpty());
        auto restored = Account::load(store->profile);
        QCOMPARE(restored.chats.size(), 1);
        auto peer = Account{};
        peer.setProfile("Bob", {});
        peer.inspect(restored.offers.first().invite.url());
        peer.incoming(event);
        peer.accept();
        const auto join = peer.outbox.at(0)["event"].toObject();
        store->writable = false;
        emit relay->received(join);
        QVERIFY(!Account::load(store->profile).chats.first().mls);
        store->writable = true;
        emit relay->received(join);
        QVERIFY(Account::load(store->profile).chats.first().mls.has_value());
        QCOMPARE(errors.size(), 2);
    }

    void historyAcrossSweeps() {
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        auto repo = std::make_unique<Vault>(dir.filePath("data"), dir.filePath("config"));
        auto fake = std::make_unique<StubRelay>();
        auto *relay = fake.get();
        Session s(std::move(repo), std::move(fake));
        QSignalSpy errors(&s, &Session::failed), snapshots(&s, &Session::snapshot);
        QSignalSpy notifications(&s, &Session::newMessage);
        s.start();
        QString id;
        s.execute("invite", [&](Account &a) {
            a.setProfile("Alice", {});
            a.preferences["preview"] = true;
            id = a.invite("Bob", "first");
            return a.offers.first().invite.url();
        });
        const auto invite = snapshots.last()
                                .first()
                                .toJsonObject()["chats"]
                                .toArray()
                                .first()
                                .toObject()["invite"]
                                .toString();
        Account peer;
        peer.setProfile("Bob", {});
        peer.inspect(invite);
        const auto peerId = peer.accept();
        const auto flush = [&] {
            for (int pass = 0; pass < 5 && (!peer.outbox.isEmpty() || !relay->out.isEmpty()); ++pass) {
                const auto sent = relay->out;
                for (const auto item : sent) {
                    const auto e = item.toObject()["event"].toObject();
                    if (peer.subscriptions().contains(nostr::destination(e)))
                        peer.incoming(e);
                    emit relay->accepted(e["id"].toString());
                }
                const auto received = peer.outbox;
                for (const auto item : received) {
                    const auto e = item.toObject()["event"].toObject();
                    emit relay->received(e);
                    peer.acknowledge(e["id"].toString());
                }
            }
        };
        flush();
        for (int i = 0; i < 5; i++) {
            peer.send(peerId, QStringLiteral("incoming %1").arg(i));
            QTest::qWait(2);
            s.execute("send", [&](Account &a) {
                a.send(id, QStringLiteral("outgoing %1").arg(i));
                return QString{};
            });
            flush();
            QCOMPARE(notifications.count(), i + 1);
            QCOMPARE(notifications.last().at(2).toString(), QStringLiteral("incoming %1").arg(i));
        }
        peer.markRead(peerId);
        s.execute("read", [&](Account &a) {
            a.markRead(id);
            return QString{};
        });
        flush();
        const auto messages = [&] {
            return snapshots.last().at(0).toJsonObject()["chats"].toArray().at(0)["items"].toArray();
        };
        QCOMPARE(messages().size(), 11);
        const auto before = messages();
        QTest::qWait(5300); // two actual housekeeping ticks on the worker
        QCOMPARE(messages(), before);
        QVERIFY(relay->out.isEmpty());
        s.stop();
        s.start();
        QCOMPARE(messages(), before);
        QVERIFY(errors.isEmpty());
    }

    void loopback() {
        rtc::WebSocketServerConfiguration config;
        config.bindAddress = "127.0.0.1";
        config.port = 0;
        std::mutex guard;
        std::shared_ptr<rtc::WebSocket> client;
        std::atomic<bool> auth{false}, requested{false};
        rtc::WebSocketServer server(config);
        const auto url = QStringLiteral("ws://127.0.0.1:%1").arg(server.port());
        const auto tag = QString(32, 'a');
        const auto event = nostr::packet(tag, "test");
        server.onClient([&](auto ws) {
            std::lock_guard lock(guard);
            client = ws;
            std::weak_ptr<rtc::WebSocket> weak = ws;
            ws->onMessage([&, weak](rtc::message_variant raw) {
                const auto socket = weak.lock();
                if (!socket || !std::holds_alternative<std::string>(raw))
                    return;
                auto send = [&](const QJsonArray &msg) {
                    socket->send(QJsonDocument(msg).toJson(QJsonDocument::Compact).toStdString());
                };
                const auto m =
                    QJsonDocument::fromJson(QByteArray::fromStdString(std::get<std::string>(raw))).array();
                if (m[0] == "REQ" && !requested.exchange(true)) {
                    send({"AUTH", "local challenge"});
                    send({"EVENT", m[1], event});
                } else if (m[0] == "AUTH") {
                    const auto response = m[1].toObject();
                    auth = nostr::verify(response) && response["kind"].toInt() == 22242;
                    send({"OK", response["id"], true, ""});
                } else if (m[0] == "EVENT") {
                    send({"OK", m[1]["id"], true, "saved"});
                }
            });
        });
        RelayPool pool({url});
        QSignalSpy connected(&pool, &Transport::online), events(&pool, &Transport::received),
            ack(&pool, &Transport::accepted);
        auto first = event, second = nostr::packet(tag, "another packet");
        if (first["id"].toString() < second["id"].toString())
            std::swap(first, second);
        pool.sync({tag}, {QJsonObject{{"chat", "one"}, {"event", first}},
                          QJsonObject{{"chat", "one"}, {"event", second}}});
        QTRY_VERIFY_WITH_TIMEOUT(auth.load() && requested.load(), 5000);
        QTRY_VERIFY(ack.size() >= 2);
        QCOMPARE(ack.at(0).first().toString(), first["id"].toString());
        QCOMPARE(ack.at(1).first().toString(), second["id"].toString());
        QTRY_COMPARE(events.size(), 1);
        QCOMPARE(events.first().first().toJsonObject(), event);
        pool.stop();
        QCOMPARE(connected.last().first().toInt(), 0);
        server.stop();
        std::lock_guard lock(guard);
        if (client)
            client->resetCallbacks();
    }
};
QTEST_GUILESS_MAIN(PlatformTest)
#include "platform_tests.moc"
