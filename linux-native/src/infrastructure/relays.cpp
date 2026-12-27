#include "relays.h"
#include "tor.h"
#include "domain/invitation.h"
#include "protocol/nostr.h"
#include <QDateTime>
#include <QElapsedTimer>
#include <QJsonDocument>
#include <QMap>
#include <QPointer>
#include <QRandomGenerator>
#include <QTimer>
#include <QWebSocket>
#include <algorithm>
#include <limits>

namespace echo {
namespace {
QStringList defaultUrls() {
    QStringList urls;
    for (const auto &host : relayHosts())
        urls.append("wss://" + host);
    return urls;
}

constexpr auto Sub = "echo";
constexpr int PingInterval = 22000;
constexpr int ReplayPage = 128;
constexpr int MaxPages = 128;
constexpr int MaxReplayLimit = 512;
// Relays answer newest first, and MLS++ retains ten skipped keys. A larger
// batch of consecutive messages could discard the keys of its oldest ones.
constexpr int RecoveryBatch = 10;
constexpr qint64 AuthWaitMs = 15000;
constexpr qint64 MaxHistory = std::numeric_limits<qint64>::max();

ConnectionIssue socketIssue(QAbstractSocket::SocketError error) {
    switch (error) {
    case QAbstractSocket::SocketTimeoutError:
    case QAbstractSocket::ProxyConnectionTimeoutError:
        return ConnectionIssue::Timeout;
    case QAbstractSocket::SslHandshakeFailedError:
    case QAbstractSocket::SslInternalError:
        return ConnectionIssue::Tls;
    case QAbstractSocket::ConnectionRefusedError:
        return ConnectionIssue::Refused;
    case QAbstractSocket::HostNotFoundError:
        return ConnectionIssue::HostUnavailable;
    case QAbstractSocket::RemoteHostClosedError:
        return ConnectionIssue::Closed;
    case QAbstractSocket::ProxyAuthenticationRequiredError:
    case QAbstractSocket::ProxyConnectionRefusedError:
    case QAbstractSocket::ProxyConnectionClosedError:
    case QAbstractSocket::ProxyNotFoundError:
    case QAbstractSocket::ProxyProtocolError:
        return ConnectionIssue::Proxy;
    default:
        return ConnectionIssue::Network;
    }
}
} // namespace

struct RelayPool::Relay {
    QString url;
    int server = -1;
    QElapsedTimer elapsed;
    QWebSocket *socket = nullptr;
    int unanswered = 0;
    qint64 pingAt = 0;
    int failures = 0;
    bool ready = false;
    qint64 retryAt = 0;
    qint64 challengeAt = 0;
    QString challenge;
    qint64 authWaitUntil = 0;
    qint64 since = 0;
    QString page;
    int pages = 0;
    qint64 serial = 0;
    qint64 until = MaxHistory;
    int limit = ReplayPage;
    qint64 oldest = MaxHistory;
    int count = 0;
    QMap<QString, qint64> sent;
    QString recovery;
    QSet<QString> asked;

    void send(const QJsonArray &packet) {
        if (ready && socket)
            socket->sendTextMessage(QString::fromUtf8(QJsonDocument(packet).toJson(QJsonDocument::Compact)));
    }

    void resetPaging() {
        page.clear();
        pages = 0;
        until = MaxHistory;
        limit = ReplayPage;
        oldest = MaxHistory;
        count = 0;
        authWaitUntil = 0;
    }

    void requestPage(const QStringList &tags, const QString &name, qint64 through, int size) {
        page = name;
        ++pages;
        until = through;
        limit = size;
        oldest = MaxHistory;
        count = 0;
        QJsonArray req{"REQ", name};
        for (int offset = 0; offset < tags.size(); offset += 100) {
            QJsonObject filter{{"kinds", QJsonArray{nostr::Stored, nostr::Ephemeral}},
                               {"#h", QJsonArray::fromStringList(tags.mid(offset, 100))},
                               {"since", since},
                               {"limit", size}};
            if (through != MaxHistory)
                filter["until"] = through;
            req.append(filter);
        }
        send(req);
    }

    // NIP-01 uses inclusive second timestamps. Overlap the boundary instead of
    // skipping the rest of a busy second while keeping the live subscription open.
    void finishPage(const QStringList &tags, const QString &name) {
        if (page.isEmpty() || name != page)
            return;
        if (name != Sub)
            send({"CLOSE", name});
        page.clear();
        if (count >= limit && oldest != MaxHistory && pages < MaxPages) {
            if (oldest < until) {
                requestPage(tags, QStringLiteral("older-%1").arg(++serial), oldest, ReplayPage);
                return;
            }
            if (limit < MaxReplayLimit) {
                requestPage(tags, QStringLiteral("older-%1").arg(++serial), oldest, 2 * limit);
                return;
            }
            if (oldest > since) {
                requestPage(tags, QStringLiteral("older-%1").arg(++serial), oldest - 1, ReplayPage);
                return;
            }
        }
    }
};

RelayPool::RelayPool() : RelayPool(defaultUrls()) {
}

RelayPool::RelayPool(const QStringList &urls) : timer(new QTimer(this)) {
    for (const auto &url : urls) {
        auto r = std::make_unique<Relay>();
        r->url = url;
        r->server = relayHosts().indexOf(QUrl(url).host());
        relays.push_back(std::move(r));
    }
    timer->setInterval(1500);
    connect(timer, &QTimer::timeout, this, &RelayPool::tick);
}

RelayPool::~RelayPool() {
    stop();
}

void RelayPool::setTorProxy(std::optional<quint16> port) {
    stop();
    torPort = port;
    idle = false;
}

void RelayPool::sync(const QStringList &destinations, const QJsonArray &outbox) {
    const bool changed = tags != destinations;
    tags = destinations;
    // Keep the persisted send order. A hash-sorted batch can put a new
    // epoch's first message before its commit, or a read before delivery.
    events = {};
    pending.clear();
    for (const auto item : outbox) {
        const auto event = item.toObject()["event"].toObject();
        const auto id = event["id"].toString();
        if (!id.isEmpty() && !pending.contains(id)) {
            pending.insert(id);
            events.append(event);
        }
    }
    if (tags.isEmpty() && events.isEmpty()) {
        if (torPort && !idle)
            emit connectionEvent({ConnectionEvent::RelayIdle});
        idle = true;
        stop();
        return;
    }
    idle = false;
    if (!timer->isActive())
        timer->start();
    for (auto &r : relays) {
        r->sent.removeIf([&](auto it) { return !pending.contains(it.key()); });
        if (r->ready && changed)
            subscribe(*r);
    }
    tick();
}

void RelayPool::status() {
    int openCount = 0;
    const int active = timer->isActive() ? int(relays.size()) : 0;
    bool allFailed = active > 0;
    for (const auto &r : relays) {
        openCount += int(r->ready);
        allFailed = allFailed && r->failures > 0;
    }
    if (total != active || retrying != allFailed) {
        total = active;
        retrying = allFailed;
        emit relayActivity(total, retrying);
    }
    if (count != openCount) {
        count = openCount;
        emit online(count);
    }
}

void RelayPool::tick() {
    const auto time = QDateTime::currentMSecsSinceEpoch();
    for (auto &r : relays) {
        if (!r->socket) {
            if (r->retryAt <= time)
                open(*r);
        } else if (!r->ready) {
            if (r->retryAt <= time)
                disconnectRelay(*r, ConnectionIssue::Timeout);
        } else {
            if (r->authWaitUntil > 0 && time > r->authWaitUntil && r->challenge.isEmpty()) {
                disconnectRelay(*r, ConnectionIssue::Closed);
                continue;
            }
            if (r->pingAt <= time) {
                if (r->unanswered >= 2) {
                    disconnectRelay(*r, ConnectionIssue::NoPong);
                    continue;
                }
                r->pingAt = time + PingInterval;
                ++r->unanswered;
                r->socket->ping();
            }
            if (r->ready)
                flush(*r);
        }
    }
    status();
}

void RelayPool::open(Relay &relay) {
    if (torPort) {
        relay.elapsed.start();
        emit connectionEvent({.kind = ConnectionEvent::RelayStart, .server = relay.server});
    }
    relay.retryAt = QDateTime::currentMSecsSinceEpoch() + (torPort ? 90000 : 12000);
    auto *socket = new QWebSocket(QString{}, QWebSocketProtocol::VersionLatest, this);
    relay.socket = socket;
    socket->setMaxAllowedIncomingFrameSize(256 * 1024);
    socket->setMaxAllowedIncomingMessageSize(256 * 1024);
    socket->setProxy(torPort ? torProxy(*torPort) : QNetworkProxy(QNetworkProxy::NoProxy));
    connect(socket, &QWebSocket::connected, this, [this, &relay] {
        if (torPort)
            emit connectionEvent({.kind = ConnectionEvent::RelayConnected,
                                  .server = relay.server,
                                  .elapsedMs = relay.elapsed.elapsed()});
        relay.ready = true;
        relay.failures = 0;
        relay.unanswered = 0;
        relay.pingAt = QDateTime::currentMSecsSinceEpoch() + PingInterval;
        subscribe(relay);
        if (relay.ready)
            flush(relay);
        status();
    });
    connect(socket, &QWebSocket::pong, this, [&relay] { relay.unanswered = 0; });
    // Qt can emit disconnected before errorOccurred on a SOCKS failure.
    // Allow the specific error to win and ignore a superseded socket.
    connect(
        socket, &QWebSocket::disconnected, this,
        [this, &relay, source = QPointer(socket)] {
            if (source && relay.socket == source)
                disconnectRelay(relay, ConnectionIssue::Closed);
        },
        torPort ? Qt::QueuedConnection : Qt::AutoConnection);
    connect(socket, &QWebSocket::errorOccurred, this, [this, &relay](QAbstractSocket::SocketError error) {
        disconnectRelay(relay, socketIssue(error));
    });
    connect(socket, &QWebSocket::textMessageReceived, this, [this, &relay](const QString &text) {
        try {
            receive(relay, text.toUtf8());
        } catch (const std::exception &) {
            disconnectRelay(relay, ConnectionIssue::Protocol);
        }
    });
    socket->open(QUrl(relay.url));
}

void RelayPool::disconnectRelay(Relay &relay, ConnectionIssue issue) {
    const bool connected = relay.ready;
    relay.ready = false;
    relay.sent.clear();
    relay.recovery.clear();
    relay.asked.clear();
    relay.challenge.clear();
    relay.challengeAt = 0;
    relay.resetPaging();
    relay.since = 0;
    if (auto *socket = std::exchange(relay.socket, nullptr)) {
        // The socket and pool live on the session thread. Detach all handlers
        // before aborting so an old connection cannot affect its successor.
        socket->disconnect(this);
        socket->abort();
        socket->deleteLater();
    }
    if (issue == ConnectionIssue::None) {
        relay.retryAt = 0;
        relay.failures = 0;
        return;
    }
    relay.failures = std::min(relay.failures + 1, 6);
    const int delay = 1000 * (1 << relay.failures) + QRandomGenerator::global()->bounded(1500);
    relay.retryAt = QDateTime::currentMSecsSinceEpoch() + delay;
    if (torPort)
        emit connectionEvent({.kind = ConnectionEvent::RelayFailure,
                              .issue = issue,
                              .server = relay.server,
                              .retrySeconds = (delay + 999) / 1000,
                              .elapsedMs = connected ? -1 : relay.elapsed.elapsed()});
    status();
}

void RelayPool::stop() {
    timer->stop();
    tags.clear();
    events = {};
    pending.clear();
    missing.clear();
    for (auto &r : relays)
        disconnectRelay(*r);
    status();
}

void RelayPool::reconnect() {
    if (tags.isEmpty() && events.isEmpty())
        return;
    for (auto &r : relays)
        disconnectRelay(*r);
    status();
    tick();
}

void RelayPool::subscribe(Relay &r) {
    if (!r.page.isEmpty() && r.page != Sub)
        r.send({"CLOSE", r.page});
    r.resetPaging();
    if (tags.isEmpty()) {
        r.send({"CLOSE", Sub});
        return;
    }
    r.since = QDateTime::currentSecsSinceEpoch() - 30 * 86400;
    r.requestPage(tags, Sub, MaxHistory, ReplayPage);
}

void RelayPool::recover(const QStringList &ids) {
    missing = ids;
    const QSet<QString> wanted(missing.cbegin(), missing.cend());
    for (auto &r : relays) {
        r->asked.intersect(wanted);
        requestMissing(*r);
    }
}

// Some of these IDs may belong to forged packets. Ask each connection for an ID
// only once, one batch at a time.
void RelayPool::requestMissing(Relay &r) {
    if (!r.ready || !r.recovery.isEmpty())
        return;
    QJsonArray batch;
    for (const auto &id : std::as_const(missing)) {
        if (r.asked.contains(id))
            continue;
        r.asked.insert(id);
        batch.append(id);
        if (batch.size() == RecoveryBatch)
            break;
    }
    if (batch.isEmpty())
        return;
    r.recovery = QStringLiteral("missed-%1").arg(++r.serial);
    r.send({"REQ", r.recovery, QJsonObject{{"ids", batch}}});
}

void RelayPool::flush(Relay &r) {
    const auto time = QDateTime::currentMSecsSinceEpoch();
    int batch = 0;
    for (const auto value : std::as_const(events)) {
        const auto event = value.toObject();
        const auto id = event["id"].toString();
        if (time - r.sent.value(id) < 15000)
            continue;
        if (event["kind"].toInt() == nostr::Ephemeral && time / 1000 - event["created_at"].toInteger() >= 20)
            continue;
        if (!r.ready || ++batch > 25 || r.socket->bytesToWrite() > 512 * 1024)
            break;
        r.send({"EVENT", event});
        r.sent.insert(id, time);
    }
}

void RelayPool::receive(Relay &r, const QByteArray &bytes) {
    if (!r.ready)
        return;
    const auto msg = QJsonDocument::fromJson(bytes).array();
    if (msg.size() < 2)
        return;
    if (msg[0] == "EVENT" && msg.size() >= 3) {
        const auto subId = msg[1].toString();
        const auto evt = msg[2].toObject();
        const bool recovered =
            !r.recovery.isEmpty() && subId == r.recovery && r.asked.contains(evt["id"].toString());
        if (recovered || subId == Sub || (!r.page.isEmpty() && subId == r.page)) {
            if (tags.contains(nostr::destination(evt))) {
                if (!r.page.isEmpty() && subId == r.page) {
                    const auto createdAt = evt["created_at"].toInteger(-1);
                    if (createdAt >= r.since && createdAt <= r.until) {
                        ++r.count;
                        r.oldest = std::min(r.oldest, createdAt);
                    }
                }
                emit received(evt);
            }
        }
    } else if (msg[0] == "EOSE" && msg.size() >= 2) {
        if (!r.recovery.isEmpty() && msg[1] == r.recovery) {
            r.send({"CLOSE", std::exchange(r.recovery, {})});
            requestMissing(r);
            return;
        }
        r.finishPage(tags, msg[1].toString());
    } else if (msg[0] == "CLOSED" && msg.size() >= 2) {
        const auto closedSub = msg[1].toString();
        if (!r.recovery.isEmpty() && closedSub == r.recovery) {
            // The next sync continues with the remaining IDs.
            r.recovery.clear();
            return;
        }
        const auto reason = msg.size() > 2 ? msg[2].toString() : QString{};
        if (closedSub == Sub || (!r.page.isEmpty() && closedSub == r.page)) {
            if (!r.challenge.isEmpty() || reason.startsWith(QStringLiteral("auth-required:"))) {
                if (r.authWaitUntil == 0)
                    r.authWaitUntil = QDateTime::currentMSecsSinceEpoch() + AuthWaitMs;
            } else if (closedSub == Sub) {
                disconnectRelay(r, ConnectionIssue::Closed);
            } else {
                r.page.clear();
            }
        }
    } else if (msg[0] == "OK" && msg.size() >= 3) {
        const auto id = msg[1].toString();
        if (!r.challenge.isEmpty() && id == r.challenge) {
            r.challenge.clear();
            r.authWaitUntil = 0;
            if (msg[2].toBool()) {
                r.sent.clear();
                subscribe(r);
                flush(r);
            }
        } else if (r.sent.contains(id) && pending.contains(id) &&
                   (msg[2].toBool() || (msg.size() > 3 && msg[3].toString().startsWith("duplicate:")))) {
            emit accepted(id);
        }
    } else if (msg[0] == "AUTH" && msg[1].isString() && msg[1].toString().size() <= 1024) {
        const auto time = QDateTime::currentSecsSinceEpoch();
        if (time - r.challengeAt < 5)
            return;
        r.challengeAt = time;
        r.authWaitUntil = 0;
        const auto event =
            nostr::sign(22242, {QJsonArray{"relay", r.url}, QJsonArray{"challenge", msg[1]}}, {});
        r.challenge = event["id"].toString();
        r.send({"AUTH", event});
    }
}
} // namespace echo
