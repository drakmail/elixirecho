#include "media.h"
#include <QDir>
#include <QMediaFormat>
#include <QAudioDevice>
#include <QAudioInput>
#include <QAudioOutput>
#include <QFileInfo>
#include <QImageReader>
#include <QMediaCaptureSession>
#include <QMediaDevices>
#include <QMediaPlayer>
#include <QMediaRecorder>
#include <QStandardPaths>
#include <QPainter>

QByteArray Media::postPhoto(const QImage &image) {
    if (image.isNull())
        return {};
    const auto size = qMax(image.width(), image.height()) > 1600
                          ? image.size().scaled(1600, 1600, Qt::KeepAspectRatio)
                          : image.size();
    if (size.isEmpty())
        return {};
    // Drawing onto a new surface keeps the selected pixels but discards
    // camera, GPS and other image metadata, just like the web canvas.
    QImage clean(size, QImage::Format_RGB32);
    clean.fill(Qt::white);
    QPainter painter(&clean);
    painter.setRenderHint(QPainter::SmoothPixmapTransform);
    painter.drawImage(clean.rect(), image);
    painter.end();
    QByteArray jpeg;
    QBuffer buffer(&jpeg);
    buffer.open(QIODevice::WriteOnly);
    return clean.save(&buffer, "JPEG", 82) ? jpeg : QByteArray{};
}

Media::~Media() {
    stop();
}

bool Media::playing() const {
    return player && player->isPlaying();
}

bool Media::loaded() const {
    return player && buffer.isOpen() && player->sourceDevice() == &buffer;
}

qint64 Media::elapsed() const {
    return loaded() ? player->position() : 0;
}

qint64 Media::length() const {
    return loaded() ? player->duration() : 0;
}

void Media::display(QVideoSink *sink) {
    output = sink;
    if (player)
        player->setVideoSink(sink);
}

void Media::toggle() {
    if (!loaded())
        return;
    if (playing())
        player->pause();
    else
        player->play();
}

void Media::seek(qint64 position) {
    if (loaded() && player->isSeekable())
        player->setPosition(qBound<qint64>(0, position, length()));
}

bool Media::recording() const {
    return recorder && recorder->recorderState() == QMediaRecorder::RecordingState;
}

void Media::record(const QString &chat) {
    if (chat.isEmpty() || recording() || microphone)
        return;
    stop();
    if (QMediaDevices::defaultAudioInput().isNull()) {
        emit error(tr("No microphone is available."));
        return;
    }
    const auto runtime = QStandardPaths::writableLocation(QStandardPaths::RuntimeLocation);
    audioDir = std::make_unique<QTemporaryDir>((runtime.isEmpty() ? QDir::tempPath() : runtime) +
                                               "/echo-record-XXXXXX");
    if (!audioDir->isValid()) {
        emit error(tr("Could not create a temporary recording."));
        return;
    }
    if (!capture) {
        capture = new QMediaCaptureSession(this);
        recorder = new QMediaRecorder(capture);
        capture->setRecorder(recorder);
        QMediaFormat format(QMediaFormat::Mpeg4Audio);
        format.setAudioCodec(QMediaFormat::AudioCodec::AAC);
        recorder->setMediaFormat(format);
        recorder->setAudioChannelCount(1);
        recorder->setAudioSampleRate(48000);
        recorder->setAudioBitRate(64000);
        connect(recorder, &QMediaRecorder::errorOccurred, this, [this] {
            sending = keep = false;
            emit error(tr("Recording failed. Check microphone access."));
        });
        connect(recorder, &QMediaRecorder::durationChanged, this, [this](qint64 duration) {
            seconds = std::max(seconds, int((duration + 999) / 1000));
            emit durationChanged();
            if (seconds >= 600 && recording())
                endRecording();
        });
        connect(recorder, &QMediaRecorder::recorderStateChanged, this, [this](auto state) {
            if (state != QMediaRecorder::StoppedState) {
                emit recordingChanged();
                return;
            }
            capture->setAudioInput(nullptr);
            if (microphone)
                microphone->deleteLater();
            microphone = nullptr;
            const auto path = recorder->actualLocation().toLocalFile();
            if ((sending || keep) && audioDir && !path.isEmpty() &&
                QFileInfo(path).absolutePath() == audioDir->path() && QFileInfo(path).size() > 0) {
                if (sending)
                    emit ready(recipient, path, std::max(1, seconds));
                else
                    retained = path;
            } else {
                if (sending || keep)
                    emit error(tr("Recording failed. Check microphone access."));
                cleanupRecording();
            }
            sending = keep = false;
            emit recordingChanged();
        });
    }
    seconds = 0;
    recipient = chat;
    emit durationChanged();
    microphone = new QAudioInput(capture);
    capture->setAudioInput(microphone);
    recorder->setOutputLocation(QUrl::fromLocalFile(audioDir->filePath("voice.m4a")));
    recorder->record();
}

void Media::endRecording() {
    if (!recording() || keep || sending)
        return;
    // Hitting the duration limit stops capture. Only an explicit press on
    // Send may start an upload, including after the ten-minute limit.
    keep = true;
    recorder->stop();
}

void Media::finish(bool send) {
    if (recorded()) {
        const auto path = std::exchange(retained, {});
        if (send)
            emit ready(recipient, path, std::max(1, seconds));
        else
            cleanupRecording();
        emit recordingChanged();
    } else if (recording()) {
        keep = false;
        sending = send;
        recorder->stop();
    } else if (!send) {
        sending = keep = false;
    }
}

void Media::cleanupRecording() {
    if (!recording() && !recorded())
        audioDir.reset();
}

void Media::stop() {
    finish(false);
    const bool hadMedia = loaded();
    if (player) {
        player->stop();
        player->setSourceDevice(nullptr);
    }
    if (output)
        output->setVideoFrame({});
    buffer.close();
    buffer.setData({});
    if (hadMedia) {
        emit playbackChanged();
        emit positionChanged();
    }
    if (!preview.isEmpty()) {
        preview.clear();
        emit imageChanged();
    }
}

void Media::show(const QByteArray &bytes, const QString &mime) {
    stop();
    buffer.setData(bytes);
    buffer.open(QIODevice::ReadOnly);
    if (mime.startsWith("image/")) {
        QImageReader reader(&buffer);
        reader.setAutoTransform(true);
        const auto size = reader.size();
        if (size.isValid() && qint64(size.width()) * size.height() <= 40000000 &&
            QList<QByteArray>{"png", "jpeg", "gif", "webp"}.contains(reader.format())) {
            if (std::max(size.width(), size.height()) > 1500)
                reader.setScaledSize(size.scaled(1500, 1500, Qt::KeepAspectRatio));
            auto frame = reader.read();
            QByteArray png;
            QBuffer out(&png);
            out.open(QIODevice::WriteOnly);
            if (!frame.isNull() && frame.save(&out, "PNG")) {
                preview = "data:image/png;base64," + QString::fromLatin1(png.toBase64());
                emit imageChanged();
                return;
            }
        }
    } else if (mime == "audio/mp4" || mime == "audio/mpeg" || mime == "audio/webm" || mime == "audio/ogg" ||
               mime == "audio/aac" ||
               ((mime == "video/mp4" || mime == "video/quicktime") && bytes.mid(4, 4) == "ftyp") ||
               (mime == "video/webm" && bytes.startsWith(QByteArray::fromHex("1a45dfa3")))) {
        if (!player) {
            player = new QMediaPlayer(this);
            connect(player, &QMediaPlayer::hasAudioChanged, this, [this](bool audio) {
                if (audio && !player->audioOutput())
                    player->setAudioOutput(new QAudioOutput(player));
            });
            connect(player, &QMediaPlayer::playingChanged, this, &Media::playingChanged);
            connect(player, &QMediaPlayer::durationChanged, this, &Media::playbackChanged);
            connect(player, &QMediaPlayer::positionChanged, this, &Media::positionChanged);
            connect(player, &QMediaPlayer::errorOccurred, this,
                    [this] { emit error(tr("Cannot play this recording.")); });
        }
        player->setVideoSink(output);
        player->setSourceDevice(&buffer);
        emit playbackChanged();
        player->play();
        return;
    }
    stop();
    emit error(tr("Preview unavailable. Save the file to open it."));
}
