#include "rtcpeer.h"
#include <QElapsedTimer>
#include <QMutex>
#include <QRandomGenerator>
#include <QTimer>
#include <QtEndian>
#include <rtc/rtc.hpp>

namespace echo {
namespace {
using PC = rtc::PeerConnection;
using SDP = rtc::Description;

void require(bool ok) {
    if (!ok)
        throw std::invalid_argument("Unsupported WebRTC description");
}

// RFC 7741, one VP8 partition per frame. libdatachannel supplies the RTP
// header, timestamps, sequence numbers, marker and SRTP protection.
class Vp8Packetizer final : public rtc::RtpPacketizer {
public:
    using RtpPacketizer::RtpPacketizer;

    std::vector<rtc::binary> fragment(rtc::binary data) override {
        std::vector<rtc::binary> payloads;
        constexpr size_t mtu = 1100;
        for (size_t pos = 0; pos < data.size(); pos += mtu) {
            const auto end = std::min(pos + mtu, data.size());
            auto &packet = payloads.emplace_back();
            packet.reserve(1 + end - pos);
            packet.push_back(pos == 0 ? std::byte{0x10} : std::byte{0});
            packet.insert(packet.end(), data.begin() + pos, data.begin() + end);
        }
        return payloads;
    }
};

struct Format {
    std::string mid;
    int payload = -1;
};

Format selectFormat(const SDP &description, bool video) {
    const auto codec = video ? "vp8" : "opus";
    for (int i = 0; i < description.mediaCount(); ++i) {
        auto v = description.media(i);
        const auto *entry = std::get_if<const SDP::Media *>(&v);
        if (!entry || (*entry)->isRemoved() || (*entry)->type() != (video ? "video" : "audio"))
            continue;
        for (auto pt : (*entry)->payloadTypes()) {
            const auto *map = (*entry)->rtpMap(pt);
            if (!map || map->clockRate != (video ? 90000 : 48000) || pt < 96 || pt > 127)
                continue;
            if (QString::fromStdString(map->format).toLower() == codec)
                return {(*entry)->mid(), pt};
        }
    }
    throw std::invalid_argument("Missing required call codec");
}

SDP parse(const QString &sdp, SDP::Type type) {
    require(sdp.startsWith("v=0") && sdp.size() <= 30000 && !sdp.contains(QChar(0)));
    SDP d(sdp.toStdString(), type);
    require(d.mediaCount() >= 1 && d.mediaCount() <= 8 && d.fingerprint() && d.fingerprint()->isValid() &&
            d.candidates().size() <= 96);
    return d;
}
} // namespace

struct RtcPeer::Impl {
    // No callbacks can post to the QObject after shutdown. Packets are
    // processed on the owner's event loop, including wrap-around detection.
    struct Gate {
        QMutex mutex;
        RtcPeer *owner = nullptr;
        int pending = 0;

        template <typename Handler> void post(Handler fn, bool packet = false) {
            QMutexLocker lock(&mutex);
            if (!owner || (packet && pending > 512))
                return;
            ++pending;
            QMetaObject::invokeMethod(
                owner,
                [this, target = owner, fn = std::move(fn)] {
                    {
                        QMutexLocker lock(&mutex);
                        --pending;
                    }
                    fn(target);
                },
                Qt::QueuedConnection);
        }
    };

    std::shared_ptr<Gate> gate = std::make_shared<Gate>();
    std::unique_ptr<PC> pc;

    struct Stream {
        std::shared_ptr<rtc::Track> track;
        quint32 start = 0;
        int payload = -1;
        std::string mid;
    };

    Stream sound, picture;
    QByteArray assembling;
    quint16 sequence = 0;
    quint32 timestamp = 0;
    QElapsedTimer requested;
    bool published = false;

    void stream(bool video, const Format &format) {
        const auto ssrc = QRandomGenerator::system()->generate() | 1u;
        auto &m = video ? picture : sound;
        m.payload = format.payload;
        m.mid = format.mid;
        SDP::Media media = [&]() -> SDP::Media {
            if (video) {
                SDP::Video desc(m.mid, SDP::Direction::SendRecv);
                desc.addVP8Codec(m.payload);
                return desc;
            }
            SDP::Audio desc(m.mid, SDP::Direction::SendRecv);
            desc.addOpusCodec(m.payload);
            return desc;
        }();
        media.addSSRC(ssrc, "echo", "echo", video ? "camera" : "microphone");
        m.track = pc->addTrack(media);
        auto config =
            std::make_shared<rtc::RtpPacketizationConfig>(ssrc, "echo", m.payload, video ? 90000 : 48000);
        m.start = config->startTimestamp;
        std::shared_ptr<rtc::RtpPacketizer> packets;
        if (video)
            packets = std::make_shared<Vp8Packetizer>(config);
        else
            packets = std::make_shared<rtc::OpusRtpPacketizer>(config);
        packets->addToChain(std::make_shared<rtc::RtcpSrReporter>(config));
        packets->addToChain(std::make_shared<rtc::RtcpNackResponder>(video ? 256 : 64));
        if (video)
            packets->addToChain(std::make_shared<rtc::PliHandler>(
                [weak = gate] { weak->post([](RtcPeer *p) { emit p->keyframeRequested(); }); }));
        packets->addToChain(std::make_shared<rtc::RtcpReceivingSession>());
        m.track->setMediaHandler(packets);
        m.track->onMessage(
            [weak = gate, video](rtc::binary packet) {
                if (packet.size() < 12 || packet.size() > 16384)
                    return;
                QByteArray data(reinterpret_cast<const char *>(packet.data()), packet.size());
                weak->post([video, data](RtcPeer *p) { p->receive(video, data); }, true);
            },
            nullptr);
    }
};

RtcPeer::RtcPeer(const QStringList &stun, QObject *parent) : QObject(parent), impl(std::make_unique<Impl>()) {
    impl->gate->owner = this;
    rtc::Configuration config;
    config.disableAutoNegotiation = true;
    config.forceMediaTransport = true;
    for (const auto &server : stun)
        config.iceServers.emplace_back(server.toStdString());
    impl->pc = std::make_unique<PC>(config);
    impl->pc->onGatheringStateChange([gate = impl->gate](PC::GatheringState state) {
        if (state == PC::GatheringState::Complete)
            gate->post([](RtcPeer *p) { p->publish(); });
    });
    impl->pc->onStateChange([gate = impl->gate](PC::State state) {
        gate->post([state](RtcPeer *p) {
            if (state == PC::State::Connected)
                emit p->connected();
            else if (state == PC::State::Failed || state == PC::State::Closed)
                emit p->failed();
            else if (state == PC::State::Disconnected)
                QTimer::singleShot(7000, p, [p] {
                    if (p->impl->pc->state() != PC::State::Connected)
                        emit p->failed();
                });
        });
    });
}

RtcPeer::~RtcPeer() {
    {
        QMutexLocker lock(&impl->gate->mutex);
        impl->gate->owner = nullptr;
    }
    impl->pc->resetCallbacks();
    try {
        impl->pc->close();
    } catch (const std::exception &) {
    }
}

void RtcPeer::start(bool video, const QString &offer) {
    require(!impl->sound.track);
    if (offer.isEmpty()) {
        impl->stream(false, {"0", 111});
        if (video)
            impl->stream(true, {"1", 96});
        impl->pc->setLocalDescription(SDP::Type::Offer);
    } else {
        const auto remote = parse(offer, SDP::Type::Offer);
        impl->stream(false, selectFormat(remote, false));
        if (video)
            impl->stream(true, selectFormat(remote, true));
        impl->pc->setRemoteDescription(remote);
        impl->pc->setLocalDescription(SDP::Type::Answer);
    }
    QTimer::singleShot(3200, this, &RtcPeer::publish);
}

void RtcPeer::answer(const QString &sdp) {
    auto remote = parse(sdp, SDP::Type::Answer);
    for (bool video : {false, true}) {
        const auto &m = video ? impl->picture : impl->sound;
        if (!m.track)
            continue;
        const auto f = selectFormat(remote, video);
        require(f.payload == m.payload && f.mid == m.mid);
    }
    impl->pc->setRemoteDescription(remote);
}

void RtcPeer::publish() {
    if (impl->published)
        return;
    impl->published = true;
    try {
        const auto d = impl->pc->localDescription();
        require(d.has_value());
        const auto sdp = QString::fromStdString(d->generateSdp());
        require(sdp.size() <= 30000);
        emit description(sdp);
    } catch (const std::exception &) {
        emit failed();
    }
}

void RtcPeer::send(bool video, const QByteArray &frame, quint32 timestamp) {
    const auto &m = video ? impl->picture : impl->sound;
    if (!m.track || !m.track->isOpen() || frame.isEmpty())
        return;
    try {
        m.track->sendFrame(reinterpret_cast<const std::byte *>(frame.constData()), frame.size(),
                           rtc::FrameInfo(m.start + timestamp));
    } catch (const std::exception &) {
        emit failed();
    }
}

void RtcPeer::requestKeyframe() {
    if (!impl->picture.track || !impl->picture.track->isOpen() ||
        (impl->requested.isValid() && impl->requested.elapsed() < 700))
        return;
    impl->requested.start();
    try {
        impl->picture.track->requestKeyframe();
    } catch (const std::exception &) {
    }
}

void RtcPeer::receive(bool video, const QByteArray &data) {
    const auto *p = reinterpret_cast<const uchar *>(data.constData());
    int end = data.size();
    if (end < 12 || (p[0] >> 6) != 2 ||
        (p[1] & 0x7f) != (video ? impl->picture.payload : impl->sound.payload))
        return;
    int pos = 12 + (p[0] & 15) * 4;
    if (p[0] & 0x20)
        end -= p[end - 1];
    if (p[0] & 0x10) {
        if (pos + 4 > end)
            return;
        pos += 4 + 4 * qFromBigEndian<quint16>(p + pos + 2);
    }
    if (pos >= end)
        return;
    const auto ts = qFromBigEndian<quint32>(p + 4);
    if (!video) {
        if (end - pos <= 4096)
            emit frame(false, data.mid(pos, end - pos), ts);
        return;
    }
    const auto seq = qFromBigEndian<quint16>(p + 2);
    const auto descriptor = p[pos++];
    if (descriptor & 0x80) {
        if (pos >= end)
            return;
        const auto ext = p[pos++];
        if (ext & 0x80) {
            if (pos >= end)
                return;
            pos += (p[pos] & 0x80) ? 2 : 1;
        }
        if (ext & 0x40)
            ++pos;
        if (ext & 0x30)
            ++pos;
    }
    if (pos >= end)
        return;
    const bool start = (descriptor & 0x17) == 0x10;
    if (start) {
        impl->assembling.clear();
        impl->timestamp = ts;
    } else if (impl->assembling.isEmpty() || ts != impl->timestamp || seq != quint16(impl->sequence + 1)) {
        impl->assembling.clear();
        requestKeyframe();
        return;
    }
    if (impl->assembling.size() + end - pos > 1024 * 1024) {
        impl->assembling.clear();
        return;
    }
    impl->sequence = seq;
    impl->assembling.append(data.constData() + pos, end - pos);
    if (p[1] & 0x80)
        emit frame(true, std::exchange(impl->assembling, {}), ts);
}
} // namespace echo
