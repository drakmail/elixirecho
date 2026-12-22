#include "torlog.h"
#include "domain/invitation.h"
#include "protocol/attachment.h"
#include <QUrl>

namespace {
using Event = echo::ConnectionEvent;
using Issue = echo::ConnectionIssue;

enum Role { Stamp = Qt::UserRole, Tone };
} // namespace

QHash<int, QByteArray> TorLog::roleNames() const {
    return {{Qt::DisplayRole, "description"}, {Stamp, "stamp"}, {Tone, "tone"}};
}

int TorLog::rowCount(const QModelIndex &parent) const {
    return parent.isValid() ? 0 : int(events.size());
}

QVariant TorLog::data(const QModelIndex &index, int role) const {
    if (!index.isValid() || !checkIndex(index, CheckIndexOption::ParentIsInvalid))
        return {};
    const auto &event = events.at(index.row());
    switch (role) {
    case Stamp:
        return event.time.toString("HH:mm:ss");
    case Tone:
        switch (event.kind) {
        case Event::TorFailure:
        case Event::RelayFailure:
        case Event::FileFailure:
            return -1;
        case Event::TorReady:
        case Event::RelayConnected:
        case Event::FileComplete:
            return 1;
        default:
            return 0;
        }
    case Qt::DisplayRole:
        return describe(event);
    default:
        return {};
    }
}

void TorLog::append(const Event &event) {
    if (events.size() == Limit) {
        beginRemoveRows({}, 0, 0);
        events.removeFirst();
        endRemoveRows();
    }
    beginInsertRows({}, rowCount(), rowCount());
    events.append(event);
    endInsertRows();
}

void TorLog::clear() {
    if (events.isEmpty())
        return;
    beginResetModel();
    events.clear();
    endResetModel();
}

void TorLog::retranslate() {
    if (!events.isEmpty())
        emit dataChanged(index(0), index(rowCount() - 1), {Qt::DisplayRole});
}

QString TorLog::reason(Issue issue) {
    switch (issue) {
    case Issue::Storage:
        return tr("Cannot access Tor state or cache");
    case Issue::Network:
        return tr("Network error");
    case Issue::Filtered:
        return tr("Tor traffic may be filtered");
    case Issue::Clock:
        return tr("Check the system clock");
    case Issue::Directory:
        return tr("Tor directory unavailable");
    case Issue::Unreachable:
        return tr("Cannot reach the Tor network");
    case Issue::Listener:
        return tr("Local Tor listener failed");
    case Issue::Timeout:
        return tr("Connection timed out");
    case Issue::HostUnavailable:
        // Qt groups several SOCKS replies under HostNotFoundError.
        return tr("Server unreachable via Tor");
    case Issue::Refused:
        return tr("Connection refused");
    case Issue::Closed:
        return tr("Connection closed");
    case Issue::Proxy:
        return tr("Tor tunnel failed");
    case Issue::Tls:
        return tr("TLS handshake failed");
    case Issue::Protocol:
        return tr("Relay protocol error");
    case Issue::NoPong:
        return tr("No response to ping");
    case Issue::Http:
        return tr("Request failed");
    case Issue::InvalidResponse:
        return tr("Invalid file server response");
    case Issue::None:
    case Issue::Runtime:
        return tr("Tor client unavailable");
    }
    return tr("Tor client unavailable");
}

QString TorLog::describe(const Event &event) {
    QStringList parts;
    switch (event.kind) {
    case Event::TorStart:
        return tr("Starting the built-in Tor client (Arti)");
    case Event::TorProgress:
        return tr("Connecting to Tor · %1%").arg(event.percent);
    case Event::TorWaiting:
        return tr("Waiting for Tor · %1% for %2 s").arg(event.percent).arg(event.elapsedMs / 1000);
    case Event::TorReady:
        parts << tr("Tor ready · 100%");
        break;
    case Event::TorFailure:
        parts << "Arti" << reason(event.issue);
        if (!event.retrySeconds)
            parts << tr("Retrying");
        break;
    case Event::Offline:
        return tr("Offline mode · Tor is disabled");
    case Event::Reconnect:
        return tr("Manual reconnection");
    case Event::RelayIdle:
        return tr("No relay connections needed");
    case Event::RelayStart:
    case Event::RelayConnected:
    case Event::RelayFailure:
        parts << echo::relayHosts().value(event.server, tr("Relay"));
        if (event.kind == Event::RelayStart)
            parts << tr("Connecting to relay");
        else if (event.kind == Event::RelayConnected)
            parts << tr("Relay connected");
        else
            parts << reason(event.issue);
        break;
    case Event::Upload:
    case Event::Download:
    case Event::FileComplete:
    case Event::FileFailure:
        parts << QUrl(echo::attachment::servers().value(event.server)).host();
        if (event.kind == Event::Upload)
            parts << tr("Uploading encrypted data");
        else if (event.kind == Event::Download)
            parts << tr("Downloading encrypted data");
        else if (event.kind == Event::FileComplete)
            parts << tr("Transfer complete");
        else
            parts << reason(event.issue);
        if (event.httpStatus > 0)
            parts << QStringLiteral("HTTP %1").arg(event.httpStatus);
        break;
    }
    if (event.elapsedMs >= 0)
        parts << tr("%1 ms").arg(event.elapsedMs);
    if (event.retrySeconds)
        parts << tr("Retry in %1 s").arg(event.retrySeconds);
    return parts.join(" · ");
}
