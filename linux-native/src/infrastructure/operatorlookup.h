#pragma once
#include "application/botdirectory.h"
#include <QNetworkAccessManager>
#include <QNetworkReply>
#include <QPointer>
#include <memory>

namespace echo {
class OperatorLookup final : public BotDirectory {
public:
    ~OperatorLookup() override;
    void setTorProxy(std::optional<quint16> port) override;
    void fetch(const QString &domain, Response done) override;
    void cancel() override;
    static QNetworkRequest requestFor(const QString &domain);

private:
    std::unique_ptr<QNetworkAccessManager> network;
    std::optional<quint16> torPort;
    QPointer<QNetworkReply> pending;
};
} // namespace echo
