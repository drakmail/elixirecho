#include "embeddedtor.h"
#include "tor.h"
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <unistd.h>

// C ABI implemented by the echo-tor static library in src/tor.
extern "C" {
EchoTor *echo_tor_start(const char *directory, const char *password);
int32_t echo_tor_status(const EchoTor *client, uint16_t *port, uint16_t *issue);
void echo_tor_stop(EchoTor *client);
}

namespace echo {
namespace {
constexpr auto Private = QFileDevice::ReadOwner | QFileDevice::WriteOwner | QFileDevice::ExeOwner;

bool prepare(const QString &path) {
    const QFileInfo dir(path);
    if (!dir.isAbsolute() || dir.isSymLink() || dir.isRoot() || !QDir().mkpath(path, Private))
        return false;
    const QFileInfo created(path);
    return created.isDir() && created.ownerId() == geteuid() && QFile::setPermissions(path, Private);
}
} // namespace

EmbeddedTor::EmbeddedTor(QString directory) : dataDirectory(std::move(directory)) {
    retry.setSingleShot(true);
    connect(&poll, &QTimer::timeout, this, &EmbeddedTor::query);
    connect(&retry, &QTimer::timeout, this, &EmbeddedTor::start);
}

EmbeddedTor::~EmbeddedTor() {
    stop();
}

void EmbeddedTor::start() {
    if (client)
        return;
    retry.stop();
    setStatus(0);
    if (!prepare(dataDirectory)) {
        failed(ConnectionIssue::Storage);
        return;
    }
    client = echo_tor_start(QFile::encodeName(dataDirectory).constData(), torPassword().constData());
    if (!client) {
        failed(ConnectionIssue::Runtime);
        return;
    }
    poll.start(500);
}

void EmbeddedTor::query() {
    quint16 port = 0, code = 0;
    const auto progress = echo_tor_status(client, &port, &code);
    const auto issue = static_cast<ConnectionIssue>(code);
    if (progress < 0 || (progress == 100 && !port)) {
        failed(issue == ConnectionIssue::None ? ConnectionIssue::Runtime : issue);
        return;
    }
    // Arti can diagnose a stalled bootstrap while still trying to recover.
    // Leave the running client alone and report only changes of diagnosis.
    if (issue != ConnectionIssue::None) {
        setStatus(-1, 0, issue);
        return;
    }
    if (port)
        retryDelay = 2000;
    setStatus(progress, port);
}

void EmbeddedTor::shutdown() {
    poll.stop();
    if (client)
        echo_tor_stop(std::exchange(client, nullptr));
}

void EmbeddedTor::failed(ConnectionIssue issue) {
    shutdown();
    retry.start(retryDelay);
    setStatus(-1, 0, issue, retryDelay / 1000);
    retryDelay = qMin(60000, retryDelay * 2);
}

void EmbeddedTor::stop() {
    retry.stop();
    retryDelay = 2000;
    shutdown();
    setStatus(0);
}
} // namespace echo
