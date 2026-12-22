#pragma once
#include "application/ports.h"
#include <QNetworkAccessManager>
#include <QSet>
#include <memory>

namespace echo {
class Blossom final : public BlobStore {
    Q_OBJECT
public:
    ~Blossom() override { cancelAll(); }

    void setTorProxy(std::optional<quint16> port) override;
    void upload(const QByteArray &clear, const QJsonObject &attributes, Uploaded done) override;
    void download(const QJsonObject &info, Downloaded done) override;
    void cancelAll() override;

private:
    struct Job;
    std::unique_ptr<QNetworkAccessManager> network;
    std::optional<quint16> torPort;
    QSet<QNetworkReply *> active;
    void request(const std::shared_ptr<Job> &job);
};
} // namespace echo
