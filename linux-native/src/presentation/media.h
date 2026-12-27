#pragma once
#include <QBuffer>
#include <QObject>
#include <QPointer>
#include <QVideoSink>
#include <QVideoFrame>
#include <QTemporaryDir>
#include <memory>

class QAudioInput;
class QMediaCaptureSession;
class QMediaPlayer;
class QMediaRecorder;
class QImage;

class Media final : public QObject {
    Q_OBJECT
    Q_PROPERTY(QString image READ image NOTIFY imageChanged)
    Q_PROPERTY(bool recording READ recording NOTIFY recordingChanged)
    Q_PROPERTY(bool recorded READ recorded NOTIFY recordingChanged)
    Q_PROPERTY(int duration READ duration NOTIFY durationChanged)
    Q_PROPERTY(bool playing READ playing NOTIFY playingChanged)
    Q_PROPERTY(bool loaded READ loaded NOTIFY playbackChanged)
    Q_PROPERTY(qint64 elapsed READ elapsed NOTIFY positionChanged)
    Q_PROPERTY(qint64 length READ length NOTIFY playbackChanged)
public:
    using QObject::QObject;
    ~Media() override;

    QString image() const { return preview; }

    bool playing() const;
    bool loaded() const;
    qint64 elapsed() const;
    qint64 length() const;
    Q_INVOKABLE void display(QVideoSink *sink);
    Q_INVOKABLE void toggle();
    Q_INVOKABLE void seek(qint64 position);
    bool recording() const;

    bool recorded() const { return !retained.isEmpty(); }

    int duration() const { return seconds; }

    static QString avatar(const QImage &image);
    static QByteArray postPhoto(const QImage &image);
    Q_INVOKABLE void record(const QString &chat);
    Q_INVOKABLE void endRecording();
    Q_INVOKABLE void finish(bool send);
    Q_INVOKABLE void stop();
    void show(const QByteArray &bytes, const QString &mime);
    void cleanupRecording();
signals:
    void imageChanged();
    void recordingChanged();
    void durationChanged();
    void playingChanged();
    void playbackChanged();
    void positionChanged();
    void error(const QString &message);
    void ready(const QString &chat, const QString &path, int duration);

private:
    QString preview;
    QMediaPlayer *player = nullptr;
    QPointer<QVideoSink> output;
    QBuffer buffer;
    std::unique_ptr<QTemporaryDir> audioDir;
    QMediaCaptureSession *capture = nullptr;
    QMediaRecorder *recorder = nullptr;
    QAudioInput *microphone = nullptr;
    int seconds = 0;
    QString recipient, retained;
    bool sending = false, keep = false;
};
