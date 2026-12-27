#pragma once
#include <QObject>
#include <QMap>

namespace echo {
class Notifications final : public QObject {
    Q_OBJECT
public:
    explicit Notifications(QObject *parent = nullptr);
    ~Notifications() override;
    void show(const QString &chat, const QString &title, const QString &preview);
    void clear();
    void dismiss(const QString &chat);
signals:
    void opened(const QString &chat);
private slots:
    void action(uint id, const QString &name);
    void closed(uint id, uint reason);

private:
    quint64 next = 0;
    QMap<QString, quint64> pending;
    QMap<QString, uint> ids;
};
} // namespace echo
