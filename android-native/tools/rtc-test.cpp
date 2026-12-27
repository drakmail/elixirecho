// Emulator only. Use the same RtcPeer and codecs as EchoLinux, with a test
// image and tone in place of physical capture devices. No STUN, no relay.
#include "infrastructure/callcodecs.h"
#include "infrastructure/rtcpeer.h"
#include <QCoreApplication>
#include <QJsonDocument>
#include <QJsonObject>
#include <QTcpServer>
#include <QTcpSocket>
#include <QTimer>
#include <cmath>
#include <iostream>
using namespace echo;

int main(int argc, char **argv) {
    QCoreApplication app(argc, argv);
    QTcpServer server;
    if (!server.listen(QHostAddress::LocalHost, 18127))
        return 2;
    QTimer::singleShot(75000, &app, [] { QCoreApplication::exit(3); });
    QImage bars(640, 360, QImage::Format_RGB32);
    for (int y = 0; y < bars.height(); ++y)
        for (int x = 0; x < bars.width(); ++x)
            bars.setPixel(x, y, qRgb(x < 320 ? 230 : 20, y < 180 ? 154 : 60, 140));
    QByteArray tone(CallEncoder::Samples * 2, Qt::Uninitialized);
    auto *samples = reinterpret_cast<qint16 *>(tone.data());
    for (int n = 0; n < CallEncoder::Samples; ++n)
        samples[n] = qint16(std::sin(n * 2.0 * 3.14159265 * 450 / CallEncoder::Rate) * 4200);

    int round = 0;
    QObject::connect(&server, &QTcpServer::newConnection, &app, [&] {
        auto *socket = server.nextPendingConnection();
        auto *pc = new RtcPeer({}, socket);
        auto *timer = new QTimer(socket);
        auto enc = std::make_shared<CallEncoder>(true, false);
        auto dec = std::make_shared<CallDecoder>(true);
        auto reply = [socket](const QJsonObject &p) {
            socket->write(QJsonDocument(p).toJson(QJsonDocument::Compact) + '\n');
        };
        QObject::connect(pc, &RtcPeer::description, socket,
                         [reply](const QString &sdp) { reply({{"sdp", sdp}}); });
        QObject::connect(pc, &RtcPeer::connected, socket, [timer] { timer->start(20); });
        QObject::connect(pc, &RtcPeer::frame, socket,
                         [socket, dec](bool video, const QByteArray &frame, quint32) {
                             if (video && dec->video(frame).isValid())
                                 socket->setProperty("video", true);
                             if (!video && !dec->audio(frame).isEmpty())
                                 socket->setProperty("audio", true);
                         });
        QObject::connect(timer, &QTimer::timeout, socket, [&, pc, enc, n = 0]() mutable {
            pc->send(false, enc->audio(tone), n * 960);
            if (n % 4 == 0)
                pc->send(true, enc->video(bars, n % 20 == 0), n * 1800);
            n++;
        });
        QObject::connect(socket, &QTcpSocket::readyRead, socket, [socket, pc, reply, timer] {
            if (socket->bytesAvailable() > 64000)
                return socket->abort();
            while (socket->canReadLine()) {
                const auto req = QJsonDocument::fromJson(socket->readLine()).object();
                const auto cmd = req["op"].toString();
                const auto sdp = req["sdp"].toString();
                // The Android emulator sits behind NAT. Use only the remote
                // peer-reflexive candidate learned from its ICE checks.
                if (sdp.contains("candidate:", Qt::CaseInsensitive))
                    return socket->abort();
                try {
                    if (cmd == "start")
                        pc->start(true, sdp);
                    if (cmd == "answer")
                        pc->answer(sdp);
                    if (cmd == "stats")
                        reply({{"connected", timer->isActive()},
                               {"audio", socket->property("audio").toBool()},
                               {"video", socket->property("video").toBool()}});
                } catch (const std::exception &) {
                    socket->abort();
                }
            }
        });
        QObject::connect(socket, &QTcpSocket::disconnected, &app, [&, socket] {
            std::cout << "Call " << round + 1 << ": decoded audio " << socket->property("audio").toBool()
                      << ", video " << socket->property("video").toBool() << std::endl;
            socket->deleteLater();
            if (++round == 2)
                QTimer::singleShot(80, &app, &QCoreApplication::quit);
        });
    });
    std::cout << "Ready on loopback" << std::endl;
    return app.exec();
}
