#include "bot.h"
#include "invitation.h"
#include <QJsonArray>
#include <QJsonDocument>
#include <QRegularExpression>
#include <algorithm>

namespace echo::bot {
QString domain(const QString &operatorName) {
    static const QRegularExpression valid(R"(\A(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}\z)");
    if (operatorName.size() > 253 ||
        !std::all_of(operatorName.cbegin(), operatorName.cend(), [](QChar ch) { return ch.unicode() < 128; }))
        return {};
    const auto name = operatorName.toLower();
    if (name.size() < 4 || !valid.match(name).hasMatch() || name.endsWith(".onion") ||
        name.endsWith(".local") || name.endsWith(".localhost") || name.endsWith(".internal") ||
        name.endsWith(".home.arpa"))
        return {};
    return name;
}

QJsonObject info(const QJsonValue &credential, const QByteArray &fingerprint) {
    if (!credential.isObject() || fingerprint.size() != 16)
        return {};
    static const QRegularExpression valid(R"(\A[a-z0-9_]{1,24}\z)");
    const auto b = credential.toObject();
    const auto op = b["op"].toString();
    QJsonArray commands;
    const auto input = b["cmds"].toArray();
    for (qsizetype i = 0; i < input.size() && i < 20; ++i) {
        const auto cmd = input.at(i).toObject();
        const auto name = cmd["c"].toString();
        if (valid.match(name).hasMatch())
            commands.append(
                QJsonObject{{"command", name}, {"description", cleanName(cmd["d"].toString(), 80)}});
    }
    return {{"description", cleanName(b["d"].toString(), 200)},
            {"commands", commands},
            {"operator", cleanName(op, 60)},
            {"domain", op.size() <= 60 ? domain(op) : QString{}},
            {"fingerprint", QString::fromLatin1(base64Url(fingerprint))}};
}

QString checkDirectory(const QByteArray &document, const QString &fingerprint) {
    if (document.isEmpty() || document.size() > DirectoryLimit || fingerprint.size() != 22)
        return "unavailable";
    const auto bots = QJsonDocument::fromJson(document).object().value("bots");
    if (!bots.isArray())
        return "unavailable";
    for (const auto entry : bots.toArray())
        if (entry.toObject().value("fingerprint") == fingerprint)
            return "listed";
    return "missing";
}
} // namespace echo::bot
