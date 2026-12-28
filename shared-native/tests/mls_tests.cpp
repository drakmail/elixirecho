#include "core/mls.h"
#include "core/snapshot.h"
#include "test.h"
#include <nlohmann/json.hpp>
#include <ctime>

using namespace echo::core;
using nlohmann::json;
using test::cut;
using test::flipped;
using test::longer;
using Kind = Received::Kind;

namespace {
constexpr Suite Suites[] = {Suite::Classic, Suite::PostQuantum};
constexpr Order AtOnce{.allowGap = true};

Identity person(Suite suite, std::string name) {
    return Identity::generate(suite, view(json{{"n", name}, {"d", "0123456789abcdef"}}.dump()));
}

std::string text(const Secret &s) {
    return {s.begin(), s.end()};
}

Bytes say(Group &group, std::string_view words) {
    return group.protect(view(words));
}

// Alice is the administrator with leaf 0.
struct Pair {
    Identity keys;
    Group alice, bob;

    explicit Pair(Suite suite)
        : keys(person(suite, "Bob")), alice(Group::create(person(suite, "Alice"))),
          bob(Group::join(keys, alice.commit({keys.package}).welcome)) {}
};

// Nothing may change when a message is refused.
template <class Action> bool unchanged(const Group &group, Action action) {
    const auto before = group.snapshot();
    action();
    return group.snapshot() == before;
}

mls::bytes_ns::bytes raw(View b) {
    return std::vector<uint8_t>(b.begin(), b.end());
}

Bytes wire(const mls::MLSMessage &message) {
    return mls::tls::marshal(message);
}
} // namespace

TEST(identities) {
    for (const auto suite : Suites) {
        const auto a = person(suite, "Alice"), b = person(suite, "Bob");
        const auto package = inspect(suite, a.package);
        CHECK(package.signingKey == a.signingKey);
        CHECK(json::parse(package.credential).at("n") == "Alice");
        const auto signature = a.sign(view("hello"));
        CHECK(verify(suite, a.signingKey, view("hello"), signature));
        CHECK(!verify(suite, b.signingKey, view("hello"), signature));
        CHECK(!verify(suite, a.signingKey, view("hallo"), signature));
        CHECK(!verify(suite, a.signingKey, view("hello"), flipped(signature, 5)));
        CHECK(!verify(suite, a.signingKey, view("hello"), {}));
        CHECK(!verify(suite, {}, view("hello"), signature));
        CHECK(!verify(suite, cut(a.signingKey, 10), view("hello"), signature));
        CHECK(!verify(suite, a.signingKey, view("hello"), longer(signature)));
        CHECK(!verify(Suite(1), a.signingKey, view("hello"), signature));

        const auto loaded = Identity::load(suite, a.package, a.privateKeys);
        CHECK(loaded.privateKeys == a.privateKeys && loaded.signingKey == a.signingKey);
        // Every private key must belong to the package.
        CHECK(a.privateKeys.size() == b.privateKeys.size());
        REJECTS(Identity::load(suite, b.package, a.privateKeys));
        for (const size_t at : {size_t(5), a.privateKeys.size() / 2, a.privateKeys.size() - 5}) {
            auto mixed = a.privateKeys;
            // The keys of both sides stay valid, but come from different people.
            for (size_t i = at; i < mixed.size(); ++i)
                mixed[i] = b.privateKeys[i];
            REJECTS(Identity::load(suite, a.package, mixed));
        }
        for (size_t n = 0; n < a.privateKeys.size(); ++n)
            REJECTS(Identity::load(suite, a.package, cut(a.privateKeys, n)));
        REJECTS(Identity::load(suite, a.package, longer(a.privateKeys)));
        REJECTS(Identity::load(suite, a.package, longer(a.privateKeys, 8192)));
        REJECTS(Identity::generate(suite, Bytes(16385, 'x')));
        CHECK(Identity::generate(suite, Bytes(16384, 'x')).package.size() < 65536);
        auto other = a;
        other.signingKey = b.signingKey;
        REJECTS(other.sign(view("hello")));
        REJECTS(Group::create(other));
    }
    REJECTS(Identity::generate(Suite(1), view("{}")));
}

// The web client keeps Ed25519 keys as PKCS #8.
TEST(keysOfTheWebClient) {
    const auto a = person(Suite::Classic, "Alice");
    mls::tls::istream in(raw(a.privateKeys));
    mls::HPKEPrivateKey init, leaf;
    mls::SignaturePrivateKey signer;
    in >> init >> leaf >> signer;
    CHECK(signer.data.size() == 32);
    const Bytes header{0x30, 0x2e, 2, 1, 0, 0x30, 5, 6, 3, 0x2b, 0x65, 0x70, 4, 0x22, 4, 0x20};
    auto der = header;
    der.insert(der.end(), signer.data.begin(), signer.data.end());
    signer.data = der;
    mls::tls::ostream out;
    out << init << leaf << signer;
    const auto loaded = Identity::load(Suite::Classic, a.package, out.bytes());
    CHECK(loaded.privateKeys == a.privateKeys);
}

TEST(packages) {
    for (const auto suite : Suites) {
        const auto other = suite == Suite::Classic ? Suite::PostQuantum : Suite::Classic;
        const auto good = person(suite, "Alice").package;
        auto group = Group::create(person(suite, "Bob"));
        const auto refused = [&](const Bytes &package) {
            REJECTS(inspect(suite, package));
            return unchanged(group, [&] { REJECTS(group.commit({package})); });
        };
        CHECK(refused({}));
        const size_t step = suite == Suite::Classic ? 1 : 97;
        for (size_t n = 1; n < good.size(); n += step)
            CHECK(refused(cut(good, n)));
        // One of the two signatures covers every byte.
        for (size_t at = 0; at < good.size(); at += 13 * step)
            CHECK(refused(flipped(good, at)));
        CHECK(refused(longer(good)));
        CHECK(refused(longer(good, 65536)));
        REJECTS(inspect(other, good));
        REJECTS(Group::create(person(other, "Bob")).commit({good}));
        // Another MLS message is not a package.
        CHECK(refused(group.protect(view("text"))));
    }
}

TEST(expiredPackages) {
    const auto cs = mls::CipherSuite{mls::CipherSuite::ID::EchoEd25519};
    const auto now = uint64_t(std::time(nullptr));
    const auto package = [&](uint64_t from, uint64_t to) {
        const auto init = mls::HPKEPrivateKey::generate(cs), leaf = mls::HPKEPrivateKey::generate(cs);
        const auto signer = mls::SignaturePrivateKey::generate(cs);
        const mls::LeafNode node{cs,
                                 leaf.public_key,
                                 signer.public_key,
                                 mls::Credential::basic(raw(view("{}"))),
                                 mls::Capabilities::create_default(),
                                 mls::Lifetime{from, to},
                                 {},
                                 signer};
        return wire(mls::MLSMessage(mls::KeyPackage{cs, init.public_key, node, {}, signer}));
    };
    CHECK(!inspect(Suite::Classic, package(now - 60, now + 60)).signingKey.empty());
    REJECTS(inspect(Suite::Classic, package(now - 60, now - 30)));
    REJECTS(inspect(Suite::Classic, package(now + 30, now + 60)));
}

TEST(conversation) {
    for (const auto suite : Suites) {
        Pair p(suite);
        auto &[keys, alice, bob] = p;
        CHECK(bob.index() == 1 && bob.epoch() == 1 && alice.epoch() == 1 && bob.id() == alice.id());
        CHECK(bob.suite() == suite && bob.id().size() == 16 && bob.signingKey() == keys.signingKey);
        CHECK(json::parse(bob.members().at(0).credential).at("n") == "Alice");
        CHECK(verify(suite, bob.signingKey(), view("x"), bob.sign(view("x"))));
        for (const auto &[label, size] : {std::pair{"oc/v1/nostr-tag", 16u}, std::pair{"oc/v1/ctl", 32u}}) {
            CHECK(bob.exportSecret(label) == alice.exportSecret(label));
            CHECK(bob.exportSecret(label).size() == size);
        }
        REJECTS(bob.exportSecret("oc/v1/other"));
        REJECTS(bob.exportSecret(""));

        const auto one = say(alice, "one"), two = say(alice, "two");
        CHECK(unchanged(bob, [&] { REJECTS(bob.receive(flipped(two, two.size() - 1), 0)); }));
        CHECK(text(bob.receive(two, 0).plaintext) == "two");
        bob = Group::restore(bob.snapshot());
        CHECK(text(bob.receive(one, 0).plaintext) == "one");
        // A message can be read once, and never by its sender.
        CHECK(unchanged(bob, [&] { REJECTS(bob.receive(one, 0)); }));
        CHECK(unchanged(alice, [&] { REJECTS(alice.receive(one, 0)); }));
        alice = Group::restore(alice.snapshot());
        CHECK(text(bob.receive(say(alice, "three"), 0).plaintext) == "three");
        CHECK(bob.receive(say(alice, ""), 0).plaintext.empty());

        const auto c = person(suite, "Chloe");
        const auto grow = alice.commit({c.package}, {}, view("aad"));
        auto result = bob.receive(grow.commit, 0);
        CHECK(result.kind == Kind::Commit && result.sender == 0 && !result.reader.empty());
        CHECK(std::ranges::equal(result.authenticatedData, view("aad")));
        auto chloe = Group::join(c, grow.welcome);
        CHECK(text(chloe.receive(say(bob, "hi"), 0).plaintext) == "hi");
        const auto rotate = alice.commit({});
        CHECK(rotate.welcome.empty());
        CHECK(bob.receive(rotate.commit, 0).kind == Kind::Commit);
        CHECK(chloe.receive(rotate.commit, 0).kind == Kind::Commit);
        chloe = Group::restore(chloe.snapshot());
        CHECK(text(chloe.receive(say(alice, "fresh"), 0).plaintext) == "fresh");

        const auto leave = alice.commit({}, {chloe.index()});
        CHECK(bob.receive(leave.commit, 0).kind == Kind::Commit && bob.members().size() == 2);
        CHECK(unchanged(chloe, [&] {
            const auto removed = chloe.receive(leave.commit, 0);
            CHECK(removed.kind == Kind::Removed && !removed.readmitted);
        }));
        CHECK(text(alice.receive(say(bob, "ok"), 0).plaintext) == "ok");
        CHECK(unchanged(alice, [&] { REJECTS(alice.commit({}, {77})); }));
    }
}

TEST(readmission) {
    for (const auto suite : Suites) {
        Pair p(suite);
        // The same signing key with a new package, after Bob lost the state.
        const auto again = p.bob.renew();
        CHECK(again.signingKey == p.keys.signingKey && again.package != p.keys.package);
        CHECK(inspect(suite, again.package).credential == inspect(suite, p.keys.package).credential);
        const auto change = p.alice.commit({again.package}, {p.bob.index()});
        const auto result = p.bob.receive(change.commit, 0);
        CHECK(result.kind == Kind::Removed && result.readmitted);
        auto bob = Group::join(again, change.welcome);
        CHECK(text(bob.receive(say(p.alice, "back"), 0).plaintext) == "back");
    }
}

TEST(onlyTheAdministratorCommits) {
    for (const auto suite : Suites) {
        Pair p(suite);
        auto usurper = p.bob;
        const auto commit = usurper.commit({}).commit;
        CHECK(unchanged(p.alice, [&] { REJECTS(p.alice.receive(commit, 0)); }));
        CHECK(p.alice.receive(commit, 1).kind == Kind::Commit);
    }
}

// No Echo client sends handshakes in the clear, so MLS++ builds these.
TEST(publicMessages) {
    for (const auto suite : Suites) {
        Pair p(suite);
        auto state = mls::EchoSnapshot::decode(raw(p.alice.snapshot()));
        const auto commit =
            wire(std::get<0>(state.commit(mls::random_bytes(32), mls::CommitOpts{}, {false, {}, 0})));
        auto next = mls::EchoSnapshot::decode(raw(p.alice.snapshot()));
        next = std::get<2>(next.commit(mls::random_bytes(32), mls::CommitOpts{}, {true, {}, 0}));
        const auto future =
            wire(std::get<0>(next.commit(mls::random_bytes(32), mls::CommitOpts{}, {false, {}, 0})));
        auto proposer = mls::EchoSnapshot::decode(raw(p.alice.snapshot()));
        const auto proposal =
            wire(proposer.update(mls::HPKEPrivateKey::generate(proposer.cipher_suite()), {}, {true, {}, 0}));
        CHECK(unchanged(p.bob, [&] {
            for (const auto &message : {commit, future}) {
                REJECTS(p.bob.messageEpoch(message));
                REJECTS(p.bob.receive(message, 0));
            }
            // Echo sends proposals only inside a commit.
            REJECTS(p.bob.receive(proposal, 0));
        }));
        CHECK(p.bob.receive(p.alice.commit({}).commit, 0).kind == Kind::Commit);
    }
}

TEST(damagedMessages) {
    for (const auto suite : Suites) {
        Pair p(suite);
        const auto c = person(suite, "Chloe");
        const auto message = say(p.alice, "text");
        const auto change = p.alice.commit({c.package});
        const auto size = [](const Bytes &b) {
            return std::max<size_t>(1, b.size() / 150);
        };
        CHECK(unchanged(p.bob, [&] {
            for (const auto &good : {message, change.commit}) {
                CHECK(p.bob.messageEpoch(good) == 1);
                for (size_t n = 0; n < good.size(); n += size(good)) {
                    REJECTS(p.bob.messageEpoch(cut(good, n)));
                    REJECTS(p.bob.receive(cut(good, n), 0));
                    REJECTS(p.bob.receive(flipped(good, n), 0));
                    REJECTS(p.bob.receive(flipped(good, n), 0, AtOnce));
                }
                REJECTS(p.bob.receive(longer(good), 0));
                REJECTS(p.bob.receive(longer(good, Group::MaxMessage), 0));
                // MLS 1.0 is 0x0001.
                REJECTS(p.bob.receive(flipped(good, 0), 0));
                REJECTS(p.bob.receive(flipped(good, 1), 0));
            }
            for (const auto &other : {change.welcome, c.package, Bytes{}, Bytes(100, 0), Bytes(100, 255)}) {
                REJECTS(p.bob.messageEpoch(other));
                REJECTS(p.bob.receive(other, 0));
            }
            // The same people in another group.
            Pair q(suite);
            REJECTS(p.bob.messageEpoch(say(q.alice, "text")));
            REJECTS(p.bob.receive(say(q.alice, "text"), 0));
        }));
        for (size_t n = 0; n < change.welcome.size(); n += size(change.welcome)) {
            REJECTS(Group::join(c, cut(change.welcome, n)));
            REJECTS(Group::join(c, flipped(change.welcome, n)));
        }
        REJECTS(Group::join(c, longer(change.welcome)));
        REJECTS(Group::join(c, change.commit));
        REJECTS(Group::join(person(suite, "Chloe"), change.welcome));
        const auto other = suite == Suite::Classic ? Suite::PostQuantum : Suite::Classic;
        REJECTS(Group::join(person(other, "Chloe"), change.welcome));
        CHECK(p.bob.receive(message, 0).kind == Kind::Message);
        CHECK(p.bob.receive(change.commit, 0).kind == Kind::Commit);
        CHECK(Group::join(c, change.welcome).snapshot().size() > 0);
    }
}

// A group commit can be much larger than what a relay accepts. It travels as a file of up to 4 MB.
TEST(largeCommits) {
    Pair p(Suite::PostQuantum);
    std::vector<Bytes> packages;
    for (size_t size = 0; size <= 1024 * 1024; size += packages.back().size())
        packages.push_back(person(Suite::PostQuantum, std::to_string(packages.size())).package);
    const auto commit = p.alice.commit(packages).commit;
    CHECK(commit.size() > 1024 * 1024 && commit.size() < Group::MaxMessage);
    CHECK(p.bob.receive(commit, 0).kind == Kind::Commit);
    CHECK(p.bob.members().size() == packages.size() + 2);
}

TEST(missingMessages) {
    Pair p(Suite::Classic);
    std::vector<Bytes> sent;
    for (int i = 0; i < 230; ++i)
        sent.push_back(say(p.alice, std::to_string(i)));
    const auto waits = [&](size_t i, Order order = {}) {
        Received result;
        CHECK(unchanged(p.bob, [&] { result = p.bob.receive(sent[i], 0, order); }));
        return result.kind == Kind::Waiting && result.generation == i;
    };
    const auto reads = [&](size_t i, Order order, bool skipped = false) {
        const auto result = p.bob.receive(sent[i], 0, order);
        return result.kind == Kind::Message && text(result.plaintext) == std::to_string(i) &&
               result.skipped == skipped;
    };
    CHECK(waits(1, {.ordered = true}) && waits(11) && waits(200) && waits(201));
    CHECK(reads(0, {.ordered = true}) && reads(1, {.ordered = true}));
    // A short gap keeps all keys.
    CHECK(reads(5, {}) && reads(3, {}) && reads(2, {}));
    // Message 4 is still missing, and its key is kept until message 14.
    CHECK(waits(15) && reads(14, {}) && waits(15) && reads(4, {}) && reads(15, {}));
    // Only a genuine message may wait. One that already waits is not checked again.
    const auto forged = flipped(sent[40], sent[40].size() - 1);
    CHECK(unchanged(p.bob, [&] { REJECTS(p.bob.receive(forged, 0)); }));
    CHECK(p.bob.receive(forged, 0, {.held = true}).kind == Kind::Waiting);
    // Generation 217 is 201 ahead, more than the ratchet allows.
    CHECK(unchanged(p.bob, [&] {
        CHECK(p.bob.receive(sent[217], 0, AtOnce).kind == Kind::Unreadable);
        CHECK(p.bob.receive(sent[217], 0).kind == Kind::Waiting);
    }));
    CHECK(reads(216, AtOnce, true));
    CHECK(unchanged(p.bob, [&] { REJECTS(p.bob.receive(sent[16], 0, AtOnce)); }));
    // The keys of the last eleven messages stay.
    CHECK(waits(217) && reads(217, AtOnce, true) && reads(207, {}));
    REJECTS(p.bob.receive(sent[206], 0));
}

TEST(forgottenKeys) {
    for (const auto suite : Suites) {
        Pair p(suite);
        const auto one = say(p.alice, "1"), two = say(p.alice, "2"), three = say(p.alice, "3"),
                   four = say(p.alice, "4");
        CHECK(p.bob.keptKeys().empty());
        p.bob.receive(three, 0);
        const auto kept = p.bob.keptKeys();
        CHECK(kept.size() == 2);
        CHECK(unchanged(p.bob, [&] {
            p.bob.forget({});
            p.bob.forget(std::vector<uint64_t>{kept[0] + 100, kept[0] ^ 1ULL << 63, ~0ULL});
        }));
        auto copy = p.bob;
        p.bob.forget(std::span(kept).first(1));
        p.bob = Group::restore(p.bob.snapshot());
        CHECK(p.bob.keptKeys() == std::vector{kept[1]});
        CHECK(unchanged(p.bob, [&] { REJECTS(p.bob.receive(one, 0, AtOnce)); }));
        CHECK(text(p.bob.receive(two, 0).plaintext) == "2" && p.bob.keptKeys().empty());
        CHECK(text(p.bob.receive(four, 0).plaintext) == "4");
        CHECK(text(copy.receive(one, 0).plaintext) == "1");
    }
}

TEST(lateMessages) {
    for (const auto suite : Suites) {
        Pair p(suite);
        const auto c = person(suite, "Chloe");
        const auto grow = p.alice.commit({c.package});
        CHECK(p.bob.receive(grow.commit, 0).kind == Kind::Commit);
        auto chloe = Group::join(c, grow.welcome);
        const auto one = say(p.bob, "one"), two = say(p.bob, "two"), lost = say(chloe, "lost");
        auto reader = p.alice.reader();
        const auto leave = p.alice.commit({}, {chloe.index()});
        auto beforeCommit = p.bob.reader();
        auto afterCommit = p.bob.receive(leave.commit, 0).reader;

        const auto original = reader;
        const auto second = p.alice.receivePast(reader, two);
        CHECK(second.kind == Kind::Message && second.sender == 1 && text(second.plaintext) == "two");
        CHECK(reader != original);
        CHECK(p.alice.receivePast(reader, one, {.ordered = true}).kind == Kind::Message);
        const auto read = reader;
        REJECTS(p.alice.receivePast(reader, one));
        // Chloe is not a member any more.
        REJECTS(p.alice.receivePast(reader, lost));
        REJECTS(p.alice.receivePast(reader, say(p.bob, "current")));
        REJECTS(p.alice.receivePast(reader, flipped(two, two.size() - 1)));
        for (const size_t n : {size_t(0), size_t(10), reader.size() - 1}) {
            auto damaged = cut(reader, n);
            REJECTS(p.alice.receivePast(damaged, two));
        }
        CHECK(reader == read);
        auto current = p.alice.reader();
        REJECTS(p.alice.receivePast(current, one));
        // A reader has neither the keys to send nor those of the next epoch.
        REJECTS(Group::restore(reader));

        // Late commits cannot change anything.
        const auto obsolete = p.bob.receivePast(beforeCommit, leave.commit);
        CHECK(obsolete.kind == Kind::Obsolete && obsolete.sender == 0);
        REJECTS(p.bob.receivePast(afterCommit, leave.commit));
        // Own messages come back from relays.
        REJECTS(p.bob.receivePast(beforeCommit, one));
    }
}

TEST(boxes) {
    for (const auto suite : Suites) {
        Pair p(suite);
        const auto c = person(suite, "Chloe");
        const auto grow = p.alice.commit({c.package});
        p.bob.receive(grow.commit, 0);
        const auto chloe = Group::join(c, grow.welcome);
        const auto box = p.alice.sealFor(1, "dm-invite", view("secret"));
        const auto open = [&](const Group &group, uint32_t sender, std::string_view label, const Box &b) {
            const auto clear = group.openFrom(sender, label, b);
            return clear && text(*clear) == "secret";
        };
        CHECK(open(p.bob, 0, "dm-invite", box));
        CHECK(!open(p.bob, 0, "post-report", box) && !open(p.bob, 0, "other", box));
        CHECK(!open(p.bob, 2, "dm-invite", box) && !open(p.bob, 99, "dm-invite", box));
        CHECK(!open(chloe, 0, "dm-invite", box));
        auto changed = box;
        changed.recipient = 2;
        CHECK(!open(p.bob, 0, "dm-invite", changed) && !open(chloe, 0, "dm-invite", changed));
        const auto broken = [&](Bytes key, Bytes ciphertext) {
            return !p.bob.openFrom(0, "dm-invite", {1, std::move(key), std::move(ciphertext)});
        };
        CHECK(broken(flipped(box.key, 3), box.ciphertext) && broken(box.key, flipped(box.ciphertext, 0)));
        CHECK(broken(cut(box.key, 1119), box.ciphertext) && broken(longer(box.key), box.ciphertext));
        CHECK(broken({}, box.ciphertext) && broken(box.key, {}) && broken(box.key, cut(box.ciphertext, 16)));
        CHECK(broken(box.key, longer(box.ciphertext)) && broken(box.key, Bytes(2250)) &&
              broken(box.key, Bytes(1 << 20)));

        const Bytes largest(2199, 'x');
        const auto big = p.alice.sealFor(1, "post-report", largest);
        CHECK(std::ranges::equal(*p.bob.openFrom(0, "post-report", big), largest));
        REJECTS(p.alice.sealFor(1, "dm-invite", Bytes(2200, 'x')));
        REJECTS(p.alice.sealFor(1, "dm-invite", {}));
        REJECTS(p.alice.sealFor(1, "other", view("secret")));
        REJECTS(p.alice.sealFor(3, "dm-invite", view("secret")));
        REJECTS(p.alice.sealFor(1000, "dm-invite", view("secret")));
    }
}

TEST(devices) {
    for (const auto suite : Suites) {
        Pair p(suite);
        const auto phone = p.alice.device("Phone \"1\"");
        const auto package = inspect(suite, phone.package);
        const auto credential = json::parse(package.credential);
        const auto &owner = p.alice.signingKey();
        CHECK(credential.size() == 5 && credential.at("n") == "Alice" &&
              credential.at("dv") == "Phone \"1\"");
        CHECK(credential.at("d").get<std::string>().size() == 16 && credential.at("d") != "0123456789abcdef");
        CHECK(credential.at("o") == (suite == Suite::PostQuantum ? hex(sha256(owner)) : hex(owner)));
        const auto signedText = "oc/v1/device|" + hex(p.alice.id()) + "|" + hex(phone.signingKey);
        CHECK(verify(suite, owner, view(signedText), unbase64(credential.at("c").get<std::string>())));
        const auto change = p.alice.commit({phone.package});
        // A device cannot add more devices.
        REJECTS(Group::join(phone, change.welcome).device("Tablet"));
        REJECTS(Group::create(Identity::generate(suite, view(R"({"n":"Bot","b":{}})"))).device("Phone"));
        REJECTS(Group::create(Identity::generate(suite, view("[]"))).device("Phone"));
        REJECTS(Group::create(Identity::generate(suite, view("not JSON"))).device("Phone"));
    }
}

TEST(damagedSnapshots) {
    for (const auto suite : Suites) {
        Pair p(suite);
        CHECK(p.bob.receive(say(p.alice, "text"), 0).kind == Kind::Message);
        const auto good = p.bob.snapshot();
        CHECK(Group::restore(good).snapshot() == good);
        const size_t step = suite == Suite::Classic ? 1 : 37;
        for (size_t n = 0; n < good.size(); n += step)
            REJECTS(Group::restore(cut(good, n)));
        REJECTS(Group::restore(longer(good)));
        // The version and the suite are the first four bytes.
        for (const size_t at : {0, 1, 2, 3})
            REJECTS(Group::restore(flipped(good, at)));
        // A damaged file must not crash the client. What it reads then does not matter here.
        for (size_t at = 4; at < good.size(); at += 7 * step)
            try {
                Group::restore(flipped(good, at)).members();
            } catch (const std::exception &) {
            }
    }
}
