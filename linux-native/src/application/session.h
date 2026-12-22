#pragma once
#include "account.h"
#include "ports.h"
#include <functional>
#include <memory>
#include <QElapsedTimer>
#include <QSet>

class QTimer;

namespace echo {
// All commands, relay events and timers are serialized on one QObject thread.
// Callers receive only a projection and a result, never the working account.
class Session final : public QObject {
    Q_OBJECT
public:
    using Command = std::function<QString(Account &)>;
    enum class Startup { Automatic, Interactive, TorOnly };
    Session(std::unique_ptr<Repository> store, std::unique_ptr<Transport> transport,
            std::unique_ptr<BlobStore> blobs = {}, Startup startup = Startup::Automatic,
            std::unique_ptr<TorClient> tor = {});
    void start(const QByteArray &passphrase = {});
    void confirmConnection(bool useTor, bool askAtStartup);
    void execute(const QString &action, const Command &command);
    void changePassphrase(const QByteArray &oldPassword, const QByteArray &newPassword);
    void lock();
    void stop();
    void reconnect();
    void uploadFile(const QString &chat, const QString &path, const QString &caption, int voiceDuration = 0);
    void uploadPost(const QString &chat, const QByteArray &photo, const QJsonObject &payload);
    void forward(const QJsonObject &input);
    void downloadFile(const QString &chat, const QString &uid, const QString &target = {});
signals:
    void snapshot(const QJsonObject &state);
    void finished(const QString &action, const QString &result);
    void failed(const QString &action, const QString &reason);
    void online(int count);
    void relayActivity(int total, bool retrying);
    void connectionEvent(const echo::ConnectionEvent &event);
    void torProgress(int percent);
    void locked();
    void transferring(bool busy);
    void media(const QByteArray &bytes, const QString &mime, const QString &chat, const QString &uid);
    void newMessage(const QString &id, const QString &name, const QString &text);
    void callSignal(const QJsonObject &signal);

private:
    std::unique_ptr<Repository> store;
    Transport *transport;
    BlobStore *blobs;
    const bool torForced;
    bool promptAtStartup;
    TorClient *tor;
    QElapsedTimer bootstrapTime, torProgressTime;
    quint16 activePort = 0;
    std::optional<Account> pendingStart;
    bool torOnly = false;
    QString transferAction;
    QSet<QString> pendingEvents;
    QList<qint64> fetchTimes;
    QMap<QString, qint64> retries;
    void syncTransport();
    void syncDevices();
    void finishDeviceJob(const QString &device, const QString &job, const QJsonObject &result);
    void handleEvent(const QJsonObject &event, const QByteArray &unpacked);
    void relayUpload(const QJsonObject &event);
    void relayDownload(const QJsonObject &event);
    void completeTransfer();
    void attach(const QString &chat, const QByteArray &bytes, const QJsonObject &attributes,
                const QJsonObject &payload, const QString &action,
                const std::function<bool(const Account &)> &validSource = {});
    QTimer *timer;
    std::optional<Account> current;
    bool protectedProfile = false;
    bool storageFailed = false;
    void activate(Account &&account, bool save = false);

    bool routeReady() const { return !torOnly || activePort != 0; }

    void updateRoute();
    void logTorStatus();
    void publish();
    void commit(Account &&next);
    void receive(const QJsonObject &event);
    void acknowledge(const QString &id);
    void maintain();
    void fault(const QString &operation, const std::exception &e);
};
} // namespace echo
