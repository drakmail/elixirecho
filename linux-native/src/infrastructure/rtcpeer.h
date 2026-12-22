#pragma once
#include <QObject>
#include <memory>

namespace echo {
// One unicast DTLS-SRTP connection. Group calls build a small mesh of peers.
// Codec frames are Opus packets (48 kHz) and compressed VP8 frames (90 kHz).
class RtcPeer final : public QObject {
    Q_OBJECT
public:
    explicit RtcPeer(const QStringList &stun, QObject *parent = nullptr);
    ~RtcPeer() override;
    void start(bool video, const QString &offer = {});
    void answer(const QString &sdp);
    void send(bool video, const QByteArray &frame, quint32 timestamp);
    void requestKeyframe();
signals:
    void description(const QString &sdp);
    void connected();
    void failed();
    void keyframeRequested();
    void frame(bool video, const QByteArray &data, quint32 timestamp);

private:
    struct Impl;
    std::unique_ptr<Impl> impl;
    void publish();
    void receive(bool video, const QByteArray &data);
};
} // namespace echo
