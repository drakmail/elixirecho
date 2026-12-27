#include "core/nostr.h"
#include "test.h"
#include <nlohmann/json.hpp>
#include <openssl/evp.h>
#include <openssl/hmac.h>
#include <secp256k1_schnorrsig.h>
#include <limits>

using namespace echo::core;
using nostr::Event;

namespace {
constexpr int64_t Now = 1800000000;
const std::string TagA(32, 'a'), TagB(32, 'b');

Event event(decltype(Event::tags) tags, std::string content = "text") {
    return {.createdAt = Now, .kind = 21445, .tags = std::move(tags), .content = std::move(content)};
}

// Signs events that the core refuses to sign, so only the tested check can reject them.
Event forged(Event e) {
    const Bytes key(32, 7), aux(32, 9);
    auto *ctx = secp256k1_context_create(SECP256K1_CONTEXT_NONE);
    secp256k1_keypair pair;
    secp256k1_xonly_pubkey pub;
    Bytes encoded(32), signature(64);
    CHECK(secp256k1_keypair_create(ctx, &pair, key.data()) &&
          secp256k1_keypair_xonly_pub(ctx, &pub, nullptr, &pair) &&
          secp256k1_xonly_pubkey_serialize(ctx, encoded.data(), &pub));
    e.pubkey = hex(encoded);
    const auto id =
        sha256(view(nlohmann::json::array({0, e.pubkey, e.createdAt, e.kind, e.tags, e.content}).dump()));
    CHECK(secp256k1_schnorrsig_sign32(ctx, signature.data(), id.data(), &pair, aux.data()));
    secp256k1_context_destroy(ctx);
    e.id = hex(id);
    e.sig = hex(signature);
    return e;
}

bool accepted(const Event &e) {
    return nostr::verify(forged(e), Now);
}
} // namespace

TEST(signedEvents) {
    auto a = event({{"h", TagA}, {"expiration", std::to_string(Now + 60)}},
                   "\"\\\n\t\x01 \xc3\xa9 \xf0\x9f\xa6\x8a");
    auto b = a;
    nostr::sign(a);
    nostr::sign(b);
    CHECK(a.pubkey != b.pubkey && a.sig != b.sig);
    CHECK(nostr::verify(a, Now) && nostr::verify(b, Now) && nostr::destination(a) == TagA);
    CHECK(forged(a).id != a.id && accepted(a));
    // The proof for a relay has no "h" and no expiration.
    CHECK(accepted(
        {.createdAt = Now, .kind = 22242, .tags = {{"relay", "wss://relay.invalid"}, {"challenge", "abc"}}}));
    CHECK(accepted(event({})));

    const auto changed = [&](auto change) {
        auto e = a;
        change(e);
        return !nostr::verify(e, Now);
    };
    CHECK(changed([](Event &e) { e.content += "!"; }));
    CHECK(changed([](Event &e) { ++e.createdAt; }));
    CHECK(changed([](Event &e) { ++e.kind; }));
    CHECK(changed([](Event &e) { e.tags[0][1] = TagB; }));
    CHECK(changed([](Event &e) { e.tags.pop_back(); }));
    CHECK(changed([&](Event &e) { e.pubkey = b.pubkey; }));
    CHECK(changed([&](Event &e) { e.sig = b.sig; }));
    CHECK(changed([&](Event &e) { e.id = b.id; }));
    for (auto field : {&Event::id, &Event::pubkey, &Event::sig}) {
        CHECK(changed([&](Event &e) { (e.*field).clear(); }));
        CHECK(changed([&](Event &e) { (e.*field).pop_back(); }));
        CHECK(changed([&](Event &e) { (e.*field) += "00"; }));
        CHECK(changed([&](Event &e) { (e.*field)[0] = 'G'; }));
        CHECK(changed([&](Event &e) { std::ranges::transform((e.*field), (e.*field).begin(), ::toupper); }));
        CHECK(changed([&](Event &e) { std::ranges::fill((e.*field), 'f'); }));
    }
}

TEST(eventLimits) {
    const auto rejected = [](const Event &e) {
        auto copy = e;
        REJECTS(nostr::sign(copy));
        return !accepted(e);
    };
    CHECK(accepted(event(decltype(Event::tags)(64, {"x"}))));
    CHECK(rejected(event(decltype(Event::tags)(65, {"x"}))));
    CHECK(accepted(event({std::vector<std::string>(32, "x")})));
    CHECK(rejected(event({std::vector<std::string>(33, "x")})));
    CHECK(rejected(event({{}})));
    CHECK(accepted(event({}, std::string(1000000, 'x'))));
    CHECK(rejected(event({}, std::string(1000001, 'x'))));
    auto negative = event({});
    negative.createdAt = -1;
    CHECK(rejected(negative));
    negative = event({});
    negative.kind = -1;
    CHECK(rejected(negative));
    // Not UTF-8, so it has no canonical form.
    auto broken = event({});
    nostr::sign(broken);
    broken.content = "\xff";
    CHECK(!nostr::verify(broken, Now));
    REJECTS(nostr::sign(broken));
}

TEST(expiration) {
    const auto expires = [](std::vector<std::string> tag) {
        return accepted(event({{"h", TagA}, std::move(tag)}));
    };
    const auto later = std::to_string(Now + 60);
    CHECK(expires({"expiration", later}) && expires({"expiration", std::to_string(Now)}));
    CHECK(expires({"expiration", std::to_string(std::numeric_limits<int64_t>::max())}));
    CHECK(!expires({"expiration"}));
    for (const auto &bad : {std::to_string(Now - 1), std::string(), std::string("abc"), std::string("-1"),
                            " " + later, later + " ", "+" + later, "0" + later, later + ".0", "0x" + later,
                            std::string("99999999999999999999")})
        CHECK(!expires({"expiration", bad}));
}

TEST(destinations) {
    const auto reject = [](decltype(Event::tags) tags) {
        const auto e = event(std::move(tags));
        return !accepted(e) && nostr::destination(e).empty();
    };
    CHECK(reject({{"h", TagA}, {"h", TagB}}));
    CHECK(reject({{"h", TagA}, {"h", TagA}}));
    CHECK(reject({{"h", TagA}, {"h", "invalid"}}));
    CHECK(reject({{"h", "not-hex"}}));
    CHECK(reject({{"h"}}));
    CHECK(reject({{"h", std::string(32, 'A')}}));
    CHECK(reject({{"h", TagA + "a"}}));
    CHECK(nostr::destination(event({})).empty() && nostr::destination(event({{}, {"h", TagB, "x"}})) == TagB);
}

TEST(markedKeys) {
    const Secret wake(32, 5);
    const auto marked = [&](const Event &e, std::string prefix) {
        // The key is 32 bytes in hex.
        for (size_t i = 0; i < e.pubkey.size(); i += 2)
            prefix += char(std::stoi(e.pubkey.substr(i, 2), nullptr, 16));
        unsigned char mac[32];
        unsigned size = 0;
        CHECK(HMAC(EVP_sha256(), wake.data(), int(wake.size()),
                   reinterpret_cast<const unsigned char *>(prefix.data()), prefix.size(), mac, &size));
        return mac[0] == 0 && mac[1] < 16;
    };
    for (const bool quiet : {false, true}) {
        auto e = event({{"h", TagA}});
        nostr::sign(e, nostr::Mark{wake, quiet});
        CHECK(nostr::verify(e, Now));
        CHECK(marked(e, quiet ? "echo/quiet/v1|" : "echo/wake/v1|"));
        CHECK(!marked(e, quiet ? "echo/wake/v1|" : "echo/quiet/v1|"));
    }
    auto e = event({});
    REJECTS(nostr::sign(e, nostr::Mark{Secret(31, 5), false}));
    REJECTS(nostr::sign(e, nostr::Mark{Secret(33, 5), false}));
}
