#include "mls.h"
#include "bytes.h"
#include <QJsonDocument>
#include <QtEndian>

namespace echo {
namespace {
using core::check;
using Kind = core::Received::Kind;

core::Suite native(Suite suite) {
    return core::Suite(suite);
}

QByteArray json(const QJsonObject &object) {
    return QJsonDocument(object).toJson(QJsonDocument::Compact);
}

std::string_view text(const QByteArray &data) {
    return {data.constData(), size_t(data.size())};
}

Identity identity(const core::Identity &id) {
    return {Suite(id.suite), binary(id.package), binary(id.privateKeys), binary(id.signingKey)};
}

core::Identity native(const Identity &id) {
    auto result = core::Identity::load(native(id.suite), view(id.package), view(id.privateKeys));
    check(binary(result.signingKey) == id.signingKey);
    return result;
}

Received received(core::Received r) {
    // This client does not wait for missing messages.
    check(r.kind != Kind::Waiting && r.kind != Kind::Unreadable);
    return {r.sender,
            binary(r.plaintext),
            binary(r.authenticatedData),
            r.kind != Kind::Message,
            r.kind == Kind::Removed,
            r.readmitted};
}

constexpr core::Order atOnce{.allowGap = true};
} // namespace

Identity Identity::generate(Suite suite, const QJsonObject &credential) {
    return identity(core::Identity::generate(native(suite), view(json(credential))));
}

Identity Identity::fromDevice(const QByteArray &keyPackage, const QByteArray &secrets) {
    // Browsers exchange the key package without the header of an MLS message.
    check(keyPackage.size() >= 4);
    const auto suite = core::Suite(qFromBigEndian<quint16>(keyPackage.constData() + 2));
    const auto wire = QByteArray::fromHex("00010005") + keyPackage;
    return identity(core::Identity::load(suite, view(wire), view(secrets)));
}

QByteArray Identity::credential(Suite suite, const QByteArray &package) {
    return binary(core::inspect(native(suite), view(package)).credential);
}

QByteArray Identity::validate(Suite suite, const QByteArray &package) {
    return binary(core::inspect(native(suite), view(package)).signingKey);
}

QByteArray Identity::sign(const QByteArray &message) const {
    return binary(native(*this).sign(view(message)));
}

bool verifySignature(Suite suite, const QByteArray &publicKey, const QByteArray &message,
                     const QByteArray &signature) {
    return core::verify(native(suite), view(publicKey), view(message), view(signature));
}

MlsGroup MlsGroup::create(const Identity &id) {
    return MlsGroup(core::Group::create(native(id)));
}

MlsGroup MlsGroup::join(const Identity &id, const QByteArray &welcome) {
    return MlsGroup(core::Group::join(native(id), view(welcome)));
}

MlsGroup MlsGroup::restore(const QByteArray &snapshot) {
    return MlsGroup(core::Group::restore(view(snapshot)));
}

QByteArray MlsGroup::snapshot() const {
    return binary(group.snapshot());
}

QByteArray MlsGroup::readerSnapshot() const {
    return binary(group.reader());
}

Suite MlsGroup::suite() const {
    return Suite(group.suite());
}

quint64 MlsGroup::epoch() const {
    return group.epoch();
}

QByteArray MlsGroup::id() const {
    return binary(group.id());
}

quint32 MlsGroup::index() const {
    return group.index();
}

QList<Member> MlsGroup::members() const {
    QList<Member> members;
    for (const auto &m : group.members()) {
        const auto credential = binary(m.credential);
        members.append(
            {m.index, binary(m.signingKey), QJsonDocument::fromJson(credential).object(), credential});
    }
    return members;
}

QByteArray MlsGroup::signingKey() const {
    return binary(group.signingKey());
}

QByteArray MlsGroup::sign(const QByteArray &message) const {
    return binary(group.sign(view(message)));
}

QByteArray MlsGroup::exportSecret(const QByteArray &label) const {
    return binary(group.exportSecret(text(label)));
}

QJsonObject MlsGroup::sealFor(quint32 recipient, const QByteArray &label, const QJsonObject &body) const {
    check(!body.isEmpty());
    const auto box = group.sealFor(recipient, text(label), view(json(body)));
    return {{"l", qint64(box.recipient)},
            {"e", QString::fromLatin1(binary(box.key).toBase64())},
            {"c", QString::fromLatin1(binary(box.ciphertext).toBase64())}};
}

QJsonObject MlsGroup::openFrom(quint32 sender, const QByteArray &label, const QJsonObject &box) const {
    if (box["l"].toInteger(-1) != index())
        return {};
    const auto field = [&](const char *name) {
        return raw(
            QByteArray::fromBase64(box[name].toString().toLatin1(), QByteArray::AbortOnBase64DecodingErrors));
    };
    const auto clear = group.openFrom(sender, text(label), {index(), field("e"), field("c")});
    return clear ? QJsonDocument::fromJson(binary(*clear)).object() : QJsonObject{};
}

Identity MlsGroup::renew() const {
    return identity(group.renew());
}

Identity MlsGroup::device(const QString &label) const {
    check(!label.isEmpty());
    return identity(group.device(cleanName(label, 30).toStdString()));
}

Change MlsGroup::commit(const QList<QByteArray> &packages, const QList<quint32> &remove,
                        const QByteArray &authenticatedData) {
    std::vector<core::Bytes> add;
    for (const auto &kp : packages)
        add.push_back(raw(kp));
    const auto change = group.commit(add, {remove.begin(), remove.end()}, view(authenticatedData));
    return {binary(change.commit), binary(change.welcome)};
}

QByteArray MlsGroup::protect(const QByteArray &plaintext) {
    return binary(group.protect(view(plaintext)));
}

quint64 MlsGroup::messageEpoch(const QByteArray &message) const {
    return group.messageEpoch(view(message));
}

Received MlsGroup::receive(const QByteArray &message, quint32 adminIndex) {
    return received(group.receive(view(message), adminIndex, atOnce));
}

Received MlsGroup::readDelayed(QByteArray &snapshot, const QByteArray &message) const {
    auto reader = view(snapshot);
    core::Secret past(reader.begin(), reader.end());
    const auto result = received(group.receivePast(past, view(message), atOnce));
    if (!result.isCommit)
        snapshot = binary(past);
    return result;
}
} // namespace echo
