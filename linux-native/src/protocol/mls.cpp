#include "mls.h"
#include "crypto.h"
#include "core/snapshot.h"

#include <QDateTime>
#include <QJsonDocument>
#include <QtEndian>
#include <stdexcept>

namespace echo {
namespace {
using namespace mls;

void require(bool ok) {
    if (!ok)
        throw std::runtime_error("Invalid Echo MLS message");
}

bytes raw(const QByteArray &b) {
    return std::vector<uint8_t>(b.begin(), b.end());
}

QByteArray binary(const bytes &b) {
    return QByteArray(reinterpret_cast<const char *>(b.data()), qsizetype(b.size()));
}

CipherSuite cipher(Suite suite) {
    require(suite == Suite::PostQuantum || suite == Suite::Classic);
    return CipherSuite{static_cast<CipherSuite::ID>(suite)};
}

MLSMessage decode(const QByteArray &value) {
    require(!value.isEmpty() && value.size() <= 4 * 1024 * 1024);
    tls::istream stream(raw(value));
    MLSMessage result;
    stream >> result;
    require(stream.empty() && result.version == ProtocolVersion::mls10);
    return result;
}

KeyPackage packageOf(Suite suite, const QByteArray &data) {
    const auto msg = decode(data);
    const auto &kp = std::get<KeyPackage>(msg.message);
    require(kp.version == ProtocolVersion::mls10 && kp.cipher_suite == cipher(suite));
    require(kp.leaf_node.credential.type() == CredentialType::basic);
    require(kp.verify() && kp.leaf_node.verify_expiry(QDateTime::currentSecsSinceEpoch()));
    return kp;
}

struct PrivateKeys {
    HPKEPrivateKey init;
    HPKEPrivateKey leaf;
    SignaturePrivateKey identity;

    explicit PrivateKeys(const Identity &id) {
        tls::istream stream(raw(id.privateKeys));
        stream >> init >> leaf >> identity;
        require(stream.empty());
        const auto suite = cipher(id.suite);
        init.set_public_key(suite);
        leaf.set_public_key(suite);
        identity.set_public_key(suite);
        require(binary(identity.public_key.data) == id.signingKey);
    }
};

QByteArray signData(const CipherSuite &suite, const SignaturePrivateKey &signer, const QByteArray &message) {
    auto sk = suite.sig().deserialize_private(signer.data);
    return binary(suite.sig().sign(raw(message), *sk));
}

Identity makeIdentity(Suite suite, const SignaturePrivateKey &signer, const QByteArray &credential) {
    const auto cs = cipher(suite);
    const auto init = HPKEPrivateKey::generate(cs);
    const auto leaf = HPKEPrivateKey::generate(cs);
    const auto now = uint64_t(QDateTime::currentSecsSinceEpoch());
    const Lifetime life{now - 3600, now + 90 * 86400};
    const LeafNode node{cs,
                        leaf.public_key,
                        signer.public_key,
                        Credential::basic(raw(credential)),
                        Capabilities::create_default(),
                        life,
                        {},
                        signer};
    const auto pkg = KeyPackage{cs, init.public_key, node, {}, signer};
    tls::ostream secrets;
    secrets << init << leaf << signer;
    return {suite, binary(tls::marshal(MLSMessage(pkg))), binary(secrets.bytes()),
            binary(signer.public_key.data)};
}
} // namespace

Identity Identity::generate(Suite suite, const QJsonObject &credential) {
    return makeIdentity(suite, SignaturePrivateKey::generate(cipher(suite)),
                        QJsonDocument(credential).toJson(QJsonDocument::Compact));
}

Identity Identity::fromDevice(const QByteArray &keyPackage, const QByteArray &secrets) {
    require(keyPackage.size() >= 4 && keyPackage.size() < 65536 && secrets.size() < 8192);
    const auto suite = Suite(qFromBigEndian<quint16>(keyPackage.constData() + 2));
    const auto wire = QByteArray::fromHex("00010005") + keyPackage;
    const auto kp = packageOf(suite, wire);
    tls::istream in(raw(secrets));
    HPKEPrivateKey init, leaf;
    SignaturePrivateKey signer;
    in >> init >> leaf >> signer;
    require(in.empty() && init.data.size() == 32 && leaf.data.size() == 32);
    const auto cs = cipher(suite);
    init.set_public_key(cs);
    leaf.set_public_key(cs);
    if (suite == Suite::Classic && signer.data.size() == 48)
        signer = SignaturePrivateKey::parse_der(cs, signer.data);
    else
        signer.set_public_key(cs);
    require(init.public_key == kp.init_key && leaf.public_key == kp.leaf_node.encryption_key &&
            signer.public_key == kp.leaf_node.signature_key);
    tls::ostream normalized;
    normalized << init << leaf << signer;
    return {suite, wire, binary(normalized.bytes()), binary(signer.public_key.data)};
}

QByteArray Identity::credential(Suite suite, const QByteArray &package) {
    return binary(packageOf(suite, package).leaf_node.credential.get<BasicCredential>().identity);
}

QByteArray Identity::validate(Suite suite, const QByteArray &package) {
    return binary(packageOf(suite, package).leaf_node.signature_key.data);
}

QByteArray Identity::sign(const QByteArray &message) const {
    return signData(cipher(suite), PrivateKeys(*this).identity, message);
}

bool verifySignature(Suite suite, const QByteArray &publicKey, const QByteArray &message,
                     const QByteArray &signature) {
    try {
        const auto cs = cipher(suite);
        const auto &sig = cs.sig();
        return sig.verify(raw(message), raw(signature), *sig.deserialize(raw(publicKey)));
    } catch (const std::exception &) {
        return false;
    }
}

MlsGroup::MlsGroup(mls::State state) : state_(std::make_shared<State>(std::move(state))) {
    EchoSnapshot::retireUnusedSecrets(*state_);
}

MlsGroup MlsGroup::create(const Identity &id) {
    auto keys = PrivateKeys(id);
    const auto pkg = packageOf(id.suite, id.package);
    return MlsGroup(State(random_bytes(16), cipher(id.suite), std::move(keys.leaf), std::move(keys.identity),
                          pkg.leaf_node, {}));
}

MlsGroup MlsGroup::join(const Identity &id, const QByteArray &welcome) {
    const auto msg = decode(welcome);
    const auto &w = std::get<Welcome>(msg.message);
    require(w.cipher_suite == cipher(id.suite));
    auto keys = PrivateKeys(id);
    const auto kp = packageOf(id.suite, id.package);
    auto s = State(keys.init, std::move(keys.leaf), std::move(keys.identity), kp, w, std::nullopt, {});
    require(s.cipher_suite() == cipher(id.suite) && s.group_id().size() == 16);
    return MlsGroup(std::move(s));
}

MlsGroup MlsGroup::restore(const QByteArray &snapshot) {
    return MlsGroup(EchoSnapshot::decode(raw(snapshot)));
}

QByteArray MlsGroup::snapshot() const {
    return binary(EchoSnapshot::encode(*state_));
}

Suite MlsGroup::suite() const {
    return Suite(state_->cipher_suite().cipher_suite());
}

quint64 MlsGroup::epoch() const {
    return state_->epoch();
}

QByteArray MlsGroup::id() const {
    return binary(state_->group_id());
}

quint32 MlsGroup::index() const {
    return state_->index().val;
}

QByteArray MlsGroup::signingKey() const {
    return binary(EchoSnapshot::signer(*state_).public_key.data);
}

QByteArray MlsGroup::sign(const QByteArray &message) const {
    return signData(state_->cipher_suite(), EchoSnapshot::signer(*state_), message);
}

namespace {
// Echo seals a private group invitation or report for a particular device
// using the current MLS leaf key. Both leaf identities are bound to the box.
bytes sealInfo(const State &s, const QByteArray &label, quint32 from, quint32 to) {
    require(label == "dm-invite" || label == "post-report");
    const auto key = [&](quint32 index) {
        auto leaf = s.tree().leaf_node(LeafIndex{index});
        require(leaf.has_value());
        return binary(leaf->signature_key.data).first(8).toHex();
    };
    return raw("oc/v1/" + label + "|" + binary(s.group_id()).toHex() + '|' + key(from) + '|' + key(to));
}
} // namespace

QJsonObject MlsGroup::sealFor(quint32 recipient, const QByteArray &label, const QJsonObject &body) const {
    const auto clear = QJsonDocument(body).toJson(QJsonDocument::Compact);
    require(!body.isEmpty() && clear.size() < 2200 && recipient < state_->tree().size.val);
    const auto leaf = state_->tree().leaf_node(LeafIndex{recipient});
    require(leaf.has_value());
    const auto cs = state_->cipher_suite();
    const auto &hpke = cs.hpke();
    auto publicKey = hpke.kem.deserialize(leaf->encryption_key.data);
    auto [enc, context] = hpke.setup_base_s(*publicKey, sealInfo(*state_, label, index(), recipient));
    const auto ciphertext = context.seal({}, raw(clear));
    return {{"l", qint64(recipient)},
            {"e", QString::fromLatin1(binary(enc).toBase64())},
            {"c", QString::fromLatin1(binary(ciphertext).toBase64())}};
}

QJsonObject MlsGroup::openFrom(quint32 sender, const QByteArray &label, const QJsonObject &box) const {
    if (box["l"].toInteger(-1) != index() || sender >= state_->tree().size.val)
        return {};
    const auto decodeField = [&](const QString &field) {
        const auto value = box[field].toString();
        if (value.isEmpty() || value.size() >= 3000)
            return QByteArray{};
        return QByteArray::fromBase64(value.toLatin1(), QByteArray::AbortOnBase64DecodingErrors);
    };
    const auto enc = decodeField("e"), ct = decodeField("c");
    if (enc.size() != 1120 || ct.size() <= 16)
        return {};
    try {
        const auto cs = state_->cipher_suite();
        const auto &hpke = cs.hpke();
        const auto key = EchoSnapshot::leafKey(*state_);
        auto privateKey = hpke.kem.deserialize_private(key.data);
        auto context = hpke.setup_base_r(raw(enc), *privateKey, sealInfo(*state_, label, sender, index()));
        const auto clear = context.open({}, raw(ct));
        return clear ? QJsonDocument::fromJson(binary(*clear)).object() : QJsonObject{};
    } catch (const std::exception &) {
        return {};
    }
}

QList<Member> MlsGroup::members() const {
    QList<Member> members;
    const auto &tree = state_->tree();
    for (LeafIndex i{0}; i < tree.size; ++i.val) {
        auto leaf = tree.leaf_node(i);
        if (!leaf)
            continue;
        const auto &credential = leaf->credential.get<BasicCredential>();
        members.append(Member{i.val, binary(leaf->signature_key.data),
                              QJsonDocument::fromJson(binary(credential.identity)).object(),
                              binary(credential.identity)});
    }
    return members;
}

Identity MlsGroup::renew() const {
    const auto leaf = state_->tree().leaf_node(state_->index()).value();
    return makeIdentity(suite(), EchoSnapshot::signer(*state_),
                        binary(leaf.credential.get<BasicCredential>().identity));
}

Identity MlsGroup::device(const QString &label) const {
    const auto leaf = state_->tree().leaf_node(state_->index()).value();
    auto cred = QJsonDocument::fromJson(binary(leaf.credential.get<BasicCredential>().identity)).object();
    require(!cred.contains("o") && !cred.contains("b") && !label.isEmpty());
    const auto signer = SignaturePrivateKey::generate(cipher(suite()));
    const auto ref = suite() == Suite::PostQuantum ? crypto::sha256(signingKey()) : signingKey();
    cred["d"] = QString::fromLatin1(crypto::random(8).toHex());
    cred["dv"] = cleanName(label, 30);
    cred["o"] = QString::fromLatin1(ref.toHex());
    cred["c"] = QString::fromLatin1(
        sign("oc/v1/device|" + id().toHex() + '|' + binary(signer.public_key.data).toHex()).toBase64());
    return makeIdentity(suite(), signer, QJsonDocument(cred).toJson(QJsonDocument::Compact));
}

QByteArray MlsGroup::exportSecret(const QByteArray &label, int size) const {
    require(size > 0 && size <= 64);
    return binary(state_->do_export(label.toStdString(), {}, size));
}

Change MlsGroup::commit(const QList<QByteArray> &packages, const QList<quint32> &remove,
                        const QByteArray &authenticatedData) {
    State candidate = *state_;
    CommitOpts opts;
    opts.inline_tree = true;
    for (quint32 leaf : remove)
        opts.extra_proposals.push_back(candidate.remove_proposal(LeafIndex(leaf)));
    for (const auto &kp : packages)
        opts.extra_proposals.push_back(candidate.add_proposal(packageOf(suite(), kp)));
    auto [msg, welcome, next] = candidate.commit(random_bytes(32), opts, {true, raw(authenticatedData), 0});
    Change result{binary(tls::marshal(msg)), {}};
    if (!packages.isEmpty())
        result.welcome = binary(tls::marshal(MLSMessage(std::move(welcome))));
    *this = MlsGroup(std::move(next));
    return result;
}

QByteArray MlsGroup::protect(const QByteArray &plaintext) {
    State next = *state_;
    auto msg = binary(tls::marshal(next.protect({}, raw(plaintext), 0)));
    *this = MlsGroup(std::move(next));
    return msg;
}

QByteArray MlsGroup::readerSnapshot() const {
    return binary(EchoSnapshot::encode(EchoSnapshot::receivingOnly(*state_)));
}

Received MlsGroup::readDelayed(QByteArray &snapshot, const QByteArray &message) const {
    auto past = EchoSnapshot::decode(raw(snapshot), true);
    const auto msg = decode(message);
    require(std::holds_alternative<PrivateMessage>(msg.message) && past.group_id() == state_->group_id() &&
            past.epoch() < epoch());
    const auto validated = past.unwrap(msg);
    const auto &content = validated.authenticated_content().content;
    const auto sender = std::get<MemberSender>(content.sender.sender).sender;
    // A request Welcome can overtake its matching commit on another tag.
    // Authenticated handshakes of a past epoch cannot change current state.
    if (content.content_type() == ContentType::commit)
        return {sender.val, {}, {}, true};
    require(content.content_type() == ContentType::application);
    const auto oldLeaf = past.tree().leaf_node(sender);
    require(oldLeaf.has_value());
    // A leaf number can be reused after removal. Match the complete public
    // key against current membership before attributing a delayed message.
    const auto key = binary(oldLeaf->signature_key.data);
    for (const auto &member : members()) {
        if (member.index == index() || member.signingKey != key)
            continue;
        snapshot = binary(EchoSnapshot::encode(past));
        return {member.index, binary(std::get<ApplicationData>(content.content).data), {}, false};
    }
    throw std::invalid_argument("Sender left the group");
}

quint64 MlsGroup::messageEpoch(const QByteArray &message, const QByteArray &groupId) {
    auto msg = decode(message);
    require(groupId.isEmpty() || binary(msg.group_id()) == groupId);
    return msg.epoch();
}

Received MlsGroup::receive(const QByteArray &message, quint32 adminIndex) {
    const auto msg = decode(message);
    require(std::holds_alternative<PrivateMessage>(msg.message));
    State next = *state_;
    const auto validated = next.unwrap(msg);
    const auto &content = validated.authenticated_content().content;
    const quint32 sender = std::get<MemberSender>(content.sender.sender).sender.val;
    require(sender != index());
    Received result{sender, {}, binary(content.authenticated_data), false};
    if (content.content_type() == ContentType::application) {
        result.plaintext = binary(std::get<ApplicationData>(content.content).data);
    } else {
        require(content.content_type() == ContentType::commit && sender == adminIndex);
        const auto &commit = std::get<Commit>(content.content);
        for (const auto &p : commit.proposals) {
            const auto &proposal = std::get<Proposal>(p.content);
            require(proposal.proposal_type() == ProposalType::add ||
                    proposal.proposal_type() == ProposalType::remove);
            if (proposal.proposal_type() == ProposalType::remove &&
                std::get<Remove>(proposal.content).removed.val == index())
                result.removed = true;
            if (proposal.proposal_type() == ProposalType::add &&
                binary(std::get<Add>(proposal.content).key_package.leaf_node.signature_key.data) ==
                    signingKey())
                result.readmitted = true;
        }
        // The local leaf cannot derive the next epoch after removal. Only
        // a commit authenticated by the current administrator can remove it.
        if (result.removed) {
            result.isCommit = true;
            return result;
        }
        auto updated = next.handle(validated);
        require(updated.has_value());
        next = std::move(*updated);
        result.isCommit = true;
    }
    *this = MlsGroup(std::move(next));
    return result;
}
} // namespace echo
