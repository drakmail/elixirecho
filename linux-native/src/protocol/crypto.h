#pragma once
#include <QByteArray>
#include <QJsonObject>

namespace echo::crypto {
QByteArray random(int size);
QByteArray sha256(const QByteArray &data);
QByteArray derive(const QByteArray &secret, const QByteArray &label, int size = 32);
QByteArray passKey(const QByteArray &passphrase, const QByteArray &salt);
QByteArray encrypt(const QByteArray &key, const QByteArray &iv, const QByteArray &clear,
                   const QByteArray &aad = {});
QByteArray decrypt(const QByteArray &key, const QByteArray &iv, const QByteArray &cipher,
                   const QByteArray &aad = {});
QByteArray seal(const QByteArray &secret, const QByteArray &label, const QJsonObject &object);
QJsonObject unseal(const QByteArray &secret, const QByteArray &label, const QByteArray &envelope);
QString tag(const QByteArray &secret, const QByteArray &label);
} // namespace echo::crypto
