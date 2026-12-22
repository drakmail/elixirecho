#include "content.h"
#include "invitation.h"

#include <QRegularExpression>
#include <QtEndian>
#include <cmath>

namespace echo::content {
namespace {
bool validIban(const QString &iban) {
    static const QRegularExpression pattern(R"(\A[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}\z)");
    if (!pattern.match(iban).hasMatch())
        return false;
    int remainder = 0;
    for (const auto c : iban.mid(4) + iban.left(4)) {
        const int value = c.isDigit() ? c.digitValue() : c.unicode() - 'A' + 10;
        remainder = (remainder * (value > 9 ? 100 : 10) + value) % 97;
    }
    return remainder == 1;
}
} // namespace

QString photo(const QJsonValue &input) {
    const auto text = input.toString();
    if (text.size() > 2800 || !text.startsWith("iVBORw0KGgo"))
        return {};
    const auto png = QByteArray::fromBase64(text.toLatin1(), QByteArray::AbortOnBase64DecodingErrors);
    if (png.size() < 33 || png.mid(12, 4) != "IHDR" || png.toBase64() != text.toLatin1())
        return {};
    const auto width = qFromBigEndian<quint32>(png.constData() + 16);
    const auto height = qFromBigEndian<quint32>(png.constData() + 20);
    if (!width || !height || width > 128 || height > 128)
        return {};
    return text;
}

QJsonObject position(const QJsonObject &input) {
    const auto lat = input["lat"].toDouble(1000), lon = input["lon"].toDouble(1000);
    if (!std::isfinite(lat) || !std::isfinite(lon) || std::abs(lat) > 90 || std::abs(lon) > 180)
        return {};
    const auto round = [](double value) {
        return std::floor(value * 1e6 + 0.5) / 1e6;
    };
    QJsonObject point{{"lat", round(lat)}, {"lon", round(lon)}};
    if (input["acc"].isDouble())
        point["acc"] = qRound(qBound(0.0, input["acc"].toDouble(), 100000.0));
    return point;
}

QJsonObject payment(const QJsonObject &input) {
    static const QRegularExpression separators(R"([\s.-])");
    auto iban = input["iban"].toString();
    if (iban.size() > 80)
        return {};
    iban.remove(separators);
    iban = iban.toUpper();
    const auto name = cleanName(input["name"].toString(), 70),
               purpose = cleanName(input["why"].toString(), 140);
    const auto amount = input["amt"].toInteger();
    if (input["cur"] != "EUR" || amount < 1 || amount > 99999999999LL || name.isEmpty() || !validIban(iban))
        return {};
    return {{"amt", amount}, {"cur", "EUR"}, {"iban", iban}, {"name", name}, {"why", purpose}};
}

// No floating point conversion in the path from the amount field to the QR code.
qint64 cents(QString amount) {
    static const QRegularExpression decimal(R"(\A([0-9]{1,9})(?:[.,]([0-9]{1,2}))?\z)");
    const auto value = decimal.match(amount.trimmed());
    if (!value.hasMatch())
        return 0;
    return 100 * value.captured(1).toLongLong() + value.captured(2).leftJustified(2, '0').toInt();
}

QString epcText(const QJsonObject &input) {
    const auto p = payment(input);
    if (p.isEmpty())
        return {};
    const auto amount = p["amt"].toInteger();
    const QString whole = QString::number(amount / 100);
    const QString fraction = QString::number(amount % 100).rightJustified(2, '0');
    QStringList lines{"BCD",
                      "002",
                      "1",
                      "SCT",
                      "",
                      p["name"].toString(),
                      p["iban"].toString(),
                      "EUR" + whole + '.' + fraction};
    const auto purpose = p["why"].toString();
    if (!purpose.isEmpty())
        lines << "" << "" << purpose;
    const auto result = lines.join('\n');
    return result.toUtf8().size() <= 331 ? result : QString{};
}

QJsonArray mentions(const QJsonArray &entries) {
    QJsonArray result;
    for (const auto value : entries) {
        if (isHex(value.toString(), 16) && !result.contains(value))
            result.append(value);
        if (result.size() >= 50)
            break;
    }
    return result;
}
} // namespace echo::content
