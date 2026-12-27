#pragma once
#include "application/calls.h"

namespace echo {
class DesktopCalls final : public CallPort {
    Q_OBJECT
public:
    DesktopCalls();
    ~DesktopCalls() override;
    bool start(bool video, bool group) override;
    void stop() override;
    void connectTo(const QString &key, const QString &remoteOffer) override;
    void answer(const QString &key, const QString &sdp) override;
    void drop(const QString &key) override;
    void mute(bool muted) override;
    void camera(bool enabled) override;
    void display(const QString &key, QObject *sink) override;
    void ring(bool active) override;

private:
    struct Capture;
    struct Ringer;
    std::unique_ptr<Capture> devices;
    std::unique_ptr<Ringer> ringer;
};
} // namespace echo
