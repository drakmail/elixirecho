#pragma once

#include <QJsonObject>
#include <QObject>
#include <QTimer>
#include <QVariantMap>
#include <memory>

namespace echo {
class LocationPort : public QObject {
    Q_OBJECT
public:
    virtual void start() = 0;
    virtual void stop() = 0;
signals:
    void coordinates(const QJsonObject &point);
    void failed();
};

// Coordinates are requested only while composing a location or actively
// sharing it. A new process never resumes a live share from stored messages.
class Location final : public QObject {
    Q_OBJECT
    Q_PROPERTY(QVariantMap point READ point NOTIFY changed)
    Q_PROPERTY(bool waiting READ waiting NOTIFY changed)
    Q_PROPERTY(QString sharing READ sharing NOTIFY changed)
    Q_PROPERTY(QString message READ message NOTIFY changed)
public:
    explicit Location(std::unique_ptr<LocationPort> port);
    ~Location() override;

    QVariantMap point() const { return position.toVariantMap(); }

    bool waiting() const { return acquiring; }

    QString sharing() const { return target; }

    QString message() const { return uid; }

    Q_INVOKABLE void locate();
    Q_INVOKABLE void cancel();
    Q_INVOKABLE void sendPoint(const QString &chat, int seconds);
    Q_INVOKABLE void stop();
    void sent(const QString &message);
    void fail();
    void refresh(const QJsonObject &chat);
signals:
    void changed();
    void transmit(const QString &operation, const QVariantMap &data);
    void unavailable();

private:
    std::unique_ptr<LocationPort> port;
    QTimer timer;
    bool acquiring = false;
    QJsonObject position;
    QString target, uid, pending;
    qint64 until = 0, lastSent = 0;
    void clear();
    void received(const QJsonObject &point);
};
} // namespace echo
