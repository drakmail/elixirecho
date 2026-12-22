#include "vcard.h"
#include "invitation.h"
#include <QJsonObject>
#include <QRegularExpression>
#include <QStringDecoder>

namespace echo {
namespace {
QString decode(const QByteArray &head, QByteArray value) {
    if (head.contains("QUOTED-PRINTABLE")) {
        auto digit = [](char c) {
            if (c >= '0' && c <= '9')
                return c - '0';
            if (c >= 'A' && c <= 'F')
                return 10 + c - 'A';
            if (c >= 'a' && c <= 'f')
                return 10 + c - 'a';
            return -1;
        };
        QByteArray plain;
        for (int i = 0; i < value.size(); ++i) {
            if (value.at(i) == '=' && i + 2 < value.size()) {
                int a = digit(value.at(i + 1)), b = digit(value.at(i + 2));
                if (a >= 0 && b >= 0) {
                    plain.append(char(a * 16 + b));
                    i += 2;
                    continue;
                }
            }
            plain.append(value.at(i));
        }
        value = plain;
    }
    QString text;
    for (const auto &param : head.split(';')) {
        if (!param.startsWith("CHARSET=") || param.size() > 40)
            continue;
        auto charset = param.mid(8).replace("\"", "");
        QStringDecoder reader(charset.constData());
        if (reader.isValid())
            text = reader.decode(value);
    }
    if (text.isEmpty())
        text = QString::fromUtf8(value);
    return text.replace("\\n", " ", Qt::CaseInsensitive)
        .replace("\\,", ",")
        .replace("\\;", ";")
        .replace("\\\\", "\\")
        .trimmed();
}
} // namespace

QJsonArray readContactCards(QByteArray data) {
    if (data.size() > 1000000)
        return {};
    if (data.startsWith("\xef\xbb\xbf"))
        data.remove(0, 3);
    data.replace("\r\n", "\n").replace('\r', '\n').replace("=\n", "").replace("\n ", "").replace("\n\t", "");
    QJsonArray book;
    QString full, given, tel, email;
    bool active = false;
    for (const auto &raw : data.split('\n')) {
        if (raw.size() > 4096)
            continue;
        const auto line = raw.trimmed();
        if (line.compare("BEGIN:VCARD", Qt::CaseInsensitive) == 0) {
            full.clear();
            given.clear();
            tel.clear();
            email.clear();
            active = true;
            continue;
        }
        if (!active)
            continue;
        if (line.compare("END:VCARD", Qt::CaseInsensitive) == 0) {
            const auto name = full.isEmpty() ? given : full;
            if (!name.isEmpty() || !tel.isEmpty() || !email.isEmpty())
                book.append(QJsonObject{{"name", name}, {"phone", tel}, {"email", email}});
            if (book.size() >= 50)
                break;
            active = false;
            continue;
        }
        const auto colon = line.indexOf(':');
        if (colon < 1)
            continue;
        const auto head = line.left(colon).toUpper();
        const auto prop = head.split(';').first().split('.').last();
        if (prop != "FN" && prop != "N" && prop != "TEL" && prop != "EMAIL")
            continue;
        const auto text = decode(head, line.mid(colon + 1));
        if (prop == "FN" && full.isEmpty())
            full = cleanName(text);
        if (prop == "N" && given.isEmpty()) {
            const auto parts = text.split(';');
            given = cleanName(parts.value(1) + " " + parts.value(0));
        }
        if (prop == "TEL" && tel.isEmpty()) {
            static const QRegularExpression cleanup("[^+0-9]");
            tel = QString(text).remove(cleanup).left(20);
        }
        if (prop == "EMAIL" && email.isEmpty()) {
            static const QRegularExpression valid(R"(^[^\s@]+@[^\s@]+\.[^\s@]+$)");
            const auto s =
                cleanName(text.startsWith("mailto:", Qt::CaseInsensitive) ? text.mid(7) : text, 120);
            if (valid.match(s).hasMatch())
                email = s;
        }
    }
    return book;
}
} // namespace echo
