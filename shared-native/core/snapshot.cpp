#include "snapshot.h"

namespace mls {
namespace {
constexpr uint16_t format = 1;

uint32_t count(tls::istream &in, uint32_t max) {
    uint32_t n = 0;
    in >> n;
    if (n > max)
        throw std::runtime_error("Invalid MLS snapshot count");
    return n;
}
} // namespace

std::optional<EchoSnapshot::Position> EchoSnapshot::position(const State &s, const MLSMessage &msg) {
    const auto *ct = std::get_if<PrivateMessage>(&msg.message);
    if (!ct)
        return std::nullopt;
    const auto pos = ct->application_position(s._suite, s._key_schedule.sender_data_secret);
    if (!pos)
        return std::nullopt;
    const auto &[sender, generation] = *pos;
    if (!s._tree.has_leaf(sender) || sender == s._index || generation == UINT32_MAX)
        throw std::invalid_argument("Invalid sender position");
    const auto &chains = s._keys.chains;
    const auto it = chains.find({GroupKeySource::RatchetType::application, sender});
    if (it == chains.end())
        return Position{generation, 0, 0};
    const auto &chain = it->second;
    const auto oldest = chain.cache.empty() ? chain.next_generation : chain.cache.begin()->first;
    return Position{generation, chain.next_generation, oldest};
}

void EchoSnapshot::retireUnusedSecrets(State &s) {
    s._resumption_psks.clear();
    auto &k = s._key_schedule;
    k.joiner_secret = {};
    k.epoch_secret = {};
    k.encryption_secret = {};
    k.external_secret = {};
    k.resumption_psk = {};
}

std::vector<uint64_t> EchoSnapshot::keptKeys(const State &s) {
    std::vector<uint64_t> kept;
    for (const auto &[key, chain] : s._keys.chains)
        for (const auto &[generation, value] : chain.cache)
            kept.push_back(uint64_t(std::get<0>(key)) << 63 | uint64_t(std::get<1>(key).val) << 32 |
                           generation);
    return kept;
}

void EchoSnapshot::forget(State &s, uint64_t key) {
    auto &chains = s._keys.chains;
    const auto it =
        chains.find({GroupKeySource::RatchetType(key >> 63), LeafIndex{uint32_t(key >> 32) & INT32_MAX}});
    if (it != chains.end())
        it->second.erase(uint32_t(key));
}

bytes EchoSnapshot::encode(const State &s) {
    tls::ostream out;
    out << format << s._suite << s._group_id << s._epoch << s._index << s._identity_priv << s._extensions
        << s._tree << s._transcript_hash.confirmed << s._transcript_hash.interim;
    const auto &p = s._tree_priv;
    out << p.update_secret << uint32_t(p.path_secrets.size());
    for (const auto &[node, value] : p.path_secrets)
        out << node << value;
    out << uint32_t(p.private_key_cache.size());
    for (const auto &[node, value] : p.private_key_cache)
        out << node << value;
    const auto &k = s._key_schedule;
    out << k.sender_data_secret << k.exporter_secret << k.epoch_authenticator << k.confirmation_key
        << k.confirmation_tag << k.membership_key << k.init_secret << k.external_priv;
    const auto &keys = s._keys;
    out << uint32_t(keys.secret_tree.secrets.size());
    for (const auto &[node, value] : keys.secret_tree.secrets)
        out << node << value;
    out << uint32_t(keys.chains.size());
    for (const auto &[key, chain] : keys.chains) {
        out << uint8_t(std::get<0>(key)) << std::get<1>(key) << chain.next_secret << chain.next_generation
            << uint32_t(chain.cache.size());
        for (const auto &[gen, value] : chain.cache)
            out << gen << value.key << value.nonce;
    }
    return out.bytes();
}

State EchoSnapshot::receivingOnly(const State &s) {
    State r;
    r._suite = s._suite;
    r._group_id = s._group_id;
    r._epoch = s._epoch;
    r._index = s._index;
    r._extensions = s._extensions;
    r._tree = s._tree;
    r._transcript_hash = s._transcript_hash;
    r._key_schedule.sender_data_secret = s._key_schedule.sender_data_secret;
    r._keys = s._keys;
    return r;
}

State EchoSnapshot::decode(const bytes &value, bool receiver) {
    State s;
    tls::istream in(value);
    uint16_t version = 0;
    in >> version >> s._suite;
    if (version != format || (s._suite.cipher_suite() != CipherSuite::ID::EchoMLDSA65 &&
                              s._suite.cipher_suite() != CipherSuite::ID::EchoEd25519))
        throw std::runtime_error("Unsupported MLS snapshot");
    in >> s._group_id >> s._epoch >> s._index >> s._identity_priv >> s._extensions >> s._tree;
    if (!receiver)
        s._identity_priv.set_public_key(s._suite);
    s._tree.suite = s._suite;
    s._tree.set_hash_all();
    if (!s._tree.has_leaf(s._index) ||
        (!receiver && s._tree.leaf_node(s._index)->signature_key.data != s._identity_priv.public_key.data))
        throw std::runtime_error("Invalid local MLS identity");
    s._transcript_hash = TranscriptHash(s._suite);
    in >> s._transcript_hash.confirmed >> s._transcript_hash.interim;
    const uint32_t nodes = s._tree.size.val * 2;
    auto &p = s._tree_priv;
    p.suite = s._suite;
    p.index = s._index;
    in >> p.update_secret;
    for (auto n = count(in, nodes); n; --n) {
        NodeIndex node;
        in >> node;
        in >> p.path_secrets[node];
    }
    for (auto n = count(in, nodes); n; --n) {
        NodeIndex node;
        in >> node;
        auto &priv = p.private_key_cache[node];
        in >> priv;
        priv.set_public_key(s._suite);
    }
    auto &k = s._key_schedule;
    k = KeyScheduleEpoch(s._suite);
    in >> k.sender_data_secret >> k.exporter_secret >> k.epoch_authenticator >> k.confirmation_key >>
        k.confirmation_tag >> k.membership_key >> k.init_secret >> k.external_priv;
    if (!receiver)
        k.external_priv.set_public_key(s._suite);
    auto &keys = s._keys;
    keys = GroupKeySource(s._suite, s._tree.size, {});
    keys.secret_tree.secrets.clear();
    for (auto n = count(in, nodes); n; --n) {
        NodeIndex node;
        in >> node;
        in >> keys.secret_tree.secrets[node];
    }
    for (auto n = count(in, nodes); n; --n) {
        uint8_t kind = 0;
        LeafIndex sender;
        bytes next;
        in >> kind >> sender >> next;
        if (kind > 1 || !(sender < s._tree.size))
            throw std::runtime_error("Invalid MLS sender");
        HashRatchet chain(s._suite, std::move(next));
        in >> chain.next_generation;
        for (auto j = count(in, 200); j; --j) {
            uint32_t gen = 0;
            in >> gen;
            auto &key = chain.cache[gen];
            in >> key.key >> key.nonce;
        }
        keys.chains.emplace(GroupKeySource::Key{GroupKeySource::RatchetType(kind), sender}, std::move(chain));
    }
    if (!in.empty())
        throw std::runtime_error("Trailing MLS snapshot data");
    return s;
}
} // namespace mls
