#pragma once
#include "bytes.h"
#include <memory>
#include <optional>

namespace mls {
class State;
}

// MLS groups of Echo without a user interface, storage or network. The format of the
// saved states is described in snapshot.h.
namespace echo::core {
enum class Suite : uint16_t { Classic = 0xf013, PostQuantum = 0xf017 };

// A key package for one new member and its private keys.
struct Identity {
    Suite suite;
    Bytes package;
    Secret privateKeys;
    Bytes signingKey;

    static Identity generate(Suite suite, View credential);
    // The keys may come from a linked device, so all of them are checked.
    static Identity load(Suite suite, View package, View privateKeys);
    Bytes sign(View message) const;
};

struct Package {
    Bytes signingKey;
    Bytes credential;
};

// Checks a key package of someone else.
Package inspect(Suite suite, View package);
bool verify(Suite suite, View signingKey, View message, View signature);

struct Member {
    uint32_t index;
    Bytes signingKey;
    Bytes credential;
};

struct Change {
    Bytes commit;
    Bytes welcome; // empty if nobody was added
};

// A private text for one device of the group.
struct Box {
    uint32_t recipient;
    Bytes key;
    Bytes ciphertext;
};

// MLS keeps the keys of about ten missing messages of a sender. A client that can put a
// message aside learns here that earlier ones should be read first.
struct Order {
    bool allowGap = false; // read it now, even if keys of missing messages are lost
    bool ordered = false;  // wait for every missing message
    bool held = false;     // this message was already checked and put aside
};

struct Received {
    enum class Kind {
        Message,
        Commit,     // the group is in the next epoch now
        Removed,    // a commit without this device, the group has not changed
        Waiting,    // earlier messages of the sender are missing, nothing has changed
        Unreadable, // too many messages are missing, only with allowGap
        Obsolete,   // a commit of a past epoch
    };
    Kind kind;
    uint32_t sender = 0;
    uint32_t generation = 0; // Waiting: the number of the message in the epoch
    Secret plaintext{};
    Bytes authenticatedData{};
    Secret reader{};         // Commit: reads late messages of the epoch that has ended
    bool skipped = false;    // Message: keys of missing messages were lost
    bool readmitted = false; // Removed: the same commit adds this device again
};

// Copies are cheap and independent. A client works on a copy and keeps it after the
// result has been saved. A method that throws leaves the group as it was.
class Group {
public:
    static constexpr size_t MaxMessage = 4 * 1024 * 1024;

    static Group create(const Identity &identity);
    static Group join(const Identity &identity, View welcome);

    // Only for the client's own encrypted storage. Never accept a snapshot from others.
    static Group restore(View snapshot);
    Secret snapshot() const;
    // A state that can only read messages of this epoch.
    Secret reader() const;

    Suite suite() const;
    uint64_t epoch() const;
    Bytes id() const;
    uint32_t index() const;
    std::vector<Member> members() const;
    Bytes signingKey() const;
    Bytes sign(View message) const;
    // "oc/v1/nostr-tag" has 16 bytes, "oc/v1/ctl" has 32.
    Secret exportSecret(std::string_view label) const;

    Box sealFor(uint32_t recipient, std::string_view label, View clear) const;
    // Empty if the box is for another device or damaged.
    std::optional<Secret> openFrom(uint32_t sender, std::string_view label, const Box &box) const;

    // New keys for this member after it lost the state of the group.
    Identity renew() const;
    // Keys for another device of this person, certified by this one.
    Identity device(std::string_view name) const;

    Change commit(const std::vector<Bytes> &packages, const std::vector<uint32_t> &remove = {},
                  View authenticatedData = {});
    Bytes protect(View plaintext);

    // MLS keeps the keys of a few missing messages until the end of the epoch. In a chat
    // with disappearing messages the client drops them sooner. The numbers have no meaning
    // outside this epoch.
    std::vector<uint64_t> keptKeys() const;
    void forget(std::span<const uint64_t> keys);

    // The epoch of an encrypted message for this group.
    uint64_t messageEpoch(View message) const;
    // A message of the current epoch. Only the administrator may commit.
    Received receive(View message, uint32_t admin, Order order = {});
    // A message of the past epoch of this reader. The sender must still be a member.
    Received receivePast(Secret &reader, View message, Order order = {}) const;

private:
    explicit Group(mls::State &&state);
    std::shared_ptr<const mls::State> state;
};
} // namespace echo::core
