#include "vault.h"
#include "application/actions.h"
#include "protocol/crypto.h"
#include "protocol/wipe.h"
#include <QDir>
#include <QFileInfo>
#include <QJsonDocument>
#include <QSaveFile>
#include <openssl/crypto.h>
#include <fcntl.h>
#include <unistd.h>

namespace echo {
namespace {
const QByteArray magic = "ECHOQT\x01";
constexpr int SaltSize = 16;
constexpr int NonceSize = 12;
constexpr int TagSize = 16;
constexpr qint64 MaxProfileBytes = 256 * 1024 * 1024;
const qsizetype headerSize = magic.size() + 1 + SaltSize;
const auto privateFile = QFileDevice::ReadOwner | QFileDevice::WriteOwner;

void privateDirectory(const QString &path) {
    ensure(!path.isEmpty() && QDir::isAbsolutePath(path) && path != "/", "storage");
    const QFileInfo info(path);
    ensure(!info.isSymLink(), "storage");
    if (!info.exists())
        ensure(QDir().mkpath(path), "storage");
    const QFileInfo created(path);
    ensure(created.isDir() && created.ownerId() == geteuid() &&
               QFile::setPermissions(path, privateFile | QFileDevice::ExeOwner),
           "storage");
}

QByteArray read(const QString &path, qint64 limit, qint64 min) {
    QFile f(path);
    const QFileInfo info(f);
    ensure(info.isFile() && !info.isSymLink() && info.ownerId() == geteuid() && f.open(QIODevice::ReadOnly) &&
               f.size() >= min && f.size() <= limit,
           "storage");
    auto data = f.read(limit);
    ensure(data.size() == f.size(), "storage");
    return data;
}

void atomicWrite(const QString &path, const QByteArray &contents) {
    ensure(!QFileInfo(path).isSymLink(), "storage");
    QSaveFile f(path);
    f.setDirectWriteFallback(false);
    ensure(f.open(QIODevice::WriteOnly) && f.setPermissions(privateFile) &&
               f.write(contents) == contents.size() && f.commit(),
           "storage");
}

// QSaveFile doesn't flush the directory, so a new name can be lost with the
// power even though the file itself was written.
bool durable(const QString &path) {
    for (const auto &entry : {path, QFileInfo(path).absolutePath()}) {
        const int fd = ::open(QFile::encodeName(entry).constData(), O_RDONLY | O_CLOEXEC);
        const bool flushed = fd >= 0 && fsync(fd) == 0;
        if (fd >= 0)
            ::close(fd);
        if (!flushed)
            return false;
    }
    return true;
}

bool protectedMode(const QByteArray &header) {
    if (header.size() != headerSize || !header.startsWith(magic))
        throw ActionError("corrupt");
    const auto mode = header.at(magic.size());
    ensure(mode == 0 || mode == 1, "corrupt");
    return mode == 1;
}

QByteArray makeHeader(bool pass) {
    return magic + char(pass) + crypto::random(SaltSize);
}

void clear(QByteArray &b) {
    if (!b.isEmpty())
        OPENSSL_cleanse(b.data(), b.size());
    b.clear();
}
} // namespace

Vault::Vault(const QString &data, const QString &config)
    : file(QDir(data).filePath("profile.echo")), keyFile(QDir(config).filePath("local.key")) {
}

Vault::~Vault() {
    close();
}

bool Vault::exists() const {
    return QFileInfo::exists(file) || QFileInfo(file).isSymLink();
}

bool Vault::passphraseRequired() const {
    if (!exists())
        return false;
    QFile f(file);
    ensure(!QFileInfo(f).isSymLink() && f.open(QIODevice::ReadOnly), "storage");
    return protectedMode(f.read(headerSize));
}

QByteArray Vault::deviceKey(bool create, const QByteArray &h) {
    if (!QFileInfo::exists(keyFile)) {
        ensure(create, "missingKey");
        privateDirectory(QFileInfo(keyFile).absolutePath());
        auto fresh = crypto::random(32);
        const Wipe wipe(fresh);
        atomicWrite(keyFile, fresh);
    }
    auto seed = read(keyFile, 32, 32);
    const Wipe wipe(seed);
    ensure(QFile::setPermissions(keyFile, privateFile), "storage");
    return crypto::derive(seed, "echolinux/vault/" + h.right(SaltSize));
}

QJsonObject Vault::open(const QByteArray &passphrase) {
    close();
    if (!exists())
        return {};
    const auto bytes = read(file, MaxProfileBytes, headerSize + NonceSize + TagSize);
    auto h = bytes.left(headerSize);
    const bool pass = protectedMode(h);
    ensure(!pass || !passphrase.isEmpty(), "locked");
    auto secret = pass ? crypto::passKey(passphrase, h.right(SaltSize)) : deviceKey(false, h);
    const Wipe wipe(secret);
    QByteArray cleartext;
    try {
        cleartext = crypto::decrypt(secret, bytes.mid(headerSize, NonceSize),
                                    bytes.sliced(headerSize + NonceSize), h);
    } catch (const std::exception &) {
        throw ActionError(pass ? "password" : "corrupt");
    }
    auto result = QJsonDocument::fromJson(cleartext);
    clear(cleartext);
    ensure(result.isObject() && !result.object().isEmpty(), "corrupt");
    header = h;
    key = std::move(secret);
    // The password has just opened the profile on the disk, so nothing needs
    // the device key any more. It could still open copies made before the
    // password was set. Flush the profile first: if the power fails, its
    // version without a password must not come back after the key is gone.
    if (pass && QFileInfo::exists(keyFile) && durable(file))
        QFile::remove(keyFile);
    return result.object();
}

void Vault::write(const QJsonObject &profile, const QByteArray &secret, const QByteArray &h) {
    auto cleartext = json(profile);
    ensure(cleartext.size() + headerSize + NonceSize + TagSize <= MaxProfileBytes, "storage");
    const auto nonce = crypto::random(NonceSize);
    const auto ciphertext = crypto::encrypt(secret, nonce, cleartext, h);
    clear(cleartext);
    privateDirectory(QFileInfo(file).absolutePath());
    atomicWrite(file, h + nonce + ciphertext);
}

void Vault::save(const QJsonObject &profile) {
    if (key.isEmpty()) {
        // Never silently replace a locked, corrupted, or concurrently created profile.
        ensure(!exists(), "locked");
        const auto h = makeHeader(false);
        auto k = deviceKey(true, h);
        const Wipe wipe(k);
        write(profile, k, h);
        header = h;
        key = std::move(k);
    } else {
        write(profile, key, header);
    }
}

void Vault::changePassphrase(const QJsonObject &profile, const QByteArray &oldPass,
                             const QByteArray &newPass) {
    ensure(!key.isEmpty(), "locked");
    if (protectedMode(header)) {
        ensure(!oldPass.isEmpty(), "password");
        auto check = crypto::passKey(oldPass, header.right(SaltSize));
        const bool same = CRYPTO_memcmp(check.constData(), key.constData(), 32) == 0;
        clear(check);
        ensure(same, "password");
    }
    const auto h = makeHeader(!newPass.isEmpty());
    auto k = newPass.isEmpty() ? deviceKey(true, h) : crypto::passKey(newPass, h.right(SaltSize));
    const Wipe wipe(k);
    // The key may be new. It must not be lost after the profile depends on it.
    ensure(!newPass.isEmpty() || durable(keyFile), "storage");
    write(profile, k, h);
    close();
    key = std::move(k);
    header = h;
}

void Vault::close() {
    clear(key);
    header.clear();
}
} // namespace echo
