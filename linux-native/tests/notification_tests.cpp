#include "infrastructure/notifications.h"
#include "infrastructure/portallocation.h"
#include <QDBusConnection>
#include <QDBusMessage>
#include <QtTest>

// CTest runs this on a fresh dbus-run-session bus, never on the desktop.
class Daemon final : public QObject {
    Q_OBJECT
    Q_CLASSINFO("D-Bus Interface", "org.freedesktop.Notifications")
public:
    QString preview;
    uint closed = 0;
    int messages = 0;
public slots:

    uint Notify(QString, uint, QString, QString, QString body, QStringList, QVariantMap, int) {
        preview = body;
        ++messages;
        return 77;
    }

    void CloseNotification(uint id) {
        closed = id;
        emit NotificationClosed(id, 3);
    }

signals:
    void ActionInvoked(uint id, QString name);
    void NotificationClosed(uint id, uint reason);
};

class LocationPortal final : public QObject {
    Q_OBJECT
    Q_CLASSINFO("D-Bus Interface", "org.freedesktop.portal.Location")
public:
    QDBusObjectPath session{"/org/freedesktop/portal/desktop/session/mock/echo"};
    QString request;
    int starts = 0;

    void respond(uint status) {
        auto response = QDBusMessage::createSignal(request, "org.freedesktop.portal.Request", "Response");
        response << status << QVariantMap{};
        QVERIFY(QDBusConnection::sessionBus().send(response));
    }

    void fix() {
        emit LocationUpdated(session, {{"Latitude", 12.3456789}, {"Longitude", -1.022}, {"Accuracy", 15.1}});
    }

public slots:

    QDBusObjectPath CreateSession(QVariantMap) { return session; }

    QDBusObjectPath Start(QDBusObjectPath, QString, QVariantMap options) {
        auto sender = QDBusConnection::sessionBus().baseService().mid(1).replace('.', '_');
        request =
            "/org/freedesktop/portal/desktop/request/" + sender + "/" + options["handle_token"].toString();
        ++starts;
        fix();
        return QDBusObjectPath(request);
    }

signals:
    void LocationUpdated(QDBusObjectPath session, QVariantMap point);
};

class NotificationsTest : public QObject {
    Q_OBJECT
private slots:

    void location() {
        QVERIFY(qEnvironmentVariableIsSet("ECHO_TEST_PRIVATE_BUS"));
        auto bus = QDBusConnection::sessionBus();
        LocationPortal portal;
        QVERIFY(bus.registerService("org.freedesktop.portal.Desktop"));
        QVERIFY(bus.registerObject("/org/freedesktop/portal/desktop", &portal,
                                   QDBusConnection::ExportAllSlots | QDBusConnection::ExportAllSignals));
        echo::Location location(std::make_unique<echo::PortalLocation>());
        QSignalSpy sent(&location, &echo::Location::transmit),
            failed(&location, &echo::Location::unavailable);
        QCOMPARE(portal.starts, 0);
        location.locate();
        QTRY_COMPARE(portal.starts, 1);
        QTest::qWait(50);
        QVERIFY(location.waiting() && location.point().isEmpty());
        portal.respond(1);
        QTRY_COMPARE(failed.size(), 1);
        QVERIFY(!location.waiting() && location.point().isEmpty());
        location.locate();
        QTRY_COMPARE(portal.starts, 2);
        portal.respond(0);
        QTRY_COMPARE(location.point().value("lat").toDouble(), 12.345679);
        QCOMPARE(location.point().value("acc").toInt(), 15);
        QVERIFY(sent.isEmpty());
        location.sendPoint("chat", 900);
        QCOMPARE(sent.size(), 1);
        QCOMPARE(sent.first()[1].toMap()["chat"].toString(), "chat");
        location.sent("test-message");
        QCOMPARE(location.sharing(), "chat");
        portal.fix();
        location.stop();
        QCOMPARE(sent.size(), 2);
        QVERIFY(sent.last()[1].toMap()["value"].toMap()["stop"].toBool());
        QVERIFY(location.sharing().isEmpty() && location.point().isEmpty());
        portal.fix();
        QTest::qWait(50);
        QCOMPARE(sent.size(), 2);
        QVERIFY(location.point().isEmpty());
        location.locate();
        QTRY_COMPARE(portal.starts, 3);
        location.cancel();
        portal.respond(0);
        portal.fix();
        QTest::qWait(50);
        QVERIFY(location.point().isEmpty());
        QVERIFY(!location.waiting());
    }

    void activation() {
        QVERIFY(qEnvironmentVariableIsSet("ECHO_TEST_PRIVATE_BUS"));
        Daemon daemon;
        auto bus = QDBusConnection::sessionBus();
        QVERIFY(bus.registerService("org.freedesktop.Notifications"));
        QVERIFY(bus.registerObject("/org/freedesktop/Notifications", &daemon,
                                   QDBusConnection::ExportAllSlots | QDBusConnection::ExportAllSignals));
        echo::Notifications notices;
        QSignalSpy opened(&notices, &echo::Notifications::opened);
        notices.show("abc", "Someone", {});
        QTRY_COMPARE(daemon.messages, 1);
        QCOMPARE(daemon.preview, "New message");
        QTest::qWait(60);
        emit daemon.ActionInvoked(77, "default");
        QTRY_COMPARE(opened.size(), 1);
        QCOMPARE(opened.first().first().toString(), "abc");
        QTRY_COMPARE(daemon.closed, 77u);
        daemon.closed = 0;
        notices.show("xyz", "Ada", "<b>Hello</b>");
        QTRY_COMPARE(daemon.messages, 2);
        QCOMPARE(daemon.preview, "&lt;b&gt;Hello&lt;/b&gt;");
        notices.clear();
        QTRY_COMPARE(daemon.closed, 77u);
    }
};

QTEST_GUILESS_MAIN(NotificationsTest)
#include "notification_tests.moc"
