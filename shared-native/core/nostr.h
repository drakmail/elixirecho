#pragma once
#include "bytes.h"
#include <optional>

namespace echo::core::nostr {
struct Event {
    std::string id{};
    std::string pubkey{};
    std::string sig{};
    int64_t createdAt = 0;
    int kind = 0;
    std::vector<std::vector<std::string>> tags{};
    std::string content{};
};

// Members and their push servers recognise a marked event by its one-time key. For
// everyone else the key is random. See android-native/services/push.
struct Mark {
    Secret wake;
    bool quiet = false;
};

// Signs with a new key that is never used again and sets id, pubkey and sig.
void sign(Event &event, const std::optional<Mark> &mark = {});
// Checks limits, tags, expiration, id and signature. The age of the event is up to the client.
bool verify(const Event &event, int64_t now);
// The value of the only "h" tag, empty if it is missing, repeated or invalid.
std::string destination(const Event &event);
} // namespace echo::core::nostr
