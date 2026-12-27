#include "control.h"
#include "crypto.h"
#include "handshake.h"
#include <QJsonDocument>

namespace echo::control {
namespace {
void check(bool valid) {
    if (!valid)
        throw std::invalid_argument("Invalid group control");
}

QByteArray encoded(const QJsonValue &s) {
    return s.toString().toLatin1();
}

QByteArray memberKey(const MlsGroup &state, quint32 index) {
    for (const auto &m : state.members())
        if (m.index == index)
            return m.signingKey;
    throw std::invalid_argument("Missing administrator");
}

QByteArray signedData(const MlsGroup &state, const QJsonObject &r) {
    const auto type = r.value("type").toString("rekey").toLatin1();
    auto data = "oc/v1/" + type + '|' + state.id().toHex() + '|';
    if (type != "rejoin")
        data += QByteArray::number(state.epoch()) + '|' + QByteArray::number(r["leaf"].toInt());
    if (type == "leave")
        return data;
    if (type == "device-remove")
        return data + '|' + encoded(r["target"]);
    if (type != "rejoin")
        data += '|';
    if (type == "device-add" || type == "rejoin")
        data += encoded(r["wt"]) + '|' + encoded(r["wk"]) + '|';
    return data + from64(r["kp"]);
}

QByteArray signedCert(const QByteArray &gid, const QByteArray &target) {
    return "oc/v1/admin|" + gid.toHex() + '|' + target.toHex();
}

QByteArray signedWelcome(const QByteArray &gid, const QByteArray &welcome) {
    return "oc/v1/request-welcome|" + gid.toHex() + '|' + crypto::sha256(welcome).toHex();
}

bool validCert(Suite suite, const QByteArray &gid, const QByteArray &current, const QJsonObject &cert) {
    if (!isHex(cert["k"].toString(), 2 * current.size()))
        return false;
    const auto target = QByteArray::fromHex(encoded(cert["k"]));
    return current != target && verifySignature(suite, current, signedCert(gid, target), from64(cert["s"]));
}
} // namespace

QString tag(const QString &conversationTag) {
    return shaHex("oc/v1/ctl|" + conversationTag.toLatin1()).left(32);
}

QByteArray secret(const MlsGroup &state) {
    return state.exportSecret("oc/v1/ctl", 32);
}

QJsonObject sign(const MlsGroup &state, QJsonObject request) {
    request.insert("leaf", int(state.index()));
    request.insert("epoch", QString::number(state.epoch()));
    request["sig"] = to64(state.sign(signedData(state, request)));
    return request;
}

Request validate(const MlsGroup &state, const Roster &roster, const QJsonObject &body, bool fromLocalAdmin,
                 std::optional<quint32> rejoinSender) {
    const auto type = rejoinSender ? QStringLiteral("rejoin") : body["type"].toString("rekey");
    check(type == "rekey" || type == "leave" || type == "device-remove" || type == "device-add" ||
          (type == "rejoin" && rejoinSender));
    if (!rejoinSender)
        check(body["epoch"] == QString::number(state.epoch()) && body["leaf"].toInt(-1) >= 0);
    const auto index = rejoinSender.value_or(body["leaf"].toInt());
    check((index == state.index()) == fromLocalAdmin);
    const auto &sender = roster.at(index);
    auto fields = body;
    fields["type"] = type;
    check(verifySignature(state.suite(), sender.signingKey, signedData(state, fields), from64(body["sig"])));
    Request result;
    if (type == "leave" || type == "device-remove") {
        for (const auto &p : roster.leaves) {
            if (p.index == state.index() || p.author.person != sender.author.person)
                continue;
            if (type == "leave" || (sender.author.key == sender.author.person && p.index != index &&
                                    p.signingKey.toHex() == encoded(body["target"])))
                result.remove << p.index;
        }
        check(!result.remove.isEmpty());
        return result;
    }
    if (type != "rekey") {
        result.replyTag = body["wt"].toString();
        result.replyKey = from64(body["wk"]);
        check(isHex(result.replyTag, 32) && result.replyKey.size() == 32);
        result.label = type == "rejoin" ? "rejoin-welcome" : "device-welcome";
    } else {
        result.replyKey = secret(state);
        result.label = "rekey-welcome";
    }
    result.package = from64(body["kp"]);
    const auto key = Identity::validate(state.suite(), result.package);
    const auto cred = Identity::credential(state.suite(), result.package);
    const auto list = state.members();
    const auto it =
        std::find_if(list.begin(), list.end(), [index](const Member &m) { return m.index == index; });
    check(it != list.end());
    if (type != "device-add") {
        check(!fromLocalAdmin && key == it->signingKey && cred == it->rawCredential);
        result.remove << index;
    } else {
        const auto ref =
            (state.suite() == Suite::PostQuantum ? crypto::sha256(it->signingKey) : it->signingKey).toHex();
        const auto device = QJsonDocument::fromJson(cred).object();
        check(!it->credential.contains("o") && encoded(device["o"]) == ref &&
              verifySignature(state.suite(), it->signingKey,
                              "oc/v1/device|" + state.id().toHex() + '|' + key.toHex(), from64(device["c"])));
        int count = 0;
        for (const auto &m : list) {
            check(m.signingKey != key);
            if (encoded(m.credential["o"]) == ref)
                ++count;
        }
        check(count < 4);
    }
    return result;
}

QJsonObject handOver(const MlsGroup &state, const Participant &target) {
    return {{"l", int(target.index)},
            {"k", QString::fromLatin1(target.signingKey.toHex())},
            {"s", to64(state.sign(signedCert(state.id(), target.signingKey)))}};
}

QJsonObject checkHandOver(const MlsGroup &before, const MlsGroup &after, const QByteArray &oldAdmin,
                          const QByteArray &authenticatedData) {
    const auto b = crypto::unseal(secret(before), "admin", authenticatedData);
    check(b["l"].toInt(-1) >= 0 && validCert(before.suite(), before.id(), oldAdmin, b));
    check(memberKey(after, b["l"].toInt()).toHex() == encoded(b["k"]));
    return b;
}

void appendCertificate(QJsonArray &chain, const QJsonObject &certificate) {
    for (const auto c : std::as_const(chain))
        if (c.toObject().value("s") == certificate["s"])
            return;
    chain.append(QJsonObject{{"k", certificate["k"]}, {"s", certificate["s"]}});
    while (chain.size() > 20)
        chain.removeFirst();
}

QJsonObject welcome(const MlsGroup &before, const QByteArray &welcome, const QJsonArray &certs) {
    QJsonObject reply{{"w", to64(welcome)}, {"sig", to64(before.sign(signedWelcome(before.id(), welcome)))}};
    if (before.index())
        reply["a"] = int(before.index());
    if (!certs.isEmpty())
        reply["c"] = certs;
    return reply;
}

Joined join(const Identity &keys, const QByteArray &groupId, const QByteArray &adminKey,
            const QJsonObject &welcome) {
    auto current = adminKey;
    check(current.size() == (keys.suite == Suite::Classic ? 32 : 1952));
    const auto chain = welcome["c"].toArray();
    check(chain.size() <= 20);
    QJsonArray followed;
    for (const auto c : chain) {
        if (!validCert(keys.suite, groupId, current, c.toObject()))
            continue;
        current = QByteArray::fromHex(encoded(c.toObject().value("k")));
        appendCertificate(followed, c.toObject());
    }
    const auto data = from64(welcome["w"]);
    check(verifySignature(keys.suite, current, signedWelcome(groupId, data), from64(welcome["sig"])));
    auto group = MlsGroup::join(keys, data);
    const auto admin = quint32(welcome["a"].toInt());
    check(group.id() == groupId && memberKey(group, admin) == current);
    return {std::move(group), admin, followed};
}
} // namespace echo::control
