#include "invitation.h"
#include <QJsonArray>
#include <QJsonDocument>
#include <QRegularExpression>
#include <stdexcept>

namespace echo {
namespace {
void require(bool valid) {
    if (!valid)
        throw std::invalid_argument("Invalid Echo invitation");
}

// The bit positions in compact links are fixed, including the two onion relays.
const QStringList linkHosts = {"nos.lol",
                               "relay.primal.net",
                               "nostr.mom",
                               "bitcoinr6de5lkvx4tpwdmzrdfdpla5sya2afwpcabjup2xpi5dulbad.onion",
                               "gnostr2jnapk72mnagq3cuykfon73temzp77hcbncn4silgt77boruid.onion",
                               "relay.snort.social",
                               "relay.nostr.net",
                               "nostr.girino.org"};
} // namespace

QStringList relayHosts() {
    auto hosts = linkHosts;
    hosts.remove(3, 2);
    return hosts;
}

bool isHex(const QString &s, int size) {
    if (s.size() != size)
        return false;
    return std::all_of(s.begin(), s.end(),
                       [](QChar c) { return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'); });
}

QString cleanName(QString text, int limit) {
    static const QRegularExpression controls(
        "[\\x00-\\x1f\\x7f-\\x9f\\x{061c}\\x{200b}-\\x{200f}\\x{2028}-\\x{202e}\\x{2060}-\\x{2069}\\x{feff}]");
    text = text.left(limit * 2).remove(controls).trimmed().left(limit);
    if (!text.isEmpty() && text.back().isHighSurrogate())
        text.chop(1);
    return text;
}

QByteArray base64Url(const QByteArray &data) {
    return data.toBase64(QByteArray::Base64UrlEncoding | QByteArray::OmitTrailingEquals);
}

QByteArray fromBase64Url(const QString &encoded) {
    const auto data = QByteArray::fromBase64(encoded.toLatin1(), QByteArray::Base64UrlEncoding |
                                                                     QByteArray::AbortOnBase64DecodingErrors);
    require(!data.isEmpty() && base64Url(data) == encoded.toLatin1());
    return data;
}

Invitation Invitation::fromJson(const QJsonObject &o) {
    const int version = o["v"].toInt();
    require((version == 1 || version == 2) && o["r"].isArray());
    Invitation result;
    result.suite = version == 2 ? Suite::PostQuantum : Suite::Classic;
    result.name = cleanName(o["n"].toString());
    result.secret = fromBase64Url(o["s"].toString());
    result.fingerprint = fromBase64Url(o["f"].toString());
    require(result.secret.size() == 16 && result.fingerprint.size() == 16);
    result.bot = o["bot"].toBool();
    result.shared = o["gl"].toInt() == 1;
    quint8 mask = 0;
    for (const auto host : o["r"].toArray()) {
        const auto index = linkHosts.indexOf(host.toString());
        if (index >= 0)
            mask |= 1u << index;
    }
    if (mask)
        result.relayMask = mask;
    return result;
}

QJsonObject Invitation::json() const {
    QJsonArray hosts;
    for (int i = 0; i < linkHosts.size(); ++i)
        if (relayMask & (1u << i))
            hosts.append(linkHosts[i]);
    QJsonObject obj{{"v", suite == Suite::PostQuantum ? 2 : 1},
                    {"n", name},
                    {"s", QString::fromLatin1(base64Url(secret))},
                    {"f", QString::fromLatin1(base64Url(fingerprint))},
                    {"r", hosts}};
    if (shared)
        obj["gl"] = 1;
    if (bot)
        obj["bot"] = true;
    return obj;
}

Invitation Invitation::parse(const QString &link) {
    require(link.size() <= 4096);
    static const QRegularExpression re(
        R"(^(?:(?:https://(?:elixirecho\.org/app|leag1234\.github\.io/echo-app/app)/?)?#?i=)?([a-zA-Z0-9_-]{16,})(?:&c=[0-9a-f]{24,64})?$)");
    const auto match = re.match(link.trimmed());
    require(match.hasMatch());
    const auto data = fromBase64Url(match.captured(1));
    if (data.startsWith('{'))
        return fromJson(QJsonDocument::fromJson(data).object());
    require(data.size() >= 34 && data.size() <= 58 && data[0] >= 2 && data[0] <= 5);
    Invitation result;
    result.suite = data[0] >= 4 ? Suite::PostQuantum : Suite::Classic;
    result.bot = data[0] & 1;
    result.secret = data.mid(1, 16);
    result.fingerprint = data.mid(17, 16);
    if (data[33])
        result.relayMask = quint8(data[33]);
    result.name = cleanName(QString::fromUtf8(data.sliced(34)));
    return result;
}

QString Invitation::fragment() const {
    require(secret.size() == 16 && fingerprint.size() == 16);
    if (shared)
        return QString::fromLatin1(base64Url(QJsonDocument(json()).toJson(QJsonDocument::Compact)));
    QByteArray data(1, char((suite == Suite::PostQuantum ? 4 : 2) + int(bot)));
    data += secret;
    data += fingerprint;
    data += char(relayMask);
    auto encoded = cleanName(name).toUtf8().left(24);
    while (!encoded.isValidUtf8())
        encoded.chop(1);
    return QString::fromLatin1(base64Url(data + encoded));
}

QString Invitation::url() const {
    return "https://elixirecho.org/app/#i=" + fragment();
}
} // namespace echo
