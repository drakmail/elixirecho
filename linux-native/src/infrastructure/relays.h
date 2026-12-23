#pragma once
#include "application/ports.h"
#include <QSet>
#include <memory>
#include <vector>

class QTimer;

namespace echo {
class RelayPool final : public Transport {
    Q_OBJECT
public:
    RelayPool();
    // Explicit URLs allow integration tests to use a loopback relay. The
    // application always uses the fixed Echo relay allowlist.
    explicit RelayPool(const QStringList &urls);
    ~RelayPool() override;
    void setTorProxy(std::optional<quint16> port) override;
    void sync(const QStringList &tags, const QJsonArray &outbox) override;
    void recover(const QStringList &ids) override;
    void reconnect() override;
    void stop() override;

private:
    struct Relay;
    std::optional<quint16> torPort;
    std::vector<std::unique_ptr<Relay>> relays;
    QStringList tags;
    QJsonArray events;
    QSet<QString> pending;
    QStringList missing;
    QTimer *timer;
    int count = 0;
    int total = 0;
    bool retrying = false;
    bool idle = false;
    void tick();
    void open(Relay &relay);
    void disconnectRelay(Relay &relay, ConnectionIssue issue = ConnectionIssue::None);
    void status();
    void receive(Relay &relay, const QByteArray &bytes);
    void subscribe(Relay &relay);
    void flush(Relay &relay);
    void requestMissing(Relay &relay);
};
} // namespace echo
