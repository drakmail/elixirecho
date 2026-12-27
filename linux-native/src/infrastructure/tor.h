#pragma once
#include <QNetworkAccessManager>
#include <QNetworkProxy>
#include <QUuid>
#include <memory>
#include <optional>

namespace echo {
// Keep the loopback credentials out of QML, profile files and command lines.
inline const QByteArray &torPassword() {
    static const auto password = QUuid::createUuid().toByteArray(QUuid::Id128);
    return password;
}

// A missing or unreachable SOCKS server must never cause a second attempt
// with the system or direct route.
inline QNetworkProxy torProxy(quint16 port) {
    static_assert(QT_CONFIG(socks5), "Echo requires Qt Network with SOCKS5 support");
    QNetworkProxy proxy(QNetworkProxy::Socks5Proxy, QStringLiteral("127.0.0.1"), port);
    proxy.setCapabilities(QNetworkProxy::TunnelingCapability | QNetworkProxy::HostNameLookupCapability);
    proxy.setUser(QStringLiteral("echo"));
    proxy.setPassword(QString::fromLatin1(torPassword()));
    return proxy;
}

inline std::unique_ptr<QNetworkAccessManager> httpClient(std::optional<quint16> port) {
    auto client = std::make_unique<QNetworkAccessManager>();
    if (port)
        client->setProxy(torProxy(*port));
    return client;
}
} // namespace echo
