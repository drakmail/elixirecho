#include "media.h"
#include "domain/content.h"
#include <QImage>
#include <algorithm>

namespace {
// Pick 16 colours by splitting each bucket at the median of its widest
// channel. A fresh indexed image also drops all original file metadata.
QList<QRgb> palette(const QImage &image) {
    QList<QRgb> pixels;
    for (int y = 0; y < image.height(); ++y)
        for (int x = 0; x < image.width(); ++x)
            pixels.append(image.pixel(x, y));
    for (int halves = 1; halves < 16; halves *= 2) {
        const auto step = pixels.size() / halves;
        for (auto pos = 0; pos < pixels.size(); pos += step) {
            auto begin = pixels.begin() + pos, end = begin + step;
            int axis = 0, range = -1;
            for (const auto shift : {0, 8, 16}) {
                const auto channel = [shift](QRgb v) {
                    return int(v >> shift & 255);
                };
                auto [low, high] =
                    std::minmax_element(begin, end, [&](QRgb a, QRgb b) { return channel(a) < channel(b); });
                if (channel(*high) - channel(*low) > range) {
                    range = channel(*high) - channel(*low);
                    axis = shift;
                }
            }
            std::nth_element(begin, begin + step / 2, end,
                             [axis](QRgb a, QRgb b) { return (a >> axis & 255) < (b >> axis & 255); });
        }
    }
    QList<QRgb> colors;
    const auto step = pixels.size() / 16;
    for (int i = 0; i < 16; ++i) {
        int r = 0, g = 0, b = 0;
        for (int j = 0; j < step; ++j) {
            const auto v = pixels.at(i * step + j);
            r += qRed(v);
            g += qGreen(v);
            b += qBlue(v);
        }
        colors.append(qRgb(r / step, g / step, b / step));
    }
    return colors;
}
} // namespace

QString Media::avatar(const QImage &input) {
    if (input.isNull())
        return {};
    const int side = std::min(input.width(), input.height());
    const auto square = input.copy((input.width() - side) / 2, (input.height() - side) / 2, side, side);
    for (const int n : {64, 56, 48, 40, 32}) {
        auto source = square.scaled(n, n, Qt::IgnoreAspectRatio, Qt::SmoothTransformation);
        const auto colors = palette(source);
        QImage image(n, n, QImage::Format_Indexed8);
        image.setColorTable(colors);
        for (int y = 0; y < n; ++y) {
            auto *row = image.scanLine(y);
            for (int x = 0; x < n; ++x) {
                const auto pixel = source.pixel(x, y);
                int best = 256 * 256 * 3;
                for (int i = 0; i < colors.size(); ++i) {
                    const int r = qRed(pixel) - qRed(colors.at(i)), g = qGreen(pixel) - qGreen(colors.at(i));
                    const int b = qBlue(pixel) - qBlue(colors.at(i));
                    const int d = r * r + g * g + b * b;
                    if (d < best) {
                        best = d;
                        row[x] = i;
                    }
                }
            }
        }
        QBuffer buffer;
        buffer.open(QIODevice::WriteOnly);
        if (!image.save(&buffer, "PNG"))
            return {};
        if (buffer.size() > 1536)
            continue;
        return echo::content::photo(QString::fromLatin1(buffer.data().toBase64()));
    }
    return {};
}
