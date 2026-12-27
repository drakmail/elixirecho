#include "operatorlookup.h"
#include "tor.h"
#include "domain/bot.h"
#include <QTimer>

namespace echo {
OperatorLookup::~OperatorLookup() {
    cancel();
}

void OperatorLookup::setTorProxy(std::optional<quint16> port) {
    cancel();
    torPort = port;
}

QNetworkRequest OperatorLookup::requestFor(const QString &domain) {
    const auto host = bot::domain(domain);
    if (host.isEmpty())
        return {};
    QUrl url;
    url.setScheme("https");
    url.setHost(host);
    url.setPath("/.well-known/echo-bots.json");
    QNetworkRequest req(url);
    req.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::ManualRedirectPolicy);
    req.setAttribute(QNetworkRequest::CookieLoadControlAttribute, QNetworkRequest::Manual);
    req.setAttribute(QNetworkRequest::CookieSaveControlAttribute, QNetworkRequest::Manual);
    req.setAttribute(QNetworkRequest::AuthenticationReuseAttribute, QNetworkRequest::Manual);
    req.setAttribute(QNetworkRequest::CacheLoadControlAttribute, QNetworkRequest::AlwaysNetwork);
    req.setAttribute(QNetworkRequest::CacheSaveControlAttribute, false);
    req.setRawHeader("Accept", "application/json");
    req.setTransferTimeout(10000);
    return req;
}

void OperatorLookup::fetch(const QString &domain, Response done) {
    cancel();
    const auto req = requestFor(domain);
    if (req.url().isEmpty()) {
        done({});
        return;
    }
    network = httpClient(torPort);
    auto *reply = network->get(req);
    pending = reply;
    reply->setReadBufferSize(bot::DirectoryLimit + 1);
    QObject::connect(reply, &QNetworkReply::readyRead, reply, [reply] {
        if (reply->bytesAvailable() > bot::DirectoryLimit)
            reply->abort();
    });
    QTimer::singleShot(12000, reply, &QNetworkReply::abort);
    QObject::connect(reply, &QNetworkReply::finished, network.get(), [this, reply, done = std::move(done)] {
        reply->deleteLater();
        if (pending != reply)
            return;
        pending.clear();
        const bool ok = reply->error() == QNetworkReply::NoError &&
                        reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt() == 200 &&
                        reply->bytesAvailable() <= bot::DirectoryLimit;
        done(ok ? reply->readAll() : QByteArray{});
    });
}

void OperatorLookup::cancel() {
    if (auto *reply = pending.data()) {
        pending.clear();
        reply->abort();
        reply->deleteLater();
    }
    network.reset();
}
} // namespace echo
