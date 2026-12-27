#pragma once
#include "application/ports.h"

struct TorStub final : echo::TorClient {
    static constexpr quint16 Port = 38471;
    bool immediate = true;
    bool running = false;
    int starts = 0;

    void start() override {
        ++starts;
        running = true;
        setStatus(immediate ? 100 : 0, Port);
    }

    void stop() override {
        running = false;
        setStatus(0);
    }

    void report(int progress, quint16 port = Port) { setStatus(progress, port); }

    void fail(echo::ConnectionIssue issue, int retry = 0) { setStatus(-1, 0, issue, retry); }
};
