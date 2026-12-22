#include "handshake.h"
#include "domain/bot.h"
#include "crypto.h"
#include <QDateTime>
#include <QJsonDocument>
#include <stdexcept>

namespace echo {
namespace {
void require(bool ok) {
    if (!ok)
        throw std::invalid_argument("Invalid or unverified Echo handshake");
}

QByteArray signedText(const Invitation &invite, const QByteArray &label, const QByteArray &tagName,
                      const QByteArray &payload) {
    return "oc/v1/" + label + '|' + crypto::tag(invite.secret, tagName).toLatin1() + '|' + payload;
}

void verify(const Invitation &invite, const QJsonObject &body, const QByteArray &payload) {
    const auto key = from64(body["spk"]);
    require(crypto::sha256(key).first(16) == invite.fingerprint &&
            verifySignature(invite.suite, key, payload, from64(body["sig"])));
}

template <class Signer>
QByteArray hello(const Invitation &invite, const QByteArray &key, const Signer &signer,
                 const QJsonObject &object) {
    const auto h = json(object);
    const auto sig = signer.sign(signedText(invite, "hello", "hello", h));
    return crypto::seal(invite.secret, "hello",
                        {{"h", QString::fromUtf8(h)}, {"sig", to64(sig)}, {"spk", to64(key)}});
}

QByteArray welcomeText(const Invitation &invite, const QByteArray &welcome, const QString &packageHash,
                       const QByteArray &metadata) {
    return signedText(invite, "welcome", "welcome",
                      crypto::sha256(welcome).toHex() + '|' + packageHash.toLatin1() + '|' + metadata);
}
} // namespace

QByteArray json(const QJsonObject &object) {
    return QJsonDocument(object).toJson(QJsonDocument::Compact);
}

QString shaHex(const QByteArray &value) {
    return QString::fromLatin1(crypto::sha256(value).toHex());
}

QString to64(const QByteArray &value) {
    return QString::fromLatin1(value.toBase64());
}

QByteArray from64(const QJsonValue &value) {
    return QByteArray::fromBase64(value.toString().toLatin1(), QByteArray::AbortOnBase64DecodingErrors);
}

Invitation newInvitation(const QString &name, const QByteArray &signingKey, Suite suite) {
    return {suite, cleanName(name), crypto::random(16), crypto::sha256(signingKey).first(16)};
}

QByteArray helloPacket(const Invitation &invite, const Identity &id, const QString &avatar,
                       const QJsonObject &message) {
    QJsonObject h{{"n", invite.name}, {"k", to64(id.package)}};
    if (!avatar.isEmpty())
        h["a"] = avatar;
    if (!message.isEmpty())
        h["m"] = message;
    return hello(invite, id.signingKey, id, h);
}

QByteArray groupHelloPacket(const Invitation &invite, const MlsGroup &group, const QString &avatar,
                            const QString &groupName, bool approval) {
    QJsonObject h{{"n", invite.name},
                  {"g", QJsonObject{{"name", groupName}, {"ap", int(approval)}}},
                  {"t", QDateTime::currentMSecsSinceEpoch()}};
    if (!avatar.isEmpty())
        h["a"] = avatar;
    return hello(invite, group.signingKey(), group, h);
}

Hello readHello(const Invitation &invite, const QByteArray &body) {
    const auto obj = crypto::unseal(invite.secret, "hello", body);
    const auto encoded = obj["h"].toString().toUtf8();
    verify(invite, obj, signedText(invite, "hello", "hello", encoded));
    const auto h = QJsonDocument::fromJson(encoded).object();
    require(!h.isEmpty());
    Hello result;
    result.botInfo = bot::info(h["b"], invite.fingerprint);
    result.name = cleanName(h["n"].toString());
    result.avatar = cleanName(h["a"].toString(), 16);
    const auto m = h["m"].toObject();
    const auto id = m["id"].toString();
    if (!id.isEmpty() && id.size() <= 32 && isHex(id, id.size()) && m["text"].isString())
        result.message = {
            {"id", id}, {"text", m["text"].toString().left(10000)}, {"ts", m["ts"].toInteger()}};
    if (h["g"].isObject()) {
        result.groupName = cleanName(h["g"]["name"].toString(), 60);
        result.approval = h["g"]["ap"].toInt() == 1;
    } else if (!invite.bot && h["k"].isString() && h["k"].toString().size() < 60000) {
        result.package = from64(h["k"]);
        require(Identity::validate(invite.suite, result.package) == from64(obj["spk"]));
    }
    return result;
}

QByteArray joinPacket(const Invitation &invite, const Identity &id, const QString &name) {
    return crypto::seal(invite.secret, "join", {{"n", name}, {"kp", to64(id.package)}});
}

QByteArray welcomeBackPacket(const Invitation &invite, const MlsGroup &group, const QByteArray &welcome,
                             const QString &name) {
    const auto sig = group.sign(
        signedText(invite, "welcome-back", "join", crypto::sha256(welcome).toHex() + '|' + name.toUtf8()));
    return crypto::seal(
        invite.secret, "join",
        {{"z", 1}, {"n", name}, {"w", to64(welcome)}, {"spk", to64(group.signingKey())}, {"sig", to64(sig)}});
}

MlsGroup readWelcomeBack(const Invitation &invite, const Identity &id, const QJsonObject &body) {
    const auto w = from64(body["w"]);
    const auto key = from64(body["spk"]);
    const auto data = signedText(invite, "welcome-back", "join",
                                 crypto::sha256(w).toHex() + '|' + body["n"].toString().toUtf8());
    require(body["z"].toInt() == 1 && verifySignature(invite.suite, key, data, from64(body["sig"])));
    auto group = MlsGroup::join(id, w);
    const auto roster = group.members();
    require(group.index() == 1 && roster.size() == 2 && roster[0].index == 0 && roster[0].signingKey == key);
    return group;
}

QByteArray welcomePacket(const Invitation &invite, const MlsGroup &group, const QByteArray &welcome,
                         const QString &packageHash, const QString &name, const QString &groupName,
                         const QString &groupTag) {
    QJsonObject meta{{"n", name}};
    if (!groupTag.isEmpty()) {
        meta["g"] = QJsonObject{{"name", groupName}, {"tag", groupTag}};
        if (group.index() != 0)
            meta["a"] = qint64(group.index());
    }
    const auto m = json(meta);
    const auto sig = group.sign(welcomeText(invite, welcome, packageHash, m));
    return crypto::seal(invite.secret, "welcome",
                        {{"w", to64(welcome)},
                         {"m", QString::fromUtf8(m)},
                         {"sig", to64(sig)},
                         {"spk", to64(group.signingKey())},
                         {"kpHash", packageHash}});
}

Welcome readWelcome(const Invitation &invite, const Identity &id, const QJsonObject &body) {
    const auto w = from64(body["w"]);
    const auto m = body["m"].toString().toUtf8();
    const auto hash = shaHex(id.package);
    require(body["kpHash"].toString() == hash);
    verify(invite, body, welcomeText(invite, w, hash, m));
    auto group = MlsGroup::join(id, w);
    const auto meta = QJsonDocument::fromJson(m).object();
    require(!meta.isEmpty());
    const bool isGroup = meta["g"].isObject();
    const auto tag = meta["g"]["tag"].toString();
    const auto admin = isGroup ? quint32(meta["a"].toInt()) : 0;
    const auto roster = group.members();
    require(isGroup ? isHex(tag, 32) : (roster.size() == 2 && group.index() == 1));
    require(admin != group.index() && std::any_of(roster.cbegin(), roster.cend(), [&](const Member &member) {
                return member.index == admin && member.signingKey == from64(body["spk"]);
            }));
    return {group, cleanName(meta["n"].toString()), cleanName(meta["g"]["name"].toString(), 60), tag, admin};
}

QByteArray refusalPacket(const Invitation &invite, const MlsGroup &group, const QString &hash,
                         bool declined) {
    const auto sig = group.sign(signedText(invite, "refused", "welcome", hash.toLatin1()));
    return crypto::seal(invite.secret, "welcome",
                        {{"refused", declined ? "declined" : "used"},
                         {"kpHash", hash},
                         {"sig", to64(sig)},
                         {"spk", to64(group.signingKey())}});
}

bool isRefused(const Invitation &invite, const QString &hash, const QJsonObject &body) {
    if (body["kpHash"].toString() != hash || !body.contains("refused"))
        return false;
    verify(invite, body, signedText(invite, "refused", "welcome", hash.toLatin1()));
    return true;
}
} // namespace echo
