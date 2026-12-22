#include "application/commands.h"
#include "application/session.h"
#include "infrastructure/blossom.h"
#include "infrastructure/embeddedtor.h"
#include "infrastructure/operatorlookup.h"
#include "infrastructure/relays.h"
#include "infrastructure/vault.h"
#include "protocol/attachment.h"
#include "protocol/control.h"
#include "torstub.h"
#include <QNetworkProxy>
#include "infrastructure/tor.h"
#include <QProcess>
#include <QTcpServer>
#include <QSslKey>
#include <QSslSocket>
#include <QWebSocket>
#include <QWebSocketServer>
#include <QtEndian>
#include <QtTest>

using namespace echo;

namespace {
// A loopback SOCKS5 endpoint. Never resolve a name or dial any upstream server.
// Accept only CONNECT with a hostname, so client-side DNS breaks these tests.
class SocksServer : public QTcpServer {
public:
    QStringList targets;
    bool authenticate = true;
    char failure = 5;
    std::function<void(QSslSocket *)> tunnel;

    SocksServer() { setProxy(QNetworkProxy::NoProxy); }

protected:
    void incomingConnection(qintptr descriptor) override {
        auto *client = new QSslSocket(this);
        QVERIFY(client->setSocketDescriptor(descriptor));
        connect(client, &QTcpSocket::readyRead, this, [this, client, step = 0]() mutable {
            const auto data = client->peek(512);
            if (step == 0) {
                if (data.size() < 2 || data.size() < 2 + quint8(data[1]))
                    return;
                QCOMPARE(data[0], char(5));
                QVERIFY(client->read(2 + quint8(data[1])).mid(2).contains(char(authenticate ? 2 : 0)));
                step = authenticate ? 1 : 2;
                client->write(QByteArray::fromHex(authenticate ? "0502" : "0500"));
                return;
            }
            if (step == 1) {
                const auto expected =
                    QByteArray::fromHex("0104") + "echo" + char(torPassword().size()) + torPassword();
                if (data.size() < expected.size())
                    return;
                QCOMPARE(client->read(expected.size()), expected);
                step = 2;
                client->write(QByteArray::fromHex("0100"));
                return;
            }
            if (data.size() < 5)
                return;
            QCOMPARE(data.first(4), QByteArray::fromHex("05010003"));
            const auto size = quint8(data[4]);
            if (data.size() < 7 + size)
                return;
            const auto request = client->read(7 + size);
            const auto port = qFromBigEndian<quint16>(request.constData() + 5 + size);
            targets << QString::fromLatin1(request.mid(5, size)) + ":" + QString::number(port);
            client->disconnect(this);
            if (tunnel) {
                client->write(QByteArray::fromHex("050000017f0000010000"));
                client->flush();
                tunnel(client);
            } else {
                auto response = QByteArray::fromHex("05000001000000000000");
                response[1] = failure;
                client->write(response);
                client->disconnectFromHost();
            }
        });
    }
};
} // namespace

class TorTest : public QObject {
    Q_OBJECT
private slots:

    void embeddedClientFailureAndStop() {
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        const auto data = dir.filePath("Tor state");
        QVERIFY(QDir().mkdir(data));
        // Force Arti initialization to fail before bootstrap or any network I/O.
        QFile obstacle(data + "/state");
        QVERIFY(obstacle.open(QIODevice::WriteOnly));
        obstacle.close();
        EmbeddedTor tor(data);
        QSignalSpy changes(&tor, &TorClient::changed);
        tor.start();
        QTRY_COMPARE(tor.progress(), -1);
        QCOMPARE(tor.issue(), ConnectionIssue::Storage);
        QCOMPARE(tor.retrySeconds(), 2);
        QCOMPARE(tor.port(), 0);
        QVERIFY(!(QFileInfo(data).permissions() & (QFile::ReadGroup | QFile::ReadOther)));
        QTRY_VERIFY_WITH_TIMEOUT(changes.size() >= 3, 5000); // automatic retry
        QCOMPARE(tor.progress(), -1);
        QCOMPARE(tor.issue(), ConnectionIssue::Storage);
        QCOMPARE(tor.retrySeconds(), 4);
        QCOMPARE(tor.port(), 0);
        tor.stop();
        tor.start();
        tor.stop();
        QCOMPARE(tor.progress(), 0);
        QCOMPARE(tor.issue(), ConnectionIssue::None);
        QCOMPARE(tor.retrySeconds(), 0);
        QCOMPARE(tor.port(), 0);
        QVERIFY(!tor.findChild<QProcess *>());
        for (auto *timer : tor.findChildren<QTimer *>())
            QVERIFY(!timer->isActive());
    }

    void rejectInvalidStateDirectory() {
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        const auto link = dir.filePath("link");
        QVERIFY(QFile::link(dir.path(), link));
        for (const auto &path : QStringList{link, "relative", "/"}) {
            EmbeddedTor tor(path);
            tor.start();
            QCOMPARE(tor.progress(), -1);
            QCOMPARE(tor.issue(), ConnectionIssue::Storage);
            QCOMPARE(tor.port(), 0);
            tor.stop();
        }
    }

    void idleRelays() {
        RelayPool pool;
        QSignalSpy log(&pool, &Transport::connectionEvent);
        QSignalSpy activity(&pool, &Transport::relayActivity);
        pool.setTorProxy(1);
        pool.sync({}, {});
        pool.sync({}, {});
        QCOMPARE(log.size(), 1);
        QCOMPARE(log.first().first().value<ConnectionEvent>().kind, ConnectionEvent::RelayIdle);
        QVERIFY(activity.isEmpty());
    }

    void relayFailureRecoveryAndSwitch() {
        // A direct connection would actually work here and would be observable.
        QWebSocketServer direct("direct", QWebSocketServer::NonSecureMode);
        QVERIFY(direct.listen(QHostAddress::LocalHost));
        const auto target = QStringLiteral("localhost:%1").arg(direct.serverPort());
        SocksServer socks;
        QVERIFY(socks.listen(QHostAddress::LocalHost));
        QWebSocketServer proxyRelay("via SOCKS", QWebSocketServer::NonSecureMode);
        RelayPool pool({"ws://" + target});
        QSignalSpy online(&pool, &Transport::online), ack(&pool, &Transport::accepted);
        QSignalSpy activity(&pool, &Transport::relayActivity);
        QList<ConnectionEvent> log;
        connect(&pool, &Transport::connectionEvent, this, [&](const auto &event) { log.append(event); });
        const auto tag = QString(32, 'a');
        const QJsonArray queue{QJsonObject{{"event", QJsonObject{{"id", "pending"}}}}};
        pool.setTorProxy(socks.serverPort());
        pool.sync({tag}, queue);
        QCOMPARE(activity.last(), QVariantList({1, false}));
        QCOMPARE(log.first().kind, ConnectionEvent::RelayStart);
        QCOMPARE(log.first().server, -1); // Never log non-Echo destinations.
        QTRY_COMPARE(socks.targets, QStringList{target});
        QTRY_COMPARE(log.size(), 2);
        QCOMPARE(log.last().kind, ConnectionEvent::RelayFailure);
        QCOMPARE(log.last().issue, ConnectionIssue::Refused);
        QVERIFY(log.last().retrySeconds >= 2 && log.last().retrySeconds <= 4);
        QCOMPARE(activity.last(), QVariantList({1, true}));
        QVERIFY(!direct.hasPendingConnections());
        QVERIFY(online.isEmpty());
        QVERIFY(ack.isEmpty());

        std::unique_ptr<QWebSocket> peer;
        QList<QJsonArray> received;
        connect(&proxyRelay, &QWebSocketServer::newConnection, this, [&] {
            peer.reset(proxyRelay.nextPendingConnection());
            connect(peer.get(), &QWebSocket::textMessageReceived, this,
                    [&](const QString &text) { received << QJsonDocument::fromJson(text.toUtf8()).array(); });
        });
        socks.tunnel = [&](QSslSocket *client) {
            proxyRelay.handleConnection(client);
        };
        // The built-in retry must recover without a manual reconnect.
        QTRY_COMPARE_WITH_TIMEOUT(received.size(), 2, 8000);
        QCOMPARE(activity.last(), QVariantList({1, false}));
        QCOMPARE(log.size(), 4);
        QCOMPARE(log[2].kind, ConnectionEvent::RelayStart);
        QCOMPARE(log[3].kind, ConnectionEvent::RelayConnected);
        QVERIFY(log[3].elapsedMs >= 0);
        QCOMPARE(online.last().first().toInt(), 1);
        QCOMPARE(received[0].first(), "REQ");
        QCOMPARE(received[1].first(), "EVENT");
        QCOMPARE(received[1].at(1)["id"], "pending");
        peer->sendTextMessage(R"(["OK","pending",true])");
        QTRY_COMPARE(ack.size(), 1);

        socks.close();
        peer->abort();
        QTRY_COMPARE(online.last().first().toInt(), 0);
        pool.reconnect();
        QTest::qWait(150);
        QVERIFY(!direct.hasPendingConnections());
        QCOMPARE(online.last().first().toInt(), 0);

        pool.setTorProxy(std::nullopt);
        QCOMPARE(activity.last(), QVariantList({0, false}));
        const auto logged = log.size();
        pool.sync({tag}, {});
        QTRY_VERIFY(direct.hasPendingConnections());
        std::unique_ptr<QWebSocket> clear(direct.nextPendingConnection());
        QTRY_COMPARE(online.last().first().toInt(), 1);
        QCOMPARE(log.size(), logged);
        QVERIFY(socks.listen(QHostAddress::LocalHost));
        socks.tunnel = {};
        pool.setTorProxy(socks.serverPort());
        pool.sync({tag}, queue);
        QTRY_COMPARE(clear->state(), QAbstractSocket::UnconnectedState);
        QTRY_COMPARE(socks.targets.size(), 3);
        QCOMPARE(online.last().first().toInt(), 0);
        QVERIFY(!direct.hasPendingConnections());
    }

    void chatNetworksOnWire() {
        QWebSocketServer direct("direct", QWebSocketServer::NonSecureMode);
        QWebSocketServer proxied("proxied", QWebSocketServer::NonSecureMode);
        QVERIFY(direct.listen(QHostAddress::LocalHost));
        SocksServer socks;
        QVERIFY(socks.listen(QHostAddress::LocalHost));
        socks.tunnel = [&](QSslSocket *client) {
            proxied.handleConnection(client);
        };
        QList<QJsonArray> clearFrames, torFrames;
        const auto capture = [&](QWebSocketServer &server, QList<QJsonArray> &frames) {
            connect(&server, &QWebSocketServer::newConnection, &server, [&] {
                auto *peer = server.nextPendingConnection();
                connect(peer, &QWebSocket::disconnected, peer, &QObject::deleteLater);
                connect(peer, &QWebSocket::textMessageReceived, peer, [&](const QString &data) {
                    frames.append(QJsonDocument::fromJson(data.toUtf8()).array());
                });
            });
        };
        capture(direct, clearFrames);
        capture(proxied, torFrames);
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        auto vault = std::make_unique<Vault>(dir.filePath("data"), dir.filePath("conf"));
        Account a;
        a.setProfile("Ada", {});
        const auto regular = a.createGroup("Garden", {});
        a.send(regular, "ordinary");
        a.preferences["torOnly"] = true;
        const auto hidden = a.createGroup("Readers", {});
        a.send(hidden, "through Tor");
        vault->save(a.serialize());
        vault->close();
        const auto target = QStringLiteral("localhost:%1").arg(direct.serverPort());
        auto pool = std::make_unique<RelayPool>(QStringList{"ws://" + target});
        auto stub = std::make_unique<TorStub>();
        auto *client = stub.get();
        client->immediate = false;
        Session session(std::move(vault), std::move(pool), nullptr, Session::Startup::Automatic,
                        std::move(stub));
        QSignalSpy errors(&session, &Session::failed);
        session.start();
        const auto check = [&](const QList<QJsonArray> &frames, const QString &id, int event) {
            QTRY_COMPARE(frames.size(), 2);
            const auto tag = a.chat(id).tag;
            QCOMPARE(frames[0].first(), "REQ");
            QCOMPARE(frames[0].size(), 3);
            QCOMPARE(frames[0].at(2)["#h"].toArray(), QJsonArray({tag, control::tag(tag)}));
            QCOMPARE(frames[1].first(), "EVENT");
            QCOMPARE(frames[1].at(1), a.outbox.at(event)["event"]);
        };
        const auto switchMode = [&](bool tor) {
            session.execute("pref", [tor](Account &account) {
                return perform(account, "pref", {{"key", "torOnly"}, {"value", tor}});
            });
        };
        client->report(100, socks.serverPort());
        check(torFrames, hidden, 1);
        QVERIFY(clearFrames.isEmpty());
        switchMode(false);
        check(clearFrames, regular, 0);
        QCOMPARE(torFrames.size(), 2);
        torFrames.clear();
        switchMode(true);
        client->report(100, socks.serverPort());
        check(torFrames, hidden, 1);
        QCOMPARE(clearFrames.size(), 2);
        QCOMPARE(socks.targets, QStringList({target, target}));
        QVERIFY(errors.isEmpty());
        session.stop();
    }

    void secureRelayUsesRemoteName() {
        SocksServer socks;
        socks.failure = 4;
        QVERIFY(socks.listen(QHostAddress::LocalHost));
        RelayPool pool({"wss://relay.invalid"});
        QSignalSpy online(&pool, &Transport::online);
        QSignalSpy log(&pool, &Transport::connectionEvent);
        pool.setTorProxy(socks.serverPort());
        pool.sync({QString(32, 'a')}, {});
        QTRY_COMPARE(socks.targets, QStringList{"relay.invalid:443"});
        QVERIFY(online.isEmpty());
        QTRY_COMPARE(log.size(), 2);
        QCOMPARE(log.last().first().value<ConnectionEvent>().issue, ConnectionIssue::HostUnavailable);
    }

    void encryptedRoundTrip() {
        // Trust this short-lived test certificate only in this process.
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        const auto keyPath = dir.filePath("key.pem"), certPath = dir.filePath("cert.pem");
        const auto host = QUrl(attachment::servers().first()).host();
        QProcess openssl;
        openssl.start("openssl", {"req", "-x509", "-newkey", "rsa:2048", "-noenc", "-days", "1", "-keyout",
                                  keyPath, "-out", certPath, "-subj", "/CN=relay.invalid", "-addext",
                                  "subjectAltName=DNS:relay.invalid,DNS:" + host});
        QVERIFY(openssl.waitForFinished());
        QCOMPARE(openssl.exitCode(), 0);
        const auto certs = QSslCertificate::fromPath(certPath);
        QCOMPARE(certs.size(), 1);
        QFile file(keyPath);
        QVERIFY(file.open(QIODevice::ReadOnly));
        const QSslKey key(&file, QSsl::Rsa);
        QVERIFY(!key.isNull());
        const auto previous = QSslConfiguration::defaultConfiguration();
        const auto restore = qScopeGuard([&] { QSslConfiguration::setDefaultConfiguration(previous); });
        auto config = previous;
        config.setCaCertificates(certs);
        QSslConfiguration::setDefaultConfiguration(config);

        SocksServer socks, fallback;
        fallback.authenticate = false;
        QVERIFY(socks.listen(QHostAddress::LocalHost));
        QVERIFY(fallback.listen(QHostAddress::LocalHost));
        const auto savedProxy = QNetworkProxy::applicationProxy();
        const auto restoreProxy = qScopeGuard([&] { QNetworkProxy::setApplicationProxy(savedProxy); });
        QNetworkProxy::setApplicationProxy({QNetworkProxy::Socks5Proxy, "127.0.0.1", fallback.serverPort()});
        QWebSocketServer webSocket("secure", QWebSocketServer::SecureMode);
        const QByteArray clear = "a private attachment";
        QByteArray stored;
        QStringList requests;
        QPointer<QSslSocket> lastHttp;
        socks.tunnel = [&](QSslSocket *client) {
            client->setLocalCertificate(certs.first());
            client->setPrivateKey(key);
            if (socks.targets.last() == "relay.invalid:443") {
                connect(client, &QSslSocket::encrypted, &webSocket,
                        [&, client] { webSocket.handleConnection(client); });
            } else {
                connect(client, &QSslSocket::readyRead, client, [&, client] {
                    lastHttp = client;
                    const auto data = client->peek(8192);
                    const auto end = data.indexOf("\r\n\r\n");
                    if (end < 0)
                        return;
                    const bool put = data.startsWith("PUT ");
                    const auto length = put ? clear.size() + 16 : 0;
                    if (data.size() < end + 4 + length)
                        return;
                    requests << QString::fromLatin1(data.first(data.indexOf("\r\n")));
                    client->read(end + 4);
                    if (put)
                        stored = client->read(length);
                    const auto response = put ? QByteArray("{}") : stored;
                    client->write("HTTP/1.1 200 OK\r\nContent-Length: " +
                                  QByteArray::number(response.size()) + "\r\n\r\n" + response);
                });
            }
            client->startServerEncryption();
        };

        RelayPool pool({"wss://relay.invalid"});
        QSignalSpy online(&pool, &Transport::online);
        pool.setTorProxy(socks.serverPort());
        pool.sync({QString(32, 'b')}, {});
        QTRY_VERIFY(!online.isEmpty());
        QCOMPARE(online.last().first().toInt(), 1);
        QVERIFY(webSocket.hasPendingConnections());
        std::unique_ptr<QWebSocket> peer(webSocket.nextPendingConnection());

        Blossom store;
        QList<ConnectionEvent> log;
        connect(&store, &BlobStore::connectionEvent, this, [&](const auto &event) { log.append(event); });
        store.setTorProxy(socks.serverPort());
        QJsonObject info;
        store.upload(clear, {}, [&](const auto &result) { info = result; });
        QTRY_VERIFY(attachment::valid(info));
        QVERIFY(!stored.contains(clear));
        QCOMPARE(attachment::unpack(info, stored), clear);
        QByteArray downloaded;
        store.download(info, [&](const auto &data) { downloaded = data; });
        QTRY_COMPARE(downloaded, clear);
        QCOMPARE(log.size(), 4);
        QCOMPARE(log[0].kind, ConnectionEvent::Upload);
        QCOMPARE(log[1].kind, ConnectionEvent::FileComplete);
        QCOMPARE(log[2].kind, ConnectionEvent::Download);
        QCOMPARE(log[3].kind, ConnectionEvent::FileComplete);
        QCOMPARE(log[3].httpStatus, 200);
        QCOMPARE(log[3].server, 0);
        QVERIFY(log[3].elapsedMs >= 0);
        QCOMPARE(requests,
                 QStringList({"PUT /upload HTTP/1.1", "GET /" + info["x"].toString() + " HTTP/1.1"}));
        QCOMPARE(socks.targets.first(), "relay.invalid:443");
        QVERIFY(socks.targets.contains(host + ":443"));
        QVERIFY(fallback.targets.isEmpty());
        store.setTorProxy(std::nullopt);
        QTRY_VERIFY(!lastHttp || lastHttp->state() == QAbstractSocket::UnconnectedState);
        pool.stop();
    }

    void httpsRetriesStayOnTor() {
        SocksServer socks, fallback;
        fallback.authenticate = false;
        QVERIFY(socks.listen(QHostAddress::LocalHost));
        QVERIFY(fallback.listen(QHostAddress::LocalHost));
        const auto saved = QNetworkProxy::applicationProxy();
        const auto restore = qScopeGuard([&] { QNetworkProxy::setApplicationProxy(saved); });
        QNetworkProxy::setApplicationProxy({QNetworkProxy::Socks5Proxy, "127.0.0.1", fallback.serverPort()});

        Blossom store;
        QList<ConnectionEvent> log;
        connect(&store, &BlobStore::connectionEvent, this, [&](const auto &event) { log.append(event); });
        store.setTorProxy(socks.serverPort());
        QStringList hosts;
        for (const auto &server : attachment::servers())
            hosts << QUrl(server).host() + ":443";
        bool uploaded = false, downloaded = false;
        store.upload("example", {}, [&](const auto &result) {
            QVERIFY(result.isEmpty());
            uploaded = true;
        });
        QTRY_VERIFY(uploaded);
        QCOMPARE(socks.targets, hosts);
        QCOMPARE(log.size(), 2 * hosts.size());
        for (int i = 0; i < hosts.size(); ++i) {
            QCOMPARE(log[2 * i].server, i);
            QCOMPARE(log[2 * i + 1].kind, ConnectionEvent::FileFailure);
            QCOMPARE(log[2 * i + 1].issue, ConnectionIssue::Refused);
        }
        socks.targets.clear();
        store.download(attachment::pack("example", {}).info, [&](const QByteArray &result) {
            QVERIFY(result.isNull());
            downloaded = true;
        });
        QTRY_VERIFY(downloaded);
        QCOMPARE(socks.targets, hosts);

        OperatorLookup directory;
        directory.setTorProxy(socks.serverPort());
        bool done = false;
        directory.fetch("operator.invalid", [&](const auto &) { done = true; });
        QTRY_VERIFY(done);
        QCOMPARE(socks.targets.last(), "operator.invalid:443");
        QVERIFY(fallback.targets.isEmpty());

        // Cancel in flight, including the automatic second-server attempt.
        socks.tunnel = [](QSslSocket *) {
        };
        socks.targets.clear();
        store.upload("stale", {}, [](const auto &) { QFAIL("superseded upload completed"); });
        QTRY_COMPARE(socks.targets.size(), 1);
        store.setTorProxy(std::nullopt);
        const auto logged = log.size();
        store.upload("new", {}, [&](const auto &) { uploaded = false; });
        QTRY_VERIFY(!uploaded);
        QCOMPARE(fallback.targets, hosts);
        QCOMPARE(socks.targets.size(), 1);
        QCOMPARE(log.size(), logged);
    }
};

QTEST_GUILESS_MAIN(TorTest)
#include "tor_tests.moc"
