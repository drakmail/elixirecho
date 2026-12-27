#include "callmedia.h"
#include "callcodecs.h"
#include "rtcpeer.h"
#include <QAudioDevice>
#include <QAudioSink>
#include <QAudioSource>
#include <QBuffer>
#include <QCamera>
#include <QCameraDevice>
#include <QElapsedTimer>
#include <QMediaCaptureSession>
#include <QMediaDevices>
#include <QPointer>
#include <QRandomGenerator>
#include <QVideoSink>
#include <cmath>

namespace echo {
namespace {
QAudioFormat voiceFormat() {
    QAudioFormat format;
    format.setChannelCount(1);
    format.setSampleFormat(QAudioFormat::Int16);
    format.setSampleRate(CallEncoder::Rate);
    return format;
}

QStringList stunServers() {
    // Draw two from Echo's pool once per call. Only reached after the caller
    // initiates or the recipient explicitly accepts a call.
    QStringList pool{"stun:stun.linphone.org:3478", "stun:stun.ippi.fr:3478",
                     "stun:stun.voys.nl:3478",      "stun:stun.1und1.de:3478",
                     "stun:stun.t-online.de:3478",  "stun:stun.easybell.de:3478",
                     "stun:stun.nextcloud.com:443", "stun:stun.tel.lu:3478"};
    std::shuffle(pool.begin(), pool.end(), *QRandomGenerator::global());
    return pool.mid(0, 2);
}

struct Stream {
    RtcPeer peer;
    CallDecoder decoder;
    QPointer<QVideoSink> sink;
    QPointer<QIODevice> output;
    QAudioSink speaker;
    quint32 expected = 0;
    bool received = false;

    explicit Stream(const QStringList &stun, bool video)
        : peer(stun), decoder(video), speaker(QMediaDevices::defaultAudioOutput(), voiceFormat()) {
        speaker.setBufferSize(CallEncoder::Samples * 2 * 6);
        output = speaker.start();
        if (!output)
            throw std::runtime_error("No audio output");
    }

    ~Stream() { speaker.stop(); }

    void play(const QByteArray &packet, quint32 timestamp) {
        if (!output)
            return;
        if (received) {
            const auto gap = qint32(timestamp - expected);
            if (gap < 0 && gap > -48000)
                return;
            if (gap == CallEncoder::Samples && speaker.bytesFree() >= 4 * CallEncoder::Samples)
                output->write(decoder.audio({})); // Opus loss concealment
        }
        const auto pcm = decoder.audio(packet);
        if (pcm.isEmpty())
            return;
        expected = timestamp + pcm.size() / 2;
        if (!received)
            output->write(QByteArray(2 * CallEncoder::Samples, 0));
        received = true;
        if (speaker.bytesFree() >= pcm.size())
            output->write(pcm);
    }
};
} // namespace

struct DesktopCalls::Ringer {
    QBuffer buffer;
    QAudioSink output{QMediaDevices::defaultAudioOutput(), voiceFormat()};
    QTimer timer;

    Ringer() {
        QByteArray data(CallEncoder::Rate * 2, Qt::Uninitialized);
        auto *samples = reinterpret_cast<qint16 *>(data.data());
        for (int i = 0; i < CallEncoder::Rate; ++i) {
            const double t = double(i) / CallEncoder::Rate;
            const double note = t < 0.24 ? 523.25 : t < 0.48 ? 659.25 : 783.99;
            const double local = std::fmod(t, 0.24);
            const double envelope = qMin(1., local * 70) * std::exp(-12 * local);
            samples[i] = t >= 0.72 ? 0 : qint16(3600 * envelope * std::sin(6.283185307 * note * t));
        }
        buffer.setData(data);
        buffer.open(QIODevice::ReadOnly);
        QObject::connect(&timer, &QTimer::timeout, &buffer, [this] {
            output.stop();
            buffer.seek(0);
            output.start(&buffer);
        });
        timer.start(3200);
        output.start(&buffer);
    }

    ~Ringer() { output.stop(); }
};

struct DesktopCalls::Capture {
    CallEncoder encoder;
    bool video, group, muted = false, forceFrame = true, enabled = true;
    QMap<QString, std::shared_ptr<Stream>> peers;
    QStringList stun = stunServers();
    QPointer<QVideoSink> preview;
    QAudioSource input{QMediaDevices::defaultAudioInput(), voiceFormat()};
    QPointer<QIODevice> microphone;
    QByteArray pcm;
    quint32 sample = 0;
    QElapsedTimer clock;
    qint64 lastVideo = -1000;
    std::unique_ptr<QCamera> camera;
    QMediaCaptureSession capture;
    QVideoSink frames;

    Capture(bool video, bool group) : encoder(video, group), video(video), group(group) {
        input.setBufferSize(CallEncoder::Samples * 2 * 4);
        microphone = input.start();
        if (!microphone)
            throw std::runtime_error("No microphone");
        clock.start();
        if (video) {
            const auto device = QMediaDevices::defaultVideoInput();
            if (device.isNull())
                throw std::runtime_error("No camera");
            camera = std::make_unique<QCamera>(device);
            capture.setCamera(camera.get());
            capture.setVideoSink(&frames);
        }
    }

    ~Capture() {
        if (camera)
            camera->stop();
        input.stop();
        capture.setCamera(nullptr);
        capture.setVideoSink(nullptr);
    }

    void sound() {
        if (!microphone)
            return;
        auto bytes = microphone->readAll();
        if (muted || peers.isEmpty()) {
            sample += bytes.size() / 2;
            pcm.clear();
            return;
        }
        constexpr int block = 2 * CallEncoder::Samples;
        pcm += bytes;
        if (pcm.size() > block * 10) {
            sample += (pcm.size() - block) / 2;
            pcm = pcm.right(block);
        }
        while (pcm.size() >= block) {
            const auto encoded = encoder.audio(pcm.first(block));
            pcm.remove(0, block);
            for (const auto &p : std::as_const(peers))
                p->peer.send(false, encoded, sample);
            sample += CallEncoder::Samples;
        }
    }

    void picture(const QVideoFrame &frame) {
        if (!enabled || !frame.isValid())
            return;
        if (preview)
            preview->setVideoFrame(frame);
        const auto time = clock.elapsed();
        if (peers.isEmpty() || time - lastVideo < (group ? 198 : 63))
            return;
        lastVideo = time;
        const auto encoded = encoder.video(frame.toImage(), std::exchange(forceFrame, false));
        for (const auto &p : std::as_const(peers))
            p->peer.send(true, encoded, quint32(time * 90));
    }
};

DesktopCalls::DesktopCalls() = default;
DesktopCalls::~DesktopCalls() = default;

bool DesktopCalls::start(bool video, bool group) {
    stop();
    if (QMediaDevices::defaultAudioInput().isNull() || QMediaDevices::defaultAudioOutput().isNull())
        return false;
    try {
        devices = std::make_unique<Capture>(video, group);
        auto *d = devices.get();
        connect(d->microphone, &QIODevice::readyRead, &d->frames, [d] { d->sound(); });
        connect(&d->input, &QAudioSource::stateChanged, &d->frames, [this, d](auto state) {
            if (state == QtAudio::StoppedState && d->input.error() != QtAudio::NoError)
                QTimer::singleShot(0, &d->frames, [this] { emit mediaFailed(); });
        });
        if (video) {
            connect(&d->frames, &QVideoSink::videoFrameChanged, &d->frames,
                    [d](const QVideoFrame &f) { d->picture(f); });
            connect(d->camera.get(), &QCamera::errorOccurred, &d->frames,
                    [this, d] { QTimer::singleShot(0, &d->frames, [this] { emit mediaFailed(); }); });
            d->camera->start();
        }
        return true;
    } catch (const std::exception &) {
        stop();
        return false;
    }
}

void DesktopCalls::stop() {
    ringer.reset();
    devices.reset();
}

void DesktopCalls::connectTo(const QString &key, const QString &remoteOffer) {
    if (!devices)
        return;
    auto *d = devices.get();
    auto p = std::make_shared<Stream>(d->stun, d->video);
    auto *s = p.get();
    connect(&s->peer, &RtcPeer::description, &s->peer,
            [this, key](const QString &sdp) { emit description(key, sdp); });
    connect(&s->peer, &RtcPeer::connected, &s->peer, [this, key, d] {
        d->forceFrame = true;
        emit connected(key);
    });
    connect(&s->peer, &RtcPeer::failed, &s->peer, [this, key] { emit failed(key); }, Qt::QueuedConnection);
    connect(&s->peer, &RtcPeer::keyframeRequested, &s->peer, [d] { d->forceFrame = true; });
    connect(&s->peer, &RtcPeer::frame, &s->peer, [s](bool video, const QByteArray &data, quint32 ts) {
        if (!video) {
            s->play(data, ts);
            return;
        }
        const auto frame = s->decoder.video(data);
        if (!frame.isValid())
            s->peer.requestKeyframe();
        else if (s->sink)
            s->sink->setVideoFrame(frame);
    });
    s->peer.start(d->video, remoteOffer);
    d->peers.insert(key, std::move(p));
}

void DesktopCalls::answer(const QString &key, const QString &sdp) {
    if (devices && devices->peers.contains(key))
        devices->peers[key]->peer.answer(sdp);
}

void DesktopCalls::drop(const QString &key) {
    if (devices)
        devices->peers.remove(key);
}

void DesktopCalls::mute(bool muted) {
    if (!devices)
        return;
    devices->muted = muted;
    if (muted) {
        devices->pcm.clear();
        devices->input.suspend();
    } else
        devices->input.resume();
}

void DesktopCalls::camera(bool enabled) {
    if (!devices || !devices->camera)
        return;
    devices->enabled = enabled;
    devices->forceFrame = true;
    devices->camera->setActive(enabled);
    if (!enabled) {
        if (devices->preview)
            devices->preview->setVideoFrame({});
        // Clear the last frame on the remote screen as soon as the camera
        // is disabled. Keep the negotiated track for a later restart.
        QImage blank(16, 16, QImage::Format_RGB32);
        blank.fill(Qt::black);
        const auto bytes = devices->encoder.video(blank, true);
        const auto ts = quint32(devices->clock.elapsed() * 90);
        for (const auto &peer : std::as_const(devices->peers))
            peer->peer.send(true, bytes, ts);
    }
}

void DesktopCalls::display(const QString &key, QObject *sink) {
    if (!devices)
        return;
    auto *video = qobject_cast<QVideoSink *>(sink);
    if (key.isEmpty())
        devices->preview = video;
    else if (devices->peers.contains(key))
        devices->peers[key]->sink = video;
}

void DesktopCalls::ring(bool active) {
    if (active && !ringer && !QMediaDevices::defaultAudioOutput().isNull())
        ringer = std::make_unique<Ringer>();
    else if (!active)
        ringer.reset();
}
} // namespace echo
