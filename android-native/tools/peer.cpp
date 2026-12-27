// Local, in-memory EchoLinux participant. The test driver forwards the actual
// signed relay events between this process and the Kotlin implementation.
#include "application/account.h"
#include "application/commands.h"
#include "protocol/attachment.h"
#include "protocol/crypto.h"
#include "protocol/handshake.h"
#include "protocol/nostr.h"
#include "protocol/snapshot.h"
#include <QCoreApplication>
#include <QDateTime>
#include <QJsonDocument>
#include <iostream>
using namespace echo;

int main(int argc, char **argv) {
    QCoreApplication app(argc, argv);
    Account a;
    a.name = "EchoLinux";
    QString chat;
    QString device;
    std::string line;
    while (std::getline(std::cin, line)) {
        try {
            const auto request = QJsonDocument::fromJson(QByteArray::fromStdString(line)).object();
            const auto op = request["op"].toString();
            QJsonObject reply;
            if (op == "invite") {
                a.preferences["pq"] = request["pq"].toBool(true);
                chat = a.invite({}, request["text"].toString());
                reply["link"] = a.offers.first().invite.url();
            } else if (op == "group") {
                chat = a.createGroup("Наша группа", {});
                reply["link"] = a.groupInvite(chat, false);
            } else if (op == "inspect") {
                a.inspect(request["link"].toString());
            } else if (op == "accept") {
                chat = a.accept({});
            } else if (op == "receive") {
                reply["accepted"] = a.incoming(request["event"].toObject());
            } else if (op == "send") {
                a.send(chat, request["text"].toString());
            } else if (op == "reload") {
                a = Account::load(a.serialize());
            } else if (op == "maintain") {
                a.maintain(QDateTime::currentMSecsSinceEpoch() + request["after"].toInteger());
            } else if (op == "link") {
                device = a.linkDevice("Linux", request["link"].toString());
                reply["code"] = a.devices[device].channel.code();
            } else if (op == "confirm") {
                a.confirmDevice(device, true);
                auto &jobs = a.devices[device].jobs;
                if (!jobs.isEmpty()) {
                    auto key = jobs.keys().first();
                    auto data = jobs.value(key).toObject()["put"].toObject();
                    auto packed = attachment::pack(json(data), {});
                    reply["cipher"] = to64(packed.data);
                    a.completeJob(device, key, packed.info);
                }
            } else if (op == "unpack") {
                reply["clear"] =
                    to64(attachment::unpack(request["file"].toObject(), from64(request["data"])));
            } else if (op == "remove") {
                for (const auto &p : a.chats[chat].roster.people()) {
                    if (!p.toObject()["mine"].toBool()) {
                        a.removeMember(chat, p.toObject()["person"].toString());
                        break;
                    }
                }
            } else if (op == "tor") {
                a.preferences["torOnly"] = true;
            } else if (op == "perform") {
                auto params = request["input"].toObject();
                if (!params.contains("chat") && !chat.isEmpty())
                    params["chat"] = chat;
                reply["result"] = perform(a, request["action"].toString(), params);
            } else if (op == "payload") {
                a.sendPayload(chat, request["payload"].toObject());
            } else if (op == "rawPayload") {
                auto &c = a.chats[chat];
                auto p = request["payload"].toObject();
                if (!p.contains("id"))
                    p["id"] = Account::randomId();
                if (!p.contains("ts"))
                    p["ts"] = Account::now();
                auto ev = nostr::packet(c.tag, c.mls->protect(json(p)).toBase64());
                a.outbox.append(QJsonObject{{"chat", c.id}, {"net", a.usesTor() ? "tor" : "direct"}, {"event", ev}});
            } else if (op == "publicCommit") {
                // No Echo client sends this, so MLS++ builds it from the given state.
                const auto snapshot = from64(request["snapshot"]);
                auto state =
                    mls::EchoSnapshot::decode(std::vector<uint8_t>(snapshot.begin(), snapshot.end()));
                const auto commit =
                    std::get<0>(state.commit(mls::random_bytes(32), mls::CommitOpts{}, {false, {}, 0}));
                const std::vector<uint8_t> wire = mls::tls::marshal(commit);
                reply["body"] =
                    to64(QByteArray(reinterpret_cast<const char *>(wire.data()), qsizetype(wire.size())));
            } else if (op == "botInvite") {
                const auto suite = request["pq"].toBool(true) ? Suite::PostQuantum : Suite::Classic;
                QJsonObject cred{{"n", request["name"].toString("HelperBot")},
                                 {"d", Account::randomId()},
                                 {"b", request["bot"].toObject()}};
                auto keys = Identity::generate(suite, cred);
                auto inv = newInvitation(cred["n"].toString(), keys.signingKey, suite);
                inv.bot = true;
                Conversation conv;
                conv.id = Account::randomId();
                conv.created = Account::now();
                conv.name = cred["n"].toString();
                conv.group = false;
                conv.viaTor = a.usesTor();
                auto &c = a.chats.insert(conv.id, conv).value();
                chat = c.id;
                Offer o;
                o.keys = keys;
                o.invite = inv;
                o.outgoing = true;
                o.chat = c.id;
                o.created = Account::now();
                QJsonObject h{{"n", inv.name}, {"b", request["bot"].toObject()}};
                const auto encoded = json(h);
                const auto sig = keys.sign("oc/v1/hello|" + crypto::tag(inv.secret, "hello").toLatin1() + "|" + encoded);
                const auto env = crypto::seal(
                    inv.secret, "hello",
                    {{"h", QString::fromUtf8(encoded)}, {"sig", to64(sig)}, {"spk", to64(keys.signingKey)}});
                auto ev = nostr::packet(crypto::tag(inv.secret, "hello"), env);
                a.outbox.append(QJsonObject{{"chat", c.id}, {"net", a.usesTor() ? "tor" : "direct"}, {"event", ev}});
                a.offers.insert(Account::randomId(), o);
                reply["link"] = inv.url();
            }
            if (a.chats.contains(chat)) {
                const auto &c = a.chats[chat];
                reply["number"] = c.roster.safetyNumber;
                QJsonArray history;
                for (const auto &m : c.history.items)
                    history.append(m);
                reply["history"] = history;
                reply["tag"] = c.tag;
                reply["id"] = chat;
                reply["people"] = c.roster.people();
            }
            QJsonArray events;
            for (const auto &v : std::exchange(a.outbox, {}))
                events.append(v.toObject()["event"]);
            reply["events"] = events;
            reply["tags"] = QJsonArray::fromStringList(a.subscriptions());
            std::cout << json(reply).constData() << std::endl;
        } catch (const std::exception &) {
            std::cout << "{\"error\":true}" << std::endl;
        }
    }
}
