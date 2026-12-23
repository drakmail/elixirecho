// Echo's MLS++ wire suites and snapshot codec are shared with the desktop.
// This adapter owns no persistent state and never accepts a peer's snapshot.
#include "codec.h"
#include "snapshot.h"
#include <ctime>

namespace mobile {
namespace {
using namespace mls;

CipherSuite suite(int id) {
    auto cs = static_cast<CipherSuite::ID>(id);
    check(cs == CipherSuite::ID::EchoEd25519 || cs == CipherSuite::ID::EchoMLDSA65);
    return CipherSuite{cs};
}

MLSMessage message(const bytes &b) {
    check(!b.empty() && b.size() <= 4 * 1024 * 1024);
    tls::istream in(b);
    MLSMessage msg;
    in >> msg;
    check(in.empty() && msg.version == ProtocolVersion::mls10);
    return msg;
}

KeyPackage package(const CipherSuite &cs, const bytes &wire) {
    check(wire.size() < 65536);
    const auto kp = std::get<KeyPackage>(message(wire).message);
    check(kp.version == ProtocolVersion::mls10 && kp.cipher_suite == cs &&
          kp.leaf_node.credential.type() == CredentialType::basic && kp.verify() &&
          kp.leaf_node.verify_expiry(std::time(nullptr)));
    return kp;
}

struct Identity {
    HPKEPrivateKey init, leaf;
    SignaturePrivateKey signer;
    KeyPackage kp;

    Identity(const CipherSuite &cs, const Json &v) : kp(package(cs, field(v, "kp"))) {
        tls::istream in(field(v, "secret"));
        in >> init >> leaf >> signer;
        check(in.empty());
        init.set_public_key(cs);
        leaf.set_public_key(cs);
        if (cs.cipher_suite() == CipherSuite::ID::EchoEd25519 && signer.data.size() == 48)
            signer = SignaturePrivateKey::parse_der(cs, signer.data);
        else
            signer.set_public_key(cs);
        check(init.public_key == kp.init_key && leaf.public_key == kp.leaf_node.encryption_key &&
              signer.public_key == kp.leaf_node.signature_key);
    }
};

Json makeIdentity(const CipherSuite &cs, const bytes &credential, const SignaturePrivateKey &signer) {
    const auto init = HPKEPrivateKey::generate(cs);
    const auto leaf = HPKEPrivateKey::generate(cs);
    const auto t = std::time(nullptr);
    const auto now = t > 0 ? uint64_t(t) : 0ULL;
    check(credential.size() <= 16384);
    LeafNode node{cs,
                  leaf.public_key,
                  signer.public_key,
                  Credential::basic(credential),
                  Capabilities::create_default(),
                  Lifetime{now > 3600 ? now - 3600 : 0, now + 90 * 86400},
                  {},
                  signer};
    KeyPackage kp{cs, init.public_key, node, {}, signer};
    tls::ostream secrets;
    secrets << init << leaf << signer;
    return {{"suite", int(cs.cipher_suite())},
            {"kp", encode(tls::marshal(MLSMessage(kp)))},
            {"secret", encode(secrets.bytes())},
            {"key", encode(signer.public_key.data)}};
}

std::string sign(const CipherSuite &cs, const SignaturePrivateKey &key, const bytes &b) {
    auto sk = cs.sig().deserialize_private(key.data);
    return encode(cs.sig().sign(b, *sk));
}

bytes sealInfo(const State &s, const std::string &label, uint32_t from, uint32_t to) {
    check(label == "dm-invite" || label == "post-report");
    auto keyHex = [&](uint32_t idx) {
        auto leaf = s.tree().leaf_node(LeafIndex{idx});
        check(leaf.has_value() && leaf->signature_key.data.size() >= 8);
        return hex(Bytes(leaf->signature_key.data.begin(), leaf->signature_key.data.begin() + 8));
    };
    const std::string info = "oc/v1/" + label + "|" + hex(s.group_id()) + "|" + keyHex(from) + "|" + keyHex(to);
    return Bytes(info.begin(), info.end());
}

Json save(State &s, bool full = false) {
    EchoSnapshot::retireUnusedSecrets(s);
    Json out = {{"snapshot", encode(EchoSnapshot::encode(s))}};
    if (!full)
        return out;
    out["gid"] = hex(s.group_id());
    out["suite"] = int(s.cipher_suite().cipher_suite());
    out["epoch"] = s.epoch();
    out["me"] = s.index().val;
    out["members"] = Json::array();
    for (LeafIndex i{0}; i < s.tree().size; ++i.val) {
        auto l = s.tree().leaf_node(i);
        if (l) {
            const auto &cred = l->credential.get<BasicCredential>().identity;
            out["members"].push_back(
                {{"index", i.val}, {"key", encode(l->signature_key.data)}, {"credential", encode(cred)}});
        }
    }
    return out;
}

Json receive(const Json &r, State &s) {
    const auto msg = message(field(r, "body"));
    check(msg.group_id() == s.group_id());
    if (msg.epoch() > s.epoch())
        return {{"future", msg.epoch()}};
    bool delayed = msg.epoch() < s.epoch();
    const auto myIndex = s.index();
    auto senderKey = [&](const State &state, LeafIndex idx) {
        return state.tree().leaf_node(idx).value().signature_key.data;
    };
    std::optional<State> prev;
    if (delayed) {
        prev = EchoSnapshot::decode(field(r.at("past"), std::to_string(msg.epoch()).c_str()), true);
        check(prev->group_id() == s.group_id() && prev->epoch() == msg.epoch());
    }
    auto &reader = delayed ? *prev : s;
    const auto pos = EchoSnapshot::position(reader, msg);
    bool wouldEvict = false;
    if (pos) {
        const auto gen = uint64_t(pos->generation);
        // MLS++ retains ten skipped keys. Short gaps (e.g. an ephemeral
        // receipt) can be processed immediately if no key would be evicted.
        wouldEvict = gen > pos->oldest + 10ULL;
        const bool reordering = gen > pos->expected && r.value("ordered", false);
        if (gen > pos->expected + 200ULL) {
            if (r.value("allowGap", false))
                return {{"unreadable", true}};
            return {{"future", msg.epoch()}, {"generation", pos->generation}};
        }
        if ((wouldEvict || reordering) && !r.value("allowGap", false)) {
            // Sender data only covers a sample of the ciphertext. Anyone can
            // attach another body to a genuine header, so authenticate the
            // whole message on a copy before it may occupy the queue. The
            // ratchet refuses larger gaps; those keep the header check only.
            if (!r.value("held", false)) {
                State probe = reader;
                probe.unwrap(msg);
            }
            return {{"future", msg.epoch()}, {"generation", pos->generation}};
        }
    }
    auto validated = reader.unwrap(msg);
    const auto &c = validated.authenticated_content().content;
    if (delayed && c.content_type() == ContentType::commit)
        return {{"ignored", true}};
    auto sender = std::get<MemberSender>(c.sender.sender).sender;
    if (delayed) {
        const auto key = senderKey(reader, sender);
        bool matched = false;
        for (LeafIndex i{0}; i < s.tree().size; ++i.val) {
            if (s.tree().leaf_node(i) && senderKey(s, i) == key) {
                sender = i;
                matched = true;
                break;
            }
        }
        check(matched);
    }
    check(sender != myIndex);
    if (c.content_type() == ContentType::application) {
        check(std::holds_alternative<PrivateMessage>(msg.message));
        auto out = save(s);
        if (delayed) {
            out["readEpoch"] = msg.epoch();
            out["reader"] = encode(EchoSnapshot::encode(reader));
        }
        out["sender"] = sender.val;
        if (wouldEvict)
            out["skipped"] = true;
        out["plaintext"] = encode(std::get<ApplicationData>(c.content).data);
        return out;
    }
    check(!delayed && c.content_type() == ContentType::commit && sender.val == r.at("admin"));
    bool removed = false, readmitted = false;
    const auto myKey = senderKey(s, myIndex);
    for (const auto &p : std::get<Commit>(c.content).proposals) {
        const auto &prop = std::get<Proposal>(p.content);
        if (prop.proposal_type() == ProposalType::remove)
            removed |= std::get<Remove>(prop.content).removed == myIndex;
        else {
            check(prop.proposal_type() == ProposalType::add);
            readmitted |= std::get<Add>(prop.content).key_package.leaf_node.signature_key.data == myKey;
        }
    }
    if (removed)
        return {{"removed", true}, {"readmitted", readmitted}};
    auto next = s.handle(validated);
    check(next.has_value());
    auto out = save(*next, true);
    out["reader"] = encode(EchoSnapshot::encode(EchoSnapshot::receivingOnly(s)));
    out["aad"] = encode(c.authenticated_data);
    return out;
}
} // namespace

Json mlsRequest(const Json &r) {
    const auto op = r.at("op").get<std::string>();
    if (!r.contains("snapshot")) {
        const auto cs = suite(r.at("suite").get<int>());
        if (op == "generate")
            return makeIdentity(cs, field(r, "credential"), SignaturePrivateKey::generate(cs));
        if (op == "package") {
            auto kp = package(cs, field(r, "kp"));
            return {{"key", encode(kp.leaf_node.signature_key.data)},
                    {"credential", encode(kp.leaf_node.credential.get<BasicCredential>().identity)}};
        }
        if (op == "verify") {
            auto vk = cs.sig().deserialize(field(r, "key"));
            check(cs.sig().verify(field(r, "data"), field(r, "sig"), *vk));
            return {{"ok", true}};
        }
        Identity id(cs, r);
        if (op == "sign")
            return {{"sig", sign(cs, id.signer, field(r, "data"))}};
        if (op == "create") {
            auto s =
                State(random_bytes(16), cs, std::move(id.leaf), std::move(id.signer), id.kp.leaf_node, {});
            return save(s, true);
        }
        check(op == "join");
        const auto msg = message(field(r, "welcome"));
        const auto &w = std::get<Welcome>(msg.message);
        check(w.cipher_suite == cs);
        State s(id.init, std::move(id.leaf), std::move(id.signer), id.kp, w, std::nullopt, {});
        check(s.cipher_suite() == cs && s.group_id().size() == 16);
        return save(s, true);
    }
    auto s = EchoSnapshot::decode(field(r, "snapshot"));
    const auto &cs = s.cipher_suite();
    if (op == "sign")
        return {{"sig", sign(cs, EchoSnapshot::signer(s), field(r, "data"))}};
    if (op == "reader")
        return {{"reader", encode(EchoSnapshot::encode(EchoSnapshot::receivingOnly(s)))}};
    if (op == "renew")
        return makeIdentity(cs,
                            s.tree().leaf_node(s.index()).value().credential.get<BasicCredential>().identity,
                            EchoSnapshot::signer(s));
    if (op == "device") {
        auto signer = SignaturePrivateKey::generate(cs);
        auto cred = r.at("credential");
        std::string input = "oc/v1/device|" + hex(s.group_id()) + "|" + hex(signer.public_key.data);
        cred["c"] = sign(cs, EchoSnapshot::signer(s), Bytes(input.begin(), input.end()));
        auto json = cred.dump();
        return makeIdentity(cs, Bytes(json.begin(), json.end()), signer);
    }
    if (op == "export") {
        const std::string label = r.at("label");
        check(label == "oc/v1/nostr-tag" || label == "oc/v1/ctl");
        return {{"secret", encode(s.do_export(label, {}, label == "oc/v1/ctl" ? 32 : 16))}};
    }
    if (op == "commit") {
        CommitOpts opts;
        opts.inline_tree = true;
        for (const auto &index : r.at("remove"))
            opts.extra_proposals.push_back(s.remove_proposal(LeafIndex(index.get<uint32_t>())));
        for (const auto &kp : r.at("add"))
            opts.extra_proposals.push_back(s.add_proposal(package(cs, decode(kp))));
        auto reader = encode(EchoSnapshot::encode(EchoSnapshot::receivingOnly(s)));
        bytes aad = r.contains("aad") ? field(r, "aad") : Bytes{};
        auto [msg, w, next] = s.commit(random_bytes(32), opts, {true, aad, 0});
        auto reply = save(next, true);
        reply["reader"] = reader;
        reply["body"] = encode(tls::marshal(msg));
        if (!r.at("add").empty())
            reply["welcome"] = encode(tls::marshal(MLSMessage(std::move(w))));
        return reply;
    }
    if (op == "protect") {
        auto msg = s.protect({}, field(r, "data"), 0);
        auto out = save(s);
        out["body"] = encode(tls::marshal(msg));
        return out;
    }
    if (op == "sealFor") {
        const auto recipient = r.at("recipient").get<uint32_t>();
        const auto label = r.at("label").get<std::string>();
        const auto clear = field(r, "data");
        check(!clear.empty() && clear.size() < 2200 && recipient < s.tree().size.val);
        const auto leaf = s.tree().leaf_node(LeafIndex{recipient});
        check(leaf.has_value());
        const auto &hpke = cs.hpke();
        auto publicKey = hpke.kem.deserialize(leaf->encryption_key.data);
        auto [enc, context] = hpke.setup_base_s(*publicKey, sealInfo(s, label, s.index().val, recipient));
        const auto ciphertext = context.seal({}, clear);
        return {{"l", recipient}, {"e", encode(enc)}, {"c", encode(ciphertext)}};
    }
    if (op == "openFrom") {
        const auto sender = r.at("sender").get<uint32_t>();
        const auto label = r.at("label").get<std::string>();
        const auto &box = r.at("box");
        if (!box.is_object() || box.value("l", -1LL) != int64_t(s.index().val) || sender >= s.tree().size.val)
            return Json::object();
        try {
            const auto enc = decode(box.at("e").get<std::string>());
            const auto ct = decode(box.at("c").get<std::string>());
            if (enc.size() != 1120 || ct.size() <= 16)
                return Json::object();
            const auto &hpke = cs.hpke();
            const auto key = EchoSnapshot::leafKey(s);
            auto privateKey = hpke.kem.deserialize_private(key.data);
            auto context = hpke.setup_base_r(enc, *privateKey, sealInfo(s, label, sender, s.index().val));
            const auto clear = context.open({}, ct);
            if (!clear)
                return Json::object();
            return {{"plaintext", encode(*clear)}};
        } catch (...) {
            return Json::object();
        }
    }
    check(op == "receive");
    return receive(r, s);
}
} // namespace mobile
