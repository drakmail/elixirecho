#include "actions.h"
#include "protocol/control.h"
#include "protocol/crypto.h"
#include "protocol/nostr.h"

namespace echo {
void Account::publishRequest(Conversation &c, const QJsonObject &request) {
    const auto packet = control::sign(*c.mls, request);
    if (c.isAdmin()) {
        applyChange(c, packet);
        return;
    }
    const auto body = crypto::seal(control::secret(*c.mls), "rekey", packet);
    queue(c.id, nostr::packet(control::tag(c.tag), body));
    if (request["type"] == "device-add") {
        // Local metadata lets unlink cancel retries without exposing the
        // device identity in the signed relay packet.
        auto entry = outbox.last().toObject();
        entry["adding"] = request["key"];
        outbox.replace(outbox.size() - 1, entry);
    }
}

void Account::requestChange(Conversation &c, QJsonObject request) {
    ensure(c.canSend() || (c.mls && request.value("type") == "device-remove"));
    if (!c.isAdmin()) {
        request["at"] = now();
        c.outbound.append(request);
    }
    publishRequest(c, request);
}

void Account::applyChange(Conversation &c, const QJsonObject &body, std::optional<quint32> rejoinSender) {
    const bool removeOwnDevice =
        !rejoinSender && body["type"] == "device-remove" && body["leaf"].toInt(-1) == int(c.admin);
    ensure(c.isAdmin() && (c.canSend() || removeOwnDevice));
    const auto before = *c.mls;
    const auto req = control::validate(before, c.roster, body,
                                       !rejoinSender && body["leaf"].toInt(-1) == int(c.admin), rejoinSender);
    QList<QByteArray> add;
    if (!req.package.isEmpty())
        add << req.package;
    auto next = before;
    const auto update = next.commit(add, req.remove);
    c.installRotation(std::move(next), c.admin);
    queue(c.id, nostr::packet(c.tag, update.commit.toBase64()));
    if (!update.welcome.isEmpty()) {
        const auto reply = control::welcome(before, update.welcome, c.adminCerts);
        const auto destination = req.replyTag.isEmpty() ? control::tag(c.tag) : req.replyTag;
        queue(c.id, nostr::packet(destination, crypto::seal(req.replyKey, req.label, reply)));
    }
}

void Account::afterRotation(Conversation &c) {
    if (!c.mls)
        return;
    publishProfile(c);
    c.renewals = {};
    if (c.buffered.isEmpty()) {
        c.prefs.remove("behind");
        c.rejoin = {};
    }
    if (c.outbound.isEmpty())
        return;
    QSet<QString> keys;
    for (const auto &p : std::as_const(c.roster.leaves))
        keys.insert(QString::fromLatin1(p.signingKey.toHex()));
    const auto pending = std::exchange(c.outbound, {});
    for (const auto value : pending) {
        auto request = value.toObject();
        if (request.value("type") != "device-remove" && now() - request["at"].toInteger() >= 30 * Day)
            continue;
        if (request["type"] == "device-add") {
            if (keys.contains(request["key"].toString()))
                continue;
        } else if (!keys.contains(request["target"].toString()))
            continue;
        if (!c.isAdmin())
            c.outbound.append(request);
        publishRequest(c, request);
    }
}

void Account::refreshLeaf(Conversation &c, qint64 time, bool rejoin) {
    const auto keys = c.mls->renew();
    QJsonObject local{{"at", time}, {"kp", to64(keys.package)}, {"priv", to64(keys.privateKeys)}};
    if (rejoin) {
        local["wk"] = to64(crypto::random(32));
        local["wt"] = QString::fromLatin1(crypto::random(16).toHex());
        c.rejoin = local;
        const auto signedBody = control::sign(
            *c.mls, {{"type", "rejoin"}, {"kp", local["kp"]}, {"wk", local["wk"]}, {"wt", local["wt"]}});
        transmit(c,
                 {{"t", "rejoin"},
                  {"kp", local["kp"]},
                  {"wk", local["wk"]},
                  {"wt", local["wt"]},
                  {"sig", signedBody["sig"]}},
                 false);
    } else {
        c.renewals.append(local);
        while (c.renewals.size() > 3)
            c.renewals.removeFirst();
        publishRequest(c, {{"type", "rekey"}, {"kp", local["kp"]}});
    }
}

void Account::readUpdate(Conversation &c, const QByteArray &body, bool rejoin) {
    const auto &before = *c.mls;
    if (c.isAdmin()) {
        ensure(!rejoin);
        auto request = crypto::unseal(control::secret(before), "rekey", body);
        ensure(request.value("leaf").toInt(-1) != int(c.admin));
        applyChange(c, request);
        return;
    }
    const auto pending = rejoin ? QJsonArray{c.rejoin} : c.renewals;
    if (pending.isEmpty())
        return;
    const auto reply = rejoin ? crypto::unseal(from64(c.rejoin["wk"]), "rejoin-welcome", body)
                              : crypto::unseal(control::secret(before), "rekey-welcome", body);
    std::optional<control::Joined> next;
    for (const auto item : pending) {
        const auto data = item.toObject();
        const Identity keys{before.suite(), from64(data["kp"]), from64(data["priv"]), before.signingKey()};
        try {
            next = control::join(keys, before.id(), c.roster.at(c.admin).signingKey, reply);
            break;
        } catch (const std::exception &) {
            // The Welcome may be for another outstanding KeyPackage.
        }
    }
    if (!next || next->state.epoch() <= before.epoch())
        return;
    if (rejoin)
        dropForgedEpochs(c, next->state.epoch(), c.rejoin["at"].toInteger());
    c.installRotation(std::move(next->state), next->admin);
    for (const auto cert : std::as_const(next->followed))
        control::appendCertificate(c.adminCerts, cert.toObject());
    c.rejoin = {};
    afterRotation(c);
    drain(c);
    // Packets that arrived in the meantime get the full waiting period again.
    // Otherwise each of them could trigger another rejoin at once.
    if (rejoin && c.prefs.contains("behind"))
        c.prefs["behind"] = now();
}

void Account::leaveGroup(const QString &id) {
    auto &c = chatOnNetwork(id);
    ensure(c.group && !c.isAdmin() && c.canSend());
    requestChange(c, {{"type", "leave"}, {"target", QString::fromLatin1(c.mls->signingKey().toHex())}});
    c.prefs["left"] = true;
    c.scheduled = {};
    c.receivers.clear();
}

void Account::handOver(const QString &id, const QString &person, bool leave) {
    auto &c = chatOnNetwork(id);
    ensure(c.group && c.isAdmin() && c.canSend());
    const Participant *target = nullptr;
    for (const auto &p : std::as_const(c.roster.leaves)) {
        if (p.author.person != person || p.author.mine || p.bot)
            continue;
        target = &p;
        if (p.author.key == p.author.person)
            break;
    }
    ensure(target, "missing");
    const auto cert = control::handOver(*c.mls, *target);
    const auto data = crypto::seal(control::secret(*c.mls), "admin", cert);
    c.retainReceiver();
    const auto update = c.mls->commit({}, {}, data);
    queue(id, nostr::packet(c.tag, update.commit.toBase64()));
    c.admin = target->index;
    c.rotated = now();
    control::appendCertificate(c.adminCerts, cert);
    c.updateRoster();
    offers.removeIf([&](auto it) { return it.value().chat == id && it.value().outgoing; });
    if (leave)
        leaveGroup(id);
}
} // namespace echo
