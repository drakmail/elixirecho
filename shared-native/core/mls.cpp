#include "mls.h"
#include "snapshot.h"
#include <nlohmann/json.hpp>
#include <ctime>

namespace echo::core {
namespace {
using namespace mls;

bytes raw(View b) {
    bytes result(b.size());
    std::copy(b.begin(), b.end(), result.begin());
    return result;
}

Bytes plain(const bytes &b) {
    return b.as_vec();
}

Secret secret(const bytes &b) {
    return Secret(b.begin(), b.end());
}

CipherSuite cipher(Suite suite) {
    check(suite == Suite::Classic || suite == Suite::PostQuantum);
    return CipherSuite{static_cast<CipherSuite::ID>(suite)};
}

MLSMessage decode(View wire) {
    check(!wire.empty() && wire.size() <= Group::MaxMessage);
    tls::istream in(raw(wire));
    MLSMessage msg;
    in >> msg;
    check(in.empty() && msg.version == ProtocolVersion::mls10);
    return msg;
}

KeyPackage packageOf(const CipherSuite &cs, View wire) {
    check(wire.size() < 65536);
    const auto kp = std::get<KeyPackage>(decode(wire).message);
    check(kp.version == ProtocolVersion::mls10 && kp.cipher_suite == cs &&
          kp.leaf_node.credential.type() == CredentialType::basic && kp.verify() &&
          kp.leaf_node.verify_expiry(uint64_t(std::time(nullptr))));
    return kp;
}

const bytes &credentialOf(const LeafNode &leaf) {
    return leaf.credential.get<BasicCredential>().identity;
}

struct Keys {
    CipherSuite suite;
    KeyPackage package;
    HPKEPrivateKey init, leaf;
    SignaturePrivateKey signer;

    Keys(Suite id, View wire, View privateKeys) : suite(cipher(id)), package(packageOf(suite, wire)) {
        check(privateKeys.size() < 8192);
        tls::istream in(raw(privateKeys));
        in >> init >> leaf >> signer;
        check(in.empty() && init.data.size() == 32 && leaf.data.size() == 32);
        init.set_public_key(suite);
        leaf.set_public_key(suite);
        // The web client keeps Ed25519 keys as PKCS #8.
        if (id == Suite::Classic && signer.data.size() == 48)
            signer = SignaturePrivateKey::parse_der(suite, signer.data);
        else
            signer.set_public_key(suite);
        check(init.public_key == package.init_key && leaf.public_key == package.leaf_node.encryption_key &&
              signer.public_key == package.leaf_node.signature_key);
    }

    explicit Keys(const Identity &id) : Keys(id.suite, id.package, id.privateKeys) {
        check(signer.public_key.data == raw(id.signingKey));
    }
};

Secret pack(const HPKEPrivateKey &init, const HPKEPrivateKey &leaf, const SignaturePrivateKey &signer) {
    tls::ostream out;
    out << init << leaf << signer;
    return secret(out.bytes());
}

Identity makeIdentity(const CipherSuite &cs, View credential, const SignaturePrivateKey &signer) {
    check(credential.size() <= 16384);
    const auto init = HPKEPrivateKey::generate(cs);
    const auto leaf = HPKEPrivateKey::generate(cs);
    const auto t = std::time(nullptr);
    const auto now = t > 0 ? uint64_t(t) : 0ULL;
    const LeafNode node{cs,
                        leaf.public_key,
                        signer.public_key,
                        Credential::basic(raw(credential)),
                        Capabilities::create_default(),
                        Lifetime{now > 3600 ? now - 3600 : 0, now + 90 * 86400},
                        {},
                        signer};
    const KeyPackage kp{cs, init.public_key, node, {}, signer};
    return {Suite(cs.cipher_suite()), plain(tls::marshal(MLSMessage(kp))), pack(init, leaf, signer),
            plain(signer.public_key.data)};
}

Bytes signData(const CipherSuite &cs, const SignaturePrivateKey &key, View message) {
    const auto sk = cs.sig().deserialize_private(key.data);
    return plain(cs.sig().sign(raw(message), *sk));
}

// Echo seals a private group invitation or a report for one device with the current key
// of its leaf. The box is bound to the group and to the identities of both leaves.
bytes sealInfo(const State &s, std::string_view label, uint32_t from, uint32_t to) {
    check(label == "dm-invite" || label == "post-report");
    const auto key = [&](uint32_t index) {
        const auto leaf = s.tree().leaf_node(LeafIndex{index});
        check(leaf.has_value() && leaf->signature_key.data.size() >= 8);
        return hex(View(leaf->signature_key.data.as_vec()).first(8));
    };
    const auto info =
        "oc/v1/" + std::string(label) + "|" + hex(s.group_id().as_vec()) + "|" + key(from) + "|" + key(to);
    return raw(view(info));
}

MLSMessage encrypted(const State &s, View wire) {
    auto msg = decode(wire);
    check(std::holds_alternative<PrivateMessage>(msg.message) && msg.group_id() == s.group_id());
    return msg;
}

// Returns a result if the message must not be read now.
std::optional<Received> postpone(const State &s, const MLSMessage &msg, Order order, bool &skipped) {
    const auto pos = EchoSnapshot::position(s, msg);
    if (!pos)
        return std::nullopt;
    skipped = pos->generation > pos->oldest + 10ULL;
    // The ratchet refuses such a message.
    const bool far = pos->generation > pos->expected + 200ULL;
    if (order.allowGap)
        return far ? std::optional(Received{.kind = Received::Kind::Unreadable}) : std::nullopt;
    const bool gap = order.ordered && pos->generation > pos->expected;
    if (!far && !skipped && !gap)
        return std::nullopt;
    // Sender data only covers a sample of the ciphertext. Anyone can attach another body to
    // a genuine header, so authenticate the whole message on a copy before it may be put aside.
    if (!far && !order.held) {
        State probe = s;
        probe.unwrap(msg);
    }
    return Received{.kind = Received::Kind::Waiting, .generation = pos->generation};
}
} // namespace

Identity Identity::generate(Suite suite, View credential) {
    const auto cs = cipher(suite);
    return makeIdentity(cs, credential, SignaturePrivateKey::generate(cs));
}

Identity Identity::load(Suite suite, View package, View privateKeys) {
    const Keys keys(suite, package, privateKeys);
    return {suite, Bytes(package.begin(), package.end()), pack(keys.init, keys.leaf, keys.signer),
            plain(keys.signer.public_key.data)};
}

Bytes Identity::sign(View message) const {
    const Keys keys(*this);
    return signData(keys.suite, keys.signer, message);
}

Package inspect(Suite suite, View package) {
    const auto kp = packageOf(cipher(suite), package);
    return {plain(kp.leaf_node.signature_key.data), plain(credentialOf(kp.leaf_node))};
}

bool verify(Suite suite, View signingKey, View message, View signature) {
    try {
        const auto cs = cipher(suite);
        const auto &sig = cs.sig();
        return sig.verify(raw(message), raw(signature), *sig.deserialize(raw(signingKey)));
    } catch (const std::exception &) {
        return false;
    }
}

Group::Group(State &&next) {
    EchoSnapshot::retireUnusedSecrets(next);
    state = std::make_shared<const State>(std::move(next));
}

Group Group::create(const Identity &id) {
    Keys keys(id);
    return Group(State(random_bytes(16), keys.suite, std::move(keys.leaf), std::move(keys.signer),
                       keys.package.leaf_node, {}));
}

Group Group::join(const Identity &id, View welcome) {
    const auto msg = decode(welcome);
    const auto &w = std::get<Welcome>(msg.message);
    Keys keys(id);
    check(w.cipher_suite == keys.suite);
    State s(keys.init, std::move(keys.leaf), std::move(keys.signer), keys.package, w, std::nullopt, {});
    check(s.cipher_suite() == keys.suite && s.group_id().size() == 16);
    return Group(std::move(s));
}

Group Group::restore(View snapshot) {
    return Group(EchoSnapshot::decode(raw(snapshot)));
}

Secret Group::snapshot() const {
    return secret(EchoSnapshot::encode(*state));
}

Secret Group::reader() const {
    return secret(EchoSnapshot::encode(EchoSnapshot::receivingOnly(*state)));
}

Suite Group::suite() const {
    return Suite(state->cipher_suite().cipher_suite());
}

uint64_t Group::epoch() const {
    return state->epoch();
}

Bytes Group::id() const {
    return plain(state->group_id());
}

uint32_t Group::index() const {
    return state->index().val;
}

std::vector<Member> Group::members() const {
    std::vector<Member> members;
    const auto &tree = state->tree();
    for (LeafIndex i{0}; i < tree.size; ++i.val)
        if (const auto leaf = tree.leaf_node(i))
            members.push_back({i.val, plain(leaf->signature_key.data), plain(credentialOf(*leaf))});
    return members;
}

Bytes Group::signingKey() const {
    return plain(EchoSnapshot::signer(*state).public_key.data);
}

Bytes Group::sign(View message) const {
    return signData(state->cipher_suite(), EchoSnapshot::signer(*state), message);
}

Secret Group::exportSecret(std::string_view label) const {
    check(label == "oc/v1/nostr-tag" || label == "oc/v1/ctl");
    return secret(state->do_export(std::string(label), {}, label == "oc/v1/ctl" ? 32 : 16));
}

Box Group::sealFor(uint32_t recipient, std::string_view label, View clear) const {
    check(!clear.empty() && clear.size() < 2200 && recipient < state->tree().size.val);
    const auto leaf = state->tree().leaf_node(LeafIndex{recipient});
    check(leaf.has_value());
    const auto cs = state->cipher_suite();
    const auto &hpke = cs.hpke();
    const auto publicKey = hpke.kem.deserialize(leaf->encryption_key.data);
    auto [enc, context] = hpke.setup_base_s(*publicKey, sealInfo(*state, label, index(), recipient));
    return {recipient, plain(enc), plain(context.seal({}, raw(clear)))};
}

std::optional<Secret> Group::openFrom(uint32_t sender, std::string_view label, const Box &box) const {
    // The web client accepts less than 3000 characters of base64.
    if (box.recipient != index() || sender >= state->tree().size.val || box.key.size() != 1120 ||
        box.ciphertext.size() <= 16 || box.ciphertext.size() >= 2250)
        return std::nullopt;
    try {
        const auto cs = state->cipher_suite();
        const auto &hpke = cs.hpke();
        const auto privateKey = hpke.kem.deserialize_private(EchoSnapshot::leafKey(*state).data);
        auto context = hpke.setup_base_r(raw(box.key), *privateKey, sealInfo(*state, label, sender, index()));
        const auto clear = context.open({}, raw(box.ciphertext));
        return clear ? std::optional(secret(*clear)) : std::nullopt;
    } catch (const std::exception &) {
        return std::nullopt;
    }
}

Identity Group::renew() const {
    const auto leaf = state->tree().leaf_node(state->index()).value();
    return makeIdentity(state->cipher_suite(), credentialOf(leaf).as_vec(), EchoSnapshot::signer(*state));
}

Identity Group::device(std::string_view name) const {
    const auto leaf = state->tree().leaf_node(state->index()).value();
    const auto &own = credentialOf(leaf);
    auto credential = nlohmann::json::parse(own.begin(), own.end());
    // Neither another device nor a bot may certify a device.
    check(credential.is_object() && !credential.contains("o") && !credential.contains("b"));
    const auto cs = state->cipher_suite();
    const auto signer = SignaturePrivateKey::generate(cs);
    const auto &owner = EchoSnapshot::signer(*state).public_key.data;
    const auto certified = "oc/v1/device|" + hex(id()) + "|" + hex(signer.public_key.data.as_vec());
    credential["d"] = hex(random_bytes(8).as_vec());
    credential["dv"] = name;
    credential["o"] = suite() == Suite::PostQuantum ? hex(sha256(owner.as_vec())) : hex(owner.as_vec());
    credential["c"] = base64(sign(view(certified)));
    return makeIdentity(cs, view(credential.dump()), signer);
}

Change Group::commit(const std::vector<Bytes> &packages, const std::vector<uint32_t> &remove,
                     View authenticatedData) {
    State candidate = *state;
    CommitOpts opts;
    opts.inline_tree = true;
    for (const auto leaf : remove)
        opts.extra_proposals.push_back(candidate.remove_proposal(LeafIndex(leaf)));
    for (const auto &kp : packages)
        opts.extra_proposals.push_back(candidate.add_proposal(packageOf(candidate.cipher_suite(), kp)));
    auto [msg, welcome, next] = candidate.commit(random_bytes(32), opts, {true, raw(authenticatedData), 0});
    Change result{plain(tls::marshal(msg)), {}};
    if (!packages.empty())
        result.welcome = plain(tls::marshal(MLSMessage(std::move(welcome))));
    *this = Group(std::move(next));
    return result;
}

Bytes Group::protect(View plaintext) {
    State next = *state;
    auto message = plain(tls::marshal(next.protect({}, raw(plaintext), 0)));
    *this = Group(std::move(next));
    return message;
}

std::vector<uint64_t> Group::keptKeys() const {
    return EchoSnapshot::keptKeys(*state);
}

void Group::forget(std::span<const uint64_t> keys) {
    State next = *state;
    for (const auto key : keys)
        EchoSnapshot::forget(next, key);
    *this = Group(std::move(next));
}

uint64_t Group::messageEpoch(View message) const {
    return encrypted(*state, message).epoch();
}

Received Group::receive(View message, uint32_t admin, Order order) {
    const auto msg = encrypted(*state, message);
    check(msg.epoch() == epoch());
    bool skipped = false;
    if (auto result = postpone(*state, msg, order, skipped))
        return std::move(*result);
    State next = *state;
    const auto validated = next.unwrap(msg);
    const auto &content = validated.authenticated_content().content;
    const auto sender = std::get<MemberSender>(content.sender.sender).sender;
    check(sender != state->index());
    Received result{.kind = Received::Kind::Message,
                    .sender = sender.val,
                    .authenticatedData = plain(content.authenticated_data)};
    if (content.content_type() == ContentType::application) {
        result.plaintext = secret(std::get<ApplicationData>(content.content).data);
        result.skipped = skipped;
        *this = Group(std::move(next));
        return result;
    }
    check(content.content_type() == ContentType::commit && sender.val == admin);
    result.kind = Received::Kind::Commit;
    const auto &own = EchoSnapshot::signer(*state).public_key;
    for (const auto &item : std::get<Commit>(content.content).proposals) {
        const auto &proposal = std::get<Proposal>(item.content);
        if (proposal.proposal_type() == ProposalType::remove) {
            if (std::get<Remove>(proposal.content).removed == state->index())
                result.kind = Received::Kind::Removed;
        } else {
            check(proposal.proposal_type() == ProposalType::add);
            result.readmitted |= std::get<Add>(proposal.content).key_package.leaf_node.signature_key == own;
        }
    }
    // The local leaf cannot derive the next epoch after its removal.
    if (result.kind == Received::Kind::Removed)
        return result;
    auto updated = next.handle(validated);
    check(updated.has_value());
    result.reader = secret(EchoSnapshot::encode(EchoSnapshot::receivingOnly(next)));
    *this = Group(std::move(*updated));
    return result;
}

Received Group::receivePast(Secret &reader, View message, Order order) const {
    auto past = EchoSnapshot::decode(raw(reader), true);
    const auto msg = encrypted(*state, message);
    check(past.group_id() == state->group_id() && past.epoch() < epoch() && msg.epoch() == past.epoch());
    bool skipped = false;
    if (auto result = postpone(past, msg, order, skipped))
        return std::move(*result);
    const auto validated = past.unwrap(msg);
    const auto &content = validated.authenticated_content().content;
    const auto sender = std::get<MemberSender>(content.sender.sender).sender;
    // A Welcome can overtake its commit on another tag, and commits of a past epoch
    // cannot change the current state.
    if (content.content_type() == ContentType::commit)
        return {.kind = Received::Kind::Obsolete, .sender = sender.val};
    check(content.content_type() == ContentType::application);
    // The number of a leaf can be used again after a removal. Look for the complete key
    // among the current members before the message is attributed to anyone.
    const auto key = past.tree().leaf_node(sender).value().signature_key;
    const auto &tree = state->tree();
    for (LeafIndex i{0}; i < tree.size; ++i.val) {
        const auto leaf = tree.leaf_node(i);
        if (!leaf || i == state->index() || leaf->signature_key != key)
            continue;
        Received result{.kind = Received::Kind::Message,
                        .sender = i.val,
                        .plaintext = secret(std::get<ApplicationData>(content.content).data),
                        .authenticatedData = plain(content.authenticated_data),
                        .skipped = skipped};
        reader = secret(EchoSnapshot::encode(past));
        return result;
    }
    throw std::invalid_argument("The sender has left the group");
}
} // namespace echo::core
