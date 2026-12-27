#include "link.h"
#include "crypto.h"
#include "handshake.h"
#include "core/wipe.h"
#include <QJsonDocument>
#include <QtEndian>
#include <openssl/evp.h>
#include <openssl/core_names.h>
#include <memory>

namespace echo {
namespace {
using Key = std::unique_ptr<EVP_PKEY, decltype(&EVP_PKEY_free)>;
using Context = std::unique_ptr<EVP_PKEY_CTX, decltype(&EVP_PKEY_CTX_free)>;

void check(bool ok) {
    if (!ok)
        throw std::invalid_argument("Invalid device link");
}

QByteArray generate(QByteArray &publicKey) {
    Key key(EVP_PKEY_Q_keygen(nullptr, nullptr, "EC", "prime256v1"), EVP_PKEY_free);
    check(bool(key));
    publicKey.resize(65);
    size_t len = 65;
    check(EVP_PKEY_get_octet_string_param(key.get(), OSSL_PKEY_PARAM_PUB_KEY,
                                          reinterpret_cast<unsigned char *>(publicKey.data()), 65,
                                          &len) == 1 &&
          len == 65);
    const auto size = i2d_PrivateKey(key.get(), nullptr);
    check(size > 0);
    QByteArray der(size, Qt::Uninitialized);
    auto *ptr = reinterpret_cast<unsigned char *>(der.data());
    check(i2d_PrivateKey(key.get(), &ptr) == size);
    return der;
}

QByteArray sharedKey(const QByteArray &sk, QByteArray pub, const QByteArray &salt) {
    check(pub.size() == 65 && pub[0] == 4 && salt.size() == 16);
    const auto *der = reinterpret_cast<const unsigned char *>(sk.constData());
    Key local(d2i_PrivateKey(EVP_PKEY_EC, nullptr, &der, sk.size()), EVP_PKEY_free);
    Context reader(EVP_PKEY_CTX_new_from_name(nullptr, "EC", nullptr), EVP_PKEY_CTX_free);
    check(local && reader && EVP_PKEY_fromdata_init(reader.get()) == 1);
    char name[] = "prime256v1";
    OSSL_PARAM params[] = {OSSL_PARAM_construct_utf8_string(OSSL_PKEY_PARAM_GROUP_NAME, name, 0),
                           OSSL_PARAM_construct_octet_string(OSSL_PKEY_PARAM_PUB_KEY, pub.data(), pub.size()),
                           OSSL_PARAM_construct_end()};
    EVP_PKEY *raw = nullptr;
    check(EVP_PKEY_fromdata(reader.get(), &raw, EVP_PKEY_PUBLIC_KEY, params) == 1);
    Key peer(raw, EVP_PKEY_free);
    Context ctx(EVP_PKEY_CTX_new(local.get(), nullptr), EVP_PKEY_CTX_free);
    QByteArray shared(32, Qt::Uninitialized);
    const Wipe wipeShared(shared);
    size_t size = 32;
    check(ctx && EVP_PKEY_derive_init(ctx.get()) == 1 &&
          EVP_PKEY_derive_set_peer(ctx.get(), peer.get()) == 1 &&
          EVP_PKEY_derive(ctx.get(), reinterpret_cast<unsigned char *>(shared.data()), &size) == 1 &&
          size == 32);
    QByteArray input = shared + salt;
    const Wipe wipeInput(input);
    return crypto::derive(input, "link/key");
}

// An account and its candidate copies share this buffer. Only the last owner
// may zero it, because a rejected candidate leaves the key in use.
void release(QByteArray &secret) {
    if (secret.isDetached())
        OPENSSL_cleanse(secret.data(), secret.size());
    secret.clear();
}

QString deviceName(const QString &s) {
    const auto name = cleanName(s, 30);
    return name.isEmpty() ? QStringLiteral("Echo") : name;
}
} // namespace

LinkChannel::~LinkChannel() {
    release(ephemeral);
}

LinkChannel LinkChannel::start(const QString &localLabel) {
    LinkChannel c;
    c.salt = crypto::random(16);
    QByteArray pub;
    c.ephemeral = generate(pub);
    const auto data = json({{"v", 1},
                            {"s", QString::fromLatin1(base64Url(c.salt))},
                            {"k", QString::fromLatin1(base64Url(pub))},
                            {"d", deviceName(localLabel)}});
    c.offer = "https://elixirecho.org/app/#l=" + QString::fromLatin1(base64Url(data));
    return c;
}

LinkChannel LinkChannel::accept(const QString &url, const QString &localLabel, const QString &name,
                                QByteArray &hello) {
    auto fragment = url.trimmed().section("#l=", -1).section('&', 0, 0);
    check(!fragment.isEmpty() && fragment.size() <= 1024);
    const auto data = QJsonDocument::fromJson(fromBase64Url(fragment)).object();
    check(data["v"].toInt() == 1);
    LinkChannel c;
    c.newDevice = false;
    c.salt = fromBase64Url(data["s"].toString());
    c.label = deviceName(data["d"].toString());
    const auto pub = fromBase64Url(data["k"].toString());
    QByteArray mine;
    auto sk = generate(mine);
    const Wipe wipe(sk);
    c.key = sharedKey(sk, pub, c.salt);
    hello = c.seal({{"t", "hello"}, {"n", name}, {"d", deviceName(localLabel)}}, mine);
    return c;
}

QByteArray LinkChannel::seal(const QJsonObject &payload, const QByteArray &publicKey) const {
    check(key.size() == 32);
    QJsonObject envelope{{"b", QString::fromLatin1(crypto::seal(key, "link", payload))}};
    if (!publicKey.isEmpty())
        envelope["e"] = QString::fromLatin1(base64Url(publicKey));
    return json(envelope);
}

QJsonObject LinkChannel::open(const QByteArray &envelope) {
    const auto data = QJsonDocument::fromJson(envelope).object();
    check(data["b"].isString());
    const auto cipher = data["b"].toString().toLatin1();
    if (!key.isEmpty())
        return crypto::unseal(key, "link", cipher);
    check(newDevice && !ephemeral.isEmpty());
    if (!data.contains("e"))
        return {}; // data may arrive before the hello
    auto secret = sharedKey(ephemeral, fromBase64Url(data["e"].toString()), salt);
    const Wipe wipe(secret);
    const auto hello = crypto::unseal(secret, "link", cipher);
    check(hello["t"] == "hello");
    name = cleanName(hello["n"].toString());
    check(!name.isEmpty());
    label = deviceName(hello["d"].toString());
    key = std::move(secret);
    release(ephemeral);
    offer.clear();
    return hello;
}

QString LinkChannel::code() const {
    if (key.isEmpty())
        return {};
    const auto bytes = crypto::derive(key, "link/code", 4);
    const auto group = [&](int pos) {
        return QString::number(qFromBigEndian<quint16>(bytes.constData() + pos) % 10000)
            .rightJustified(4, '0');
    };
    return group(0) + ' ' + group(2);
}

QString LinkChannel::tag(bool incoming, bool welcome) const {
    const QByteArray role = incoming == newDevice ? "new" : "old";
    return crypto::tag(salt, (welcome ? "link/welcome-" : "link/to-") + role);
}

QByteArray LinkChannel::welcomeKey(bool incoming) const {
    const QByteArray role = incoming == newDevice ? "new" : "old";
    return crypto::derive(key, "link/wk-" + role);
}

QJsonObject LinkChannel::serialize() const {
    return {{"salt", to64(salt)}, {"key", to64(key)}, {"private", to64(ephemeral)},
            {"offer", offer},     {"label", label},   {"name", name},
            {"new", newDevice}};
}

LinkChannel LinkChannel::load(const QJsonObject &o) {
    LinkChannel c{from64(o["salt"]),     from64(o["key"]),     from64(o["private"]), o["offer"].toString(),
                  o["label"].toString(), o["name"].toString(), o["new"].toBool()};
    check(c.salt.size() == 16 && (c.key.size() == 32 || (c.newDevice && !c.ephemeral.isEmpty())));
    return c;
}
} // namespace echo
