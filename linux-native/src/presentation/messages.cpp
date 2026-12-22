#include "messages.h"
#include <QJsonObject>
#include <QSet>

namespace {
enum Role { Entry = Qt::UserRole, Previous, Quote };

QString uidAt(const QJsonArray &items, int row) {
    return items.at(row)["uid"].toString();
}
} // namespace

QHash<int, QByteArray> Messages::roleNames() const {
    return {{Entry, "entry"}, {Previous, "previous"}, {Quote, "quote"}};
}

int Messages::rowCount(const QModelIndex &parent) const {
    return parent.isValid() ? 0 : int(rows.size());
}

QVariant Messages::data(const QModelIndex &index, int role) const {
    if (!checkIndex(index, CheckIndexOption::ParentIsInvalid) || !index.isValid())
        return {};
    const auto row = index.row();
    switch (role) {
    case Entry:
        return rows.at(row).toObject().toVariantMap();
    case Previous:
        return row ? rows.at(row - 1).toObject().toVariantMap() : QVariantMap{};
    case Quote:
        return item(rows.at(row)["reply"].toString());
    case Qt::DisplayRole:
        return rows.at(row)["text"].toString();
    default:
        return {};
    }
}

int Messages::locate(const QString &uid) const {
    if (!uid.isEmpty())
        for (int row = 0; row < rows.size(); ++row)
            if (rows.at(row)["uid"] == uid)
                return row;
    return -1;
}

QVariantMap Messages::item(const QString &uid) const {
    const auto row = locate(uid);
    return row < 0 ? QVariantMap{} : rows.at(row).toObject().toVariantMap();
}

void Messages::update(const QString &chat, const QJsonArray &messages) {
    if (chat != id) {
        beginResetModel();
        rows = messages;
        id = chat;
        endResetModel();
        emit countChanged();
        return;
    }
    if (messages == rows)
        return;

    const int old = int(rows.size()), count = int(messages.size());
    int start = 0;
    while (start < old && start < count && uidAt(rows, start) == uidAt(messages, start))
        ++start;

    // Message IDs are unique and existing messages retain chronological order.
    // Keep their delegates alive across expiry, delayed delivery and local hides.
    QSet<QString> changed;
    if (start < old) {
        QHash<QString, int> positions;
        for (int i = start; i < count; ++i)
            positions.insert(uidAt(messages, i), i);
        int next = count;
        for (int end = old - 1; end >= start;) {
            const auto pos = positions.value(uidAt(rows, end), -1);
            if (pos >= 0 && pos < next) {
                next = pos;
                --end;
                continue;
            }
            int first = end;
            while (first > start && !positions.contains(uidAt(rows, first - 1)))
                --first;
            beginRemoveRows({}, first, end);
            for (int i = end; i >= first; --i) {
                changed.insert(uidAt(rows, i));
                rows.removeAt(i);
            }
            endRemoveRows();
            if (first < rows.size())
                emit dataChanged(index(first), index(first), {Previous});
            end = first - 1;
        }
    }
    bool appendedRows = false;
    for (int i = start; i < count;) {
        const auto next = i < rows.size() ? uidAt(rows, i) : QString{};
        if (uidAt(messages, i) == next) {
            ++i;
            continue;
        }
        int end = i;
        while (end + 1 < count && uidAt(messages, end + 1) != next)
            ++end;
        appendedRows |= i == rows.size();
        beginInsertRows({}, i, end);
        for (; i <= end; ++i) {
            changed.insert(uidAt(messages, i));
            rows.insert(i, messages.at(i));
        }
        endInsertRows();
        if (i < rows.size())
            emit dataChanged(index(i), index(i), {Previous});
    }
    for (int i = 0; i < count; ++i) {
        if (rows.at(i) == messages.at(i))
            continue;
        rows[i] = messages.at(i);
        changed.insert(uidAt(rows, i));
        emit dataChanged(index(i), index(qMin(i + 1, count - 1)));
    }
    // Replies can quote a row anywhere in the timeline, including one that
    // just expired. Invalidate the quote without refreshing other delegates.
    for (int i = 0; i < count; ++i)
        if (changed.contains(rows.at(i)["reply"].toString()))
            emit dataChanged(index(i), index(i), {Quote});
    if (count != old)
        emit countChanged();
    if (appendedRows)
        emit appended();
}
