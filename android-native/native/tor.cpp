#include "codec.h"
#include <algorithm>
#include <condition_variable>
#include <jni.h>
#include <mutex>
#include <queue>
#include <thread>
#include <utility>

// Implemented by the echo-tor static library in linux-native/src/tor. A stream is a number
// that is never reused, so those calls are safe with any value and at any time.
extern "C" {
struct EchoTor;
EchoTor *echo_tor_start_direct(const char *);
int32_t echo_tor_status(const EchoTor *, uint16_t *, uint16_t *);
void echo_tor_stop(EchoTor *);
void echo_tor_close_all(const EchoTor *);
uint64_t echo_tor_open(const EchoTor *, const uint8_t *, size_t, uint16_t);
int32_t echo_tor_connect(uint64_t, int32_t);
int32_t echo_tor_read(uint64_t, uint8_t *, size_t, int32_t);
int32_t echo_tor_write(uint64_t, const uint8_t *, size_t);
void echo_tor_shutdown(uint64_t, bool);
void echo_tor_close(uint64_t);
}

namespace {
// Keep the sole owning pointer native. Callers name a session, so an old one
// can neither use nor stop the client of a new one.
struct TorState {
    std::mutex lock;
    std::condition_variable cv;
    EchoTor *handle = nullptr;
    uint64_t session = 0;
    std::queue<EchoTor *> stopQueue;
    bool stopping = false;
    bool stopperStarted = false;
};

TorState &torState() {
    // Never destroy the state while a detached stopper thread may wait on it.
    static auto *state = new TorState();
    return *state;
}
} // namespace

mobile::Json mobile::torRequest(const Json &r) {
    auto *const s = &torState();
    std::unique_lock guard(s->lock);
    auto op = r.at("op");
    if (op == "torStart") {
        s->cv.wait(guard, [s] { return s->stopQueue.empty() && !s->stopping; });
        check(!s->handle);
        // Creating a thread can fail. Do it before there is a client to stop.
        if (!s->stopperStarted) {
            std::thread stopper([s] {
                for (;;) {
                    EchoTor *target = nullptr;
                    {
                        std::unique_lock workerGuard(s->lock);
                        s->cv.wait(workerGuard, [s] { return !s->stopQueue.empty(); });
                        target = s->stopQueue.front();
                        s->stopQueue.pop();
                        s->stopping = true;
                    }
                    echo_tor_stop(target);
                    {
                        std::lock_guard workerGuard(s->lock);
                        s->stopping = false;
                    }
                    s->cv.notify_all();
                }
            });
            stopper.detach();
            s->stopperStarted = true;
        }
        s->handle = echo_tor_start_direct(r.at("root").get_ref<const std::string &>().c_str());
        ++s->session;
    } else {
        const bool current = r.at("session").get<uint64_t>() == s->session;
        if (op == "torStop") {
            if (current && s->handle) {
                // The stopper waits for Arti. The streams must end before this returns.
                echo_tor_close_all(s->handle);
                s->stopQueue.push(std::exchange(s->handle, nullptr));
                s->cv.notify_all();
            }
            return Json::object();
        }
        check(current && op == "torStatus");
    }
    check(s->handle);
    uint16_t port = 0, issue = 0;
    const int progress = echo_tor_status(s->handle, &port, &issue);
    return {{"session", s->session}, {"progress", progress}, {"issue", issue}};
}

// The functions of Native in Wire.kt. Kotlin checks the bounds of the arrays.
extern "C" {
JNIEXPORT jlong JNICALL Java_org_echolinux_android_Native_torOpen(JNIEnv *env, jobject, jlong session,
                                                                  jbyteArray host, jint port) {
    uint8_t name[253];
    const auto n = env->GetArrayLength(host);
    if (n < 1 || n > jsize(sizeof name) || port < 1 || port > 65535)
        return 0;
    env->GetByteArrayRegion(host, 0, n, reinterpret_cast<jbyte *>(name));
    auto &s = torState();
    std::lock_guard guard(s.lock);
    if (!s.handle || uint64_t(session) != s.session)
        return 0;
    return jlong(echo_tor_open(s.handle, name, size_t(n), uint16_t(port)));
}

JNIEXPORT jint JNICALL Java_org_echolinux_android_Native_torConnect(JNIEnv *, jobject, jlong stream,
                                                                    jint timeout) {
    return echo_tor_connect(uint64_t(stream), timeout);
}

JNIEXPORT jint JNICALL Java_org_echolinux_android_Native_torRead(JNIEnv *env, jobject, jlong stream,
                                                                 jbyteArray bytes, jint offset, jint length,
                                                                 jint timeout) {
    uint8_t buffer[16384];
    const auto n = echo_tor_read(uint64_t(stream), buffer, std::min(size_t(length), sizeof buffer), timeout);
    if (n > 0)
        env->SetByteArrayRegion(bytes, offset, n, reinterpret_cast<const jbyte *>(buffer));
    return n;
}

JNIEXPORT jint JNICALL Java_org_echolinux_android_Native_torWrite(JNIEnv *env, jobject, jlong stream,
                                                                  jbyteArray bytes, jint offset,
                                                                  jint length) {
    uint8_t buffer[16384];
    jint result = 0;
    while (length > 0 && result == 0) {
        const auto n = std::min(length, jint(sizeof buffer));
        env->GetByteArrayRegion(bytes, offset, n, reinterpret_cast<jbyte *>(buffer));
        result = echo_tor_write(uint64_t(stream), buffer, size_t(n));
        offset += n;
        length -= n;
    }
    return result;
}

JNIEXPORT void JNICALL Java_org_echolinux_android_Native_torShutdown(JNIEnv *, jobject, jlong stream,
                                                                     jboolean output) {
    echo_tor_shutdown(uint64_t(stream), output == JNI_TRUE);
}

JNIEXPORT void JNICALL Java_org_echolinux_android_Native_torClose(JNIEnv *, jobject, jlong stream) {
    echo_tor_close(uint64_t(stream));
}
}
