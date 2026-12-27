#pragma once
#include <QString>
#include <functional>
#include <optional>

namespace echo {
// A lookup sends only the operator's domain to the network adapter. The
// fingerprint comparison stays local. Cancellation drops the callback.
class BotDirectory {
public:
    using Response = std::function<void(const QByteArray &)>;
    virtual ~BotDirectory() = default;
    virtual void setTorProxy(std::optional<quint16> port) = 0;
    virtual void fetch(const QString &domain, Response done) = 0;
    virtual void cancel() = 0;
};
} // namespace echo
