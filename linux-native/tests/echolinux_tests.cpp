#include <QDir>
#include <QFile>
#include <QJsonDocument>
#include <QJsonObject>
#include <QLocalServer>
#include <QLocalSocket>
#include <QQmlApplicationEngine>
#include <QQmlContext>
#include <QQuickItem>
#include <QQuickStyle>
#include <QQuickWindow>
#include <QRegularExpression>
#include <QTemporaryDir>
#include <QtTest>
#include <QtTest/qtestwheel.h>

#include <QFontDatabase>
#include "presentation/backend.h"
#include "presentation/look.h"
#include "infrastructure/vault.h"
#include "infrastructure/relays.h"
#include "protocol/crypto.h"
#include "theme.h"
#include "translator.h"
#include "sample.h"
#include "callstub.h"
#include "torstub.h"

namespace {

class DirectoryStub : public echo::BotDirectory {
public:
    QStringList requests;
    Response respond;
    std::optional<quint16> torPort;

    void setTorProxy(std::optional<quint16> port) override {
        cancel();
        torPort = port;
    }

    void fetch(const QString &domain, Response done) override {
        requests.append(domain);
        respond = std::move(done);
    }

    void cancel() override { respond = {}; }
};

bool write(const QString &path, const QByteArray &contents) {
    QFile file(path);
    return file.open(QIODevice::WriteOnly) && file.write(contents) == contents.size();
}

int lines(const QString &path) {
    QFile file(path);
    return file.open(QIODevice::ReadOnly) ? file.readAll().count('\n') : 0;
}

// The window's item with this objectName. What a Repeater, ListView or Loader
// makes isn't a QObject child of the window, so findChild never finds it; walk
// the items instead. Popups aren't items: find those with findChild.
QQuickItem *item(QQuickItem *from, const QString &name) {
    for (auto *child : from->childItems()) {
        if (child->objectName() == name)
            return child;
        if (auto *found = item(child, name))
            return found;
    }
    return nullptr;
}

// A hyprctl that answers with response.json beside it and counts its calls.
// Counts a call after answering it. Whoever sees the count can then change the response.
QString fakeHyprctl(const QString &directory) {
    const QString command = directory + "/hyprctl";
    write(command, "#!/bin/bash\ncat '" + directory.toUtf8() + "/response.json'\necho >> '" +
                       directory.toUtf8() + "/calls'\n");
    QFile::setPermissions(command, QFile::ReadOwner | QFile::WriteOwner | QFile::ExeOwner);
    return command;
}

QJsonObject readCatalog(const QString &path) {
    QFile file(path);
    return file.open(QIODevice::ReadOnly) ? QJsonDocument::fromJson(file.readAll()).object() : QJsonObject();
}

// The placeholders in a text, sorted: %1 to %99, and the count (%n, %Ln).
QStringList placeholders(const QString &text) {
    static const QRegularExpression placeholder("%L?(?:[1-9][0-9]?|n)");
    QStringList found;
    for (auto it = placeholder.globalMatch(text); it.hasNext();)
        found << it.next().captured();
    found.sort();
    return found;
}

// Every text the sources hand to qsTr() or tr(), and whether a call passes it
// a count. It walks the code a token at a time, so a string never hides a
// comment or the other way round, C++'s adjacent literals join, and QML's
// single quotes count. A text that isn't a literal can't be in a catalog.
QMap<QString, bool> translatables(const QString &folder, QStringList *problems) {
    QMap<QString, bool> found;
    for (const auto &sub : QDir(folder).entryInfoList(QDir::Dirs | QDir::NoDotAndDotDot))
        found.insert(translatables(sub.filePath(), problems));
    for (const QFileInfo &info : QDir(folder).entryInfoList({"*.qml", "*.js", "*.cpp", "*.h"}, QDir::Files)) {
        QFile file(info.filePath());
        if (!file.open(QIODevice::ReadOnly))
            continue;
        const QString code = QString::fromUtf8(file.readAll());
        qsizetype i = 0;
        auto literal = [&](QString *text) {
            const QChar quote = code[i++];
            for (; i < code.size() && code[i] != quote; ++i) {
                if (code[i] == '\\' && i + 1 < code.size()) {
                    const QChar escaped = code[++i];
                    const int digits = escaped == 'u' ? 4 : escaped == 'x' ? 2 : 0;
                    bool hex = false;
                    const ushort unit = code.mid(i + 1, digits).toUShort(&hex, 16);
                    if (digits && hex) {
                        *text += QChar(unit);
                        i += digits;
                    } else {
                        *text += escaped == 'n' ? QChar('\n') : escaped == 't' ? QChar('\t') : escaped;
                    }
                } else {
                    *text += code[i];
                }
            }
            ++i;
        };
        auto skipSpace = [&] {
            while (i < code.size() && code[i].isSpace())
                ++i;
        };
        while (i < code.size()) {
            const QChar c = code[i];
            if (code.mid(i, 2) == "//") {
                i = code.indexOf('\n', i);
                if (i < 0)
                    break;
            } else if (code.mid(i, 2) == "/*") {
                i = code.indexOf("*/", i + 2);
                if (i < 0)
                    break;
                i += 2;
            } else if (code.mid(i, 2) == "R\"") {
                // A C++ raw string may contain quotes, e.g. a URL pattern.
                const auto open = code.indexOf('(', i + 2);
                if (open < 0 || open - i > 18)
                    break;
                const auto end = ')' + code.mid(i + 2, open - i - 2) + '"';
                i = code.indexOf(end, open + 1);
                if (i < 0)
                    break;
                i += end.size();
            } else if (c == '"' || c == '\'') {
                QString skipped;
                literal(&skipped);
            } else if (c.isLetter() || c == '_') {
                const qsizetype start = i;
                while (i < code.size() && (code[i].isLetterOrNumber() || code[i] == '_'))
                    ++i;
                const QString word = code.mid(start, i - start);
                skipSpace();
                if ((word != "qsTr" && word != "tr") || i >= code.size() || code[i] != '(')
                    continue;
                ++i;
                skipSpace();
                if (i >= code.size() || (code[i] != '"' && code[i] != '\'')) {
                    *problems << info.fileName() + ": not a literal: " + code.mid(start, 40);
                    continue;
                }
                QString text;
                do {
                    literal(&text);
                    skipSpace();
                } while (i < code.size() && code[i] == '"');
                // The arguments after the text, to the call's closing parenthesis.
                int depth = 0, commas = 0;
                while (i < code.size()) {
                    const QChar d = code[i];
                    if (d == '"' || d == '\'') {
                        QString skipped;
                        literal(&skipped);
                        continue;
                    }
                    if (d == '(' || d == '[' || d == '{')
                        ++depth;
                    else if ((d == ')' || d == ']' || d == '}') && depth-- == 0)
                        break;
                    else if (d == ',' && depth == 0)
                        ++commas;
                    ++i;
                }
                found[text] = found.value(text) || commas >= 2;
            } else {
                ++i;
            }
        }
    }
    return found;
}

} // namespace

class EchoTests : public QObject {
    Q_OBJECT

private slots:

    void initTestCase() {
        QQuickStyle::setStyle("Material");
        QVERIFY(QFontDatabase::addApplicationFont(":/assets/figtree-latin.ttf") >= 0);
    }

    void attachmentPlayback() {
        // Two seconds of 32x24 solid blue VP8. No camera or audio device.
        QFile clip(QFINDTESTDATA("fixtures/blue.webm"));
        QVERIFY(clip.open(QIODevice::ReadOnly));
        Media player;
        QVideoSink sink;
        QSignalSpy errors(&player, &Media::error);
        player.display(&sink);
        player.show(clip.readAll(), "video/webm");
        QTRY_VERIFY(player.loaded());
        QTRY_VERIFY(sink.videoFrame().isValid());
        QCOMPARE(sink.videoFrame().size(), QSize(32, 24));
        QVERIFY(player.length() >= 1900);
        player.toggle();
        QTRY_VERIFY(!player.playing());
        player.seek(800);
        QTRY_VERIFY(player.elapsed() >= 700);
        player.toggle();
        QTRY_VERIFY(player.playing());
        player.stop();
        QVERIFY(!player.loaded());
        QVERIFY(!sink.videoFrame().isValid());
        QCOMPARE(player.elapsed(), 0);
        QCOMPARE(errors.count(), 0);
        player.show("invalid file", "video/webm");
        QCOMPARE(errors.count(), 1);
        QVERIFY(!player.loaded());
    }

    void postPhotosRemoveMetadata() {
        QImage image(2412, 1206, QImage::Format_RGB32);
        image.fill(QColor("#ce6250"));
        image.setText("Comment", "Do not include this");
        const auto bytes = Media::postPhoto(image);
        QVERIFY(!bytes.isEmpty());
        QVERIFY(!bytes.contains("Do not include this"));
        const auto output = QImage::fromData(bytes, "JPEG");
        QCOMPARE(output.size(), QSize(1600, 800));
        QVERIFY(output.textKeys().isEmpty());
        QVERIFY(Media::postPhoto({}).isEmpty());
    }

    void timelineKeepsUnaffectedRows() {
        Messages model;
        QAbstractItemModelTester check(&model, QAbstractItemModelTester::FailureReportingMode::QtTest);
        const QJsonObject first{{"uid", "a"}, {"text", "first"}};
        const QJsonObject temporary{{"uid", "b"}, {"text", "temporary"}, {"expiresIn", 60}};
        const QJsonObject response{{"uid", "c"}, {"reply", "b"}, {"text", "response"}};
        const QJsonObject last{{"uid", "d"}, {"text", "last"}};
        model.update("chat", {first, temporary, response, last});
        const QPersistentModelIndex reply(model.index(2)), tail(model.index(3));
        QSignalSpy appended(&model, &Messages::appended);
        QSignalSpy removed(&model, &Messages::rowsRemoved);
        QSignalSpy inserted(&model, &Messages::rowsInserted);
        QSignalSpy changed(&model, &Messages::dataChanged);
        model.update("chat", {first, response, last});
        QCOMPARE(reply.row(), 1);
        QCOMPARE(tail.row(), 2);
        QCOMPARE(removed.size(), 1);
        QCOMPARE(inserted.size(), 0);
        QCOMPARE(reply.data(Qt::UserRole + 1).toMap().value("text"), "first");
        QCOMPARE(reply.data(Qt::UserRole + 2).toMap(), QVariantMap{});
        QVERIFY(!changed.isEmpty());
        model.update("chat", {first, temporary, response, last});
        QCOMPARE(tail.row(), 3);
        QCOMPARE(reply.row(), 2);
        QCOMPARE(reply.data(Qt::UserRole + 2).toMap().value("text"), "temporary");
        QCOMPARE(appended.size(), 0);
        auto edited = temporary;
        edited.insert("text", "edited");
        changed.clear();
        model.update("chat", {first, edited, response, last});
        QCOMPARE(reply.data(Qt::UserRole + 2).toMap().value("text"), "edited");
        QVERIFY(!changed.isEmpty());
        model.update("chat", {response, last, QJsonObject{{"uid", "e"}}});
        QCOMPARE(appended.size(), 1);
        QCOMPARE(tail.row(), 1);
        QCOMPARE(reply.row(), 0);
        model.update("chat", {});
        QVERIFY(!reply.isValid());
        QCOMPARE(model.rowCount(), 0);
    }

    void themeFallsBack() {
        QTemporaryDir dir;
        Theme theme(dir.path());
        QCOMPARE(theme.accent(), QColor("#FFD60A"));
        QCOMPARE(theme.accentForeground(), QColor("black"));
        QVERIFY(!theme.light());
        QCOMPARE(theme.radius(), 0);
    }

    void themeReadsThePalette() {
        QTemporaryDir dir;
        QVERIFY(QDir(dir.path()).mkpath("theme"));
        QVERIFY(write(dir.path() + "/theme/colors.toml", "mode = \"light\"\n"
                                                         "theme_type = \"dark\"\n"
                                                         "accent = \"#112233\"\n"
                                                         "bg = #fafafa # paper\n"
                                                         "foreground = '#202020'\n"
                                                         "color1 = \"#aa0000\"\n"));

        Theme theme(dir.path());
        QCOMPARE(theme.accent(), QColor("#112233"));
        QCOMPARE(theme.accentForeground(), QColor("white"));
        QCOMPARE(theme.background(), QColor("#fafafa"));
        QCOMPARE(theme.foreground(), QColor("#202020"));
        QCOMPARE(theme.colors().value("red").value<QColor>(), QColor("#aa0000"));
        QVERIFY(theme.light());
    }

    void themeAsksHyprlandAgainOnlyWhenItReloads() {
        // The fake Hyprland lives outside the theme directory, whose changes
        // the Theme also follows.
        QTemporaryDir dir, hypr;
        const QString command = fakeHyprctl(hypr.path());
        QVERIFY(write(hypr.filePath("response.json"), "{\"int\":4}"));
        QLocalServer events;
        QVERIFY(events.listen(hypr.filePath("events.sock")));

        // Once on start, and once more when the event socket connects.
        Theme theme(dir.path(), nullptr, command, events.fullServerName());
        QTRY_VERIFY(events.hasPendingConnections());
        QLocalSocket *hyprland = events.nextPendingConnection();
        QTRY_COMPARE(lines(hypr.filePath("calls")), 2);
        QTRY_COMPARE(theme.radius(), 4);

        QVERIFY(write(hypr.filePath("response.json"), "{\"int\":10}"));
        QTest::qWait(300);
        QCOMPARE(lines(hypr.filePath("calls")), 2);
        // Events arrive in pieces; only a whole configreloaded line counts.
        hyprland->write("activewindow>>kitty,~\nconfigrel");
        hyprland->flush();
        QTest::qWait(100);
        QCOMPARE(lines(hypr.filePath("calls")), 2);
        hyprland->write("oaded>>\n");
        QTRY_COMPARE(theme.radius(), 10);
        QCOMPARE(lines(hypr.filePath("calls")), 3);
    }

    void themeReachesHyprlandOnceItListens() {
        QTemporaryDir dir, hypr;
        const QString command = fakeHyprctl(hypr.path());
        QVERIFY(write(hypr.filePath("response.json"), "{\"int\":4}"));
        Theme theme(dir.path(), nullptr, command, hypr.filePath("events.sock"));
        QTRY_COMPARE(theme.radius(), 4);

        QVERIFY(write(hypr.filePath("response.json"), "{\"int\":8}"));
        QLocalServer events;
        QVERIFY(events.listen(hypr.filePath("events.sock")));
        QTRY_VERIFY_WITH_TIMEOUT(events.hasPendingConnections(), 5000);
        QTRY_COMPARE(theme.radius(), 8);
    }

    void translatorFallsBackToEnglish() {
        QTemporaryDir dir;
        Translator translator(dir.path() + "/language", dir.path());
        QCOMPARE(translator.language(), QString("en"));
        QVERIFY(translator.translate("Main", "Save").isNull());
    }

    void translatorFollowsTheLanguageFile() {
        QTemporaryDir dir;
        QVERIFY(write(dir.path() + "/language", "pt-BR\n"));
        QVERIFY(write(dir.path() + "/pt.json", R"({"Save": "Guardar", "Open": "Abrir"})"));
        QVERIFY(write(dir.path() + "/pt-BR.json", R"({"Save": "Salvar"})"));

        Translator translator(dir.path() + "/language", dir.path());
        QCOMPARE(translator.language(), QString("pt-BR"));
        QCOMPARE(translator.translate("Main", "Save"), QString("Salvar"));
        QCOMPARE(translator.translate("Main", "Open"), QString("Abrir"));
        QVERIFY(translator.translate("Main", "Quit").isNull());
    }

    void translatorSeesAFirstPick() {
        // Before the first pick there is no ~/.config/omarchy to watch.
        QTemporaryDir dir;
        QVERIFY(write(dir.path() + "/da.json", R"({"Save": "Gem"})"));
        Translator translator(dir.path() + "/omarchy/language", dir.path());
        QVERIFY(QDir(dir.path()).mkpath("omarchy"));
        QVERIFY(write(dir.path() + "/omarchy/language", "da\n"));
        QTRY_COMPARE(translator.translate("Main", "Save"), QString("Gem"));
    }

    void translatorPicksPluralForms() {
        QTemporaryDir dir;
        QVERIFY(write(dir.path() + "/language", "ru\n"));
        QVERIFY(write(dir.path() + "/en.json", R"({"%n clips": {"one": "%n clip", "other": "%n clips"},
                                                   "%n files": {"one": "%n file", "other": "%n files"}})"));
        QVERIFY(write(
            dir.path() + "/ru.json",
            R"({"%n clips": {"one": "%n клип", "few": "%n клипа", "many": "%n клипов", "other": "%n клипа"}})"));

        Translator translator(dir.path() + "/language", dir.path());
        QCOMPARE(translator.translate("Main", "%n clips", nullptr, 21), QString("%n клип"));
        QCOMPARE(translator.translate("Main", "%n clips", nullptr, 22), QString("%n клипа"));
        QCOMPARE(translator.translate("Main", "%n clips", nullptr, 25), QString("%n клипов"));
        // An untranslated counted string falls back to English, with English rules.
        QCOMPARE(translator.translate("Main", "%n files", nullptr, 21), QString("%n files"));
    }

    void englishCatalogListsEveryString() {
        // en.json is what translators work from: every text the sources
        // translate is in it, as itself or, when counted, as its English
        // plural forms, and nothing else is.
        const QString sources = QFileInfo(QFINDTESTDATA("../src/Main.qml")).absolutePath();
        QStringList problems;
        const QMap<QString, bool> used = translatables(sources, &problems);
        const QJsonObject english = readCatalog(sources + "/i18n/en.json");
        for (auto it = used.begin(); it != used.end(); ++it) {
            const QJsonValue value = english.value(it.key());
            if (value.isUndefined())
                problems << "missing from en.json: " + it.key();
            else if (it.value() && (value.toObject().keys() != QStringList{"one", "other"} ||
                                    value.toObject().value("other").toString() != it.key()))
                problems << "counted, so needs its one and other forms: " + it.key();
            else if (!it.value() && value.toString() != it.key())
                problems << "should be itself: " + it.key();
        }
        for (const QString &key : english.keys())
            if (!used.contains(key))
                problems << "in en.json but no source translates it: " + key;
        QVERIFY2(problems.isEmpty(), qPrintable(problems.join('\n')));
    }

    void catalogsMatchTheEnglishOne() {
        // A catalog may lack a string (it shows in English meanwhile), but what
        // it has translates something in en.json, with the same placeholders,
        // and a counted string has every form its language uses.
        const QString folder = QFileInfo(QFINDTESTDATA("../src/i18n/en.json")).absolutePath();
        const QJsonObject english = readCatalog(folder + "/en.json");
        QStringList problems;
        for (const QFileInfo &file : QDir(folder).entryInfoList({"*.json"}, QDir::Files)) {
            const QString code = file.completeBaseName();
            const QJsonObject catalog = readCatalog(file.filePath());
            if (catalog.isEmpty())
                problems << code + ": not a JSON object, or empty";
            // Some languages reach a form only at a million ("many" in French).
            QSet<QString> categories{"other", Translator::pluralCategory(code, 1000000)};
            for (long long n = 0; n <= 1000; ++n)
                categories << Translator::pluralCategory(code, n);
            for (auto it = catalog.begin(); it != catalog.end(); ++it) {
                const QString where = code + ": " + it.key() + ": ";
                const QJsonValue source = english.value(it.key());
                if (source.isUndefined()) {
                    problems << where + "not in en.json";
                } else if (source.isString()) {
                    if (!it.value().isString() || it.value().toString().isEmpty())
                        problems << where + "needs a translation";
                    else if (placeholders(it.value().toString()) != placeholders(it.key()))
                        problems << where + "has other placeholders than the English";
                } else {
                    const QJsonObject forms = it.value().toObject();
                    const QStringList wanted = placeholders(source.toObject().value("other").toString());
                    for (const QString &category : categories)
                        if (forms.value(category).toString().isEmpty())
                            problems << where + "needs its " + category + " form";
                    // A form other than "other" may say its number in words.
                    for (auto form = forms.begin(); form != forms.end(); ++form) {
                        const QStringList has = placeholders(form.value().toString());
                        QStringList needed = wanted;
                        if (form.key() != "other")
                            needed.removeIf(
                                [&](const QString &p) { return p.endsWith('n') && !has.contains(p); });
                        if (has != needed)
                            problems << where + form.key() + " has other placeholders than the English";
                    }
                }
            }
        }
        QVERIFY2(problems.isEmpty(), qPrintable(problems.join('\n')));
    }

    void qrRoundtrip() {
        EchoImages provider;
        const auto link = QStringLiteral("https://elixirecho.org/app/#i=ExampleTest1234567890");
        const auto image = provider.requestImage(Look::qr(link).mid(13), nullptr, {});
        QVERIFY(!image.isNull());
        QCOMPARE(EchoImages::scan(image), link);
    }

    void compactPhoto() {
        QImage input(505, 349, QImage::Format_RGB32);
        for (int y = 0; y < input.height(); ++y)
            for (int x = 0; x < input.width(); ++x)
                input.setPixel(x, y, qRgb(x % 256, y % 256, (x * y) % 256));
        input.setText("Comment", "not included in the avatar");
        const auto photo = Media::avatar(input);
        QVERIFY(!photo.isEmpty());
        const auto bytes = QByteArray::fromBase64(photo.toLatin1());
        QVERIFY(bytes.size() <= 1536);
        const auto image = QImage::fromData(bytes, "PNG");
        QVERIFY(!image.isNull());
        QVERIFY(image.width() <= 64 && image.width() == image.height());
        QVERIFY(image.text("Comment").isEmpty());
        EchoImages provider;
        for (const auto type : {"group", "person"}) {
            auto encoded = photo;
            const auto url = QString("portrait/") + type + "/" + encoded.replace('/', '_').replace('+', '-');
            const auto portrait = provider.requestImage(url, nullptr, {90, 90});
            QCOMPARE(portrait.size(), QSize(90, 90));
            QCOMPARE(qAlpha(portrait.pixel(0, 0)), 0);
            QCOMPARE(qAlpha(portrait.pixel(45, 45)), 255);
        }
        echo::Account a, b;
        a.setProfile("Ada", "🐙", photo);
        const auto chat = sample::conversation(a, b, "Bea", "🦊", "Hello!");
        QCOMPARE(b.chats.first().view()["photo"].toString(), photo);
        b.setProfile("Bea", {}, photo);
        sample::relay(b, a);
        a = echo::Account::load(a.serialize());
        QCOMPARE(a.chat(chat).view()["photo"].toString(), photo);
        const auto group = a.createGroup("Photo", {});
        a.setGroupPicture(group, {}, photo);
        b.inspect(a.groupInvite(group, true));
        sample::relay(a, b);
        const auto bg = b.accept();
        sample::relay(b, a);
        sample::relay(a, b);
        QCOMPARE(b.chat(bg).view()["photo"].toString(), photo);
        a.setGroupPicture(group, "🌻", {});
        sample::relay(a, b);
        QCOMPARE(b.chat(bg).avatar, "🌻");
        QVERIFY(b.chat(bg).view()["photo"].toString().isEmpty());
    }

    void botInfoAndCommands() {
        using namespace echo;
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        QVERIFY(write(dir.filePath("language"), qEnvironmentVariable("ECHO_TEST_LANGUAGE", "en").toUtf8()));
        Translator translator(dir.filePath("language"));
        QCoreApplication::installTranslator(&translator);
        Theme theme(dir.path());
        Look look(&theme);
        Account local;
        local.setProfile("Alex", "🐙");
        const auto id = local.invite("Library", {});
        const auto inv = local.offers.first().invite;
        const auto bot = Identity::generate(
            inv.suite,
            {{"n", "Library"},
             {"b", QJsonObject{{"d", "Books and reading lists"},
                               {"op", "library.example.org"},
                               {"cmds", QJsonArray{QJsonObject{{"c", "search"}, {"d", "Find a book"}}}}}}});
        QVERIFY(
            local.incoming(nostr::packet(crypto::tag(inv.secret, "join"), joinPacket(inv, bot, "Library"))));
        const auto info = local.chat(id).view()["botInfo"].toObject();
        const auto domain = info["domain"].toString();
        const auto fpr = info["fingerprint"].toString();
        QCOMPARE(domain, "library.example.org");
        local.preferences["torOnly"] = true;
        const auto torId = local.invite("Library via Tor", {});
        for (const auto &offer : std::as_const(local.offers)) {
            if (offer.chat != torId)
                continue;
            const auto invite = offer.invite;
            QVERIFY(local.incoming(
                nostr::packet(crypto::tag(invite.secret, "join"), joinPacket(invite, bot, "Library"))));
            break;
        }
        local.preferences["torOnly"] = false;
        auto vault = std::make_unique<Vault>(dir.filePath("data"), dir.filePath("config"));
        vault->save(local.serialize());
        vault->close();
        auto directory = std::make_unique<DirectoryStub>();
        auto *stub = directory.get();
        auto tor = std::make_unique<TorStub>();
        auto *client = tor.get();
        client->immediate = false;
        Backend backend(std::make_unique<Session>(std::move(vault),
                                                  std::make_unique<RelayPool>(QStringList{}), nullptr,
                                                  Session::Startup::Automatic, std::move(tor)),
                        nullptr, nullptr, nullptr, std::move(directory));
        connect(&backend, &Backend::appearance, &look, &Look::update);
        QQmlApplicationEngine engine;
        QSignalSpy warnings(&engine, &QQmlApplicationEngine::warnings);
        engine.rootContext()->setContextProperty("translator", &translator);
        engine.rootContext()->setContextProperty("theme", &theme);
        engine.rootContext()->setContextProperty("backend", &backend);
        engine.rootContext()->setContextProperty("look", &look);
        engine.addImageProvider("echo", new EchoImages);
        engine.load(QUrl("qrc:/Main.qml"));
        QVERIFY(!engine.rootObjects().isEmpty());
        auto *window = qobject_cast<QQuickWindow *>(engine.rootObjects().first());
        QVERIFY(window);
        QVERIFY(QTest::qWaitForWindowExposed(window));
        backend.start();
        QTRY_COMPARE(backend.chats().size(), 2);
        QVERIFY(QMetaObject::invokeMethod(window, "openChat", Q_ARG(QVariant, id), Q_ARG(QVariant, "")));
        const auto find = [window](const QString &name) {
            return item(window->contentItem(), name);
        };
        const auto click = [window](QQuickItem *target) {
            // A freshly created ListView delegate can exist one frame before
            // its parent positions it above the composer.
            QSignalSpy frames(window, &QQuickWindow::frameSwapped);
            window->update();
            QVERIFY(frames.wait(1500));
            const auto pos = target->mapToScene(target->boundingRect().center()).toPoint();
            QVERIFY(QRect(QPoint(), window->size()).contains(pos));
            if (qEnvironmentVariableIsSet("ECHO_TEST_SHOTS"))
                QVERIFY(window->grabWindow().save(qEnvironmentVariable("ECHO_TEST_SHOTS") + "/" +
                                                  target->objectName() + ".png"));
            QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier, pos);
        };
        QTRY_VERIFY(find("botCommand") && find("botCommand")->isVisible());
        click(find("botCommand"));
        QTRY_COMPARE_WITH_TIMEOUT(find("messageInput")->property("text").toString(), "/search ", 2000);
        QCOMPARE(backend.messages()->rowCount(), 0);
        QVERIFY(
            QMetaObject::invokeMethod(window, "go", Q_ARG(QVariant, "info"), Q_ARG(QVariant, QVariantMap{})));
        QTRY_VERIFY(find("checkBot") && find("checkBot")->isVisible());
        backend.checkBot("different.example.org", fpr);
        backend.checkBot(domain, QString(22, 'a'));
        QVERIFY(stub->requests.isEmpty());
        click(find("checkBot"));
        QTRY_COMPARE_WITH_TIMEOUT(stub->requests, QStringList{domain}, 2000);
        const auto key = domain + "/" + fpr;
        QCOMPARE(backend.botChecks()[key].toString(), "checking");
        QVERIFY(stub->respond);
        stub->respond(json({{"bots", QJsonArray{QJsonObject{{"fingerprint", fpr}}}}}));
        QCOMPARE(backend.botChecks()[key].toString(), "listed");
        if (qEnvironmentVariableIsSet("ECHO_TEST_SHOTS")) {
            QTest::qWait(300);
            QVERIFY(window->grabWindow().save(qEnvironmentVariable("ECHO_TEST_SHOTS") + "/bot.png"));
        }
        backend.password({}, "test only");
        QTRY_VERIFY(backend.profile()["protected"].toBool());
        backend.checkBot(domain, fpr);
        const auto stale = stub->respond;
        QVERIFY(stale);
        backend.run("pref", {{"key", "torOnly"}, {"value", true}});
        QTRY_VERIFY(backend.torOnly() && !backend.canCheckBots());
        QVERIFY(!stub->respond);
        stale("{}");
        QVERIFY(backend.botChecks().isEmpty());
        backend.checkBot(domain, fpr);
        QVERIFY(!stub->respond);
        QMetaObject::invokeMethod(client, [client] { client->report(100); });
        QTRY_COMPARE(stub->torPort, std::optional(TorStub::Port));
        QVERIFY(backend.chat()["paused"].toBool());
        QVERIFY(!find("checkBot")->isVisible());
        backend.checkBot(domain, fpr);
        QVERIFY(!stub->respond);
        backend.select(torId);
        QTRY_VERIFY(find("checkBot")->isVisible());
        backend.checkBot(domain, fpr);
        QVERIFY(stub->respond);
        QMetaObject::invokeMethod(client, [client] { client->report(-1); });
        QTRY_VERIFY(!backend.canCheckBots() && !stub->respond);
        QMetaObject::invokeMethod(client, [client] { client->report(100, 38800); });
        QTRY_COMPARE(stub->torPort, std::optional<quint16>(38800));
        backend.checkBot(domain, fpr);
        const auto late = stub->respond;
        QVERIFY(late);
        backend.lock();
        QTRY_VERIFY(backend.locked());
        QVERIFY(!stub->respond);
        late("{}");
        QVERIFY(backend.botChecks().isEmpty());
        QVERIFY(warnings.isEmpty());
    }

    void messageLinks() {
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        auto vault = std::make_unique<echo::Vault>(dir.filePath("data"), dir.filePath("conf"));
        auto offline = std::make_unique<echo::RelayPool>(QStringList{});
        Backend backend(std::make_unique<echo::Session>(std::move(vault), std::move(offline)), nullptr);
        for (const QString input :
             {"<img src='file:///etc/hostname'>", "file:///www.example.org",
              "https://person@example.org/path", "https://localhost:8000", "https://example.org/\u202Esecret",
              "ftp://www.example.org/", "https://elixirecho.org/app/#l=private"})
            QVERIFY2(backend.linkedText(input).isEmpty(), qPrintable(input));
        const auto result =
            backend.linkedText("<b>plain</b>\n(https://example.org/wiki/A_(B)), www.example.net/?a=1&b=2! "
                               "https://münchen.de/ https://elixirecho.org/app/#i=example");
        const auto markup = result.value("markup").toString();
        QVERIFY(markup.startsWith("&lt;b&gt;plain&lt;/b&gt;<br>("));
        QVERIFY(markup.contains("A_(B)</a>),"));
        QVERIFY(markup.contains("?a=1&amp;b=2</a>!"));
        const auto links = result.value("links").toList();
        QCOMPARE(links.size(), 4);
        QCOMPARE(links[0].toMap()["href"].toString(), "https://example.org/wiki/A_(B)");
        QCOMPARE(links[1].toMap()["href"].toString(), "https://www.example.net/?a=1&b=2");
        QCOMPARE(links[2].toMap()["host"].toString(), "xn--mnchen-3ya.de");
        QVERIFY(!links[2].toMap()["invite"].toBool());
        QVERIFY(links[3].toMap()["invite"].toBool());
        const auto cyrillic = backend.linkedText("См. https://пример.рф/путь.");
        const auto target = cyrillic.value("links").toList().value(0).toMap();
        QCOMPARE(target["host"].toString(), "xn--e1afmkfd.xn--p1ai");
        QCOMPARE(QUrl(target["href"].toString()).path(), "/путь");
    }

    void emojiSearch() {
        const auto find = [](const QString &text) {
            return Backend::emojiSuggestions(text, int(text.size()));
        };
        const auto first = [&](const QString &text) {
            return find(text)["items"].toList().value(0).toMap()["symbol"].toString();
        };
        QCOMPARE(first(":smi"), "😄");
        QCOMPARE(first(":SMILE"), "😄");
        QCOMPARE(first("😄:heart"), "❤️");
        QCOMPARE(first("❤️:red_heart"), "❤️");
        QCOMPARE(first("(:thumbs-up"), "👍");
        QCOMPARE(first("ок :+1"), "👍");
        QCOMPARE(first(":-1"), "👎");
        QCOMPARE(first(":100"), "💯");
        QCOMPARE(first("первая строка\n:СЕРДЦЕ"), "❤️");
        QCOMPARE(first(":слёзы"), "😭");
        QCOMPARE(first(":woman_tech"), "👩‍💻");
        QCOMPARE(first(":flag_ru"), "🇷🇺");
        QCOMPARE(first(":пламя"), "🔥");
        QVERIFY(find(":heart")["exact"].toBool());
        QVERIFY(!find(":hear")["exact"].toBool());
        QSet<QString> seen;
        for (const auto &row : find(":heart")["items"].toList()) {
            const QString symbol = row.toMap()["symbol"].toString();
            QVERIFY(!symbol.isEmpty() && !seen.contains(symbol));
            seen.insert(symbol);
        }
        QVERIFY(seen.contains("😍"));
        const QString prefix = "🍉 Привет ";
        const auto match = Backend::emojiSuggestions(prefix + ":wave:!", int(prefix.size()) + 5);
        QCOMPARE(match["start"].toInt(), prefix.size());
        QCOMPARE(match["end"].toInt(), prefix.size() + 6);
        QCOMPARE(Backend::emojiSuggestions(":wave:cat", 5)["end"].toInt(), 5);
        for (const QString value : {":", "10:30", "https://test.org/:heart", "localhost:100", "name:smile",
                                    "\\:heart", "::heart", ":no_such_emoji", ":smile:", ":cat "})
            QVERIFY2(find(value).isEmpty(), qPrintable(value));
        QVERIFY(find(":" + QString(2000, 'a')).isEmpty());
        QVERIFY(Backend::emojiSuggestions(":s", -1).isEmpty());
        QVERIFY(Backend::emojiSuggestions(":s", 20).isEmpty());
    }

    void emojiComposer() {
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        const auto language = qEnvironmentVariable("ECHO_TEST_LANGUAGE", "en");
        QVERIFY(write(dir.filePath("language"), language.toUtf8()));
        QDir().mkpath(dir.filePath("theme"));
        if (!qEnvironmentVariableIsSet("ECHO_TEST_DARK"))
            QVERIFY(write(dir.filePath("theme/colors.toml"),
                          "background = \"#F7F6F1\"\nforeground = \"#1B1C1A\"\n"));
        Translator translator(dir.filePath("language"));
        QCoreApplication::installTranslator(&translator);
        Theme theme(dir.path());
        Look look(&theme);
        auto vault = std::make_unique<echo::Vault>(dir.filePath("data"), dir.filePath("conf"));
        echo::Account a, b;
        const auto id = sample::prepare(a, b, language == "ru");
        vault->save(a.serialize());
        vault->close();
        auto offline = std::make_unique<echo::RelayPool>(QStringList{});
        Backend backend(std::make_unique<echo::Session>(std::move(vault), std::move(offline)), nullptr);
        connect(&backend, &Backend::appearance, &look, &Look::update);
        QQmlApplicationEngine engine;
        QSignalSpy warnings(&engine, &QQmlEngine::warnings);
        engine.rootContext()->setContextProperty("translator", &translator);
        engine.rootContext()->setContextProperty("theme", &theme);
        engine.rootContext()->setContextProperty("backend", &backend);
        engine.rootContext()->setContextProperty("look", &look);
        engine.addImageProvider("echo", new EchoImages);
        engine.load(QUrl("qrc:/Main.qml"));
        QVERIFY(!engine.rootObjects().isEmpty());
        auto *window = qobject_cast<QQuickWindow *>(engine.rootObjects().first());
        QVERIFY(window);
        QVERIFY(QTest::qWaitForWindowExposed(window));
        window->requestActivate();
        backend.start();
        QTRY_COMPARE(backend.chats().size(), 5);
        QVERIFY(QMetaObject::invokeMethod(window, "openChat", Q_ARG(QVariant, id), Q_ARG(QVariant, "")));
        QTRY_COMPARE(backend.messages()->rowCount(), 6);
        auto *input = item(window->contentItem(), "messageInput");
        auto *bar = item(window->contentItem(), "emojiSuggestions");
        QVERIFY(input && bar);
        auto *list = item(bar, "emojiChoices");
        QVERIFY(list);
        input->forceActiveFocus();
        const auto type = [&](const QByteArray &keys) {
            for (const char key : keys)
                QTest::keyClick(window, key);
        };
        const auto text = [&] {
            return input->property("text").toString();
        };
        const auto shot = [&](const QString &name) {
            if (qEnvironmentVariableIsSet("ECHO_TEST_SHOTS")) {
                QTest::qWait(250);
                QVERIFY(
                    window->grabWindow().save(qEnvironmentVariable("ECHO_TEST_SHOTS") + "/" + name + ".png"));
            }
        };
        type(":");
        QVERIFY(!bar->isVisible());
        type("smi");
        QTRY_VERIFY(bar->isVisible());
        QTest::keyClick(window, Qt::Key_Down);
        QCOMPARE(list->property("currentIndex").toInt(), 1);
        QTest::keyClick(window, Qt::Key_Escape);
        QCOMPARE(window->property("page").toString(), "chat");
        QVERIFY(!bar->isVisible());
        QCOMPARE(text(), ":smi");
        QCOMPARE(input->property("cursorPosition").toInt(), 4);
        QVERIFY(input->hasActiveFocus());
        QTest::keyClick(window, Qt::Key_Left);
        QTest::keyClick(window, Qt::Key_Right);
        QVERIFY(!bar->isVisible());
        QCOMPARE(input->property("cursorPosition").toInt(), 4);
        type("le");
        QCOMPARE(text(), ":smile");
        QVERIFY(!bar->isVisible());
        for (int i = 0; i < 5; ++i)
            QTest::keyClick(window, Qt::Key_Backspace);
        QCOMPARE(text(), ":");
        type("heart");
        QVERIFY(!bar->isVisible());
        type(":");
        QCOMPARE(text(), ":heart:");
        input->setProperty("text", "");
        type(":smi");
        QVERIFY(bar->isVisible());
        QTest::keyClick(window, Qt::Key_Escape);
        type("le :smile");
        QCOMPARE(text(), ":smile :smile");
        QVERIFY(bar->isVisible());
        QTest::keyClick(window, Qt::Key_Escape);
        QTest::keyClick(window, Qt::Key_A, Qt::ControlModifier);
        type(":smile");
        QVERIFY(bar->isVisible());
        QCOMPARE(list->property("currentIndex").toInt(), 0);
        QTest::keyClick(window, Qt::Key_Escape);
        QInputMethodEvent commit;
        commit.setCommitString(" :рак");
        QCoreApplication::sendEvent(input, &commit);
        QVERIFY(bar->isVisible());
        QTest::keyClick(window, Qt::Key_Tab);
        QCOMPARE(text(), ":smile 🚀");
        QTest::keyClick(window, Qt::Key_A, Qt::ControlModifier);
        type(":smile");
        QTest::keyClick(window, Qt::Key_Return);
        QCOMPARE(text(), "😄");
        QVERIFY(!bar->isVisible());
        QCOMPARE(backend.messages()->rowCount(), 6);
        QTest::keyClick(window, Qt::Key_Z, Qt::ControlModifier);
        QCOMPARE(text(), ":smile");
        QTest::keyClick(window, Qt::Key_Escape);
        type(":");
        QCOMPARE(text(), ":smile:");
        input->setProperty("text", "");
        type(":thumbs_up:");
        QCOMPARE(text(), "👍");
        type(":rocket");
        QTest::keyClick(window, Qt::Key_Tab);
        QCOMPARE(text(), "👍🚀");
        type(" :fir");
        QTest::keyClick(window, Qt::Key_Return, Qt::ShiftModifier);
        QVERIFY(!bar->isVisible());
        QCOMPARE(text(), "👍🚀 :fir\n");
        type(":wave");
        QTest::keyClick(window, Qt::Key_A, Qt::ControlModifier);
        QVERIFY(!bar->isVisible());
        QTest::keyClick(window, Qt::Key_End);
        QTRY_VERIFY(bar->isVisible());
        QInputMethodEvent composing("な", {});
        QCoreApplication::sendEvent(input, &composing);
        QVERIFY(!bar->isVisible());
        QInputMethodEvent cancel;
        QCoreApplication::sendEvent(input, &cancel);
        QCOMPARE(text(), "👍🚀 :fir\n:wave");
        const QString prefix = language == "ru" ? "Тогда до вечера! " : "See you tonight! ";
        input->setProperty("text", prefix);
        input->setProperty("cursorPosition", prefix.size());
        type(":heart");
        QTRY_VERIFY(bar->isVisible());
        shot("emoji");
        window->resize(385, 744);
        shot("emoji-compact");
        QCOMPARE(qRound(list->width()) % bar->property("cell").toInt(), 0);
        QTest::keyClick(window, translator.rtl() ? Qt::Key_Left : Qt::Key_Right);
        QCOMPARE(list->property("currentIndex").toInt(), 1);
        QTest::keyClick(window, Qt::Key_Return);
        QCOMPARE(text(), prefix + "😍");
        const QString before = "🍉 Привет\n";
        input->setProperty("text", before + ":woman_tech, привет!");
        input->setProperty("cursorPosition", before.size() + 11);
        QTRY_VERIFY(bar->isVisible());
        QTRY_VERIFY(item(bar, "emojiChoice0") && item(bar, "emojiChoice0")->isVisible());
        QSignalSpy frames(window, &QQuickWindow::frameSwapped);
        window->update();
        QVERIFY(frames.wait(1500));
        auto *choice = item(bar, "emojiChoice0");
        QVERIFY(choice);
        const auto pos = choice->mapToScene(choice->boundingRect().center()).toPoint();
        QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier, pos);
        QCOMPARE(text(), before + "👩‍💻, привет!");
        QCOMPARE(input->property("cursorPosition").toInt(), (before + "👩‍💻").size());
        QVERIFY(input->hasActiveFocus());
        QTRY_COMPARE(backend.chat()["prefs"].toMap()["draft"].toString(), text());
        QCOMPARE(backend.messages()->rowCount(), 6);
        QTest::keyClick(window, Qt::Key_Return);
        QTRY_COMPARE(backend.messages()->rowCount(), 7);
        const auto sent = backend.messages()->data(backend.messages()->index(6), Qt::UserRole).toMap();
        QCOMPARE(sent["text"].toString(), before + "👩‍💻, привет!");
        QTRY_VERIFY(text().isEmpty());
        window->setProperty("dialog", "emoji");
        QTRY_VERIFY(item(window->contentItem(), "sheet"));
        QTest::keyClick(window, Qt::Key_Escape);
        QTRY_VERIFY(window->property("dialog").toString().isEmpty());
        QCOMPARE(window->property("page").toString(), "chat");
        QVERIFY(text().isEmpty());
        input->forceActiveFocus();
        type(":smi");
        QVERIFY(bar->isVisible());
        QTest::keyClick(window, Qt::Key_Escape);
        QVERIFY(!bar->isVisible());
        QTest::keyClick(window, Qt::Key_Escape);
        QTRY_COMPARE(window->property("page").toString(), "home");
        QVERIFY(QMetaObject::invokeMethod(window, "openChat", Q_ARG(QVariant, id), Q_ARG(QVariant, "")));
        input = item(window->contentItem(), "messageInput");
        bar = item(window->contentItem(), "emojiSuggestions");
        QVERIFY(input && bar);
        input->forceActiveFocus();
        QCOMPARE(text(), ":smi");
        QCOMPARE(input->property("cursorPosition").toInt(), 4);
        QVERIFY(!bar->isVisible());
        type("le");
        QCOMPARE(text(), ":smile");
        QVERIFY(!bar->isVisible());
        type(" :fire");
        QVERIFY(bar->isVisible());
        QTest::keyClick(window, Qt::Key_Return);
        QCOMPARE(text(), ":smile 🔥");
        QVERIFY(warnings.isEmpty());
    }

    void torLogHistory() {
        using namespace echo;
        TorLog log;
        QAbstractItemModelTester tester(&log);
        for (int i = 0; i < TorLog::Limit + 3; ++i)
            log.append({.kind = ConnectionEvent::RelayConnected, .server = 0, .elapsedMs = i});
        QCOMPARE(log.rowCount(), TorLog::Limit);
        const auto first = log.index(0);
        QVERIFY(first.data().toString().contains("nos.lol"));
        QVERIFY(first.data().toString().contains("3 ms"));
        const auto stampRole = log.roleNames().key("stamp");
        QVERIFY(QTime::fromString(first.data(stampRole).toString(), "HH:mm:ss").isValid());
        log.append({.kind = ConnectionEvent::FileFailure,
                    .issue = ConnectionIssue::Http,
                    .server = 0,
                    .httpStatus = 503,
                    .elapsedMs = 125});
        const auto last = log.index(log.rowCount() - 1);
        QVERIFY(last.data().toString().contains("nostr.download"));
        QVERIFY(last.data().toString().contains("HTTP 503"));
        QCOMPARE(last.data(log.roleNames().key("tone")).toInt(), -1);
        log.clear();
        QCOMPARE(log.rowCount(), 0);
    }

    void torCallWarnings() {
        using namespace echo;
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        QVERIFY(write(dir.filePath("language"), qEnvironmentVariable("ECHO_TEST_LANGUAGE", "en").toUtf8()));
        Translator translator(dir.filePath("language"));
        QCoreApplication::installTranslator(&translator);
        Theme theme(dir.path());
        Look look(&theme);
        Account a;
        a.setProfile("Ada", {});

        struct Chats {
            QString id, group, sender, member;
        };

        const auto createChats = [&](bool tor) {
            a.preferences["torOnly"] = tor;
            Account b, reader;
            const auto id = sample::conversation(a, b, tor ? "Maya" : "Lea", "🦊", "Hi");
            const auto group = a.createGroup(tor ? "Book club" : "Garden", {});
            reader.setProfile("Zoë", {});
            reader.inspect(a.groupInvite(group, true));
            sample::relay(a, reader);
            reader.accept();
            sample::relay(reader, a);
            sample::relay(a, reader);
            return Chats{id, group, b.chats.first().roster.self().author.key,
                         reader.chats.first().roster.self().author.key};
        };
        const auto torChats = createChats(true);
        const auto regular = createChats(false);
        auto vault = std::make_unique<Vault>(dir.filePath("data"), dir.filePath("conf"));
        vault->save(a.serialize());
        vault->changePassphrase(a.serialize(), {}, "test only");
        vault->close();
        auto pool = std::make_unique<RelayPool>(QStringList{});
        auto *relay = pool.get();
        auto phone = std::make_unique<CallStub>();
        const auto *port = phone.get();
        auto torClient = std::make_unique<TorStub>();
        auto *client = torClient.get();
        client->immediate = false;
        Backend backend(std::make_unique<Session>(std::move(vault), std::move(pool), nullptr,
                                                  Session::Startup::Interactive, std::move(torClient)),
                        nullptr, std::move(phone));
        connect(&backend, &Backend::appearance, &look, &Look::update);
        QQmlApplicationEngine engine;
        QSignalSpy warnings(&engine, &QQmlApplicationEngine::warnings), errors(&backend, &Backend::error);
        engine.rootContext()->setContextProperty("translator", &translator);
        engine.rootContext()->setContextProperty("theme", &theme);
        engine.rootContext()->setContextProperty("backend", &backend);
        engine.rootContext()->setContextProperty("look", &look);
        engine.addImageProvider("echo", new EchoImages);
        engine.load(QUrl("qrc:/Main.qml"));
        QVERIFY(!engine.rootObjects().isEmpty());
        auto *window = qobject_cast<QQuickWindow *>(engine.rootObjects().first());
        QVERIFY(window);
        QVERIFY(QTest::qWaitForWindowExposed(window));
        const auto find = [window](const QString &name) {
            return item(window->contentItem(), name);
        };
        const auto shot = [window](const QString &name) {
            if (qEnvironmentVariableIsSet("ECHO_TEST_SHOTS")) {
                QTest::qWait(150);
                QVERIFY(
                    window->grabWindow().save(qEnvironmentVariable("ECHO_TEST_SHOTS") + "/" + name + ".png"));
            }
        };
        backend.start();
        QTRY_VERIFY(backend.locked());
        QVERIFY(!find("connectionSetup"));
        backend.unlock("test only");
        QTRY_VERIFY(find("connectionSetup") && find("torOnly") && find("askAtStartup"));
        QVERIFY(backend.chats().isEmpty());
        QVERIFY(!find("torOnly")->property("on").toBool());
        QVERIFY(find("askAtStartup")->property("on").toBool());
        shot("connection-direct");
        window->resize(340, 440);
        const auto click = [&](const QString &name) {
            auto *button = find(name);
            QVERIFY(button && button->isVisible() && button->isEnabled());
            const auto pos = button->mapToScene(button->boundingRect().center()).toPoint();
            QVERIFY(QRect(QPoint{}, window->size()).contains(pos));
            QTest::mouseClick(window, Qt::LeftButton, {}, pos);
        };
        QTest::qWait(50);
        click("torOnly");
        click("askAtStartup");
        QVERIFY(find("torOnly")->property("on").toBool());
        QVERIFY(!find("askAtStartup")->property("on").toBool());
        QVERIFY(!backend.torOnly() && backend.chats().isEmpty());
        shot("connection-tor-compact");
        click("confirmConnection");
        QTRY_COMPARE(backend.chats().size(), 4);
        QVERIFY(!find("connectionSetup"));
        QVERIFY(backend.torOnly());
        QTRY_VERIFY(find("torStatus") && find("torStatus")->isVisible());
        window->resize(1200, 864);
        QMetaObject::invokeMethod(client, [client] { client->report(45); });
        QTRY_VERIFY(find("torStatus")->property("text").toString().contains("45%"));
        shot("tor-starting");
        auto *log = backend.torLog();
        QCOMPARE(log->rowCount(), 2);
        QVERIFY(log->index(0).data().toString().contains("Arti"));
        QVERIFY(log->index(1).data().toString().contains("45%"));
        click("torStatus");
        QTRY_VERIFY(find("torLog") && find("torLogEntries"));
        QTRY_COMPARE(find("torLogEntries")->property("count").toInt(), 2);
        QMetaObject::invokeMethod(client, [client] { client->report(100); });
        QTRY_COMPARE(backend.torProgress(), 100);
        QVERIFY(!backend.profile().contains("torPort"));
        QVERIFY(!backend.profile().contains("torLog"));
        QTRY_COMPARE(find("torLogEntries")->property("count").toInt(), 3);
        QVERIFY(log->index(2).data().toString().contains("100%"));
        const auto status = [&] {
            return find("torStatus")->property("text").toString();
        };
        QCOMPARE(status(), QCoreApplication::translate("Main", "Tor ready"));
        click("closeSheet");
        QTRY_VERIFY(!find("torLog"));
        shot("tor-ready");
        // A ready Tor client and a pending WebSocket are distinct states.
        QMetaObject::invokeMethod(relay, [relay] {
            emit relay->relayActivity(6, false);
            for (int i = 0; i < 6; ++i)
                emit relay->connectionEvent({.kind = ConnectionEvent::RelayStart, .server = i});
        });
        QTRY_COMPARE(status(), QCoreApplication::translate("Main", "Tor · Connecting…"));
        shot("tor-connecting");
        click("torStatus");
        QTRY_VERIFY(find("torLog"));
        QMetaObject::invokeMethod(relay, [relay] {
            emit relay->connectionEvent({.kind = ConnectionEvent::RelayFailure,
                                         .issue = ConnectionIssue::Tls,
                                         .server = 2,
                                         .retrySeconds = 4,
                                         .elapsedMs = 820});
            emit relay->connectionEvent(
                {.kind = ConnectionEvent::RelayConnected, .server = 0, .elapsedMs = 918});
            emit relay->online(1);
        });
        QTRY_COMPARE(status(), QCoreApplication::translate("Main", "Connected via Tor"));
        QTRY_COMPARE(find("torLogEntries")->property("count").toInt(), 11);
        QVERIFY(log->index(9).data().toString().contains("TLS"));
        QVERIFY(log->index(9).data().toString().contains("nostr.mom"));
        QVERIFY(log->index(9).data().toString().contains("4"));
        shot("tor-log");
        window->resize(340, 440);
        auto *entries = find("torLogEntries");
        QTRY_VERIFY(entries->property("contentHeight").toReal() > entries->height());
        QTRY_VERIFY(entries->property("atYEnd").toBool());
        shot("tor-log-compact");
        const auto position = entries->mapToScene(entries->boundingRect().center());
        QTest::wheelEvent(window, position, QPoint(0, 480));
        QTRY_VERIFY(!entries->property("atYEnd").toBool() && !entries->property("moving").toBool());
        const auto scroll = entries->property("contentY").toReal();
        QMetaObject::invokeMethod(relay, [relay] {
            emit relay->connectionEvent(
                {.kind = ConnectionEvent::RelayConnected, .server = 3, .elapsedMs = 2185});
        });
        QTRY_COMPARE(entries->property("count").toInt(), 12);
        QTest::qWait(80);
        QCOMPARE(entries->property("contentY").toReal(), scroll);
        QVERIFY(!entries->property("atYEnd").toBool());
        QTest::keyClick(window, Qt::Key_Escape);
        QTRY_VERIFY(!find("torLog"));
        QMetaObject::invokeMethod(relay, [relay] {
            emit relay->online(0);
            emit relay->relayActivity(6, true);
        });
        QTRY_COMPARE(status(), QCoreApplication::translate("Main", "Tor · Retrying relays…"));
        window->resize(1200, 864);
        for (const bool tor : {true, false}) {
            if (!tor) {
                window->setProperty("page", "settings");
                QTRY_VERIFY(find("torOnly") && find("askAtStartup"));
                QVERIFY(!find("askAtStartup")->property("on").toBool());
                shot("settings-tor");
                click("connectionStatus");
                QTRY_VERIFY(find("torLog"));
                QCOMPARE(log->rowCount(), 12);
                click("closeSheet");
                QTRY_VERIFY(!find("torLog"));
                click("reconnect");
                QTRY_COMPARE(log->rowCount(), 13);
                click("askAtStartup");
                QTRY_VERIFY(find("askAtStartup")->property("on").toBool());
                click("torOnly");
                QTRY_VERIFY(!find("torOnly")->property("on").toBool());
                QCOMPARE(log->rowCount(), 0);
                window->setProperty("page", "home");
                QTRY_VERIFY(find("torStatus") && !find("torStatus")->isVisible());
            }
            QCOMPARE(backend.torOnly(), tor);
            const auto &[id, group, sender, member] = tor ? torChats : regular;
            QMetaObject::invokeMethod(relay, [relay] { emit relay->online(1); });
            QTRY_COMPARE(backend.online(), 1);
            QVERIFY(QMetaObject::invokeMethod(window, "openChat", Q_ARG(QVariant, id), Q_ARG(QVariant, "")));
            window->setProperty("dialog", "call");
            QTRY_VERIFY(find("startCall") && find("torCallWarning"));
            QCOMPARE(find("torCallWarning")->isVisible(), tor);
            QVERIFY(!port->captured);
            shot(tor ? "tor-dial" : "direct-dial");
            QVERIFY(QMetaObject::invokeMethod(find("startCall"), "clicked"));
            QTRY_VERIFY(port->captured);
            backend.calls()->hangup();
            QTRY_VERIFY(!find("callView"));
            const QJsonObject incoming{{"chat", id},
                                       {"ts", Account::now()},
                                       {"sender", sender},
                                       {"name", "Maya"},
                                       {"data", QJsonObject{{"k", "offer"},
                                                            {"sdp", "v=0 synthetic"},
                                                            {"cid", Account::randomId()},
                                                            {"video", true}}}};
            window->resize(340, 440);
            backend.calls()->incoming(backend.chat(), incoming, false);
            QTRY_VERIFY(find("answerCall") && find("torCallWarning"));
            QCOMPARE(find("torCallWarning")->isVisible(), tor);
            QVERIFY(!port->captured);
            shot(tor ? "tor-answer" : "direct-answer");
            QVERIFY(QMetaObject::invokeMethod(find("answerCall"), "clicked"));
            QTRY_VERIFY(port->captured);
            QVERIFY(!find("torCallWarning")->isVisible());
            backend.calls()->hangup();
            QTRY_VERIFY(!find("callView"));
            window->resize(1200, 864);
            QVERIFY(
                QMetaObject::invokeMethod(window, "openChat", Q_ARG(QVariant, group), Q_ARG(QVariant, "")));
            const QJsonObject live{
                {"chat", group},
                {"ts", Account::now()},
                {"sender", member},
                {"name", "Zoë"},
                {"data", QJsonObject{{"k", "here"}, {"cid", Account::randomId()}, {"video", true}}}};
            backend.calls()->incoming(backend.chat(), live, false);
            QVERIFY(backend.calls()->ongoing().contains(group));
            window->setProperty("dialog", "call");
            QTRY_VERIFY(find("startCall") && find("torCallWarning"));
            QCOMPARE(find("torCallWarning")->isVisible(), tor);
            QVERIFY(!port->captured);
            QVERIFY(QMetaObject::invokeMethod(find("startCall"), "clicked"));
            QTRY_VERIFY(port->captured && port->cameraOn);
            backend.calls()->hangup();
            QTRY_VERIFY(!find("callView"));
            QMetaObject::invokeMethod(relay, [relay] { emit relay->online(0); });
            QTRY_COMPARE(backend.online(), 0);
        }
        backend.run("pref", {{"key", "torOnly"}, {"value", true}});
        QTRY_VERIFY(backend.torOnly());
        QTRY_COMPARE(log->rowCount(), 1);
        backend.lock();
        QTRY_VERIFY(backend.locked());
        QCOMPARE(log->rowCount(), 0);
        backend.unlock("test only");
        QTRY_COMPARE(backend.chats().size(), 4);
        QTRY_COMPARE(log->rowCount(), 1);
        QVERIFY(!find("connectionSetup"));
        QVERIFY(warnings.isEmpty());
        QVERIFY(errors.isEmpty());
    }

    void pausedChats() {
        using namespace echo;
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        const auto language = qEnvironmentVariable("ECHO_TEST_LANGUAGE", "en");
        const bool ru = language == "ru";
        QVERIFY(write(dir.filePath("language"), language.toUtf8()));
        QDir().mkpath(dir.filePath("theme"));
        if (!qEnvironmentVariableIsSet("ECHO_TEST_DARK"))
            QVERIFY(write(dir.filePath("theme/colors.toml"),
                          "background = \"#F7F6F1\"\nforeground = \"#1B1C1A\"\n"));
        Translator translator(dir.filePath("language"));
        QCoreApplication::installTranslator(&translator);
        Theme theme(dir.path());
        Look look(&theme);
        Account a, b, c;
        const auto regular = sample::prepare(a, b, ru);
        a.preferences["torOnly"] = true;
        const auto tor = sample::conversation(a, c, ru ? "Ирина" : "Irene", "🐼",
                                              ru ? "Встретимся у входа?" : "Meet by the entrance?");
        a.chat(tor).prefs["draft"] = ru ? "В шесть" : "At six";
        const auto pending = a.invite(ru ? "Саша" : "Alex", {});
        a.preferences["torOnly"] = false;
        auto vault = std::make_unique<Vault>(dir.filePath("data"), dir.filePath("conf"));
        vault->save(a.serialize());
        vault->close();
        Backend backend(std::make_unique<Session>(std::move(vault),
                                                  std::make_unique<RelayPool>(QStringList{}), nullptr,
                                                  Session::Startup::Automatic, std::make_unique<TorStub>()),
                        nullptr);
        connect(&backend, &Backend::appearance, &look, &Look::update);
        QQmlApplicationEngine engine;
        QSignalSpy warnings(&engine, &QQmlApplicationEngine::warnings), errors(&backend, &Backend::error);
        engine.rootContext()->setContextProperty("translator", &translator);
        engine.rootContext()->setContextProperty("theme", &theme);
        engine.rootContext()->setContextProperty("backend", &backend);
        engine.rootContext()->setContextProperty("look", &look);
        engine.addImageProvider("echo", new EchoImages);
        engine.load(QUrl("qrc:/Main.qml"));
        QVERIFY(!engine.rootObjects().isEmpty());
        auto *window = qobject_cast<QQuickWindow *>(engine.rootObjects().first());
        QVERIFY(window);
        window->resize(1200, 864);
        QVERIFY(QTest::qWaitForWindowExposed(window));
        window->requestActivate();
        const auto find = [window](const QString &name) {
            return item(window->contentItem(), name);
        };
        const auto click = [&](const QString &name) {
            QSignalSpy frame(window, &QQuickWindow::frameSwapped);
            window->update();
            QVERIFY(frame.wait(1500));
            auto *button = find(name);
            QVERIFY2(button && button->isVisible() && button->isEnabled(), qPrintable(name));
            const auto pos = button->mapToScene(button->boundingRect().center()).toPoint();
            QVERIFY(QRect(QPoint{}, window->size()).contains(pos));
            QTest::mouseClick(window, Qt::LeftButton, {}, pos);
        };
        const auto shot = [window](const QString &name) {
            if (qEnvironmentVariableIsSet("ECHO_TEST_SHOTS")) {
                QTest::qWait(200);
                QVERIFY(
                    window->grabWindow().save(qEnvironmentVariable("ECHO_TEST_SHOTS") + "/" + name + ".png"));
            }
        };
        backend.start();
        QTRY_COMPARE(backend.chats().size(), 7);
        QTRY_VERIFY(find("currentNetwork") && find("currentNetwork")->isVisible());
        QVERIFY(!find("currentNetwork")->property("tor").toBool());
        QVERIFY(find("pausedNetwork")->property("tor").toBool());
        QVERIFY(!backend.posts().isEmpty());
        click("chatRow_" + pending);
        QTRY_COMPARE(backend.selected(), pending);
        QVERIFY(!backend.chat().contains("invite"));
        QVERIFY(!find("messageInput")->isVisible());
        click("chatRow_" + tor);
        QTRY_COMPARE(backend.selected(), tor);
        QCOMPARE(backend.messages()->rowCount(), 1);
        QVERIFY(!backend.chat()["callable"].toBool());
        QVERIFY(!find("messageInput")->isVisible());
        QVERIFY(find("pausedChat")->isVisible());
        shot("paused-tor");
        window->resize(340, 440);
        shot("paused-compact");
        click("pausedChat");
        QTRY_VERIFY(find("torOnly") && find("torOnly")->isVisible());
        click("torOnly");
        QTRY_VERIFY(backend.torOnly() && backend.chat()["writable"].toBool());
        QVERIFY(backend.posts().isEmpty());
        QTest::keyClick(window, Qt::Key_Escape);
        QTRY_VERIFY(find("messageInput") && find("messageInput")->isVisible());
        QCOMPARE(find("messageInput")->property("text").toString(), a.chat(tor).prefs["draft"].toString());
        QVERIFY(!find("pausedChat")->isVisible());
        window->resize(1200, 864);
        QTRY_VERIFY(find("currentNetwork")->isVisible() && find("currentNetwork")->property("tor").toBool());
        QVERIFY(!find("pausedNetwork")->property("tor").toBool());
        click("chatRow_" + regular);
        QTRY_COMPARE(backend.selected(), regular);
        QVERIFY(find("pausedChat")->isVisible());
        QVERIFY(!find("sendMessage")->isVisible());
        QCOMPARE(backend.messages()->rowCount(), 6);
        shot("paused-regular");
        backend.run("pref", {{"key", "torOnly"}, {"value", false}});
        QTRY_VERIFY(!backend.torOnly() && find("messageInput")->isVisible());
        QCOMPARE(backend.selected(), regular);
        QCOMPARE(backend.messages()->rowCount(), 6);
        QVERIFY(!backend.posts().isEmpty());
        QVERIFY(warnings.isEmpty());
        QVERIFY(errors.isEmpty());
    }

    void conversationStaysVisible() {
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        const auto language = qEnvironmentVariable("ECHO_TEST_LANGUAGE", "en");
        QVERIFY(write(dir.filePath("language"), language.toUtf8()));
        QDir().mkpath(dir.filePath("theme"));
        if (!qEnvironmentVariableIsSet("ECHO_TEST_DARK"))
            QVERIFY(write(dir.filePath("theme/colors.toml"),
                          "background = \"#F7F6F1\"\nforeground = \"#1B1C1A\"\n"));
        Translator translator(dir.filePath("language"));
        QCoreApplication::installTranslator(&translator);
        Theme theme(dir.path());
        Look look(&theme);
        auto vault = std::make_unique<echo::Vault>(dir.filePath("data"), dir.filePath("conf"));
        echo::Account a, b;
        const auto id = sample::prepare(a, b, language == "ru");
        // The system message at the start of the conversation has its own date.
        a.chat(id).created = a.chat(id).history.items.first().value("ts").toInteger() - 2 * 86400000LL;
        vault->save(a.serialize());
        vault->close();
        auto offline = std::make_unique<echo::RelayPool>(QStringList{});
        auto phone = std::make_unique<CallStub>();
        const auto *port = phone.get();
        Backend backend(std::make_unique<echo::Session>(std::move(vault), std::move(offline)), nullptr,
                        std::move(phone));
        connect(&backend, &Backend::appearance, &look, &Look::update);
        QStringList warnings;
        QQmlApplicationEngine engine;
        connect(&engine, &QQmlEngine::warnings, this, [&](const QList<QQmlError> &errors) {
            for (const auto &error : errors)
                warnings << error.toString();
        });
        QSignalSpy issues(&backend, &Backend::error);
        engine.rootContext()->setContextProperty("translator", &translator);
        engine.rootContext()->setContextProperty("theme", &theme);
        engine.rootContext()->setContextProperty("backend", &backend);
        engine.rootContext()->setContextProperty("look", &look);
        engine.addImageProvider("echo", new EchoImages);
        engine.load(QUrl("qrc:/Main.qml"));
        QVERIFY(!engine.rootObjects().isEmpty());
        auto *window = qobject_cast<QQuickWindow *>(engine.rootObjects().first());
        QVERIFY(window);
        window->resize(1200, 864);
        QVERIFY(QTest::qWaitForWindowExposed(window));
        window->requestActivate();
        const auto open = [&](int expected) {
            QVERIFY(QMetaObject::invokeMethod(window, "openChat", Q_ARG(QVariant, id), Q_ARG(QVariant, "")));
            QTRY_COMPARE(backend.messages()->rowCount(), expected);
            QTRY_VERIFY(item(window->contentItem(), "bubbleText"));
        };
        const auto shot = [&](const QString &name) {
            if (!qEnvironmentVariableIsSet("ECHO_TEST_SHOTS"))
                return;
            QTest::qWait(300);
            QVERIFY(window->grabWindow().save(qEnvironmentVariable("ECHO_TEST_SHOTS") + "/" + name + ".png"));
        };
        backend.start();
        QTRY_COMPARE(backend.chats().size(), 5);
        QVERIFY(a.chat(id).history.unread > 0);
        open(6);
        QTRY_COMPARE(backend.chat()["unread"].toInt(), 0);
        QTest::qWait(2800);
        QCOMPARE(backend.messages()->rowCount(), 6);
        auto *day = item(window->contentItem(), "messageDay");
        QVERIFY(day && day->isVisible());
        auto *bubble = item(window->contentItem(), "bubble");
        QVERIFY(bubble);
        auto *messageText = item(bubble, "bubbleText");
        auto *metadata = item(bubble, "bubbleMetadata");
        QVERIFY(messageText && metadata);
        const auto textBounds = messageText->mapRectToItem(bubble, messageText->boundingRect());
        const auto timeBounds = metadata->mapRectToItem(bubble, metadata->boundingRect());
        QVERIFY(!textBounds.intersects(timeBounds));
        shot("conversation");
        const auto bounds = [](QQuickItem *it) {
            return it->mapRectToScene(it->boundingRect());
        };
        const auto trailingMargin = [&](QQuickItem *it) {
            return translator.rtl() ? bounds(it).left() : window->width() - bounds(it).right();
        };
        auto *scan = item(window->contentItem(), "scanButton");
        auto *writeButton = item(window->contentItem(), "write");
        QVERIFY(scan && scan->isVisible() && writeButton && writeButton->isVisible());
        QCOMPARE(bounds(writeButton).center().y(), bounds(scan).center().y());
        QVERIFY(trailingMargin(writeButton) + writeButton->width() <= trailingMargin(scan));
        QTest::mouseClick(window, Qt::LeftButton, {}, bounds(writeButton).center().toPoint());
        QTRY_VERIFY(item(window->contentItem(), "recipientSearch"));
        QTest::keyClick(window, Qt::Key_Escape);
        QTRY_COMPARE(window->property("page").toString(), "chat");
        QTest::keyClick(window, Qt::Key_Escape);
        QTRY_COMPARE(window->property("page").toString(), "home");
        open(6);
        window->resize(385, 744);
        shot("compact");
        window->resize(1200, 864);
        auto *input = item(window->contentItem(), "messageInput");
        auto *tabs = item(window->contentItem(), "chatTabs");
        auto *bar = item(window->contentItem(), "composer");
        QVERIFY(input && tabs && bar);
        QTRY_COMPARE(bounds(bar).top(), bounds(tabs).top());
        look.update({{"preferences", QJsonObject{{"size", "xl"}}}});
        QTRY_COMPARE(bar->height(), tabs->height());
        shot("conversation-xl");
        look.update({});
        input->forceActiveFocus();
        const QByteArray text = "www.example.org" + QByteArray(" A long message that wraps.").repeated(10);
        for (const char key : text)
            QTest::keyClick(window, key);
        QTRY_VERIFY(bar->height() > tabs->height());
        auto *send = item(window->contentItem(), "sendMessage");
        QVERIFY(send);
        QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier,
                          send->mapToScene(send->boundingRect().center()).toPoint());
        QTest::mouseMove(window, QPoint(window->width() / 2, 10));
        QTRY_COMPARE(backend.messages()->rowCount(), 7);
        QTRY_VERIFY(input->property("text").toString().isEmpty());
        QTRY_COMPARE(bar->height(), tabs->height());
        QTest::qWait(2800);
        QCOMPARE(backend.messages()->rowCount(), 7);
        const auto last = [&] {
            return backend.messages()->data(backend.messages()->index(6), Qt::UserRole).toMap();
        };
        QCOMPARE(last()["text"].toString(), QString::fromLatin1(text));
        const auto sentId = last()["uid"].toString();
        QVERIFY(!sentId.isEmpty());
        auto *timeline = item(window->contentItem(), "messages");
        auto *info = item(window->contentItem(), "chatInfo");
        QVERIFY(timeline && info);
        for (const auto width : {1680, 900, 840, 385}) {
            window->resize(width, 864);
            QVERIFY(QTest::qWaitForWindowExposed(window));
            QTRY_VERIFY(item(window->contentItem(), "linkedBubble"));
            auto *link = item(window->contentItem(), "linkedBubble");
            QTRY_VERIFY(trailingMargin(info) >= 0 && trailingMargin(info) <= 24);
            QTRY_COMPARE(trailingMargin(send), trailingMargin(info));
            QVERIFY(input->width() >= timeline->width() - 200);
            // Only the gutters, bubble padding and the message menu need space beside the text.
            QTRY_VERIFY(link->width() >= timeline->width() - 100);
            QTRY_VERIFY(link->mapToItem(timeline, QPointF(10, link->height())).y() <= timeline->height());
            shot(QString("message-%1").arg(width));
            QTest::mouseClick(window, Qt::LeftButton, {}, link->mapToScene(QPointF(90, 10)).toPoint());
            QTRY_COMPARE(window->property("dialog").toString(), "webLink");
            QTRY_VERIFY(item(window->contentItem(), "linkHost"));
            QCOMPARE(item(window->contentItem(), "linkHost")->property("text").toString(), "www.example.org");
            QTest::keyClick(window, Qt::Key_Escape);
            QTRY_VERIFY(window->property("dialog").toString().isEmpty());
        }
        const auto oldest = backend.messages()
                                ->data(backend.messages()->index(0), Qt::UserRole)
                                .toMap()
                                .value("uid")
                                .toString();
        QVERIFY(QMetaObject::invokeMethod(window, "openChat", Q_ARG(QVariant, id), Q_ARG(QVariant, oldest)));
        QTRY_VERIFY(!timeline->property("stick").toBool());
        QTRY_VERIFY(!timeline->property("atYEnd").toBool());
        window->resize(385, 565);
        QTRY_VERIFY(timeline->height() < 515);
        QVERIFY(!timeline->property("atYEnd").toBool());
        window->resize(1200, 864);
        input->setProperty("text", "Not sent");
        QTRY_COMPARE(backend.chat()["prefs"].toMap()["draft"].toString(), "Not sent");
        const auto incoming = QJsonObject{{"chat", id},
                                          {"ts", echo::Account::now()},
                                          {"sender", b.chats.first().roster.self().author.key},
                                          {"name", "Maya"},
                                          {"data", QJsonObject{{"k", "offer"},
                                                               {"sdp", "v=0 synthetic"},
                                                               {"cid", "1234567890abcdef"},
                                                               {"video", true}}}};
        backend.calls()->incoming(backend.chat(), incoming, false);
        QVERIFY(!port->captured);
        QTRY_VERIFY(item(window->contentItem(), "callView"));
        shot("incoming");
        backend.calls()->accept();
        QTRY_VERIFY(port->captured);
        QTRY_COMPARE(backend.calls()->info()["status"].toString(), "connected");
        backend.calls()->toggleCamera();
        backend.calls()->toggleMute();
        QVERIFY(port->muted && !port->cameraOn);
        backend.password({}, "test only");
        QTRY_VERIFY(backend.profile()["protected"].toBool());
        backend.lock();
        QTRY_VERIFY(backend.locked());
        QVERIFY(!port->captured);
        QVERIFY(!backend.calls()->active());
        QCOMPARE(backend.messages()->rowCount(), 0);
        backend.unlock("test only");
        QTRY_VERIFY(!backend.locked());
        open(7);
        QCOMPARE(last()["uid"].toString(), sentId);
        QVERIFY(!last().contains("expiresIn"));
        QTRY_COMPARE(item(window->contentItem(), "messageInput")->property("text").toString(), "Not sent");
        QString group;
        for (const auto &chat : backend.chats())
            if (chat.toMap().value("group").toBool())
                group = chat.toMap().value("id").toString();
        QVERIFY(!group.isEmpty());
        QVERIFY(QMetaObject::invokeMethod(window, "openChat", Q_ARG(QVariant, group), Q_ARG(QVariant, "")));
        QTRY_COMPARE(backend.messages()->rowCount(), 1);
        auto *composer = item(window->contentItem(), "messageInput");
        QVERIFY(composer);
        composer->forceActiveFocus();
        composer->setProperty("text", "@zo");
        composer->setProperty("cursorPosition", 3);
        QTRY_VERIFY(item(window->contentItem(), "mentions")->isVisible());
        shot("mention");
        QTest::keyClick(window, Qt::Key_Return);
        QTRY_COMPARE(composer->property("text").toString(), "@Zoë ");
        for (const char ch : QByteArray(":wave"))
            QTest::keyClick(window, ch);
        QTRY_VERIFY(item(window->contentItem(), "emojiSuggestions")->isVisible());
        QVERIFY(!item(window->contentItem(), "mentions")->isVisible());
        QTest::keyClick(window, Qt::Key_Return);
        QCOMPARE(composer->property("text").toString(), "@Zoë 👋");
        QTest::keyClick(window, Qt::Key_Return);
        QTRY_COMPARE(backend.messages()->rowCount(), 2);
        QCOMPARE(backend.messages()
                     ->data(backend.messages()->index(1), Qt::UserRole)
                     .toMap()["mn"]
                     .toList()
                     .size(),
                 1);
        QCOMPARE(backend.posts().size(), 1);
        QVERIFY(backend.newPosts());
        QTest::keyClick(window, Qt::Key_3, Qt::ControlModifier);
        QTRY_COMPARE(window->property("page").toString(), "posts");
        QTRY_VERIFY(item(window->contentItem(), "postCard"));
        QTRY_VERIFY(!backend.newPosts());
        shot("feed");
        window->resize(380, 760);
        shot("feed-compact");
        window->resize(1200, 864);
        const auto click = [&](const QString &name) {
            QTRY_VERIFY(item(window->contentItem(), name));
            auto *button = item(window->contentItem(), name);
            QVERIFY(button->isEnabled() && button->isVisible());
            QVERIFY(QMetaObject::invokeMethod(button, "clicked"));
        };
        click("postMenu");
        QTRY_COMPARE(window->property("dialog").toString(), "postMenu");
        shot("postMenu");
        QTest::keyClick(window, Qt::Key_Escape);
        click("replyPost");
        QTRY_VERIFY(item(window->contentItem(), "postReply"));
        auto *reply = item(window->contentItem(), "postReply");
        reply->forceActiveFocus();
        reply->setProperty("text", "Another reply :joy");
        reply->setProperty("cursorPosition", 18);
        QTRY_VERIFY(item(reply, "emojiSuggestions")->isVisible());
        QTest::keyClick(window, Qt::Key_Escape);
        QCOMPARE(window->property("dialog").toString(), "postReplies");
        QCOMPARE(reply->property("text").toString(), "Another reply :joy");
        QVERIFY(!item(reply, "emojiSuggestions")->isVisible());
        reply->setProperty("text", "Another reply");
        click("submitPostReply");
        QTRY_COMPARE(backend.posts().first().toMap()["replies"].toList().size(), 2);
        QTRY_VERIFY(window->property("dialog").toString().isEmpty());
        click("composePost");
        QTRY_VERIFY(item(window->contentItem(), "postText"));
        item(window->contentItem(), "postText")->setProperty("text", "A new post");
        shot("composePost");
        click("publishPost");
        QTRY_COMPARE(backend.posts().size(), 2);
        QCOMPARE(backend.posts().first().toMap()["text"].toString(), "A new post");
        QVERIFY(window->property("dialog").toString().isEmpty());
        QVERIFY2(warnings.isEmpty(), qPrintable(warnings.join('\n')));
        QVERIFY(issues.isEmpty());
        QCoreApplication::removeTranslator(&translator);
    }

    void windowLoadsAndAnswersTheKeyboard() {
        QTemporaryDir dir;
        QVERIFY(dir.isValid());
        QVERIFY(write(dir.filePath("language"),
                      qgetenv("ECHO_TEST_LANGUAGE").isEmpty() ? "en" : qgetenv("ECHO_TEST_LANGUAGE")));
        QDir().mkpath(dir.filePath("theme"));
        if (!qEnvironmentVariableIsSet("ECHO_TEST_DARK"))
            QVERIFY(write(dir.filePath("theme/colors.toml"),
                          "background = \"#F7F6F1\"\nforeground = \"#1B1C1A\"\n"));
        Translator translator(dir.filePath("language"));
        QCoreApplication::installTranslator(&translator);
        Theme theme(dir.path());
        Look look(&theme);
        auto vault = std::make_unique<echo::Vault>(dir.filePath("data"), dir.filePath("conf"));
        auto offline = std::make_unique<echo::RelayPool>(QStringList{});
        Backend backend(std::make_unique<echo::Session>(std::move(vault), std::move(offline), nullptr,
                                                        echo::Session::Startup::Interactive),
                        nullptr);
        connect(&backend, &Backend::appearance, &look, &Look::update);
        QStringList warnings;
        QQmlApplicationEngine engine;
        connect(&engine, &QQmlEngine::warnings, this, [&](const QList<QQmlError> &errors) {
            for (const auto &error : errors)
                warnings << error.toString();
        });
        QSignalSpy issues(&backend, &Backend::error);
        engine.rootContext()->setContextProperty("translator", &translator);
        engine.rootContext()->setContextProperty("theme", &theme);
        engine.rootContext()->setContextProperty("backend", &backend);
        engine.rootContext()->setContextProperty("look", &look);
        engine.addImageProvider("echo", new EchoImages);
        engine.load(QUrl("qrc:/Main.qml"));
        QVERIFY(!engine.rootObjects().isEmpty());
        auto *window = qobject_cast<QQuickWindow *>(engine.rootObjects().first());
        QVERIFY(window);
        window->resize(1200, 864);
        QVERIFY(QTest::qWaitForWindowExposed(window));
        window->requestActivate();
        backend.start();
        QTRY_VERIFY(backend.ready());
        QTRY_VERIFY(!backend.busy());
        const auto find = [&](const QString &name) {
            return item(window->contentItem(), name);
        };
        const auto shot = [&](const QString &name) {
            if (!qEnvironmentVariableIsSet("ECHO_TEST_SHOTS"))
                return;
            QTest::qWait(300);
            const auto path = qEnvironmentVariable("ECHO_TEST_SHOTS") + "/" + name + ".png";
            QVERIFY(window->grabWindow().save(path));
        };
        QTRY_VERIFY(find("firstName"));
        QVERIFY(find("torOnly") && find("torOnly")->isVisible());
        QVERIFY(!find("connectionSetup"));
        shot("welcome");
        find("firstName")->forceActiveFocus();
        for (const char ch : QByteArray("Ada"))
            QTest::keyClick(window, ch);
        QTest::keyClick(window, Qt::Key_Return);
        QTRY_COMPARE(backend.profile()["name"].toString(), "Ada");
        QTRY_VERIFY(find("writeFirst"));
        QVERIFY(find("write") && find("write")->isVisible());
        shot("home");
        QTest::keyClick(window, Qt::Key_N, Qt::ControlModifier);
        QTRY_VERIFY(find("recipientSearch"));
        shot("write");
        QTest::keyClick(window, Qt::Key_Return);
        if (!find("recipientName"))
            QMetaObject::invokeMethod(find("newContact"), "clicked");
        QTRY_VERIFY(find("recipientName"));
        shot("compose");
        auto *first = find("firstMessage");
        QVERIFY(first);
        first->forceActiveFocus();
        for (const char ch : QByteArray(":roc"))
            QTest::keyClick(window, ch);
        QTRY_VERIFY(item(first, "emojiSuggestions")->isVisible());
        shot("emoji-invite");
        QTest::keyClick(window, Qt::Key_Return);
        QCOMPARE(first->property("text").toString(), "🚀");
        QCOMPARE(window->property("page").toString(), "compose");
        QTest::keyClick(window, Qt::Key_Escape);
        QMetaObject::invokeMethod(window, "go", Q_ARG(QVariant, "group"), Q_ARG(QVariant, QVariantMap{}));
        QTRY_VERIFY(find("groupName"));
        shot("group");
        find("groupName")->forceActiveFocus();
        for (const char ch : QByteArray("Writers"))
            QTest::keyClick(window, ch);
        QTest::keyClick(window, Qt::Key_Return);
        QTRY_COMPARE(backend.chat()["name"].toString(), "Writers");
        QTRY_VERIFY(find("messageInput"));
        find("messageInput")->forceActiveFocus();
        for (const char ch : QByteArray("See you at the library?"))
            QTest::keyClick(window, ch);
        QTest::keyClick(window, Qt::Key_Return);
        QTRY_COMPARE(backend.messages()->rowCount(), 1);
        QTRY_VERIFY(find("bubbleText"));
        shot("chat");
        window->setProperty("dialog", "payment");
        QTRY_VERIFY(find("paymentAmount"));
        find("paymentAmount")->setProperty("text", "12,50");
        find("paymentName")->setProperty("text", "Test User");
        find("paymentIban")->setProperty("text", "ZZ3900000000001");
        QVERIFY(QMetaObject::invokeMethod(find("sendPayment"), "clicked"));
        QTRY_COMPARE(backend.messages()->rowCount(), 2);
        QTRY_VERIFY(find("paymentCard"));
        QVERIFY(QMetaObject::invokeMethod(find("paymentCard"), "clicked"));
        QTRY_VERIFY(find("paymentQr") && find("paymentQr")->isVisible());
        shot("payment");
        QTest::keyClick(window, Qt::Key_Escape);
        window->setProperty("dialog", "location");
        QTRY_VERIFY(find("latitude"));
        find("latitude")->setProperty("text", "12.345678");
        find("longitude")->setProperty("text", "-12.34567");
        QVERIFY(QMetaObject::invokeMethod(find("sendLocation"), "clicked"));
        QTRY_COMPARE(backend.messages()->rowCount(), 3);
        QTRY_VERIFY(find("locationCard"));
        QVERIFY(QMetaObject::invokeMethod(find("locationCard"), "clicked"));
        QTRY_COMPARE(window->property("dialog").toString(), "location");
        shot("location");
        QTest::keyClick(window, Qt::Key_Escape);
        shot("cards");
        window->setProperty("dialog", "groupPicture");
        QTRY_VERIFY(find("saveGroupPicture"));
        QImage swatch(100, 100, QImage::Format_RGB32);
        swatch.fill(QColor("#1e688e"));
        const auto avatar = Media::avatar(swatch);
        QVERIFY(!avatar.isEmpty());
        emit backend.photoSelected(avatar);
        shot("groupPicture");
        QVERIFY(QMetaObject::invokeMethod(find("saveGroupPicture"), "clicked"));
        QTRY_COMPARE(backend.chat().value("photo").toString(), avatar);
        for (const auto kind :
             {"help",         "scan",      "share",  "accept",      "message",    "remove",     "strict",
              "chatActions",  "forget",    "rename", "member",      "kick",       "reset",      "inviteGroup",
              "forward",      "password",  "search", "emoji",       "contact",    "attach",     "poll",
              "schedule",     "scheduled", "post",   "postReplies", "reportPost", "sharePost",  "postMenu",
              "postSettings", "voice",     "upload", "attachment",  "handOver",   "leaveGroup", "unlink",
              "book",         "call"}) {
            window->setProperty("dialog", kind);
            QCoreApplication::processEvents();
            QVERIFY(find("sheet"));
            auto *close = find("closeSheet");
            auto *title = find("sheetTitle");
            QVERIFY(close && title);
            QVERIFY(!title->mapRectToItem(close, title->boundingRect()).intersects(close->boundingRect()));
        }
        window->setProperty("dialog", "");
        for (auto page : {"info", "settings", "appearance", "posts", "contacts", "devices", "link"}) {
            window->setProperty("page", page);
            QCoreApplication::processEvents();
            shot(page);
        }
        QTRY_VERIFY(find("showDeviceCode"));
        QMetaObject::invokeMethod(find("showDeviceCode"), "clicked");
        QTRY_COMPARE(backend.profile()["devices"].toList().size(), 1);
        QTRY_VERIFY(find("linkQR")->isVisible());
        shot("pairing");
        QVERIFY2(warnings.isEmpty(), qPrintable(warnings.join('\n')));
        QVERIFY(issues.isEmpty());
        QCoreApplication::removeTranslator(&translator);
    }
};

QTEST_MAIN(EchoTests)
#include "echolinux_tests.moc"
