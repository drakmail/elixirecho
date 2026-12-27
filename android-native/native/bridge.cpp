#include "codec.h"
#include "core/wipe.h"
#include <jni.h>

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
            result = mobile::torRequest(request);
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
