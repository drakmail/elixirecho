#pragma once
#include "application/calls.h"

struct CallStub : echo::CallPort {
    bool captured = false;
    bool ringing = false;
    bool muted = false;
    bool cameraOn = false;
    QStringList peers;

    bool start(bool video, bool) override {
        captured = true;
        cameraOn = video;
        return true;
    }

    void stop() override {
        captured = ringing = muted = cameraOn = false;
        peers.clear();
    }

    void connectTo(const QString &key, const QString &offer) override {
        peers << key;
        emit description(key, offer.isEmpty() ? "v=0 offer" : "v=0 answer");
        if (!offer.isEmpty())
            emit connected(key);
    }

    void answer(const QString &key, const QString &) override { emit connected(key); }

    void drop(const QString &key) override { peers.removeAll(key); }

    void mute(bool flag) override { muted = flag; }

    void camera(bool enabled) override { cameraOn = enabled; }

    void display(const QString &, QObject *) override {}

    void ring(bool enabled) override { ringing = enabled; }
};
