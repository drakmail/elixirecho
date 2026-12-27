#include <QDateTime>
#include <QtTest>
#include "protocol/mls.h"
#include "protocol/attachment.h"
#include "protocol/nostr.h"
#include "protocol/handshake.h"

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

    // The checks themselves are tested in shared-native. These tests cover the types of Qt.
    void events() {
        const auto tag = QString(32, 'a');
        const auto packet = nostr::packet(tag, "text");
        QVERIFY(nostr::verify(packet));
        QCOMPARE(nostr::destination(packet), tag);
        QCOMPARE(packet["tags"].toArray().last().toArray().first().toString(), "expiration");
        QVERIFY(!nostr::verify(nostr::packet(tag, "text", nostr::Stored, -1)));
        QVERIFY(nostr::verify(nostr::packet(tag, "text", nostr::Ephemeral, -1)));
        QVERIFY_THROWS_EXCEPTION(std::exception, nostr::packet("tag", "text"));
        QVERIFY_THROWS_EXCEPTION(std::exception, nostr::packet(tag, "text", 1));
        QVERIFY(nostr::verify(nostr::sign(nostr::Ephemeral, {}, "\"é\n\U0001F98A\"")));

        for (const auto &field : {"id", "pubkey", "sig", "created_at", "kind", "tags", "content"})
            for (const auto &value :
                 {QJsonValue(), QJsonValue(-1), QJsonValue("x"), QJsonValue(QJsonArray{1})}) {
                auto changed = packet;
                changed[field] = value;
                QVERIFY(!nostr::verify(changed));
                changed.remove(field);
                QVERIFY(!nostr::verify(changed));
            }
        for (const auto &tags : {QJsonArray{"h"}, QJsonArray{QJsonArray{"h", 42}}}) {
            QVERIFY_THROWS_EXCEPTION(std::exception, nostr::sign(nostr::Ephemeral, tags, {}));
            QCOMPARE(nostr::destination({{"tags", tags}}), QString{});
        }
        const auto wrong = nostr::sign(nostr::Ephemeral, {QJsonArray{"h", "tag"}}, {});
        QVERIFY(!nostr::verify(wrong));
        QCOMPARE(nostr::destination(wrong), QString{});
    }

    void groups_data() {
        QTest::addColumn<int>("code");
        QTest::addRow("ml-dsa-65") << int(Suite::PostQuantum);
        QTest::addRow("ed25519") << int(Suite::Classic);
    }

    void groups() {
        QFETCH(int, code);
        const auto suite = static_cast<Suite>(code);
        const auto a = Identity::generate(suite, {{"n", "Alice"}});
        const auto b = Identity::generate(suite, {{"n", "Bob"}});
        QCOMPARE(Identity::validate(suite, a.package), a.signingKey);
        QCOMPARE(QJsonDocument::fromJson(Identity::credential(suite, a.package))["n"].toString(), "Alice");
        QVERIFY(verifySignature(suite, a.signingKey, "hello", a.sign("hello")));
        QVERIFY(!verifySignature(suite, b.signingKey, "hello", a.sign("hello")));

        // Keys from another device can be cut anywhere.
        for (qsizetype n = 0; n < a.privateKeys.size(); ++n)
            QVERIFY_THROWS_EXCEPTION(std::exception,
                                     Identity::fromDevice(a.package.mid(4), a.privateKeys.first(n)));
        QVERIFY_THROWS_EXCEPTION(std::exception, Identity::fromDevice({}, a.privateKeys));
        const auto same = Identity::fromDevice(a.package.mid(4), a.privateKeys);
        QCOMPARE(same.package, a.package);
        QCOMPARE(same.privateKeys, a.privateKeys);
        QCOMPARE(same.signingKey, a.signingKey);
        QCOMPARE(same.suite, suite);

        auto alice = MlsGroup::create(a);
        const auto add = alice.commit({b.package});
        auto bob = MlsGroup::join(b, add.welcome);
        QCOMPARE(bob.suite(), suite);
        QCOMPARE(bob.members().first().credential["n"].toString(), "Alice");
        QCOMPARE(bob.messageEpoch(alice.protect("one")), bob.epoch());
        const auto two = bob.receive(alice.protect("two"));
        QVERIFY(!two.isCommit && !two.removed);
        QCOMPARE(two.plaintext, QByteArray("two"));

        // This client reads a message at once, whatever is missing. The ratchet allows 200.
        for (int i = 0; i < 200; ++i)
            alice.protect("missing");
        QCOMPARE(bob.receive(alice.protect("far")).plaintext, QByteArray("far"));
        for (int i = 0; i < 201; ++i)
            alice.protect("missing");
        QVERIFY_THROWS_EXCEPTION(std::exception, bob.receive(alice.protect("too far")));

        auto box = bob.sealFor(0, "dm-invite", {{"inv", "text"}});
        QCOMPARE(alice.openFrom(1, "dm-invite", box), QJsonObject({{"inv", "text"}}));
        QCOMPARE(alice.openFrom(1, "post-report", box), QJsonObject{});
        QCOMPARE(bob.openFrom(1, "dm-invite", box), QJsonObject{});
        for (const auto &field : {"l", "e", "c"}) {
            auto changed = box;
            changed[field] = "~";
            QCOMPARE(alice.openFrom(1, "dm-invite", changed), QJsonObject{});
            changed.remove(field);
            QCOMPARE(alice.openFrom(1, "dm-invite", changed), QJsonObject{});
        }
        QVERIFY_THROWS_EXCEPTION(std::exception, bob.sealFor(0, "dm-invite", {}));

        const auto late = bob.protect("late");
        auto reader = alice.readerSnapshot();
        const auto before = reader;
        const auto rotation = alice.commit({}, {}, "data");
        const auto r = bob.receive(rotation.commit);
        QVERIFY(r.isCommit && !r.removed);
        QCOMPARE(r.authenticatedData, QByteArray("data"));
        QCOMPARE(alice.readDelayed(reader, late).plaintext, QByteArray("late"));
        QVERIFY(reader != before);
        QVERIFY_THROWS_EXCEPTION(std::exception, alice.readDelayed(reader, late));

        const auto phone = alice.device("Phone");
        QCOMPARE(QJsonDocument::fromJson(Identity::credential(suite, phone.package))["dv"].toString(),
                 "Phone");
        QVERIFY_THROWS_EXCEPTION(std::exception, alice.device({}));
        const auto again = bob.renew();
        QCOMPARE(again.signingKey, b.signingKey);
        const auto removed = bob.receive(alice.commit({again.package}, {1}).commit);
        QVERIFY(removed.isCommit && removed.removed && removed.readmitted);
        QCOMPARE(MlsGroup::restore(bob.snapshot()).snapshot(), bob.snapshot());
    }
};

QTEST_GUILESS_MAIN(ProtocolTests)
#include "protocol_tests.moc"
