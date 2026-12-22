#include "infrastructure/callcodecs.h"
#include "infrastructure/rtcpeer.h"
#include <QtTest>
#include <cmath>
using namespace echo;

namespace {
QByteArray tone() {
    QByteArray data(CallEncoder::Samples * 2, Qt::Uninitialized);
    auto *samples = reinterpret_cast<qint16 *>(data.data());
    for (int i = 0; i < CallEncoder::Samples; ++i)
        samples[i] = qint16(std::sin(i * 2.0 * 3.14159265 * 440 / CallEncoder::Rate) * 12000);
    return data;
}

QImage bars() {
    QImage image(640, 360, QImage::Format_RGB32);
    for (int y = 0; y < image.height(); ++y)
        for (int x = 0; x < image.width(); ++x)
            image.setPixel(x, y,
                           qRgb(x < 320 ? 232 : 21, y < 180 ? 140 : 45, (x / 8 + y / 8) % 2 ? 210 : 40));
    return image;
}
} // namespace

class RtcTests : public QObject {
    Q_OBJECT
private:
#ifdef BROWSER_TEST
    void chromium(bool nativeOffers) {
        QProcess browser;
        auto environment = QProcessEnvironment::systemEnvironment();
        environment.insert("ECHO_RTC_CHROMIUM", BROWSER_TEST);
        browser.setProcessEnvironment(environment);
        browser.setProcessChannelMode(QProcess::ForwardedErrorChannel);
        browser.start(NODE, {QFINDTESTDATA("webrtc.mjs")});
        QVERIFY(browser.waitForStarted());
        auto close = qScopeGuard([&] {
            browser.closeWriteChannel();
            browser.waitForFinished(4000);
        });
        const auto ask = [&](const QJsonObject &req) {
            browser.write(QJsonDocument(req).toJson(QJsonDocument::Compact) + '\n');
            while (!browser.canReadLine())
                if (!browser.waitForReadyRead(8000))
                    return QJsonObject{};
            const auto response = QJsonDocument::fromJson(browser.readLine()).object();
            if (response.contains("error"))
                qWarning() << response["error"].toString();
            return response;
        };
        RtcPeer a({});
        QSignalSpy descriptions(&a, &RtcPeer::description), opened(&a, &RtcPeer::connected);
        QString offer;
        if (!nativeOffers) {
            offer = ask({})["sdp"].toString();
            QVERIFY(!offer.isEmpty());
        }
        a.start(true, offer);
        QTRY_VERIFY_WITH_TIMEOUT(descriptions.size(), 4500);
        const auto reply = ask({{"sdp", descriptions.first()[0].toString()}});
        if (nativeOffers) {
            QVERIFY(reply.contains("sdp"));
            a.answer(reply["sdp"].toString());
        }
        CallEncoder encoder(true, false);
        CallDecoder decoder(true);
        bool heard = false, saw = false;
        connect(&a, &RtcPeer::frame, this, [&](bool video, const QByteArray &packet, quint32) {
            if (video)
                saw |= decoder.video(packet).isValid();
            else
                heard |= !decoder.audio(packet).isEmpty();
        });
        QTRY_VERIFY_WITH_TIMEOUT(opened.size(), 8000);
        const auto image = bars();
        for (int n = 0; n < 60; n++) {
            a.send(false, encoder.audio(tone()), n * 960);
            if (n % 4 == 0)
                a.send(true, encoder.video(image, n % 20 == 0), n * 1800);
            QTest::qWait(20);
        }
        const auto stats = ask({{"stats", true}});
        QCOMPARE(stats["state"].toString(), "connected");
        QVERIFY(stats["audio"].toInt() > 0);
        QVERIFY(stats["video"].toInt() > 0);
        QVERIFY(heard);
        QVERIFY(saw);
    }
#endif
private slots:

    void codecs() {
        for (bool group : {false, true}) {
            CallEncoder enc(true, group);
            CallDecoder dec(true);
            QVERIFY(enc.audio("bad").isEmpty());
            const auto pcm = dec.audio(enc.audio(tone()));
            QCOMPARE(pcm.size(), 1920);
            QVERIFY(pcm.count(char(0)) < 1600);
            const auto packet = enc.video(bars(), false);
            QVERIFY(!packet.isEmpty());
            QVERIFY(!dec.video("invalid").isValid());
            const auto frame = dec.video(packet);
            QVERIFY(frame.isValid());
            QCOMPARE(frame.size(), group ? QSize(160, 120) : QSize(640, 360));
            const auto rgb = frame.toImage();
            QVERIFY(!rgb.isNull());
            QVERIFY(rgb.pixelColor(12, 12).red() > 190);
            QVERIFY(rgb.pixelColor(rgb.width() - 12, 12).red() < 60);
        }
    }

    // Keep the slot list independent of the optional browser path. Switching
    // it in an existing build only needs to recompile the data rows.
    void loopback_data() {
        QTest::addColumn<QString>("peer");
        QTest::addRow("native") << QStringLiteral("native");
#ifdef BROWSER_TEST
        QTest::addRow("chromium-offer") << QStringLiteral("offer");
        QTest::addRow("chromium-answer") << QStringLiteral("answer");
#endif
    }

    void loopback() {
        QFETCH(QString, peer);
#ifdef BROWSER_TEST
        if (peer != "native") {
            chromium(peer == "offer");
            return;
        }
#endif
        QCOMPARE(peer, "native");
        RtcPeer a({}), b({});
        QSignalSpy offer(&a, &RtcPeer::description), answer(&b, &RtcPeer::description);
        QSignalSpy openedA(&a, &RtcPeer::connected), openedB(&b, &RtcPeer::connected);
        QSignalSpy rxA(&a, &RtcPeer::frame), rxB(&b, &RtcPeer::frame);
        a.start(true);
        QTRY_COMPARE_WITH_TIMEOUT(offer.count(), 1, 6000);
        const auto sdp = offer.first()[0].toString();
        QVERIFY(sdp.contains("opus/48000/2", Qt::CaseInsensitive));
        QVERIFY(sdp.contains("VP8/90000", Qt::CaseInsensitive));
        b.start(true, sdp);
        QTRY_COMPARE_WITH_TIMEOUT(answer.count(), 1, 6000);
        a.answer(answer.first()[0].toString());
        QTRY_VERIFY_WITH_TIMEOUT(openedA.size() && openedB.size(), 8000);
        CallEncoder encoder(true, false);
        const auto voice = encoder.audio(tone()), video = encoder.video(bars(), true);
        QVERIFY(video.size() > 1100);
        for (int i = 0; i < 6 && (rxA.size() < 2 || rxB.size() < 2); ++i) {
            for (auto peer : {&a, &b}) {
                peer->send(false, voice, 960 * i);
                peer->send(true, video, 6000 * i);
            }
            QTest::qWait(110);
        }
        for (auto *spy : {&rxA, &rxB}) {
            bool heard = false, saw = false;
            for (const auto &signal : *spy) {
                const bool picture = signal[0].toBool();
                QCOMPARE(signal[1].toByteArray(), picture ? video : voice);
                if (picture)
                    saw = true;
                else
                    heard = true;
            }
            QVERIFY(heard);
            QVERIFY(saw);
        }
    }
};

QTEST_GUILESS_MAIN(RtcTests)
#include "rtc_tests.moc"
