#pragma once
#include <QAbstractListModel>
#include <QJsonArray>

// Keep existing delegates, selection and scroll position when a receipt or
// reaction changes. Rows are sorted chronologically by the application layer.
class Messages final : public QAbstractListModel {
    Q_OBJECT
    Q_PROPERTY(int count READ rowCount NOTIFY countChanged)
public:
    using QAbstractListModel::QAbstractListModel;
    QHash<int, QByteArray> roleNames() const override;
    int rowCount(const QModelIndex &parent = {}) const override;
    QVariant data(const QModelIndex &index, int role) const override;
    Q_INVOKABLE int locate(const QString &uid) const;
    Q_INVOKABLE QVariantMap item(const QString &uid) const;
    void update(const QString &chat, const QJsonArray &messages);
signals:
    void countChanged();
    void appended();

private:
    QString id;
    QJsonArray rows;
};
