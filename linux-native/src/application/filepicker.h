#pragma once
#include <QObject>
#include <QUrl>

class FilePicker : public QObject {
    Q_OBJECT
public:
    using QObject::QObject;
    virtual void openFile(const QString &title) = 0;
    virtual void saveFile(const QString &name) = 0;
signals:
    void openSelected(const QUrl &url);
    void saveSelected(const QUrl &url);
    void failed(const QString &message);
};
