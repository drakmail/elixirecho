#include <QGuiApplication>
#include <QIcon>
#include <QKeySequence>
#include <QQmlApplicationEngine>
#include <QQmlContext>
#include <QQuickStyle>
#include <QQuickWindow>
#include <QTimer>
#include <QUrl>

#include <QCommandLineParser>
#include <QDir>
#include <QFontDatabase>
#include <QLockFile>
#include <QStandardPaths>
#include <QTemporaryDir>
#include "infrastructure/portalfilepicker.h"
#include "infrastructure/portallocation.h"
#include "infrastructure/relays.h"
#include "infrastructure/embeddedtor.h"
#include "infrastructure/vault.h"
#include "infrastructure/blossom.h"
#include "infrastructure/callmedia.h"
#include "infrastructure/notifications.h"
#include "infrastructure/operatorlookup.h"
#include "presentation/backend.h"
#include "presentation/look.h"
#include "theme.h"
#include "translator.h"

int main(int argc, char *argv[]) {
    for (int i = 1; i < argc; ++i)
        if (QByteArrayView(argv[i]) == "--help" || QByteArrayView(argv[i]) == "--version" ||
            QByteArrayView(argv[i]) == "-h" || QByteArrayView(argv[i]) == "-v")
            qputenv("QT_QPA_PLATFORM", "offscreen");
    if (qEnvironmentVariable("QT_QPA_PLATFORM") == "offscreen" &&
        !qEnvironmentVariableIsEmpty("OMARCHY_LOOK_SCREENSHOT"))
        qputenv("QT_QUICK_BACKEND", "software");
    QGuiApplication app(argc, argv);
    app.setApplicationName("echolinux");
    app.setApplicationVersion("0.1.0");

    // Matches the window to echolinux.desktop, so the compositor (Wayland app_id)
    // and the launcher pick up the installed icon. The compiled-in copy covers
    // a run from build/, and needs qt6-svg's icon engine.
    app.setDesktopFileName("echolinux");
    app.setWindowIcon(QIcon::fromTheme("echolinux", QIcon(":/echolinux.svg")));

    QQuickStyle::setStyle("Material");

    // Installed before anything is translated, and every qsTr() binding is
    // re-evaluated when the Omarchy language changes.
    Translator translator;
    app.installTranslator(&translator);

    QCommandLineParser arguments;
    arguments.setApplicationDescription(QObject::tr("Echo encrypted messenger"));
    arguments.addHelpOption();
    arguments.addVersionOption();
    arguments.addOption({"offline", QObject::tr("Do not connect to relays.")});
    arguments.addOption({"tor-only", QObject::tr("Use the built-in Tor client for this session.")});
    arguments.process(app);
    const bool capturing = !qEnvironmentVariableIsEmpty("OMARCHY_LOOK_SCREENSHOT");
    std::unique_ptr<QTemporaryDir> isolated;
    auto data = QStandardPaths::writableLocation(QStandardPaths::AppDataLocation);
    auto config = QStandardPaths::writableLocation(QStandardPaths::AppConfigLocation);
    if (capturing) {
        isolated = std::make_unique<QTemporaryDir>();
        if (!isolated->isValid())
            return 1;
        data = isolated->filePath("data");
        config = isolated->filePath("config");
    }
    if (!QDir().mkpath(data))
        return 1;
    QLockFile lock(data + "/session.lock");
    lock.setStaleLockTime(0);
    if (!lock.tryLock()) {
        qWarning().noquote() << QObject::tr("This Echo profile is already open or inaccessible.");
        return 1;
    }
    QFontDatabase::addApplicationFont(":/assets/figtree-latin.ttf");
    Theme theme;
    Look look(&theme);
    PortalFilePicker files;
    auto store = std::make_unique<echo::Vault>(data, config);
    const bool offline = capturing || arguments.isSet("offline");
    auto pool =
        offline ? std::make_unique<echo::RelayPool>(QStringList{}) : std::make_unique<echo::RelayPool>();
    using Startup = echo::Session::Startup;
    const auto startup = arguments.isSet("tor-only") ? Startup::TorOnly
                         : offline                   ? Startup::Automatic
                                                     : Startup::Interactive;
    auto tor = offline ? nullptr : std::make_unique<echo::EmbeddedTor>(data + "/tor");
    Backend backend(std::make_unique<echo::Session>(std::move(store), std::move(pool),
                                                    offline ? nullptr : std::make_unique<echo::Blossom>(),
                                                    startup, std::move(tor)),
                    &files, offline ? nullptr : std::make_unique<echo::DesktopCalls>(),
                    offline ? nullptr : std::make_unique<echo::PortalLocation>(),
                    offline ? nullptr : std::make_unique<echo::OperatorLookup>());
    QObject::connect(&backend, &Backend::appearance, &look, &Look::update);

    QQmlApplicationEngine engine;
    QObject::connect(&translator, &Translator::changed, &engine, &QQmlEngine::retranslate);
    QObject::connect(&translator, &Translator::changed, backend.torLog(), &TorLog::retranslate);
    engine.rootContext()->setContextProperty("translator", &translator);
    engine.rootContext()->setContextProperty("theme", &theme);
    engine.rootContext()->setContextProperty("backend", &backend);
    engine.addImageProvider("echo", new EchoImages);
    engine.rootContext()->setContextProperty("look", &look);
    engine.load(QUrl("qrc:/Main.qml"));
    if (engine.rootObjects().isEmpty())
        return 1;

    std::unique_ptr<echo::Notifications> notices;
    if (!offline) {
        notices = std::make_unique<echo::Notifications>();
        auto *window = qobject_cast<QQuickWindow *>(engine.rootObjects().constFirst());
        auto *alerts = notices.get();
        QObject::connect(alerts, &echo::Notifications::opened, &backend, &Backend::notificationOpened);
        QObject::connect(
            &backend, &Backend::notify, alerts,
            [&backend, window, alerts](const QString &id, const QString &name, const QString &text) {
                if (backend.locked() || (window && window->isActive() &&
                                         (backend.calls()->active() ||
                                          (id == backend.selected() && window->property("page") == "chat" &&
                                           window->property("dialog").toString().isEmpty()))))
                    return;
                alerts->show(id, name, text);
            });
        QObject::connect(&backend, &Backend::changed, alerts, [&backend, alerts, window] {
            if (backend.locked() ||
                !backend.profile().value("preferences").toMap().value("notifications", true).toBool())
                alerts->clear();
            else if (window && window->isActive() && !backend.chat().value("unread").toInt())
                alerts->dismiss(backend.selected());
        });
    }
    backend.start();

    // `omarchy agent look app` runs the app offscreen with these set, to see
    // the window without a display: size it to OMARCHY_LOOK_SIZE when given,
    // press the keys in OMARCHY_LOOK_KEYS through the window's Shortcuts,
    // save it once it has settled, and quit.
    if (const QString shot = qEnvironmentVariable("OMARCHY_LOOK_SCREENSHOT"); !shot.isEmpty()) {
        const QStringList size = qEnvironmentVariable("OMARCHY_LOOK_SIZE").split('x');
        if (auto *window = qobject_cast<QQuickWindow *>(engine.rootObjects().constFirst());
            window && size.size() == 2)
            window->resize(size[0].toInt(), size[1].toInt());
        const QStringList keys = qEnvironmentVariable("OMARCHY_LOOK_KEYS").split(' ', Qt::SkipEmptyParts);
        for (int i = 0; i < keys.size(); ++i) {
            QTimer::singleShot(800 + i * 300, &app, [&engine, key = QKeySequence(keys[i])] {
                for (QObject *shortcut : engine.rootObjects().constFirst()->findChildren<QObject *>()) {
                    if (qstrcmp(shortcut->metaObject()->className(), "QQuickShortcut") == 0 &&
                        shortcut->property("enabled").toBool() &&
                        QKeySequence(shortcut->property("sequence").toString()) == key) {
                        QMetaObject::invokeMethod(shortcut, "activated");
                        break;
                    }
                }
            });
        }
        const int delay = qEnvironmentVariableIsSet("OMARCHY_LOOK_DELAY_MS")
                              ? qEnvironmentVariableIntValue("OMARCHY_LOOK_DELAY_MS")
                              : 1500;
        QTimer::singleShot(800 + keys.size() * 300 + delay, &app, [&engine, shot] {
            if (auto *window = qobject_cast<QQuickWindow *>(engine.rootObjects().constFirst()))
                window->grabWindow().save(shot);
            QCoreApplication::quit();
        });
    }

    return app.exec();
}
