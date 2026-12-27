#include <QDateTime>
#include <QtTest>
#include "protocol/mls.h"
#include "protocol/attachment.h"
#include "protocol/nostr.h"
#include "protocol/handshake.h"
#include "core/snapshot.h"

using namespace echo;

class ProtocolTests : public QObject {
    Q_OBJECT
private slots:

    void attachments() {
        auto file = attachment::pack("test contents", {{"name", "hello.txt"}});
        const auto digest = file.info["x"].toString();
        const auto auth = attachment::authorization(digest);
        QVERIFY(auth.startsWith("Nostr "));
        const auto signedEvent = QJsonDocument::fromJson(QByteArray::fromBase64(auth.mid(6))).object();
        QVERIFY(nostr::verify(signedEvent));
        QCOMPARE(signedEvent["kind"].toInt(), 24242);
        QCOMPARE(attachment::unpack(file.info, file.data), "test contents");
        file.info["urls"] = QJsonArray{"https://nostr.download.invalid/" + digest,
                                       "https://example.org/collect", "http://127.0.0.1/"};
        QCOMPARE(attachment::sources(file.info), QStringList({"https://nostr.download/" + digest,
                                                              "https://blossom.yakihonne.com/" + digest}));
        file.data[0] ^= 1;
        QVERIFY_THROWS_EXCEPTION(std::invalid_argument, attachment::unpack(file.info, file.data));
        file.info["x"] = shaHex(file.data);
        QVERIFY_THROWS_EXCEPTION(std::runtime_error, attachment::unpack(file.info, file.data));
    }

    void nostrValidation() {
        const auto now = QDateTime::currentSecsSinceEpoch();
        const auto tagA = QString(32, 'a');
        const auto tagB = QString(32, 'b');

        const auto valid = nostr::sign(
            nostr::Ephemeral,
            QJsonArray{QJsonArray{"h", tagA}, QJsonArray{"expiration", QString::number(now + 60)}}, "ok");
        QVERIFY(nostr::verify(valid));
        QCOMPARE(nostr::destination(valid), tagA);

        const auto expired = nostr::sign(
            nostr::Ephemeral,
            QJsonArray{QJsonArray{"h", tagA}, QJsonArray{"expiration", QString::number(now - 1)}}, "old");
        QVERIFY(!nostr::verify(expired));

        for (const auto &bad : {QJsonArray{"expiration"},
                                QJsonArray{"expiration", "abc"},
                                QJsonArray{"expiration", "-1"},
                                QJsonArray{"expiration", " " + QString::number(now + 60)},
                                QJsonArray{"expiration", "+" + QString::number(now + 60)}}) {
            const auto event = nostr::sign(nostr::Ephemeral, QJsonArray{QJsonArray{"h", tagA}, bad}, "bad");
            QVERIFY(!nostr::verify(event));
        }

        const auto twoH =
            nostr::sign(nostr::Ephemeral, QJsonArray{QJsonArray{"h", tagA}, QJsonArray{"h", tagB}}, "dup");
        QVERIFY(!nostr::verify(twoH));
        QCOMPARE(nostr::destination(twoH), QString{});

        const auto mixedH = nostr::sign(
            nostr::Ephemeral, QJsonArray{QJsonArray{"h", tagA}, QJsonArray{"h", "invalid"}}, "mixed");
        QVERIFY(!nostr::verify(mixedH));
        QCOMPARE(nostr::destination(mixedH), QString{});

        const auto badH = nostr::sign(nostr::Ephemeral, QJsonArray{QJsonArray{"h", "not-hex"}}, "bad-h");
        QVERIFY(!nostr::verify(badH));
        QCOMPARE(nostr::destination(badH), QString{});

        const auto emptyH = nostr::sign(nostr::Ephemeral, QJsonArray{QJsonArray{"h"}}, "empty-h");
        QVERIFY(!nostr::verify(emptyH));
        QCOMPARE(nostr::destination(emptyH), QString{});

        QJsonArray tooMany;
        for (int i = 0; i < 65; ++i)
            tooMany.append(QJsonArray{"x", QString::number(i)});
        QVERIFY(!nostr::verify(nostr::sign(nostr::Ephemeral, tooMany, "many")));

        QJsonArray emptyTagTags;
        emptyTagTags.append(QJsonArray{});
        QVERIFY(!nostr::verify(nostr::sign(nostr::Ephemeral, emptyTagTags, "empty")));

        QJsonArray longTag{"x"};
        for (int i = 0; i < 32; ++i)
            longTag.append("v");
        QJsonArray longTagTags;
        longTagTags.append(longTag);
        QVERIFY(!nostr::verify(nostr::sign(nostr::Ephemeral, longTagTags, "long")));

        QJsonArray nonStrTags;
        nonStrTags.append(QJsonArray{"x", 42});
        QVERIFY(!nostr::verify(nostr::sign(nostr::Ephemeral, nonStrTags, "non-str")));

        // Kind 22242 NIP-42 auth events have no "h" or "expiration" tag.
        const auto auth = nostr::sign(
            22242, QJsonArray{QJsonArray{"relay", "wss://relay.invalid"}, QJsonArray{"challenge", "abc"}},
            {});
        QVERIFY(nostr::verify(auth));
    }

    void nativeMls_data() {
        QTest::addColumn<int>("code");
        QTest::addRow("ml-dsa-65") << int(Suite::PostQuantum);
        QTest::addRow("ed25519") << int(Suite::Classic);
    }

    void nativeMls() {
        QFETCH(int, code);
        const auto suite = static_cast<Suite>(code);
        const auto a = Identity::generate(suite, {{"n", "Alice"}});
        const auto b = Identity::generate(suite, {{"n", "Bob"}});
        const auto c = Identity::generate(suite, {{"n", "Chloe"}});
        QCOMPARE(Identity::validate(suite, a.package), a.signingKey);
        QVERIFY(verifySignature(suite, a.signingKey, "hello", a.sign("hello")));
        QVERIFY(!verifySignature(suite, b.signingKey, "hello", a.sign("hello")));

        // Keys from another device can be cut anywhere.
        for (qsizetype n = 0; n < a.privateKeys.size(); ++n)
            QVERIFY_THROWS_EXCEPTION(std::exception,
                                     Identity::fromDevice(a.package.mid(4), a.privateKeys.first(n)));
        QCOMPARE(Identity::fromDevice(a.package.mid(4), a.privateKeys).signingKey, a.signingKey);

        auto alice = MlsGroup::create(a);
        const auto add = alice.commit({b.package});
        auto bob = MlsGroup::join(b, add.welcome);
        QCOMPARE(bob.index(), 1u);
        QCOMPARE(bob.epoch(), alice.epoch());
        QCOMPARE(bob.id(), alice.id());
        QCOMPARE(bob.members().first().credential["n"].toString(), "Alice");
        QCOMPARE(bob.exportSecret("oc/v1/nostr-tag", 16), alice.exportSecret("oc/v1/nostr-tag", 16));
        const auto one = alice.protect("one");
        const auto two = alice.protect("two");
        auto damaged = two;
        damaged[damaged.size() - 1] ^= 1;
        QVERIFY_THROWS_EXCEPTION(std::exception, bob.receive(damaged));
        QCOMPARE(bob.receive(two).plaintext, QByteArray("two"));
        bob = MlsGroup::restore(bob.snapshot());
        QCOMPARE(bob.receive(one).plaintext, QByteArray("one"));
        QVERIFY_THROWS_EXCEPTION(std::exception, bob.receive(one));
        alice = MlsGroup::restore(alice.snapshot());
        QCOMPARE(bob.receive(alice.protect("three")).plaintext, QByteArray("three"));
        const auto grow = alice.commit({c.package});
        QVERIFY(bob.receive(grow.commit).isCommit);
        auto chloe = MlsGroup::join(c, grow.welcome);
        QCOMPARE(chloe.receive(bob.protect("hi")).plaintext, QByteArray("hi"));
        auto rotate = alice.commit({});
        QVERIFY(bob.receive(rotate.commit).isCommit);
        QVERIFY(chloe.receive(rotate.commit).isCommit);
        chloe = MlsGroup::restore(chloe.snapshot());
        QCOMPARE(chloe.receive(alice.protect("fresh")).plaintext, QByteArray("fresh"));
        auto leave = alice.commit({}, {chloe.index()});
        QVERIFY(bob.receive(leave.commit).isCommit);
        QCOMPARE(bob.members().size(), 2);
        QCOMPARE(alice.receive(bob.protect("ok")).plaintext, QByteArray("ok"));
    }

    void publicCommit_data() { nativeMls_data(); }

    // No Echo client sends handshakes in the clear, so MLS++ builds this one.
    void publicCommit() {
        QFETCH(int, code);
        const auto suite = static_cast<Suite>(code);
        const auto b = Identity::generate(suite, {{"n", "Bob"}});
        auto alice = MlsGroup::create(Identity::generate(suite, {{"n", "Alice"}}));
        auto bob = MlsGroup::join(b, alice.commit({b.package}).welcome);
        const auto snapshot = alice.snapshot();
        auto state = mls::EchoSnapshot::decode(std::vector<uint8_t>(snapshot.begin(), snapshot.end()));
        const auto commit =
            std::get<0>(state.commit(mls::random_bytes(32), mls::CommitOpts{}, {false, {}, 0}));
        const std::vector<uint8_t> wire = mls::tls::marshal(commit);
        const QByteArray packet(reinterpret_cast<const char *>(wire.data()), qsizetype(wire.size()));
        const auto epoch = bob.epoch();
        QVERIFY_THROWS_EXCEPTION(std::exception, bob.receive(packet));
        QCOMPARE(bob.epoch(), epoch);
        QVERIFY(bob.receive(alice.commit({}).commit).isCommit);
    }
};

QTEST_GUILESS_MAIN(ProtocolTests)
#include "protocol_tests.moc"
