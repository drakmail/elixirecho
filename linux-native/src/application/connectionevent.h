#pragma once
#include <QDateTime>
#include <QMetaType>

namespace echo {
// Values 0..8 are shared with Issue in shared-native/tor/core/src/issue.rs.
enum class ConnectionIssue : quint16 {
    None = 0,
    Runtime = 1,
    Storage = 2,
    Network = 3,
    Filtered = 4,
    Clock = 5,
    Directory = 6,
    Unreachable = 7,
    Listener = 8,
    Timeout,
    HostUnavailable,
    Refused,
    Closed,
    Proxy,
    Tls,
    Protocol,
    NoPong,
    Http,
    InvalidResponse
};

// Only fixed server list indices and numeric diagnostics cross into the UI.
// Never keep a raw error, URL, SOCKS credential or attachment identifier here.
struct ConnectionEvent {
    enum Kind {
        TorStart,
        TorProgress,
        TorWaiting,
        TorReady,
        TorFailure,
        Offline,
        Reconnect,
        RelayStart,
        RelayConnected,
        RelayFailure,
        RelayIdle,
        Upload,
        Download,
        FileComplete,
        FileFailure
    } kind;

    ConnectionIssue issue = ConnectionIssue::None;
    int server = -1;
    int percent = 0;
    int httpStatus = 0;
    int retrySeconds = 0;
    qint64 elapsedMs = -1;
    QDateTime time = QDateTime::currentDateTime();
};
} // namespace echo

Q_DECLARE_METATYPE(echo::ConnectionEvent)
