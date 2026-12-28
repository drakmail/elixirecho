#include "EchoCore.h"
#include "core/mls.h"
#include "core/nostr.h"
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <new>
#include <nlohmann/json.hpp>

using namespace echo::core;

struct EchoGroup {
    Group group;
};

namespace {
View view(EchoView v) {
    check(v.data || !v.size);
    return {v.data, v.size};
}

std::string_view text(EchoView v) {
    const auto b = view(v);
    return {reinterpret_cast<const char *>(b.data()), b.size()};
}

Bytes copy(EchoView v) {
    const auto b = view(v);
    return {b.begin(), b.end()};
}

EchoBytes give(View b) {
    if (b.empty())
        return {};
    auto *data = static_cast<uint8_t *>(std::malloc(b.size()));
    if (!data)
        throw std::bad_alloc();
    std::memcpy(data, b.data(), b.size());
    return {data, b.size()};
}

EchoIdentity give(const Identity &id) {
    return {give(id.package), give(id.privateKeys), give(id.signingKey)};
}

EchoReceived give(const Received &r, bool moved, const Group &group) {
    using Kind = Received::Kind;
    // This client does not wait for missing messages.
    check(r.kind != Kind::Waiting && r.kind != Kind::Unreadable);
    const auto kind = r.kind == Kind::Message   ? EchoMessage
                      : r.kind == Kind::Commit  ? EchoCommit
                      : r.kind == Kind::Removed ? EchoRemoved
                                                : EchoObsolete;
    return {kind,
            r.sender,
            give(r.plaintext),
            give(r.authenticatedData),
            give(r.reader),
            r.readmitted,
            moved ? new EchoGroup{group} : nullptr};
}

Identity load(uint16_t suite, EchoView package, EchoView secrets) {
    return Identity::load(Suite(suite), view(package), view(secrets));
}

template <class Action> bool attempt(Action action) noexcept {
    try {
        action();
        return true;
    } catch (...) {
        return false;
    }
}

template <class Action> EchoGroup *make(Action action) noexcept {
    try {
        return new EchoGroup{action()};
    } catch (...) {
        return nullptr;
    }
}

constexpr Order AtOnce{.allowGap = true};
} // namespace

void echo_free(void *data, size_t size) {
    if (data)
        OPENSSL_cleanse(data, size);
    std::free(data);
}

bool echo_identity_new(uint16_t suite, EchoView credential, EchoIdentity *identity) {
    return attempt([&] { *identity = give(Identity::generate(Suite(suite), view(credential))); });
}

bool echo_identity_load(uint16_t suite, EchoView package, EchoView secrets, EchoIdentity *identity) {
    return attempt([&] { *identity = give(load(suite, package, secrets)); });
}

bool echo_identity_sign(uint16_t suite, EchoView package, EchoView secrets, EchoView message,
                        EchoBytes *signature) {
    return attempt([&] { *signature = give(load(suite, package, secrets).sign(view(message))); });
}

bool echo_inspect(uint16_t suite, EchoView package, EchoBytes *key, EchoBytes *credential) {
    return attempt([&] {
        const auto p = inspect(Suite(suite), view(package));
        *key = give(p.signingKey);
        *credential = give(p.credential);
    });
}

bool echo_verify(uint16_t suite, EchoView key, EchoView message, EchoView signature) {
    return attempt([&] { check(verify(Suite(suite), view(key), view(message), view(signature))); });
}

EchoGroup *echo_group_new(uint16_t suite, EchoView package, EchoView secrets) {
    return make([&] { return Group::create(load(suite, package, secrets)); });
}

EchoGroup *echo_group_join(uint16_t suite, EchoView package, EchoView secrets, EchoView welcome) {
    return make([&] { return Group::join(load(suite, package, secrets), view(welcome)); });
}

EchoGroup *echo_group_restore(EchoView snapshot) {
    return make([&] { return Group::restore(view(snapshot)); });
}

void echo_group_free(EchoGroup *group) {
    delete group;
}

uint16_t echo_group_suite(const EchoGroup *group) {
    return uint16_t(group->group.suite());
}

uint64_t echo_group_epoch(const EchoGroup *group) {
    return group->group.epoch();
}

uint32_t echo_group_index(const EchoGroup *group) {
    return group->group.index();
}

bool echo_group_id(const EchoGroup *group, EchoBytes *id) {
    return attempt([&] { *id = give(group->group.id()); });
}

bool echo_group_members(const EchoGroup *group, void *context,
                        void (*visit)(void *, uint32_t, EchoView, EchoView)) {
    return attempt([&] {
        for (const auto &m : group->group.members())
            visit(context, m.index, {m.signingKey.data(), m.signingKey.size()},
                  {m.credential.data(), m.credential.size()});
    });
}

bool echo_group_snapshot(const EchoGroup *group, EchoBytes *snapshot) {
    return attempt([&] { *snapshot = give(group->group.snapshot()); });
}

bool echo_group_reader(const EchoGroup *group, EchoBytes *reader) {
    return attempt([&] { *reader = give(group->group.reader()); });
}

bool echo_group_sign(const EchoGroup *group, EchoView message, EchoBytes *signature) {
    return attempt([&] { *signature = give(group->group.sign(view(message))); });
}

bool echo_group_export(const EchoGroup *group, EchoView label, EchoBytes *secret) {
    return attempt([&] { *secret = give(group->group.exportSecret(text(label))); });
}

bool echo_group_open(const EchoGroup *group, uint32_t sender, EchoView label, EchoView key,
                     EchoView ciphertext, EchoBytes *plaintext) {
    return attempt([&] {
        const auto clear =
            group->group.openFrom(sender, text(label), {group->group.index(), copy(key), copy(ciphertext)});
        check(clear.has_value());
        *plaintext = give(*clear);
    });
}

bool echo_group_renew(const EchoGroup *group, EchoIdentity *identity) {
    return attempt([&] { *identity = give(group->group.renew()); });
}

bool echo_group_device(const EchoGroup *group, EchoView name, EchoIdentity *identity) {
    return attempt([&] { *identity = give(group->group.device(text(name))); });
}

EchoGroup *echo_group_commit(const EchoGroup *group, EchoView package, const uint32_t *remove, size_t removed,
                             EchoBytes *commit, EchoBytes *welcome) {
    return make([&] {
        check(remove || !removed);
        auto next = group->group;
        std::vector<Bytes> packages;
        if (package.size)
            packages.push_back(copy(package));
        const auto change = next.commit(packages, {remove, remove + removed});
        *commit = give(change.commit);
        *welcome = give(change.welcome);
        return next;
    });
}

EchoGroup *echo_group_protect(const EchoGroup *group, EchoView plaintext, EchoBytes *message) {
    return make([&] {
        auto next = group->group;
        *message = give(next.protect(view(plaintext)));
        return next;
    });
}

bool echo_group_message_epoch(const EchoGroup *group, EchoView message, uint64_t *epoch) {
    return attempt([&] { *epoch = group->group.messageEpoch(view(message)); });
}

bool echo_group_receive(const EchoGroup *group, EchoView message, uint32_t admin, EchoReceived *received) {
    return attempt([&] {
        auto next = group->group;
        const auto r = next.receive(view(message), admin, AtOnce);
        *received = give(r, r.kind != Received::Kind::Removed, next);
    });
}

bool echo_group_receive_late(const EchoGroup *group, EchoView reader, EchoView message,
                             EchoReceived *received) {
    return attempt([&] {
        const auto saved = view(reader);
        Secret past(saved.begin(), saved.end());
        auto r = group->group.receivePast(past, view(message), AtOnce);
        r.reader = std::move(past);
        *received = give(r, false, group->group);
    });
}

bool echo_group_kept_keys(const EchoGroup *group, void *context, void (*visit)(void *, uint64_t)) {
    return attempt([&] {
        for (const auto key : group->group.keptKeys())
            visit(context, key);
    });
}

EchoGroup *echo_group_forget(const EchoGroup *group, const uint64_t *keys, size_t count) {
    return make([&] {
        check(keys || !count);
        auto next = group->group;
        next.forget({keys, count});
        return next;
    });
}

namespace {
nostr::Event event(const nlohmann::json &e) {
    return {.createdAt = e.at("created_at"),
            .kind = e.at("kind"),
            .tags = e.at("tags"),
            .content = e.at("content")};
}
} // namespace

bool echo_nostr_sign(EchoView json, EchoBytes *result) {
    return attempt([&] {
        auto e = nlohmann::json::parse(text(json));
        auto signedEvent = event(e);
        nostr::sign(signedEvent);
        e["id"] = signedEvent.id;
        e["pubkey"] = signedEvent.pubkey;
        e["sig"] = signedEvent.sig;
        *result = give(view(e.dump()));
    });
}

bool echo_nostr_verify(EchoView json) {
    return attempt([&] {
        const auto e = nlohmann::json::parse(text(json));
        auto signedEvent = event(e);
        signedEvent.id = e.at("id");
        signedEvent.pubkey = e.at("pubkey");
        signedEvent.sig = e.at("sig");
        check(nostr::verify(signedEvent, std::time(nullptr)));
    });
}
