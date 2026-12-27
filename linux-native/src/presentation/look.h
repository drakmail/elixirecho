#pragma once
#include "theme.h"
#include <QJsonObject>
#include <QQuickImageProvider>
#include <QVariantMap>

class Look final : public QObject {
    Q_OBJECT
    Q_PROPERTY(QVariantMap colors READ colors NOTIFY changed)
    Q_PROPERTY(QVariantList hues READ hues NOTIFY changed)
    Q_PROPERTY(QVariantMap themes READ themes NOTIFY changed)
    Q_PROPERTY(QVariantMap accents READ accents NOTIFY changed)
    Q_PROPERTY(bool dark READ dark NOTIFY changed)
    Q_PROPERTY(QString wall READ wall NOTIFY changed)
    Q_PROPERTY(double scale READ scale NOTIFY changed)
public:
    explicit Look(Theme *theme);
    void update(const QJsonObject &profile);

    QVariantMap colors() const { return current; }

    QVariantList hues() const { return chats; }

    QVariantMap themes() const { return source["theme"].toObject().toVariantMap(); }

    QVariantMap accents() const { return source["accent"].toObject().toVariantMap(); }

    bool dark() const { return isDark; }

    QString wall() const;
    double scale() const;
    Q_INVOKABLE static int avatarIndex(const QString &name);
    Q_INVOKABLE static QString qr(const QString &text);
signals:
    void changed();

private:
    void refresh();
    Theme *os;
    QJsonObject data, source, prefs;
    QVariantMap current;
    QVariantList chats;
    bool isDark = false;
};

class EchoImages final : public QQuickImageProvider {
public:
    EchoImages();
    QImage requestImage(const QString &id, QSize *size, const QSize &requestedSize) override;
    static QString scan(const QImage &image);

private:
    QHash<QString, QByteArray> icons;
    QJsonObject data;
    QByteArray doodles;
    QImage wallpaper(const QStringList &parts, QSize size) const;
};
