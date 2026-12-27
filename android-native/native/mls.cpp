// JSON requests of Mls.kt to the shared core. This adapter owns no persistent state:
// Kotlin passes the snapshot of a group and saves the one in the reply.
#include "codec.h"
#include "core/mls.h"

namespace mobile {
namespace {
using namespace echo::core;

Json reply(const Identity &id) {
    return {{"suite", int(id.suite)},
            {"kp", base64(id.package)},
            {"secret", base64(id.privateKeys)},
            {"key", base64(id.signingKey)}};
}

Json reply(const Group &group) {
    Json members = Json::array();
    for (const auto &m : group.members())
        members.push_back(
            {{"index", m.index}, {"key", base64(m.signingKey)}, {"credential", base64(m.credential)}});
    return {{"snapshot", base64(group.snapshot())},
            {"gid", hex(group.id())},
            {"suite", int(group.suite())},
            {"epoch", group.epoch()},
            {"me", group.index()},
            {"members", members}};
}

Json receive(const Json &r, Group &group) {
    const auto body = field(r, "body");
    const Order order{r.value("allowGap", false), r.value("ordered", false), r.value("held", false)};
    const auto epoch = group.messageEpoch(body);
    if (epoch > group.epoch())
        return {{"future", epoch}};
    const bool late = epoch < group.epoch();
    Secret past;
    if (late)
        past = field(r.at("past"), std::to_string(epoch).c_str());
    const auto result =
        late ? group.receivePast(past, body, order) : group.receive(body, r.at("admin"), order);
    switch (result.kind) {
    case Received::Kind::Waiting:
        return {{"future", epoch}, {"generation", result.generation}};
    case Received::Kind::Unreadable:
        return {{"unreadable", true}};
    case Received::Kind::Obsolete:
        return {{"ignored", true}};
    case Received::Kind::Removed:
        return {{"removed", true}, {"readmitted", result.readmitted}};
    case Received::Kind::Commit: {
        auto out = reply(group);
        out["reader"] = base64(result.reader);
        out["aad"] = base64(result.authenticatedData);
        return out;
    }
    case Received::Kind::Message:
        break;
    }
    Json out{{"snapshot", base64(group.snapshot())},
             {"sender", result.sender},
             {"plaintext", base64(result.plaintext)}};
    if (late) {
        out["readEpoch"] = epoch;
        out["reader"] = base64(past);
    }
    if (result.skipped)
        out["skipped"] = true;
    return out;
}

// Requests with a key package and its private keys instead of a group.
Json identityRequest(const std::string &op, const Json &r) {
    const auto suite = r.at("suite").get<int>();
    check(suite == int(Suite::Classic) || suite == int(Suite::PostQuantum));
    const auto id = Suite(suite);
    if (op == "generate")
        return reply(Identity::generate(id, field(r, "credential")));
    if (op == "package") {
        const auto package = inspect(id, field(r, "kp"));
        return {{"key", base64(package.signingKey)}, {"credential", base64(package.credential)}};
    }
    if (op == "verify") {
        check(verify(id, field(r, "key"), field(r, "data"), field(r, "sig")));
        return {{"ok", true}};
    }
    const auto keys = Identity::load(id, field(r, "kp"), field(r, "secret"));
    if (op == "sign")
        return {{"sig", base64(keys.sign(field(r, "data")))}};
    if (op == "create")
        return reply(Group::create(keys));
    check(op == "join");
    return reply(Group::join(keys, field(r, "welcome")));
}
} // namespace

Json mlsRequest(const Json &r) {
    const auto op = r.at("op").get<std::string>();
    if (!r.contains("snapshot"))
        return identityRequest(op, r);
    auto group = Group::restore(field(r, "snapshot"));
    if (op == "receive")
        return receive(r, group);
    if (op == "sign")
        return {{"sig", base64(group.sign(field(r, "data")))}};
    if (op == "reader")
        return {{"reader", base64(group.reader())}};
    if (op == "renew")
        return reply(group.renew());
    if (op == "device")
        return reply(group.device(r.at("name").get_ref<const std::string &>()));
    if (op == "export")
        return {{"secret", base64(group.exportSecret(r.at("label").get_ref<const std::string &>()))}};
    if (op == "protect") {
        const auto body = group.protect(field(r, "data"));
        return {{"snapshot", base64(group.snapshot())}, {"body", base64(body)}};
    }
    if (op == "commit") {
        std::vector<Bytes> add;
        for (const auto &kp : r.at("add")) {
            const auto wire = unbase64(kp.get_ref<const std::string &>());
            add.emplace_back(wire.begin(), wire.end());
        }
        const auto reader = group.reader();
        const auto change = group.commit(add, r.at("remove").get<std::vector<uint32_t>>(),
                                         r.contains("aad") ? field(r, "aad") : Secret{});
        auto out = reply(group);
        out["reader"] = base64(reader);
        out["body"] = base64(change.commit);
        if (!add.empty())
            out["welcome"] = base64(change.welcome);
        return out;
    }
    if (op == "sealFor") {
        const auto box =
            group.sealFor(r.at("recipient"), r.at("label").get_ref<const std::string &>(), field(r, "data"));
        return {{"l", box.recipient}, {"e", base64(box.key)}, {"c", base64(box.ciphertext)}};
    }
    check(op == "openFrom");
    const auto sender = r.at("sender").get<uint32_t>();
    const auto &label = r.at("label").get_ref<const std::string &>();
    try {
        const auto &box = r.at("box");
        check(box.at("l") == group.index());
        const auto key = field(box, "e"), ciphertext = field(box, "c");
        const auto clear = group.openFrom(
            sender, label,
            {group.index(), Bytes(key.begin(), key.end()), Bytes(ciphertext.begin(), ciphertext.end())});
        if (clear)
            return {{"plaintext", base64(*clear)}};
    } catch (const std::exception &) {
        // Other members can write anything into a box.
    }
    return Json::object();
}
} // namespace mobile
