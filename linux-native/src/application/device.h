#pragma once
#include "protocol/link.h"
#include <QJsonArray>

namespace echo {
struct Device {
    LinkChannel channel;
    qint64 created = 0;
    bool confirmed = false;
    bool history = false;
    QJsonObject keys;    // locally certified public keys by conversation
    QJsonObject jobs;    // durable uploads/downloads by random job ID
    QJsonObject pending; // received packages waiting for MLS Welcomes
    QJsonArray buffered;
    QJsonArray welcomes;
    QJsonArray contacts;
    QJsonArray received; // hashes of archives and contact lists, against replays

    QJsonObject view(const QString &id) const;
    QJsonObject serialize() const;
    static Device load(const QJsonObject &obj);
};

struct Conversation;
struct Identity;
QJsonObject archive(const Conversation &c, const Identity &device, bool history);
void restoreArchive(Conversation &c, const QJsonObject &entry, qint64 now);
} // namespace echo
