#pragma once
#include "application/ports.h"
#include <QTimer>

struct EchoTor;

namespace echo {
// Owned by the session thread. Arti runs on its own cancellable Rust runtime.
class EmbeddedTor final : public TorClient {
public:
    explicit EmbeddedTor(QString dataDirectory);
    ~EmbeddedTor() override;
    void start() override;
    void stop() override;

private:
    const QString dataDirectory;
    EchoTor *client = nullptr;
    QTimer poll{this}, retry{this};
    int retryDelay = 2000;
    void query();
    void failed(ConnectionIssue issue);
    void shutdown();
};
} // namespace echo
