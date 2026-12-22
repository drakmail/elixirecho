#include "backend.h"
#include <QDesktopServices>
#include <QRegularExpression>
#include <QUrl>

namespace {
QUrl webUrl(QString address) {
    static const QRegularExpression controls(R"([\p{Cc}\p{Cf}\\])");
    if (address.size() > 4096 || address.contains(controls))
        return {};
    if (address.startsWith("www.", Qt::CaseInsensitive))
        address.prepend("https://");
    const QUrl url(address, QUrl::StrictMode);
    if (!url.isValid() || (url.scheme() != "https" && url.scheme() != "http") || !url.host().contains('.') ||
        url.authority().contains('@'))
        return {};
    return url;
}

bool echoHost(const QUrl &url) {
    return url.host() == "elixirecho.org" || url.host() == "leag1234.github.io";
}

QString escape(QStringView source) {
    auto plain = source.toString().toHtmlEscaped();
    plain.replace("\r\n", "\n");
    plain.replace('\r', '\n');
    plain.replace('\n', "<br>");
    for (qsizetype i = 1; i < plain.size(); ++i)
        if (plain.at(i) == ' ' && plain.at(i - 1) == ' ')
            plain[i - 1] = QChar::Nbsp;
    return plain;
}
} // namespace

QVariantMap Backend::linkedText(const QString &source) const {
    // User content never supplies markup or attributes. Numeric anchors refer
    // only to the validated addresses alongside the escaped display string.
    static const QRegularExpression pattern(R"re((?<![/@])\b(?:https?://|www\.)[^\s<>"]+)re",
                                            QRegularExpression::CaseInsensitiveOption);
    static const QString punctuation = QStringLiteral(".,;:!?'»”’)]}*");
    auto it = pattern.globalMatch(source);
    QVariantList links;
    QString markup;
    qsizetype start = 0;
    while (it.hasNext() && links.size() < 100) {
        const auto match = it.next();
        auto label = match.capturedView();
        int parentheses = label.count(')') - label.count('(');
        int brackets = label.count(']') - label.count('[');
        while (!label.isEmpty() && punctuation.contains(label.back())) {
            if ((label.back() == ')' && parentheses-- <= 0) || (label.back() == ']' && brackets-- <= 0))
                break;
            label.chop(1);
        }
        const auto url = webUrl(label.toString());
        if (url.isEmpty())
            continue;
        const auto fragment = url.fragment();
        if (echoHost(url) && fragment.startsWith("l="))
            continue; // Never invite a user to link a device via a chat message.
        markup += escape(QStringView(source).sliced(start, match.capturedStart() - start));
        markup += "<a href=\"" + QString::number(links.size()) + "\">" + escape(label) + "</a>";
        links.append(QVariantMap{{"href", url.toString(QUrl::FullyEncoded)},
                                 {"host", QString::fromLatin1(QUrl::toAce(url.host()))},
                                 {"invite", echoHost(url) && fragment.startsWith("i=")}});
        start = match.capturedStart() + label.size();
    }
    if (links.isEmpty())
        return {};
    markup += escape(QStringView(source).sliced(start));
    return {{"markup", markup}, {"links", links}};
}

void Backend::openLink(const QString &address) {
    const auto url = webUrl(address);
    // Invitations and pairing fragments must stay inside the client.
    if (isLocked || url.isEmpty() ||
        (echoHost(url) && (url.fragment().startsWith("i=") || url.fragment().startsWith("l="))))
        return;
    if (!QDesktopServices::openUrl(url))
        emit error("openLink", tr("Could not open the link."));
}
