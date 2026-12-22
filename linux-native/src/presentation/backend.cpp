#include "backend.h"
#include "application/commands.h"
#include "domain/content.h"
#include "domain/bot.h"
#include "domain/vcard.h"
#include "look.h"
#include <QClipboard>
#include <QDateTime>
#include <QDesktopServices>
#include <QGuiApplication>
#include <QImageReader>
#include <QVideoFrame>
#include <QFileInfo>
#include <QElapsedTimer>
#include "protocol/attachment.h"
#include <QLocale>
#include <QRegularExpression>

using namespace echo;

namespace {
bool quiet(const QString &action) {
    if (action == "postsSeen" || action == "postFilter")
        return true;
    return action == "call" || action == "locationUpdate" || action == "upload" || action == "download" ||
           action == "read" || action == "chatPref" || action == "pref" || action == "dismiss" ||
           action == "receive" || action == "ack" || action == "timer";
}
} // namespace

Backend::Backend(std::unique_ptr<Session> engine, FilePicker *picker, std::unique_ptr<CallPort> calling,
                 std::unique_ptr<LocationPort> location, std::unique_ptr<BotDirectory> lookup)
    : session(engine.release()), files(picker), phone(std::move(calling)), places(std::move(location)),
      directory(std::move(lookup)) {
    session->moveToThread(&worker);
    autosave.setSingleShot(true);
    autosave.setInterval(650);
    connect(&autosave, &QTimer::timeout, this, &Backend::saveDrafts);
    releasePosts.setSingleShot(true);
    connect(&releasePosts, &QTimer::timeout, this, &Backend::refreshPosts);
    connect(&worker, &QThread::finished, session, &QObject::deleteLater);
    connect(session, &Session::snapshot, this, &Backend::update);
    connect(session, &Session::torProgress, this, &Backend::setTorProgress);
    connect(session, &Session::connectionEvent, &log, &TorLog::append);
    connect(session, &Session::relayActivity, this, [this](int total, bool again) {
        totalRelays = total;
        retrying = again;
        emit onlineChanged();
    });
    connect(session, &Session::online, this, [this](int number) {
        activeRelays = number;
        emit onlineChanged();
    });
    connect(session, &Session::newMessage, this, &Backend::notify);
    connect(&places, &Location::transmit, this, &Backend::run);
    connect(&places, &Location::unavailable, this,
            [this] { emit error("locate", tr("Location is unavailable. Enter the coordinates manually.")); });
    connect(session, &Session::callSignal, this, [this](const QJsonObject &packet) {
        const auto c = conversation(packet["chat"].toString());
        const auto muted = c["prefs"].toMap().value("muted").toLongLong();
        const auto audible = state["preferences"].toMap().value("notifications", true).toBool() &&
                             muted >= 0 && muted <= Account::now();
        phone.incoming(c, packet, audible);
    });
    connect(&phone, &Calls::send, this, [this](const QString &id, const QJsonObject &packet) {
        run("call", {{"chat", id}, {"signal", packet.toVariantMap()}});
    });
    connect(&phone, &Calls::ringing, this, [this](const QString &id, const QString &name) {
        if (!audio.recording())
            closePreview();
        const auto muted = conversation(id)["prefs"].toMap().value("muted").toLongLong();
        if (state["preferences"].toMap().value("notifications", true).toBool() && muted >= 0 &&
            muted <= Account::now())
            emit notify(id, name, tr("Incoming call"));
    });
    connect(session, &Session::locked, this, [this] {
        autosave.stop();
        drafts.clear();
        if (directory)
            directory->setTorProxy(std::nullopt);
        torPort = 0;
        log.clear();
        setTorProgress(-2);
        checking.clear();
        checks.clear();
        emit botChecksChanged();
        places.stop();
        phone.reset();
        closePreview();
        pendingFile.clear();
        postPhoto.clear();
        ++pickerGeneration;
        pendingCaption.clear();
        state.clear();
        selectedChat.clear();
        selectedId.clear();
        conversations.clear();
        records = {};
        refreshPosts();
        model.update({}, {});
        initialized = true;
        isLocked = true;
        pending = 0;
        emit busyChanged();
        emit changed();
    });
    connect(session, &Session::finished, this, [this](const QString &action, const QString &result) {
        finish(action);
        if (action == "location")
            places.sent(result);
        emit done(action, result);
    });
    connect(session, &Session::failed, this, [this](const QString &action, const QString &code) {
        finish(action);
        if (action == "upload")
            audio.cleanupRecording();
        if (action == "location")
            places.sent({});
        if (action == "locationUpdate" && !places.sharing().isEmpty())
            places.stop();
        if (action == "call")
            phone.missedSignal();
        emit error(action, errorText(code));
    });
    connect(session, &Session::transferring, this, [this](bool on) {
        transfer = on;
        if (!on)
            audio.cleanupRecording();
        emit transferChanged();
    });
    connect(session, &Session::media, this,
            [this](const QByteArray &data, const QString &mime, const QString &id, const QString &uid) {
                if (isLocked || phone.active() || previewChat != id || previewUid != uid)
                    return;
                audio.show(data, mime);
            });
    connect(&audio, &Media::error, this, [this](const QString &message) { emit error("media", message); });
    connect(&audio, &Media::ready, this, [this](const QString &id, const QString &path, int duration) {
        if (isLocked || id != selectedId) {
            audio.cleanupRecording();
            return;
        }
        QMetaObject::invokeMethod(
            session, [s = session, id, path, duration] { s->uploadFile(id, path, {}, duration); });
    });
    if (files) {
        connect(files, &FilePicker::saveSelected, this, [this](const QUrl &url) {
            QMetaObject::invokeMethod(session,
                                      [s = session, id = fileChat, uid = fileUid, path = url.toLocalFile()] {
                                          s->downloadFile(id, uid, path);
                                      });
        });
        connect(files, &FilePicker::failed, this,
                [this](const QString &reason) { emit error("file", reason); });
        connect(files, &FilePicker::openSelected, this, &Backend::picked);
    }
    worker.setObjectName("Echo session");
    worker.start();
}

Backend::~Backend() {
    if (directory)
        directory->cancel();
    saveDrafts();
    places.stop();
    phone.hangup();
    QMetaObject::invokeMethod(session, &Session::stop, Qt::BlockingQueuedConnection);
    worker.quit();
    worker.wait();
}

void Backend::checkBot(const QString &domain, const QString &fingerprint) {
    if (!canCheckBots() || domain.isEmpty() || bot::domain(domain) != domain || fingerprint.size() != 22)
        return;
    // Use only an operator declared by the signed introduction or the roster.
    const auto matches = [&](const QVariantMap &info) {
        return info.value("domain") == domain && info.value("fingerprint") == fingerprint;
    };
    bool known = matches(state.value("preview").toMap().value("botInfo").toMap());
    if (!selectedChat.value("paused").toBool())
        for (const auto &person : selectedChat.value("people").toList())
            known |= matches(person.toMap().value("botInfo").toMap());
    if (!known)
        return;
    const auto key = domain + "/" + fingerprint;
    if (checking == key)
        return;
    if (!checking.isEmpty()) {
        directory->cancel();
        checks.remove(checking);
    }
    checking = key;
    checks[key] = "checking";
    emit botChecksChanged();
    directory->fetch(domain, [this, key, fingerprint](const QByteArray &document) {
        if (checking != key || isLocked)
            return;
        checking.clear();
        checks[key] = bot::checkDirectory(document, fingerprint);
        emit botChecksChanged();
    });
}

QStringList Backend::avatars() const {
    return QStringLiteral("🦊 🐻 🐼 🦁 🐸 🐙 🦉 🐝 🌻 🚀 🎸 ☕").split(' ');
}

QStringList Backend::reactions() const {
    return History::reactions();
}

void Backend::start() {
    unlock({});
}

QVariantMap Backend::conversation(const QString &id) const {
    for (const auto &value : conversations) {
        const auto c = value.toMap();
        if (c["id"] == id)
            return c;
    }
    return {};
}

void Backend::dial(bool video) {
    if (activeRelays < 1) {
        emit error("call", tr("Connect to a relay before making a call."));
        return;
    }
    if (isLocked || !selectedChat.value("callable").toBool())
        return;
    closePreview();
    phone.dial(selectedChat, video);
}

void Backend::begin() {
    if (++pending == 1)
        emit busyChanged();
}

void Backend::finish(const QString &action) {
    if (!quiet(action) && pending > 0 && --pending == 0)
        emit busyChanged();
}

void Backend::setTorProgress(int value) {
    if (bootstrap == value)
        return;
    bootstrap = value;
    emit torProgressChanged();
}

void Backend::update(QJsonObject view) {
    initialized = true;
    isLocked = false;
    if (!view.value("torOnly").toBool())
        log.clear();
    setTorProgress(view.take("torProgress").toInt(-2));
    const auto port = quint16(view.take("torPort").toInt());
    if (directory && (view["torOnly"].toBool() != torOnly() || port != torPort)) {
        if (view["torOnly"].toBool() && !port)
            directory->cancel();
        else
            directory->setTorProxy(port ? std::optional(port) : std::nullopt);
        checking.clear();
        checks.clear();
        emit botChecksChanged();
    }
    torPort = port;
    records = view.take("chats").toArray();
    if (!places.sharing().isEmpty()) {
        QJsonObject live;
        for (const auto item : std::as_const(records))
            if (item.toObject()["id"] == places.sharing())
                live = item.toObject();
        places.refresh(live);
    }
    conversations.clear();
    for (const auto entry : std::as_const(records)) {
        auto c = entry.toObject();
        const auto list = c.take("items").toArray();
        if (!list.isEmpty())
            c.insert("last", list.last());
        conversations.append(c.toVariantMap());
    }
    state = view.toVariantMap();
    refreshSelection();
    refreshPosts();
    if (phone.active())
        phone.refresh(conversation(phone.conversation()));
    emit appearance(view);
    emit changed();
}

void Backend::refreshPosts() {
    const auto prefs = state.value("preferences").toMap();
    const auto muted = prefs.value("postsMuted").toStringList();
    const auto seen = prefs.value(torOnly() ? "torPostsSeen" : "postsSeen").toLongLong();
    const auto now = Account::now();
    qint64 next = 0;
    bool unread = false;
    QList<QJsonObject> visible;
    for (const QJsonValue group : std::as_const(records)) {
        if (!group["group"].toBool() || !group["writable"].toBool() || group["prefs"]["archived"].toBool())
            continue;
        for (const auto entry : group["posts"].toArray()) {
            const auto post = entry.toObject();
            if (muted.contains(group["id"].toString() + ':' + post["author"].toString()))
                continue;
            const auto at = post["visibleAt"].toInteger();
            if (at > now) {
                if (!next || at < next)
                    next = at;
                continue;
            }
            if (!post["mine"].toBool() && std::max(at, post["arrived"].toInteger()) > seen)
                unread = true;
            visible.append(post);
        }
    }
    releasePosts.stop();
    if (next)
        releasePosts.start(int(qMin<qint64>(next - now + 10, 3600000)));
    std::stable_sort(visible.begin(), visible.end(), [](const auto &a, const auto &b) {
        return a["visibleAt"].toInteger() > b["visibleAt"].toInteger();
    });
    QVariantList list;
    for (const auto &post : std::as_const(visible))
        list.append(post.toVariantMap());
    if (list == feed && unread == unreadPosts)
        return;
    feed = std::move(list);
    unreadPosts = unread;
    emit postsChanged();
}

void Backend::refreshSelection() {
    for (const auto entry : std::as_const(records)) {
        auto c = entry.toObject();
        if (c["id"] == selectedId) {
            const auto items = c.take("items").toArray();
            selectedChat = c.toVariantMap();
            model.update(selectedId, items);
            return;
        }
    }
    selectedId.clear();
    selectedChat.clear();
    model.update({}, {});
}

void Backend::select(const QString &id) {
    if (selectedId == id)
        return;
    closePreview();
    selectedId = id;
    refreshSelection();
    emit changed();
}

void Backend::stageDraft(const QString &id, const QString &text) {
    if (isLocked || id.isEmpty() || selectedId != id ||
        selectedChat["prefs"].toMap().value("strict").toMap().value("active").toBool())
        return;
    drafts[id] = text.left(10000);
    autosave.start();
}

void Backend::saveDrafts() {
    autosave.stop();
    auto changes = std::exchange(drafts, {});
    for (const auto &[id, text] : changes.asKeyValueRange()) {
        const auto chat = conversation(id);
        if (chat.isEmpty() || chat["prefs"].toMap().value("draft").toString() == text)
            continue;
        run("chatPref", {{"chat", id}, {"key", "draft"}, {"value", text}});
    }
}

void Backend::run(const QString &operation, const QVariantMap &input) {
    if (!quiet(operation))
        begin();
    auto fields = QJsonObject::fromVariantMap(input);
    if (!fields.contains("chat"))
        fields["chat"] = selectedId;
    if (operation == "send" || operation == "forget" || operation == "schedule")
        drafts.remove(fields.value("chat").toString());
    QMetaObject::invokeMethod(session, [s = session, operation, fields] {
        if (operation == "forward")
            s->forward(fields);
        else
            s->execute(operation, [&](Account &a) { return perform(a, operation, fields); });
    });
}

void Backend::unlock(const QString &passphrase) {
    begin();
    QMetaObject::invokeMethod(session, [s = session, p = passphrase.toUtf8()]() mutable {
        s->start(p);
        p.fill(0);
    });
}

void Backend::confirmConnection(bool useTor, bool askAtStartup) {
    if (busy() || !state.value("chooseConnection").toBool())
        return;
    begin();
    QMetaObject::invokeMethod(
        session, [s = session, useTor, askAtStartup] { s->confirmConnection(useTor, askAtStartup); });
}

void Backend::password(const QString &oldPassword, const QString &newPassword) {
    begin();
    QMetaObject::invokeMethod(session,
                              [s = session, old = oldPassword.toUtf8(), p = newPassword.toUtf8()]() mutable {
                                  s->changePassphrase(old, p);
                                  old.fill(0);
                                  p.fill(0);
                              });
}

void Backend::lock() {
    if (!state.value("protected").toBool())
        return;
    saveDrafts();
    places.stop();
    phone.hangup();
    audio.stop();
    QMetaObject::invokeMethod(session, &Session::lock);
}

void Backend::reconnect() {
    QMetaObject::invokeMethod(session, &Session::reconnect);
}

void Backend::copy(const QString &text) {
    if (auto *clipboard = QGuiApplication::clipboard())
        clipboard->setText(text);
}

QString Backend::paste() const {
    return QGuiApplication::clipboard()->text();
}

QString Backend::qrFromClipboard() const {
    const auto image = QGuiApplication::clipboard()->image();
    if (image.isNull())
        return paste().trimmed();
    return EchoImages::scan(image);
}

void Backend::scanFile() {
    ++pickerGeneration;
    fileUse = FileUse::QR;
    if (files)
        files->openFile(tr("Choose a QR code"));
}

void Backend::choosePhoto() {
    ++pickerGeneration;
    fileUse = FileUse::Photo;
    if (files)
        files->openFile(tr("Choose a photo"));
}

void Backend::choosePostPhoto() {
    if (isLocked || !files || transfer)
        return;
    ++pickerGeneration;
    fileUse = FileUse::Post;
    files->openFile(tr("Choose a photo"));
}

void Backend::clearPostPhoto() {
    if (fileUse == FileUse::Post)
        ++pickerGeneration;
    postPhoto.clear();
}

void Backend::publishPhoto(const QString &chat, const QString &caption, const QString &category, bool share) {
    if (isLocked || transfer || postPhoto.isEmpty())
        return;
    begin();
    const QJsonObject payload{{"t", "post"}, {"text", caption}, {"p", category}, {"os", share}};
    QMetaObject::invokeMethod(
        session, [s = session, chat, photo = postPhoto, payload] { s->uploadPost(chat, photo, payload); });
}

void Backend::chooseContacts() {
    ++pickerGeneration;
    fileUse = FileUse::Contacts;
    if (files)
        files->openFile(tr("Choose a contact card"));
}

void Backend::picked(const QUrl &url) {
    if (!initialized || isLocked || !url.isLocalFile())
        return;
    if (fileUse == FileUse::Attachment) {
        const auto info = QFileInfo(url.toLocalFile());
        if (!info.isFile() || info.size() < 1 || info.size() > attachment::MaxBytes) {
            emit error("file", errorText("size"));
            return;
        }
        pendingFile = info.absoluteFilePath();
        emit fileChosen(info.fileName(), info.size(), pendingCaption);
        return;
    }
    QMetaObject::invokeMethod(session, [this, path = url.toLocalFile(), use = fileUse,
                                        attempt = pickerGeneration] {
        if (use == FileUse::Contacts) {
            QFile file(path);
            QJsonArray contacts;
            if (QFileInfo(file).isFile() && file.open(QIODevice::ReadOnly))
                contacts = readContactCards(file.read(1000001));
            QMetaObject::invokeMethod(this, [this, attempt, contacts] {
                if (isLocked || attempt != pickerGeneration)
                    return;
                if (contacts.isEmpty())
                    emit error("contacts", tr("Choose a vCard file up to 1 MB with a name, phone or email."));
                else
                    emit contactsSelected(contacts.toVariantList());
            });
            return;
        }
        QImageReader reader(path);
        reader.setAutoTransform(true);
        const auto size = reader.size();
        QString result;
        QByteArray photo;
        if (size.isValid() && qint64(size.width()) * size.height() <= 40000000 &&
            QList<QByteArray>{"jpeg", "png", "webp", "bmp"}.contains(reader.format())) {
            const int limit = use == FileUse::Photo ? 768 : use == FileUse::Post ? 1600 : 2500;
            if (std::max(size.width(), size.height()) > limit)
                reader.setScaledSize(size.scaled(limit, limit, Qt::KeepAspectRatio));
            const auto image = reader.read();
            if (use == FileUse::Post)
                photo = Media::postPhoto(image);
            else
                result = use == FileUse::Photo ? Media::avatar(image) : EchoImages::scan(image);
        }
        QMetaObject::invokeMethod(this, [this, result, use, attempt, photo] {
            if (isLocked || attempt != pickerGeneration)
                return;
            if (use == FileUse::Post) {
                if (photo.isEmpty())
                    emit error("photo", tr("Choose a smaller PNG, JPEG or WebP picture."));
                else {
                    postPhoto = photo;
                    emit postPhotoSelected("data:image/jpeg;base64," + QString::fromLatin1(photo.toBase64()));
                }
            } else if (use == FileUse::Photo) {
                if (result.isEmpty())
                    emit error("photo", tr("Choose a smaller PNG, JPEG or WebP picture."));
                else
                    emit photoSelected(result);
            } else if (result.isEmpty())
                emit error("qr", tr("No Echo QR code was found."));
            else
                emit scanned(result);
        });
    });
}

void Backend::share(const QString &way, const QString &url, const QString &contact) {
    if (way == "copy") {
        copy(url);
        return;
    }
    if (!url.startsWith("https://elixirecho.org/app/#i="))
        return;
    const auto body = QUrl::toPercentEncoding(url);
    QByteArray target;
    if (way == "email") {
        target = "mailto:" + QUrl::toPercentEncoding(contact, "@") + "?subject=Echo&body=" + body;
    } else {
        auto number = contact;
        number.remove(QRegularExpression("[^0-9]"));
        if (way == "sms")
            target = "sms:" + (contact.startsWith('+') ? QByteArray("+") : QByteArray{}) + number.toLatin1() +
                     "?body=" + body;
        else if (way == "whatsapp")
            target = "https://wa.me/" + number.toLatin1() + "?text=" + body;
    }
    if (target.isEmpty() || !QDesktopServices::openUrl(QUrl::fromEncoded(target)))
        emit error("share", tr("Could not open the app. You can copy the link instead."));
}

QString Backend::paymentQr(const QVariantMap &data) const {
    return Look::qr(content::epcText(QJsonObject::fromVariantMap(data)));
}

QString Backend::amount(qint64 cents) const {
    return QLocale().toCurrencyString(cents / 100.0, QStringLiteral("€"), 2);
}

void Backend::openMap(const QVariantMap &position) {
    const auto point = content::position(QJsonObject::fromVariantMap(position));
    if (point.isEmpty())
        return;
    const auto lat = QString::number(point["lat"].toDouble(), 'f', 6);
    const auto lon = QString::number(point["lon"].toDouble(), 'f', 6);
    const QUrl url("https://www.openstreetmap.org/?mlat=" + lat + "&mlon=" + lon + "#map=16/" + lat + "/" +
                   lon);
    if (!QDesktopServices::openUrl(url))
        emit error("map", tr("Could not open the map."));
}

QString Backend::when(qint64 timestamp, bool day) const {
    const auto dt = QDateTime::fromMSecsSinceEpoch(timestamp);
    const auto today = QDate::currentDate();
    if (day) {
        if (dt.date() == today)
            return tr("Today");
        if (dt.date() == today.addDays(-1))
            return tr("Yesterday");
        return QLocale().toString(dt.date(), QLocale::LongFormat);
    }
    return QLocale().toString(dt.time(), QLocale::ShortFormat);
}

QString Backend::errorText(const QString &code) const {
    if (code == "payment")
        return tr("Check the amount, recipient and IBAN.");
    if (code == "position")
        return tr("Check the latitude and longitude.");
    if (code == "deviceLink")
        return tr("This device link is invalid or has expired.");
    if (code == "deviceLimit")
        return tr("Unlink an existing device first. You can link up to four devices.");
    if (code == "linkTransfer")
        return tr("Could not transfer the archive. Echo will try again.");
    if (code == "offline")
        return tr("File transfer is unavailable offline.");
    if (code == "routeChanged")
        return tr("Network settings changed. Start the file transfer again.");
    if (code == "paused")
        return tr("This chat is paused in the current connection mode.");
    if (code == "file")
        return tr("Cannot read or write this file.");
    if (code == "size")
        return tr("Choose a non-empty file of up to 20 MB.");
    if (code == "upload")
        return tr("The file could not be uploaded. Try again.");
    if (code == "changed")
        return tr(
            "The chat changed during the upload. Check the members and privacy settings before sending again.");
    if (code == "shared")
        return tr("You already shared this post in that group.");
    if (code == "download")
        return tr("Cannot download or verify this file.");
    if (code == "name")
        return tr("Enter a name.");
    if (code == "invitation")
        return tr("This is not a valid Echo invitation.");
    if (code == "own")
        return tr("You created this invitation. Share it with someone else.");
    if (code == "tor")
        return tr(
            "This invitation lists only .onion relays. Echo for Linux uses public relays even through Tor.");
    if (code == "length")
        return tr("Check the length of the message.");
    if (code == "storage")
        return tr("Could not save your profile. Check disk space and file permissions.");
    if (code == "corrupt")
        return tr("Could not open the profile. The original file was kept.");
    if (code == "missingKey")
        return tr("The local key file is missing. Restore it together with your profile.");
    if (code == "password")
        return tr("Incorrect passphrase or damaged profile.");
    if (code == "locked")
        return tr("Unlock Echo first.");
    if (code == "content")
        return tr("Check the message and try again.");
    if (code == "schedule")
        return tr("Pick a time in the future.");
    if (code == "queue")
        return tr("The outgoing queue is full. Check the connection.");
    if (code == "missing")
        return tr("This chat or message is no longer available.");
    if (code == "unavailable")
        return tr("This action is unavailable in this chat.");
    return tr("Echo could not complete the action.");
}

QVariantList Backend::mentions(const QString &query) const {
    const auto fold = [](const QString &word) {
        static const QRegularExpression accents(QStringLiteral("\\p{M}"));
        return word.normalized(QString::NormalizationForm_D).remove(accents).toCaseFolded();
    };
    QVariantList matches;
    const auto needle = fold(query);
    for (const auto &item : selectedChat["people"].toList()) {
        const auto member = item.toMap();
        if (member["mine"].toBool())
            continue;
        for (const auto &word : member["name"].toString().simplified().split(' ')) {
            if (!fold(word).startsWith(needle))
                continue;
            matches.append(member);
            break;
        }
        if (matches.size() >= 8)
            break;
    }
    return matches;
}

QVariantList Backend::search(const QString &text, bool all) const {
    const auto query = text.trimmed();
    QVariantList matches;
    for (auto entry : records) {
        const auto c = entry.toObject();
        if (!all && c["id"] != selectedId)
            continue;
        if (all && c["name"].toString().contains(query, Qt::CaseInsensitive))
            matches.append(QVariantMap{{"id", c["id"].toString()}, {"name", c["name"].toString()}});
        if (query.isEmpty())
            continue;
        const auto items = c["items"].toArray();
        for (auto i = items.size() - 1; i >= 0 && matches.size() < 200; --i) {
            const auto m = items.at(i).toObject();
            auto message = m["text"].toString();
            if (message.isEmpty())
                message = m["file"]["name"].toString();
            const int at = int(message.indexOf(query, 0, Qt::CaseInsensitive));
            if (at == -1)
                continue;
            matches.append(QVariantMap{{"id", c["id"].toString()},
                                       {"name", c["name"].toString()},
                                       {"uid", m["uid"].toString()},
                                       {"preview", message.mid(std::max(at - 40, 0), 120).simplified()}});
        }
        if (matches.size() >= 200)
            break;
    }
    return matches;
}

void Backend::chooseFile(const QString &caption) {
    if (!files || selectedId.isEmpty() || transfer)
        return;
    ++pickerGeneration;
    fileUse = FileUse::Attachment;
    fileChat = selectedId;
    pendingCaption = caption;
    files->openFile(tr("File or photo"));
}

void Backend::sendFile(const QString &caption) {
    if (pendingFile.isEmpty() || transfer || fileChat != selectedId)
        return;
    QMetaObject::invokeMethod(session, [s = session, id = fileChat, path = pendingFile, caption] {
        s->uploadFile(id, path, caption);
    });
}

void Backend::closePreview() {
    previewUid.clear();
    previewChat.clear();
    audio.stop();
}

void Backend::receiveFile(const QString &uid, const QString &name, bool preview, const QString &chat) {
    if (transfer || !files)
        return;
    fileChat = chat.isEmpty() ? selectedId : chat;
    fileUid = uid;
    if (preview) {
        previewUid = uid;
        previewChat = fileChat;
        QMetaObject::invokeMethod(session, [s = session, id = fileChat, uid] { s->downloadFile(id, uid); });
    } else {
        const auto filename = QFileInfo(name).fileName();
        files->saveFile(filename.isEmpty() || filename.startsWith('.') ? "attachment" : filename);
    }
}

void Backend::scanCamera(QVideoSink *sink) {
    disconnect(camera);
    if (!sink)
        return;
    camera = connect(
        sink, &QVideoSink::videoFrameChanged, this,
        [this, last = QElapsedTimer{}](const QVideoFrame &frame) mutable {
            if (decoding || !frame.isValid() || (last.isValid() && last.elapsed() < 240))
                return;
            decoding = true;
            last.start();
            auto image = frame.toImage();
            QMetaObject::invokeMethod(session, [this, image] {
                const auto code = EchoImages::scan(image);
                QMetaObject::invokeMethod(this, [this, code] {
                    decoding = false;
                    if (!code.isEmpty() && camera) {
                        disconnect(camera);
                        emit scanned(code);
                    }
                });
            });
        },
        Qt::QueuedConnection);
}
