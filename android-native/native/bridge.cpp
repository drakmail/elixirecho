#include "codec.h"
#include "wipe.h"
#include <jni.h>
#include <mutex>

#ifdef __ANDROID__
#include <condition_variable>
#include <queue>
#include <thread>
#include <utility>

extern "C" {
struct EchoTor;
EchoTor *echo_tor_start(const char *, const char *);
int32_t echo_tor_status(const EchoTor *, uint16_t *, uint16_t *);
void echo_tor_stop(EchoTor *);
}

namespace {
mobile::Json tor(const mobile::Json &r) {
    // Keep the sole owning pointer native. No caller can provide a stale handle.
    // Never destroy the state while a detached stopper thread may wait on it.
    struct TorState {
        std::mutex lock;
        std::condition_variable cv;
        EchoTor *handle = nullptr;
        std::queue<EchoTor *> stopQueue;
        bool stopping = false;
        bool stopperStarted = false;
    };
    static auto *state = new TorState();
    auto *const s = state;
    std::unique_lock guard(s->lock);
    auto op = r.at("op");
    if (op == "torStop") {
        if (auto *old = std::exchange(s->handle, nullptr)) {
            s->stopQueue.push(old);
            s->cv.notify_all();
        }
        return mobile::Json::object();
    }
    if (op == "torStart") {
        s->cv.wait(guard, [s] { return s->stopQueue.empty() && !s->stopping; });
        mobile::check(!s->handle);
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
        s->handle = echo_tor_start(r.at("root").get_ref<const std::string &>().c_str(),
                                   r.at("password").get_ref<const std::string &>().c_str());
    }
    mobile::check(s->handle);
    uint16_t port = 0, issue = 0;
    const int progress = echo_tor_status(s->handle, &port, &issue);
    return {{"port", port}, {"progress", progress}, {"issue", issue}};
}
} // namespace
#endif

// Pass UTF-8 bytes, not JNI modified UTF-8. No native state is committed while
// decoding a packet. Kotlin atomically persists the returned ratchet and event.
extern "C" JNIEXPORT jbyteArray JNICALL Java_org_echolinux_android_Native_exchange(JNIEnv *env, jobject,
                                                                                   jbyteArray input) {
    try {
        const auto n = env->GetArrayLength(input);
        mobile::check(n > 0 && n <= 32 * 1024 * 1024);
        std::string str(n, '\0');
        const echo::Wipe wipeRequest(str);
        env->GetByteArrayRegion(input, 0, n, reinterpret_cast<jbyte *>(str.data()));
        if (env->ExceptionCheck())
            return nullptr;
        auto request = mobile::Json::parse(str);
        const auto op = request.at("op").get<std::string>();
        mobile::Json result;
#ifdef __ANDROID__
        if (op.starts_with("tor"))
            result = tor(request);
        else
#endif
            if (op.starts_with("nostr"))
            result = mobile::nostrRequest(request);
        else
            result = mobile::mlsRequest(request);
        auto reply = result.dump();
        const echo::Wipe wipeReply(reply);
        mobile::check(reply.size() <= 32 * 1024 * 1024);
        auto output = env->NewByteArray(jsize(reply.size()));
        if (output)
            env->SetByteArrayRegion(output, 0, jsize(reply.size()),
                                    reinterpret_cast<const jbyte *>(reply.data()));
        return output;
    } catch (...) {
        if (!env->ExceptionCheck())
            env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),
                          "Invalid Echo packet or state");
        return nullptr;
    }
}
