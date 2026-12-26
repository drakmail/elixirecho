#pragma once
#include "application/ports.h"

namespace echo {
class Vault final : public Repository {
public:
    explicit Vault(const QString &dataDirectory, const QString &configDirectory);
    ~Vault() override;
    bool exists() const override;
    bool passphraseRequired() const override;
    QJsonObject open(const QByteArray &passphrase) override;
    void save(const QJsonObject &profile) override;
    void changePassphrase(const QJsonObject &profile, const QByteArray &oldPass,
                          const QByteArray &newPass) override;
    void close() override;

    QString path() const { return file; }

private:
    QByteArray deviceKey(bool create, const QByteArray &header);
    void write(const QJsonObject &profile, const QByteArray &key, const QByteArray &header);
    QString file, keyFile;
    QByteArray header, key;
};
} // namespace echo
