#include "roster.h"
#include "domain/bot.h"
#include "crypto.h"
#include "handshake.h"
#include <QRegularExpression>
#include <QtEndian>

namespace echo {
namespace {
const QStringList emoji =
    QStringLiteral(
        "🐶 🐱 🦊 🐻 🐼 🐨 🦁 🐮 🐷 🐸 🐵 🐔 🐧 🐦 🦆 🦉 🐴 🦄 🐝 🦋 🐌 🐞 🐢 🐍 🐙 🦀 🐟 🐬 🐳 🦒 🐘 🦔 "
        "🌵 🌲 🌻 🍄 🌙 ⭐ ☀️ 🌈 ❄️ 🔥 💧 🍎 🍌 🍇 🍓 🥕 🌽 🍕 🎂 ☕ ⚽ 🎸 🎈 🎁 🔑 🔔 ✏️ 📚 🚲 🚗 ✈️ ⚓")
        .split(' ');

QString refFor(Suite suite, const QByteArray &key) {
    return QString::fromLatin1((suite == Suite::PostQuantum ? crypto::sha256(key) : key).toHex());
}

QString shortKey(const QByteArray &key) {
    return QString::fromLatin1(key.left(8).toHex());
}
} // namespace

QString cleanAvatar(const QString &text) {
    static const QRegularExpression icon(R"(^\p{Extended_Pictographic}[^\p{L}\p{N}<>\p{Cc}]*$)");
    return text.size() <= 16 && icon.match(text).hasMatch() ? text : QString{};
}

Roster Roster::read(const MlsGroup &group, quint32 admin) {
    const auto members = group.members();
    const auto suite = group.suite();
    Roster roster;
    roster.me = group.index();
    QMap<QString, const Member *> owners;
    QSet<QString> used;
    for (const auto &m : members) {
        if (used.contains(shortKey(m.signingKey)))
            throw std::invalid_argument("Ambiguous member identifier");
        used.insert(shortKey(m.signingKey));
        owners.insert(refFor(suite, m.signingKey), &m);
    }
    QSet<QByteArray> keys;
    QMap<QString, QSet<QString>> names;
    for (const auto &m : members) {
        const Member *person = &m;
        const auto owner = owners.value(m.credential["o"].toString(), nullptr);
        if (owner && owner != &m && !owner->credential.contains("o")) {
            const auto data = "oc/v1/device|" + group.id().toHex() + '|' + m.signingKey.toHex();
            if (verifySignature(suite, owner->signingKey, data, from64(m.credential["c"])))
                person = owner;
        }
        keys.insert(person->signingKey.toHex());
        auto name = cleanName(person->credential["n"].toString());
        if (name.isEmpty())
            name = "?";
        const auto key = shortKey(person->signingKey);
        names[name].insert(key);
        Author author{shortKey(m.signingKey), key, name, false, m.index == admin};
        const auto botInfo =
            person->credential["b"].isObject()
                ? bot::info(person->credential["b"], crypto::sha256(person->signingKey).left(16))
                : QJsonObject{};
        roster.leaves.insert(
            m.index, Participant{author,
                                 m.index,
                                 m.signingKey,
                                 cleanAvatar(person->credential["a"].toString()),
                                 person == &m ? QString{} : cleanName(m.credential["dv"].toString(), 30),
                                 !botInfo.isEmpty(),
                                 {},
                                 botInfo});
    }
    roster.at(admin);
    const auto me = roster.self().author.person;
    for (auto &p : roster.leaves) {
        p.author.mine = p.author.person == me;
        if (names[p.author.name].size() > 1)
            p.author.name += " (" + p.author.person.left(4) + ")";
    }
    auto sorted = keys.values();
    std::sort(sorted.begin(), sorted.end());
    roster.digest = crypto::sha256("oc/v1/safety|" + group.id().toHex() + '|' + sorted.join('|'));
    auto bits = qFromBigEndian<quint64>(roster.digest.constData());
    for (int i = 0; i < 10; ++i)
        roster.safetyEmoji << emoji.at((bits >> (58 - 6 * i)) & 63);
    QStringList groups;
    for (int i = 0; i < 10; i += 2)
        groups << QString::number(qFromBigEndian<quint16>(roster.digest.constData() + i) % 10000)
                      .rightJustified(4, '0');
    roster.safetyNumber = groups.join(' ');
    return roster;
}

const Participant &Roster::at(quint32 index) const {
    const auto it = leaves.constFind(index);
    if (it == leaves.cend())
        throw std::invalid_argument("Unknown MLS member");
    return it.value();
}

QJsonArray Roster::people() const {
    QJsonArray result;
    QSet<QString> shown;
    for (const auto &m : leaves) {
        const auto &a = m.author;
        if (shown.contains(a.person))
            continue;
        shown.insert(a.person);
        bool admin = false;
        QStringList devices;
        for (const auto &other : leaves)
            if (other.author.person == a.person) {
                admin |= other.author.admin;
                if (!other.device.isEmpty())
                    devices << other.device;
            }
        result.append(QJsonObject{{"person", a.person},
                                  {"name", a.name},
                                  {"avatar", m.avatar},
                                  {"mine", a.mine},
                                  {"admin", admin},
                                  {"bot", m.bot},
                                  {"botInfo", m.bot ? QJsonValue(m.botInfo) : QJsonValue::Undefined},
                                  {"photo", m.photo},
                                  {"devices", QJsonArray::fromStringList(devices)}});
    }
    return result;
}
} // namespace echo
