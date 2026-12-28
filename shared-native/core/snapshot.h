#pragma once

#include <mls/state.h>

namespace mls {
// Encrypted local storage only. Never accept this format from another device.
// Echo uses inline proposals and no external PSKs. We save the *remaining*
// ratchets instead of recreating already-consumed message keys on startup.
struct EchoSnapshot {
    static bytes encode(const State &state);
    static State decode(const bytes &value, bool receiver = false);
    static State receivingOnly(const State &state);

    // Only a scheduling hint. Authentication of the full message still
    // goes through the normal MLS++ receive path.
    struct Position {
        uint32_t generation, expected, oldest;
    };
    static std::optional<Position> position(const State &state, const MLSMessage &message);

    static const SignaturePrivateKey &signer(const State &state) { return state._identity_priv; }

    static HPKEPrivateKey leafKey(const State &state) {
        return state._tree_priv.private_key(NodeIndex(state._index)).value();
    }

    static void retireUnusedSecrets(State &state);

    // The keys of messages that have not arrived: the ratchet, the sender and the generation.
    static std::vector<uint64_t> keptKeys(const State &state);
    static void forget(State &state, uint64_t key);
};
} // namespace mls
