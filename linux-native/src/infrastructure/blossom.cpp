#include "blossom.h"
#include "tor.h"
#include "protocol/attachment.h"
#include <QBuffer>
#include <QElapsedTimer>
#include <QImageReader>
#include <QJsonDocument>
#include <QNetworkReply>
#include <QNetworkRequest>
#include <QRegularExpression>

namespace echo {
namespace {
ConnectionIssue requestIssue(const QNetworkReply *reply, int status) {
    if (status && (status < 200 || status >= 300))
        return ConnectionIssue::Http;
    switch (reply->error()) {
    case QNetworkReply::SslHandshakeFailedError:
        return ConnectionIssue::Tls;
    case QNetworkReply::TimeoutError:
    case QNetworkReply::ProxyTimeoutError:
        return ConnectionIssue::Timeout;
    case QNetworkReply::ConnectionRefusedError:
        return ConnectionIssue::Refused;
    case QNetworkReply::HostNotFoundError:
        return ConnectionIssue::HostUnavailable;
    case QNetworkReply::RemoteHostClosedError:
        return ConnectionIssue::Closed;
    case QNetworkReply::NoError:
        return ConnectionIssue::InvalidResponse;
    default:
        if (reply->error() >= QNetworkReply::ProxyConnectionRefusedError &&
            reply->error() <= QNetworkReply::UnknownProxyError)
            return ConnectionIssue::Proxy;
        return ConnectionIssue::Network;
    }
}

QJsonObject withThumbnail(QByteArray bytes, QJsonObject attributes) {
    static const QStringList formats{"image/png", "image/jpeg", "image/webp", "image/gif"};
    if (!formats.contains(attributes["mime"].toString()))
        return attributes;
    QBuffer buffer(&bytes);
    buffer.open(QIODevice::ReadOnly);
    QImageReader reader(&buffer);
    reader.setAutoTransform(true);
    auto size = reader.size();
    if (!size.isValid() || qint64(size.width()) * size.height() > 24000000 ||
        !QList<QByteArray>{"png", "jpeg", "webp", "gif"}.contains(reader.format()))
        return attributes;
    reader.setScaledSize(size.scaled(220, 220, Qt::KeepAspectRatio));
    const auto image = reader.read();
    QByteArray thumb;
    QBuffer output(&thumb);
    output.open(QIODevice::WriteOnly);
    if (image.save(&output, "JPEG", 60) && thumb.size() < 34000) {
        attributes["thumb"] = "data:image/jpeg;base64," + QString::fromLatin1(thumb.toBase64());
        attributes["w"] = size.width();
        attributes["h"] = size.height();
    }
    return attributes;
}
} // namespace

struct Blossom::Job {
    QJsonObject info;
    QByteArray body;
    QStringList candidates;
    Uploaded uploaded;
    Downloaded downloaded;
    QByteArray received;
    QElapsedTimer elapsed;
    int server = -1;
    bool oversized = false;
};

void Blossom::setTorProxy(std::optional<quint16> port) {
    cancelAll();
    torPort = port;
}

void Blossom::cancelAll() {
    const auto pending = active;
    active.clear();
    for (auto *reply : pending) {
        reply->disconnect(this);
        reply->abort();
        reply->deleteLater();
    }
    // Also close idle keep-alive connections on lock and on a route change.
    network.reset();
}

void Blossom::upload(const QByteArray &clear, const QJsonObject &attributes, Uploaded done) {
    auto packed = attachment::pack(clear, withThumbnail(clear, attributes));
    auto job = std::make_shared<Job>();
    job->info = std::move(packed.info);
    job->body = std::move(packed.data);
    job->candidates = attachment::servers();
    job->uploaded = std::move(done);
    request(job);
}

void Blossom::download(const QJsonObject &info, Downloaded done) {
    auto job = std::make_shared<Job>();
    job->info = info;
    job->candidates = attachment::sources(info);
    job->downloaded = std::move(done);
    request(job);
}

void Blossom::request(const std::shared_ptr<Job> &job) {
    if (job->candidates.isEmpty() || active.size() >= 6) {
        if (job->uploaded)
            job->uploaded({});
        else
            job->downloaded({});
        return;
    }
    job->received.clear();
    job->oversized = false;
    const auto host = job->candidates.takeFirst();
    const auto digest = job->info.value("x").toString();
    const int limit = job->uploaded ? 32768 : job->info.value("size").toInt() + 16;
    QNetworkRequest req{QUrl(job->uploaded ? host + "/upload" : host)};
    if (torPort) {
        job->server = attachment::servers().indexOf("https://" + req.url().host());
        job->elapsed.start();
        emit connectionEvent({.kind = job->uploaded ? ConnectionEvent::Upload : ConnectionEvent::Download,
                              .server = job->server});
    }
    req.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::ManualRedirectPolicy);
    req.setAttribute(QNetworkRequest::CookieLoadControlAttribute, QNetworkRequest::Manual);
    req.setAttribute(QNetworkRequest::CookieSaveControlAttribute, QNetworkRequest::Manual);
    req.setAttribute(QNetworkRequest::AuthenticationReuseAttribute, QNetworkRequest::Manual);
    req.setRawHeader("Accept-Encoding", "identity");
    if (job->uploaded) {
        req.setRawHeader("Authorization", attachment::authorization(digest));
        req.setHeader(QNetworkRequest::ContentTypeHeader, "application/octet-stream");
    }
    if (!network) {
        network = httpClient(torPort);
        network->setTransferTimeout(torPort ? 90000 : 45000);
    }
    auto *reply = job->uploaded ? network->put(req, job->body) : network->get(req);
    active.insert(reply);
    reply->setReadBufferSize(65536);
    connect(reply, &QIODevice::readyRead, this, [reply, job, limit] {
        const auto remain = limit - job->received.size();
        if (reply->bytesAvailable() > remain) {
            job->oversized = true;
            reply->abort();
            return;
        }
        job->received += reply->read(remain);
    });
    connect(reply, &QNetworkReply::finished, this, [this, job, reply, host, digest, limit] {
        active.remove(reply);
        reply->deleteLater();
        const auto status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        const auto report = [&](ConnectionIssue issue) {
            if (torPort)
                emit connectionEvent({.kind = issue == ConnectionIssue::None ? ConnectionEvent::FileComplete
                                                                             : ConnectionEvent::FileFailure,
                                      .issue = issue,
                                      .server = job->server,
                                      .httpStatus = status,
                                      .elapsedMs = job->elapsed.elapsed()});
        };
        if (reply->error() == QNetworkReply::NoError && status >= 200 && status < 300) {
            if (reply->bytesAvailable())
                job->received += reply->read(limit - job->received.size() + 1);
            if (job->uploaded) {
                const auto desc = QJsonDocument::fromJson(job->received).object();
                if (job->received.size() <= limit && (!desc.contains("sha256") || desc["sha256"] == digest)) {
                    job->info["urls"] = QJsonArray{host + "/" + digest};
                    report(ConnectionIssue::None);
                    job->uploaded(job->info);
                    return;
                }
            } else {
                QByteArray clear;
                try {
                    clear = attachment::unpack(job->info, job->received);
                } catch (const std::exception &) {
                    report(ConnectionIssue::InvalidResponse);
                    request(job);
                    return;
                }
                report(ConnectionIssue::None);
                job->downloaded(clear);
                return;
            }
        }
        report(job->oversized ? ConnectionIssue::InvalidResponse : requestIssue(reply, status));
        request(job);
    });
}
} // namespace echo
