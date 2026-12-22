#include "look.h"
#include "domain/invitation.h"
#include "domain/content.h"
#include <QFile>
#include <QJsonArray>
#include <QJsonDocument>
#include <QPainter>
#include <QRegularExpression>
#include <QSvgRenderer>
#include <ZXing/CreateBarcode.h>
#include <ZXing/ReadBarcode.h>
#include <ZXing/WriteBarcode.h>
#include <cmath>

namespace {
QByteArray asset(const QString &name) {
    QFile f(":/assets/" + name);
    if (!f.open(QIODevice::ReadOnly))
        qFatal("Missing Echo resource");
    return f.readAll();
}

QJsonObject palettes() {
    static const auto value = QJsonDocument::fromJson(asset("palettes.json")).object();
    return value;
}

void apply(QVariantMap &base, const QJsonObject &add) {
    for (auto it = add.begin(); it != add.end(); ++it)
        base.insert(it.key(), it.value().toVariant());
}

QImage raster(const QByteArray &svg, const QSize &size) {
    QImage result(size, QImage::Format_ARGB32_Premultiplied);
    result.fill(Qt::transparent);
    QSvgRenderer renderer(svg);
    QPainter p(&result);
    renderer.render(&p);
    return result;
}

QColor parse(const QString &css) {
    return QColor::fromString(css.size() == 9 ? "#" + css.right(2) + css.mid(1, 6) : css);
}

QImage gradient(const QJsonArray &colors, QSize size) {
    QImage image(size, QImage::Format_ARGB32_Premultiplied);
    image.fill(parse(colors.last().toString()));
    if (colors.size() != 5)
        return image;
    const auto w = size.width(), h = size.height();
    const QPoint corners[]{QPoint(0, 0), QPoint(w, 0), QPoint(w, h), QPoint(0, h)};
    QPainter p(&image);
    for (int i = 3; i >= 0; --i) {
        QRadialGradient g(corners[i], std::hypot(w, h) * .7);
        g.setColorAt(0, parse(colors[i].toString()));
        g.setColorAt(1, Qt::transparent);
        p.fillRect(image.rect(), g);
    }
    return image;
}
} // namespace

Look::Look(Theme *theme) : os(theme), data(palettes()) {
    connect(theme, &Theme::changed, this, &Look::refresh);
    refresh();
}

void Look::update(const QJsonObject &state) {
    const auto p = state["preferences"].toObject();
    QJsonObject next;
    for (auto name : {"theme", "mode", "wall", "accent", "plain", "size"})
        if (p.contains(name))
            next[name] = p[name];
    if (next == prefs)
        return;
    prefs = std::move(next);
    refresh();
}

void Look::refresh() {
    const auto mode = prefs.value("mode").toString("system");
    isDark = mode == "system" ? !os->light() : mode == "dark";
    source = data.value(isDark ? "dark" : "light").toObject();
    auto theme = prefs.value("theme").toString("prairie");
    if (!themes().contains(theme))
        theme = "prairie";
    auto base = themes().value(theme).toMap();
    apply(base, source.value("avatar")["global"].toObject());
    auto palette = [&](const QString &hue) {
        QVariantMap result = base;
        if (theme == "prairie" && !hue.isEmpty())
            apply(result, source.value("hue")[hue].toObject());
        apply(result, source.value("accent")[prefs.value("accent").toString()].toObject());
        if (prefs.value("plain").toBool()) {
            result["bubbleMine"] = result["surface3"];
            result["onBubbleMine"] = result["text"];
            result["bubbleMineMeta"] = result["textMuted"];
            result["tickRead"] = result["primary"];
        }
        return result;
    };
    current = palette({});
    chats.clear();
    for (const auto hue : {"cornflower", "poppy", "buttercup", "sage", "lavender", "sea"})
        chats.append(palette(hue));
    emit changed();
}

QString Look::wall() const {
    const auto wall = prefs["wall"].toString("auto");
    if (wall != "auto")
        return wall;
    const QMap<QString, QString> walls{{"pop", "aube"}, {"jardin", "menthe"}, {"terrasse", "abricot"}};
    return walls.value(prefs["theme"].toString(), "prairie");
}

double Look::scale() const {
    return QMap<QString, double>{{"s", .9375}, {"l", 1.125}, {"xl", 1.25}}.value(prefs["size"].toString(), 1);
}

int Look::avatarIndex(const QString &name) {
    quint32 hash = 0;
    for (auto cp : name.toUcs4())
        hash = hash * 31 + cp;
    return 1 + int(hash % 8);
}

QString Look::qr(const QString &text) {
    if (text.isEmpty())
        return {};
    return "image://echo/qr/" + QString::fromLatin1(echo::base64Url(text.toUtf8()));
}

EchoImages::EchoImages() : QQuickImageProvider(Image), data(palettes()), doodles(asset("doodles.svg")) {
    const auto svg = QString::fromUtf8(asset("sprite.svg"));
    QRegularExpression pattern(R"re(<symbol id="([^"]+)"([^>]*?)>(.*?)</symbol>)re",
                               QRegularExpression::DotMatchesEverythingOption);
    auto it = pattern.globalMatch(svg);
    while (it.hasNext()) {
        const auto m = it.next();
        icons.insert(m.captured(1), "<svg xmlns=\"http://www.w3.org/2000/svg\"" + m.captured(2).toUtf8() +
                                        ">" + m.captured(3).toUtf8() + "</svg>");
    }
}

QImage EchoImages::wallpaper(const QStringList &parts, QSize size) const {
    const auto w = data[parts.value(1)]["wall"][parts.value(2)].toObject();
    if (w.isEmpty() || size.isEmpty())
        return {};
    const auto tile = std::clamp(parts.value(3).toInt(), 64, 1260);
    auto bg = gradient(w["wallBg"].toArray(), size);
    auto ink = gradient(w["wallInk"].toArray(), size);
    QPainter mask(&ink);
    mask.setCompositionMode(QPainter::CompositionMode_DestinationIn);
    mask.fillRect(ink.rect(), QBrush(raster(doodles, QSize(tile, tile))));
    mask.end();
    QPainter p(&bg);
    p.setOpacity(w["wallInkOpacity"].toDouble());
    p.drawImage(0, 0, ink);
    return bg;
}

QImage EchoImages::requestImage(const QString &id, QSize *size, const QSize &request) {
    const auto parts = id.split('/');
    if (request.width() > 8192 || request.height() > 8192)
        return {};
    QImage image;
    if (parts.first() == "qr") {
        try {
            const auto text = echo::fromBase64Url(parts.value(1));
            const auto code = ZXing::CreateBarcodeFromText(
                text.toStdString(), ZXing::CreatorOptions(ZXing::BarcodeFormat::QRCode));
            const auto img = ZXing::WriteBarcodeToImage(code, ZXing::WriterOptions().scale(5));
            image = QImage(img.data(), img.width(), img.height(), img.rowStride(), QImage::Format_Grayscale8)
                        .copy();
        } catch (const std::exception &) {
            return {};
        }
    } else if (parts.first() == "portrait") {
        const auto data = echo::content::photo(parts.value(2).replace('_', '/').replace('-', '+'));
        if (data.isEmpty())
            return {};
        const auto photo = QImage::fromData(QByteArray::fromBase64(data.toLatin1()), "PNG");
        if (photo.isNull())
            return {};
        const int side = qBound(32, request.width(), 256);
        image = QImage(side, side, QImage::Format_ARGB32_Premultiplied);
        image.fill(Qt::transparent);
        QPainter p(&image);
        p.setRenderHints(QPainter::Antialiasing | QPainter::SmoothPixmapTransform);
        if (parts.value(1) == "group") {
            auto shape = icons.value("seal-shape");
            p.drawImage(0, 0, raster(shape.replace("currentColor", "#ffffff"), image.size()));
        } else {
            p.setPen(Qt::NoPen);
            p.setBrush(Qt::white);
            p.drawEllipse(image.rect());
        }
        p.setCompositionMode(QPainter::CompositionMode_SourceIn);
        p.drawImage(image.rect(), photo);
    } else if (parts.first() == "wall") {
        image = wallpaper(parts, request);
    } else if (icons.contains(parts.first())) {
        const auto color = QColor::fromString("#" + parts.value(1));
        auto svg = icons.value(parts.first());
        svg.replace("currentColor", color.name().toLatin1());
        image = raster(svg, request.isEmpty() ? QSize(32, 32) : request);
    }
    if (size)
        *size = image.size();
    return image;
}

QString EchoImages::scan(const QImage &image) {
    if (image.isNull())
        return {};
    const auto gray = image.convertToFormat(QImage::Format_Grayscale8);
    try {
        const ZXing::ImageView view(gray.constBits(), gray.width(), gray.height(), ZXing::ImageFormat::Lum,
                                    gray.bytesPerLine());
        const auto result =
            ZXing::ReadBarcode(view, ZXing::ReaderOptions().formats(ZXing::BarcodeFormat::QRCode));
        return result.isValid() ? QString::fromStdString(result.text()) : QString{};
    } catch (const std::exception &) {
        return {};
    }
}
