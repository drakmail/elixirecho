#pragma once
#include <QJsonObject>
#include <QMap>
#include <QObject>
#include <QTimer>
#include <QVariantMap>
#include <memory>

namespace echo {
class CallPort : public QObject {
    Q_OBJECT
public:
    using QObject::QObject;
    virtual bool start(bool video, bool group) = 0;
    virtual void stop() = 0;
    virtual void connectTo(const QString &key, const QString &remoteOffer) = 0;
    virtual void answer(const QString &key, const QString &sdp) = 0;
    virtual void drop(const QString &key) = 0;
    virtual void mute(bool muted) = 0;
    virtual void camera(bool enabled) = 0;
    virtual void display(const QString &key, QObject *sink) = 0;
    virtual void ring(bool active) = 0;
signals:
    void description(const QString &key, const QString &sdp);
    void connected(const QString &key);
    void failed(const QString &key);
    void mediaFailed();
};

class Calls final : public QObject {
    Q_OBJECT
    Q_PROPERTY(QVariantMap info READ info NOTIFY changed)
    Q_PROPERTY(bool active READ active NOTIFY changed)
    Q_PROPERTY(QVariantMap ongoing READ ongoing NOTIFY ongoingChanged)
public:
    explicit Calls(std::unique_ptr<CallPort> port);
    ~Calls() override;

    bool active() const { return !cid.isEmpty(); }

    QVariantMap info() const;
    QVariantMap ongoing() const;
    void dial(const QVariantMap &conversation, bool video);
    void incoming(const QVariantMap &conversation, const QJsonObject &packet, bool audible);
    void refresh(const QVariantMap &conversation);
    void reset();
    void missedSignal();

    QString conversation() const { return chat; }

    Q_INVOKABLE void accept();
    Q_INVOKABLE void hangup();
    Q_INVOKABLE void toggleMute();
    Q_INVOKABLE void toggleCamera();
    Q_INVOKABLE void display(const QString &key, QObject *sink);
signals:
    void changed();
    void ongoingChanged();
    void send(const QString &chat, const QJsonObject &signal);
    void ended(const QString &reason);
    void ringing(const QString &chat, const QString &name);

private:
    struct Peer {
        QString name;
        qint64 created;
        bool offered;
        qint64 remoteTs = 0;
        bool answered = false;
        bool connected = false;
    };

    struct Live {
        QString id;
        bool video = false;
        QMap<QString, qint64> participants;
    };

    QMap<QString, Live> live;
    QMap<QString, Peer> peers;
    std::unique_ptr<CallPort> port;
    QTimer timer;
    QString chat, cid, self, name, offer, phase, caller, remoteKey;
    bool group = false, video = false, muted = false, cameraOn = false, outgoing = false;
    qint64 started = 0, connectedAt = 0, lastAnnouncement = 0;
    void prepare(const QVariantMap &c, bool withVideo, const QString &callId, bool initiator);
    void begin();
    void finish(const QString &reason, bool notify);
    void signalPeer(const QString &kind, const QString &to = {}, const QString &sdp = {});
    void connectTo(const QString &key, const QString &name, const QString &sdp = {}, qint64 remoteTs = 0);
    void drop(const QString &key);
    void tick();
};
} // namespace echo
