#pragma once
#include "application/account.h"
#include "protocol/nostr.h"
#include <QThread>

namespace sample {
using namespace echo;

inline void relay(Account &from, Account &to) {
    const auto packets = from.outbox;
    for (const auto item : packets) {
        if (!from.canPublish(item))
            continue;
        const auto e = item.toObject()["event"].toObject();
        if (to.subscriptions().contains(nostr::destination(e)))
            to.incoming(e);
        from.acknowledge(e["id"].toString());
    }
}

// Isolated local accounts and synthetic text for screenshots and the window
// regression test. Even the fixture passes through the real MLS handshakes.
inline QString conversation(Account &local, Account &remote, QString name, QString avatar, QString hello) {
    remote.setProfile(name, avatar);
    const auto id = local.invite(name, {});
    for (const auto &offer : std::as_const(local.offers))
        if (offer.chat == id)
            remote.inspect(offer.invite.url());
    relay(local, remote);
    auto other = remote.accept();
    relay(remote, local);
    relay(local, remote);
    relay(remote, local);
    remote.send(other, hello);
    relay(remote, local);
    relay(local, remote);
    return id;
}

inline QString prepare(Account &local, Account &friendAccount, bool ru) {
    local.setProfile(ru ? "Аня" : "Ana", "🌻");
    Account a, b, c;
    const auto aid = conversation(local, a, ru ? "Дима" : "Daniel", "🐻",
                                  ru ? "Суббота в силе?" : "Still on for Saturday?");
    local.chat(aid).history.items.first()["ts"] = Account::now() - 20000000;
    const auto bid = conversation(local, b, ru ? "Соня" : "Sofia", "🐝",
                                  ru ? "Фото у меня. Спасибо!" : "Got the photos. Thanks!");
    local.chat(bid).history.items.first()["ts"] = Account::now() - 12400000;
    local.markRead(bid);
    relay(local, b);
    const auto group = local.createGroup(ru ? "Книжный клуб" : "Book club", "☕");
    Account reader;
    reader.setProfile("Zoë", "🌻");
    reader.inspect(local.groupInvite(group, true));
    relay(local, reader);
    reader.accept();
    relay(reader, local);
    relay(local, reader);
    local.send(group, ru ? "Я принесу книги" : "I'll bring the books");
    relay(local, reader);
    local.chat(group).history.items.first()["ts"] = Account::now() - 8600000;
    reader.sendPayload(
        reader.chats.firstKey(),
        {{"t", "post"},
         {"p", "good"},
         {"os", true},
         {"text", ru ? "В субботу книжный клуб собирается в саду. Приносите любимые книги для обмена! 📚"
                     : "We're meeting in the garden on Saturday. Bring your favourite books to swap! 📚"}});
    relay(reader, local);
    const auto post = local.chat(group).history.items.last().value("uid").toString();
    local.control(group, post, "post-reply", ru ? "Буду в одиннадцать." : "See you at eleven.");
    local.control(group, post, "post-take", "useful");
    relay(local, reader);
    const auto third = conversation(local, c, ru ? "Лев" : "Leo", "🦉",
                                    ru ? "Буду у театра в семь" : "At the theatre around seven");
    local.chat(third).history.items.first()["ts"] = Account::now() - 3600000;
    const auto id = conversation(local, friendAccount, ru ? "Майя" : "Maya", "🦊",
                                 ru ? "Как насчёт прогулки после работы?" : "How about a walk after work?");
    local.chat(id).prefs["pinned"] = true;
    local.chat(id).prefs["hue"] = 0;
    const auto other = friendAccount.chats.firstKey();
    const auto exchange = [&](Account &from, Account &to) {
        relay(from, to);
        relay(to, from);
    };
    local.send(id, ru ? "Давай! Снова вдоль реки?" : "Yes! Along the river again?");
    exchange(local, friendAccount);
    friendAccount.send(other, ru ? "Можно через старый сад. Там зацвели яблони 🌸"
                                 : "Maybe through the old garden. The apple trees are in bloom 🌸");
    exchange(friendAccount, local);
    local.control(id, local.chat(id).history.items.last()["uid"].toString(), "react", "❤️");
    exchange(local, friendAccount);
    friendAccount.sendPayload(other, {{"t", "poll"},
                                      {"q", ru ? "Встречаемся у фонтана?" : "Meet by the fountain?"},
                                      {"opts", QJsonArray{"18:00", "18:30", "19:00"}}});
    exchange(friendAccount, local);
    local.control(id, local.chat(id).history.items.last()["uid"].toString(), "vote", QJsonArray{1});
    exchange(local, friendAccount);
    local.send(id, ru ? "В половине седьмого отлично. Я захвачу чай."
                      : "Half past six is perfect. I'll bring tea.");
    exchange(local, friendAccount);
    friendAccount.markRead(other);
    exchange(friendAccount, local);
    friendAccount.send(other, ru ? "Тогда с меня круассаны 🥐" : "Then I'll bring croissants 🥐");
    exchange(friendAccount, local);
    // Leave the last incoming messages unread. Opening the real view must
    // mark them read before the first maintenance pass.
    auto &chat = local.chat(id);
    const auto time = Account::now();
    for (int i = 0; i < chat.history.items.size(); ++i)
        chat.history.items[i]["ts"] = time - 60000 * (7 - i);
    for (auto &conv : local.chats)
        conv.created = time - 21600000;
    return id;
}
} // namespace sample
