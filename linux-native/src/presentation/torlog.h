#pragma once
#include "application/connectionevent.h"
#include <QAbstractListModel>

// Lives on the UI thread, outside the profile and its serialized projection.
class TorLog final : public QAbstractListModel {
    Q_OBJECT
public:
    using QAbstractListModel::QAbstractListModel;
    static constexpr int Limit = 256;
    QHash<int, QByteArray> roleNames() const override;
    int rowCount(const QModelIndex &parent = {}) const override;
    QVariant data(const QModelIndex &index, int role) const override;
    void append(const echo::ConnectionEvent &event);
    void clear();
    void retranslate();

private:
    static QString describe(const echo::ConnectionEvent &event);
    static QString reason(echo::ConnectionIssue issue);
    QList<echo::ConnectionEvent> events;
};
