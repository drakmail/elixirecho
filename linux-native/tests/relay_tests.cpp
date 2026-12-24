#include "infrastructure/relays.h"
#include "protocol/nostr.h"
#include <QJsonDocument>
#include <QWebSocket>
#include <QWebSocketServer>
#include <QtTest>

using namespace echo;

class RelayTest : public QObject {
    Q_OBJECT
private slots:

    // Linking a device depends on this: its Welcomes are requested only after
    // confirmation.
    void newTagReturnsEventsStoredEarlier() {
        const QString old(32, 'a'), added(32, 'b');
        const auto time = QDateTime::currentSecsSinceEpoch() - 3 * 86400;
        QWebSocketServer server("relay", QWebSocketServer::NonSecureMode);
        QVERIFY(server.listen(QHostAddress::LocalHost));
        connect(&server, &QWebSocketServer::newConnection, this, [&] {
            auto *socket = server.nextPendingConnection();
            socket->setParent(&server);
            connect(socket, &QWebSocket::textMessageReceived, socket, [&, socket](const QString &text) {
                const auto message = QJsonDocument::fromJson(text.toUtf8()).array();
                const auto filter = message.at(2);
                if (message.at(0) != "REQ" || filter["since"].toInteger() > time)
                    return;
                for (const auto tag : filter["#h"].toArray()) {
                    const QJsonObject event{{"tags", QJsonArray{QJsonArray{"h", tag}}}, {"created_at", time}};
                    const QJsonArray reply{"EVENT", message.at(1), event};
                    socket->sendTextMessage(QString::fromUtf8(QJsonDocument(reply).toJson()));
                }
            });
        });
        RelayPool pool({QStringLiteral("ws://127.0.0.1:%1").arg(server.serverPort())});
        QStringList received;
        connect(&pool, &Transport::received, this,
                [&](const QJsonObject &event) { received.append(nostr::destination(event)); });
        pool.sync({old}, {});
        QTRY_COMPARE(received, QStringList{old});
        pool.sync({old, added}, {});
        QTRY_COMPARE(received, (QStringList{old, old, added}));
        pool.stop();
    }

    void missingEventsAreRequestedOnceInSmallOrderedBatches() {
        const auto tag = QString(32, 'a');
        QStringList ids;
        QMap<QString, QJsonObject> stored;
        for (int i = 0; i < 25; ++i) {
            const auto event = nostr::packet(tag, QByteArray::number(i));
            ids.append(event["id"].toString());
            stored.insert(ids.last(), event);
        }
        // The relay lost one of the events and sends one that nobody wants.
        const auto lost = ids.at(3);
        stored.remove(lost);
        const auto unwanted = nostr::packet(tag, "unwanted");
        QStringList requested, closed;
        QList<qsizetype> sizes;
        QWebSocketServer server("relay", QWebSocketServer::NonSecureMode);
        QVERIFY(server.listen(QHostAddress::LocalHost));
        connect(&server, &QWebSocketServer::newConnection, this, [&] {
            auto *socket = server.nextPendingConnection();
            socket->setParent(&server);
            connect(socket, &QWebSocket::textMessageReceived, socket, [&, socket](const QString &text) {
                const auto send = [&](const QJsonArray &message) {
                    socket->sendTextMessage(QString::fromUtf8(QJsonDocument(message).toJson()));
                };
                const auto message = QJsonDocument::fromJson(text.toUtf8()).array();
                const auto name = message.at(1);
                if (message.at(0) == "CLOSE")
                    closed.append(name.toString());
                if (message.at(0) != "REQ")
                    return;
                const auto wanted = message.at(2)["ids"].toArray();
                if (!wanted.isEmpty()) {
                    sizes.append(wanted.size());
                    send({"EVENT", name, unwanted});
                }
                for (const auto id : wanted) {
                    requested.append(id.toString());
                    if (stored.contains(requested.last()))
                        send({"EVENT", name, stored.value(requested.last())});
                }
                send({"EOSE", name});
            });
        });
        RelayPool pool({QStringLiteral("ws://127.0.0.1:%1").arg(server.serverPort())});
        QStringList received;
        connect(&pool, &Transport::received, this,
                [&](const QJsonObject &event) { received.append(event["id"].toString()); });
        QSignalSpy online(&pool, &Transport::online);
        pool.sync({tag}, {});
        QTRY_VERIFY(!online.isEmpty());
        // Every sync passes the whole list again.
        for (int i = 0; i < 3; ++i)
            pool.recover(ids);
        QTRY_COMPARE(closed.size(), 3);
        pool.recover(ids);
        QTest::qWait(100);
        QCOMPARE(requested, ids);
        QCOMPARE(sizes, (QList<qsizetype>{10, 10, 5}));
        auto expected = ids;
        expected.removeOne(lost);
        QCOMPARE(received, expected);
        // A new connection may reach a relay that has the event by now.
        requested.clear();
        pool.reconnect();
        QTRY_COMPARE(online.size(), 3);
        pool.recover({lost});
        QTRY_COMPARE(requested, QStringList{lost});
        pool.stop();
    }
};
QTEST_GUILESS_MAIN(RelayTest)
#include "relay_tests.moc"
