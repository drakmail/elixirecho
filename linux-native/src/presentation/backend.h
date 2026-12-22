#pragma once
#include "application/filepicker.h"
#include "application/session.h"
#include "application/calls.h"
#include "application/location.h"
#include "application/botdirectory.h"
#include "messages.h"
#include "torlog.h"
#include "media.h"
#include <QQuickTextDocument>
#include <QVideoSink>
#include <QThread>

class Backend final : public QObject {
    Q_OBJECT
    Q_PROPERTY(Media *media READ media CONSTANT)
    Q_PROPERTY(echo::Calls *calls READ calls CONSTANT)
    Q_PROPERTY(echo::Location *location READ location CONSTANT)
    Q_PROPERTY(bool transferring READ transferring NOTIFY transferChanged)
    Q_PROPERTY(bool ready READ ready NOTIFY changed)
    Q_PROPERTY(bool locked READ locked NOTIFY changed)
    Q_PROPERTY(bool busy READ busy NOTIFY busyChanged)
    Q_PROPERTY(int online READ online NOTIFY onlineChanged)
    Q_PROPERTY(int relayTotal READ relayTotal NOTIFY onlineChanged)
    Q_PROPERTY(bool relaysRetrying READ relaysRetrying NOTIFY onlineChanged)
    Q_PROPERTY(bool torOnly READ torOnly NOTIFY changed)
    Q_PROPERTY(int torProgress READ torProgress NOTIFY torProgressChanged)
    Q_PROPERTY(TorLog *torLog READ torLog CONSTANT)
    Q_PROPERTY(QVariantMap profile READ profile NOTIFY changed)
    Q_PROPERTY(QVariantList chats READ chats NOTIFY changed)
    Q_PROPERTY(QVariantList posts READ posts NOTIFY postsChanged)
    Q_PROPERTY(bool newPosts READ newPosts NOTIFY postsChanged)
    Q_PROPERTY(bool canCheckBots READ canCheckBots NOTIFY changed)
    Q_PROPERTY(QVariantMap botChecks READ botChecks NOTIFY botChecksChanged)
    Q_PROPERTY(QVariantMap chat READ chat NOTIFY changed)
    Q_PROPERTY(QString selected READ selected NOTIFY changed)
    Q_PROPERTY(Messages *messages READ messages CONSTANT)
    Q_PROPERTY(QStringList avatars READ avatars CONSTANT)
    Q_PROPERTY(QStringList reactions READ reactions CONSTANT)
public:
    Backend(std::unique_ptr<echo::Session> session, FilePicker *files,
            std::unique_ptr<echo::CallPort> calling = {}, std::unique_ptr<echo::LocationPort> location = {},
            std::unique_ptr<echo::BotDirectory> directory = {});
    ~Backend() override;
    void start();

    Media *media() { return &audio; }

    echo::Calls *calls() { return &phone; }

    echo::Location *location() { return &places; }

    Q_INVOKABLE QString paymentQr(const QVariantMap &data) const;
    Q_INVOKABLE QString amount(qint64 cents) const;
    Q_INVOKABLE void openMap(const QVariantMap &position);
    Q_INVOKABLE QVariantMap linkedText(const QString &source) const;
    Q_INVOKABLE void openLink(const QString &address);
    Q_INVOKABLE void dial(bool video);

    bool transferring() const { return transfer; }

    bool ready() const { return initialized; }

    bool locked() const { return isLocked; }

    bool busy() const { return pending > 0; }

    int online() const { return activeRelays; }

    int relayTotal() const { return totalRelays; }

    bool relaysRetrying() const { return retrying; }

    bool torOnly() const { return state.value("torOnly").toBool(); }

    int torProgress() const { return bootstrap; }

    TorLog *torLog() { return &log; }

    QStringList avatars() const;
    QStringList reactions() const;

    QString selected() const { return selectedId; }

    QVariantMap profile() const { return state; }

    QVariantList posts() const { return feed; }

    bool newPosts() const { return unreadPosts; }

    bool canCheckBots() const {
        return directory && initialized && !isLocked && !state.value("chooseConnection").toBool() &&
               (!torOnly() || torPort != 0);
    }

    QVariantMap botChecks() const { return checks; }

    Q_INVOKABLE void checkBot(const QString &domain, const QString &fingerprint);

    QVariantList chats() const { return conversations; }

    QVariantMap chat() const { return selectedChat; }

    Messages *messages() { return &model; }

    Q_INVOKABLE void select(const QString &id);
    Q_INVOKABLE void stageDraft(const QString &id, const QString &text);
    Q_INVOKABLE void run(const QString &operation, const QVariantMap &input = {});
    Q_INVOKABLE void unlock(const QString &passphrase);
    Q_INVOKABLE void confirmConnection(bool useTor, bool askAtStartup);
    Q_INVOKABLE void password(const QString &oldPassword, const QString &newPassword);
    Q_INVOKABLE void lock();
    Q_INVOKABLE void reconnect();
    Q_INVOKABLE void copy(const QString &text);
    Q_INVOKABLE QString paste() const;
    Q_INVOKABLE void scanFile();
    Q_INVOKABLE void choosePhoto();
    Q_INVOKABLE void choosePostPhoto();
    Q_INVOKABLE void clearPostPhoto();
    Q_INVOKABLE void publishPhoto(const QString &chat, const QString &caption, const QString &category,
                                  bool share);
    Q_INVOKABLE void chooseContacts();
    Q_INVOKABLE void scanCamera(QVideoSink *sink);
    Q_INVOKABLE void chooseFile(const QString &caption);
    Q_INVOKABLE void sendFile(const QString &caption);
    Q_INVOKABLE void receiveFile(const QString &uid, const QString &name, bool preview,
                                 const QString &chat = {});
    Q_INVOKABLE void closePreview();
    Q_INVOKABLE void share(const QString &way, const QString &url, const QString &contact);
    Q_INVOKABLE QVariantList search(const QString &text, bool all) const;
    Q_INVOKABLE QVariantList mentions(const QString &query) const;
    Q_INVOKABLE static QVariantMap emojiSuggestions(const QString &text, int cursor);
    Q_INVOKABLE static QTextDocument *textDocument(QQuickTextDocument *editor);
    Q_INVOKABLE QString when(qint64 timestamp, bool day = false) const;
    Q_INVOKABLE QString errorText(const QString &code) const;
    Q_INVOKABLE QString qrFromClipboard() const;

signals:
    void botChecksChanged();
    void postsChanged();
    void changed();
    void onlineChanged();
    void torProgressChanged();
    void busyChanged();
    void done(const QString &operation, const QString &result);
    void error(const QString &operation, const QString &text);
    void appearance(const QJsonObject &profile);
    void notify(const QString &id, const QString &name, const QString &text);
    void notificationOpened(const QString &id);
    void transferChanged();
    void fileChosen(const QString &name, qint64 size, const QString &caption);
    void scanned(const QString &text);
    void photoSelected(const QString &png);
    void postPhotoSelected(const QString &preview);
    void contactsSelected(const QVariantList &cards);

private:
    void update(QJsonObject view);
    void setTorProgress(int value);
    void finish(const QString &action);
    void begin();
    void refreshSelection();
    void refreshPosts();
    void saveDrafts();
    QVariantMap conversation(const QString &id) const;
    void picked(const QUrl &url);
    QThread worker;
    QTimer autosave;
    QTimer releasePosts;
    QVariantList feed;
    bool unreadPosts = false;
    QMap<QString, QString> drafts;
    echo::Session *session;
    FilePicker *files;
    Messages model;
    TorLog log;
    Media audio;
    echo::Calls phone;
    echo::Location places;
    std::unique_ptr<echo::BotDirectory> directory;
    QVariantMap checks;
    QString checking;
    QMetaObject::Connection camera;
    QString pendingFile, pendingCaption, fileChat, fileUid;
    QString previewChat, previewUid;
    QByteArray postPhoto;
    enum class FileUse { Attachment, QR, Photo, Post, Contacts };
    FileUse fileUse = FileUse::Attachment;
    int pickerGeneration = 0;
    bool transfer = false, decoding = false;
    QString selectedId;
    QVariantMap state, selectedChat;
    QVariantList conversations;
    QJsonArray records;
    bool initialized = false, isLocked = false;
    int pending = 0, activeRelays = 0, totalRelays = 0;
    bool retrying = false;
    int bootstrap = -2;
    quint16 torPort = 0;
};
