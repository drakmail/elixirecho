#include "session.h"
#include "actions.h"
#include "protocol/nostr.h"
#include <QSignalBlocker>
#include <QTimer>

namespace echo {
Session::Session(std::unique_ptr<Repository> repository, std::unique_ptr<Transport> relay,
                 std::unique_ptr<BlobStore> objects, Startup mode, std::unique_ptr<TorClient> client)
    : store(std::move(repository)), transport(relay.release()), blobs(objects.release()),
      torForced(mode == Startup::TorOnly), promptAtStartup(mode == Startup::Interactive),
      tor(client.release()), timer(new QTimer(this)) {
    transport->setParent(this);
    const auto report = [this](const ConnectionEvent &event) {
        if (current && torOnly)
            emit connectionEvent(event);
    };
    connect(transport, &Transport::connectionEvent, this, report);
    connect(transport, &Transport::relayActivity, this, &Session::relayActivity);
    if (blobs) {
        blobs->setParent(this);
        connect(blobs, &BlobStore::connectionEvent, this, report);
    }
    if (tor) {
        tor->setParent(this);
        connect(tor, &TorClient::changed, this, [this] {
            if (!current || !torOnly)
                return;
            logTorStatus();
            if (tor->port() != activePort)
                publish();
            else
                emit torProgress(tor->progress());
        });
    }
    connect(transport, &Transport::received, this, &Session::receive);
    connect(transport, &Transport::accepted, this, &Session::acknowledge);
    connect(transport, &Transport::online, this, &Session::online);
    timer->setInterval(2500);
    connect(timer, &QTimer::timeout, this, &Session::maintain);
}

void Session::fault(const QString &action, const std::exception &e) {
    const auto error = dynamic_cast<const ActionError *>(&e);
    emit failed(action, error ? QString::fromLatin1(error->what()) : "internal");
}

void Session::start(const QByteArray &password) {
    if (current || pendingStart)
        return;
    try {
        protectedProfile = store->passphraseRequired();
        if (protectedProfile && password.isEmpty()) {
            emit locked();
            return;
        }
        const auto data = store->open(password);
        Account account = data.isEmpty() ? Account{} : Account::load(data);
        if (promptAtStartup && (!account.name.isEmpty() || !account.devices.isEmpty()) &&
            account.preferences.value("askAtStartup").toBool(true)) {
            // Keep the account inactive until confirmation. No sync, file jobs
            // or maintenance can run while the user is deciding how to connect.
            pendingStart.emplace(std::move(account));
            emit snapshot({{"chooseConnection", true},
                           {"protected", protectedProfile},
                           {"preferences", pendingStart->preferences},
                           {"torOnly", pendingStart->preferences.value("torOnly").toBool()}});
        } else {
            activate(std::move(account));
        }
        emit finished("start", {});
    } catch (const std::exception &e) {
        store->close();
        current.reset();
        if (protectedProfile)
            emit locked();
        fault("start", e);
    }
}

void Session::confirmConnection(bool useTor, bool askAtStartup) {
    try {
        ensure(pendingStart.has_value(), "locked");
        auto next = *pendingStart;
        next.preferences["torOnly"] = useTor;
        next.preferences["askAtStartup"] = askAtStartup;
        const bool changed = next.preferences != pendingStart->preferences;
        activate(std::move(next), changed);
        emit finished("connect", {});
    } catch (const std::exception &e) {
        fault("connect", e);
    }
}

void Session::activate(Account &&account, bool save) {
    account.torForced = torForced;
    if (account.maintain(Account::now()) || save)
        store->save(account.serialize());
    current.emplace(std::move(account));
    pendingStart.reset();
    promptAtStartup = false;
    publish();
    timer->start();
}

void Session::logTorStatus() {
    if (!tor) {
        emit connectionEvent({ConnectionEvent::Offline});
        return;
    }
    const int progress = tor->progress();
    if (progress >= 0 && progress < 100)
        torProgressTime.start();
    else
        torProgressTime.invalidate();
    if (progress < 0) {
        emit connectionEvent({.kind = ConnectionEvent::TorFailure,
                              .issue = tor->issue(),
                              .retrySeconds = tor->retrySeconds()});
    } else if (progress == 100) {
        emit connectionEvent({.kind = ConnectionEvent::TorReady, .elapsedMs = bootstrapTime.elapsed()});
    } else if (progress == 0) {
        bootstrapTime.start();
        emit connectionEvent({ConnectionEvent::TorStart});
    } else {
        emit connectionEvent({.kind = ConnectionEvent::TorProgress, .percent = progress});
    }
}

void Session::updateRoute() {
    const bool enabled = current->usesTor();
    const bool modeChanged = enabled != torOnly;
    if (modeChanged) {
        // Close the previous route before starting or stopping the Tor runtime.
        transport->stop();
        if (blobs)
            blobs->cancelAll();
    }
    if (modeChanged && enabled) {
        // A synchronous start can finish or fail before the initial snapshot.
        logTorStatus();
        if (tor) {
            const QSignalBlocker block(tor);
            tor->start();
            if (tor->progress() != 0)
                logTorStatus();
        }
    } else if (modeChanged && tor) {
        const QSignalBlocker block(tor);
        tor->stop();
    }
    const quint16 port = enabled && tor ? tor->port() : 0;
    if (!modeChanged && port == activePort)
        return;
    torOnly = enabled;
    activePort = port;
    if (routeReady()) {
        const auto proxy = torOnly ? std::optional(port) : std::nullopt;
        transport->setTorProxy(proxy);
        if (blobs)
            blobs->setTorProxy(proxy);
    } else if (!modeChanged) {
        transport->stop();
        if (blobs)
            blobs->cancelAll();
    }
    pendingEvents.clear();
    retries.clear();
    if (!transferAction.isEmpty()) {
        const auto action = transferAction;
        completeTransfer();
        emit failed(action, modeChanged ? "routeChanged" : "offline");
    }
}

void Session::publish() {
    if (!current)
        return;
    updateRoute();
    auto view = current->view();
    view.insert("protected", protectedProfile);
    view.insert("torOnly", torOnly);
    view.insert("torPort", activePort);
    view.insert("torForced", torForced);
    if (torOnly && tor)
        view.insert("torProgress", tor->progress());
    emit snapshot(view);
    syncTransport();
}

void Session::commit(Account &&next) {
    // The welcome screen lets users choose a route before naming or linking the device.
    if (!next.name.isEmpty() || !next.devices.isEmpty() || next.preferences.contains("torOnly") ||
        store->exists())
        store->save(next.serialize());
    storageFailed = false;
    current = std::move(next);
    const auto received = std::exchange(current->callSignals, {});
    publish();
    for (const auto value : received)
        emit callSignal(value.toObject());
}

void Session::execute(const QString &action, const Command &command) {
    try {
        ensure(current.has_value(), "locked");
        Account next = *current;
        const auto result = command(next);
        commit(std::move(next));
        emit finished(action, result);
    } catch (const std::exception &e) {
        fault(action, e);
    }
}

void Session::changePassphrase(const QByteArray &oldPassword, const QByteArray &newPassword) {
    try {
        ensure(current && !current->name.isEmpty(), "locked");
        store->changePassphrase(current->serialize(), oldPassword, newPassword);
        protectedProfile = !newPassword.isEmpty();
        publish();
        emit finished("password", {});
    } catch (const std::exception &e) {
        fault("password", e);
    }
}

void Session::stop() {
    timer->stop();
    if (blobs)
        blobs->setTorProxy(std::nullopt);
    pendingEvents.clear();
    retries.clear();
    completeTransfer();
    transport->setTorProxy(std::nullopt);
    torOnly = false;
    activePort = 0;
    if (tor)
        tor->stop();
    store->close();
    pendingStart.reset();
    current.reset();
}

void Session::lock() {
    if (!protectedProfile)
        return;
    stop();
    emit locked();
}

void Session::reconnect() {
    if (!current)
        return;
    if (torOnly && tor)
        emit connectionEvent({ConnectionEvent::Reconnect});
    if (routeReady())
        transport->reconnect();
    else if (tor) {
        {
            const QSignalBlocker block(tor);
            tor->stop();
        }
        logTorStatus();
        emit torProgress(0);
        tor->start();
    }
}

void Session::receive(const QJsonObject &event) {
    if (!current || !routeReady() || current->seen.contains(event["id"].toString()))
        return;
    if (event["content"].toString().startsWith("~blob ")) {
        if (blobs && nostr::verify(event) && current->subscriptions().contains(nostr::destination(event)))
            relayDownload(event);
        return;
    }
    handleEvent(event, {});
}

void Session::handleEvent(const QJsonObject &event, const QByteArray &unpacked) {
    if (!current)
        return;
    Account next = *current;
    try {
        if (!next.incoming(event, unpacked))
            return;
    } catch (const std::exception &) {
        // Ignore unrelated, malformed and unauthenticated traffic. A failure
        // cannot consume a receive key in the committed state.
        return;
    }
    QString id, name, text;
    if (next.preferences.value("notifications").toBool(true)) {
        for (const auto &c : std::as_const(next.chats)) {
            const auto prev = current->chats.constFind(c.id);
            const auto muted = c.prefs["muted"].toInteger();
            if (prev == current->chats.cend() || c.history.unread <= prev->history.unread || muted < 0 ||
                muted > Account::now() || c.prefs["archived"].toBool())
                continue;
            id = c.id;
            name = c.prefs["label"].toString();
            if (name.isEmpty())
                name = c.name;
            if (next.preferences.value("preview").toBool(false)) {
                // Relay delivery can be out of order. The last chronological
                // row may be a post, an older notification or our own reply.
                QSet<QString> previous;
                for (const auto &m : prev->history.items)
                    if (m["unread"].toBool())
                        previous.insert(m["uid"].toString());
                for (auto it = c.history.items.crbegin(); it != c.history.items.crend(); ++it) {
                    if (!it->value("unread").toBool() || previous.contains(it->value("uid").toString()))
                        continue;
                    if (!History::isTemporary(*it))
                        text = it->value("text").toString().left(140);
                    break;
                }
            }
            break;
        }
    }
    try {
        commit(std::move(next));
        if (!id.isEmpty())
            emit newMessage(id, name, text);
    } catch (const std::exception &e) {
        if (!storageFailed)
            fault("receive", e);
        storageFailed = true;
    }
}

void Session::acknowledge(const QString &id) {
    if (!current || current->outbox.isEmpty())
        return;
    auto next = *current;
    next.acknowledge(id);
    if (next.outbox.size() == current->outbox.size())
        return;
    try {
        commit(std::move(next));
    } catch (const std::exception &e) {
        if (!storageFailed)
            fault("ack", e);
        storageFailed = true;
    }
}

void Session::maintain() {
    // Arti waits before diagnosing a blocked network. Report a long wait
    // once per bootstrap step without interrupting or restarting the client.
    if (torOnly && tor && torProgressTime.isValid() && torProgressTime.elapsed() >= 15000) {
        emit connectionEvent({.kind = ConnectionEvent::TorWaiting,
                              .percent = tor->progress(),
                              .elapsedMs = torProgressTime.elapsed()});
        torProgressTime.invalidate();
    }
    if (!current || (current->name.isEmpty() && current->devices.isEmpty()))
        return;
    try {
        auto next = *current;
        if (next.maintain(Account::now()))
            commit(std::move(next));
        else if (!retries.isEmpty() && *std::min_element(retries.cbegin(), retries.cend()) <= Account::now())
            syncTransport();
    } catch (const std::exception &e) {
        if (!storageFailed)
            fault("timer", e);
        storageFailed = true;
    }
}
} // namespace echo
