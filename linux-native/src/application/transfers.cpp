#include "session.h"
#include "actions.h"
#include "commands.h"
#include "protocol/attachment.h"
#include "protocol/nostr.h"
#include <QFileInfo>
#include <QJsonDocument>
#include <QMimeDatabase>
#include <QSaveFile>

namespace echo {
void Session::completeTransfer() {
    if (!transferAction.isEmpty()) {
        transferAction.clear();
        emit transferring(false);
    }
}

void Session::uploadFile(const QString &id, const QString &path, const QString &caption, int duration) {
    if (!transferAction.isEmpty())
        return;
    try {
        ensure(current && current->chatOnNetwork(id).canSend());
        ensure(blobs && routeReady(), "offline");
        ensure(caption.size() <= 4000, "length");
        const QFileInfo fi(path);
        ensure(fi.isFile() && fi.isAbsolute() && fi.size() > 0 && fi.size() <= attachment::MaxBytes, "size");
        QFile file(path);
        ensure(file.open(QIODevice::ReadOnly), "file");
        auto bytes = file.read(attachment::MaxBytes + 1);
        ensure(bytes.size() == fi.size() && bytes.size() <= attachment::MaxBytes, "size");
        const auto mime = QMimeDatabase().mimeTypeForFileNameAndData(fi.fileName(), bytes).name();
        QJsonObject attributes{{"name", cleanName(fi.fileName(), 120)}, {"mime", mime}};
        if (duration > 0) {
            attributes["voice"] = true;
            attributes["dur"] = duration;
            attributes["name"] = "voice.m4a";
            attributes["mime"] = "audio/mp4";
        }
        attach(id, bytes, attributes, {{"t", "file"}, {"text", caption}}, "upload");
    } catch (const std::exception &e) {
        completeTransfer();
        fault("upload", e);
    }
}

void Session::uploadPost(const QString &id, const QByteArray &photo, const QJsonObject &payload) {
    if (!transferAction.isEmpty()) {
        emit failed("post", "unavailable");
        return;
    }
    try {
        ensure(current.has_value(), "locked");
        const auto &chat = current->chatOnNetwork(id);
        ensure(chat.group && chat.canSend());
        ensure(blobs && routeReady(), "offline");
        ensure(payload["t"] == "post" && payload["text"].toString().size() <= 4000, "length");
        ensure(!photo.isEmpty() && photo.size() <= attachment::MaxBytes, "size");
        attach(id, photo, {{"name", "photo.jpg"}, {"mime", "image/jpeg"}}, payload, "post");
    } catch (const std::exception &e) {
        completeTransfer();
        fault("post", e);
    }
}

void Session::forward(const QJsonObject &input) {
    if (!transferAction.isEmpty()) {
        emit failed("forward", "unavailable");
        return;
    }
    try {
        ensure(current.has_value(), "locked");
        const auto source = input["chat"].toString(), target = input["target"].toString();
        const auto uid = input["uid"].toString();
        const auto &from = current->chatOnNetwork(source);
        const auto m = from.history.find(uid);
        ensure(from.canForward(m) && source != target && current->chatOnNetwork(target).canSend());
        if (m["type"] != "file") {
            execute("forward", [&](Account &account) { return perform(account, "forward", input); });
            return;
        }
        ensure(blobs && routeReady(), "offline");
        const auto info = from.files.value(uid).toObject();
        ensure(attachment::valid(info), "file");
        const auto recipients = current->chat(target).roster.digest;
        const auto strict = current->chat(target).prefs.value("strict")["active"].toBool();
        const auto validSource = [source, uid, info](const Account &a) {
            const auto c = a.chats.constFind(source);
            return c != a.chats.cend() && a.onNetwork(*c) && c->files[uid] == info &&
                   c->canForward(c->history.find(uid));
        };
        transferAction = "forward";
        emit transferring(true);
        blobs->download(
            info, [this, target, info, m, validSource, recipients, strict](const QByteArray &bytes) {
                try {
                    ensure(!bytes.isNull(), "download");
                    ensure(current && validSource(*current), "missing");
                    const auto &chat = current->chatOnNetwork(target);
                    ensure(chat.canSend() && chat.roster.digest == recipients &&
                               strict == chat.prefs["strict"]["active"].toBool(),
                           "changed");
                    // The new recipients get a fresh encrypted blob and key.
                    // Never copy a key or a server URL from the original file.
                    QJsonObject attributes;
                    for (const auto key : {"name", "mime", "voice", "dur"})
                        if (m["file"].toObject().contains(key))
                            attributes[key] = m["file"][key];
                    attach(target, bytes, attributes, {{"t", "file"}, {"fw", true}, {"text", m["text"]}},
                           "forward", validSource);
                } catch (const std::exception &e) {
                    completeTransfer();
                    fault("forward", e);
                }
            });
    } catch (const std::exception &e) {
        completeTransfer();
        fault("forward", e);
    }
}

void Session::attach(const QString &id, const QByteArray &bytes, const QJsonObject &attributes,
                     const QJsonObject &payload, const QString &action,
                     const std::function<bool(const Account &)> &validSource) {
    const auto recipients = current->chat(id).roster.digest;
    const bool strict = current->chat(id).prefs.value("strict")["active"].toBool();
    if (transferAction.isEmpty()) {
        transferAction = action;
        emit transferring(true);
    }
    blobs->upload(bytes, attributes,
                  [this, id, payload, action, recipients, strict, validSource](const QJsonObject &info) {
                      completeTransfer();
                      try {
                          ensure(attachment::valid(info), "upload");
                          ensure(current && current->chatOnNetwork(id).canSend());
                          ensure(!validSource || validSource(*current), "missing");
                          const auto &chat = current->chat(id);
                          // A long upload can span a group change or a change of privacy mode.
                          ensure(chat.roster.digest == recipients &&
                                     strict == chat.prefs["strict"]["active"].toBool(),
                                 "changed");
                          auto next = *current;
                          auto message = payload;
                          message["file"] = info;
                          next.sendPayload(id, message);
                          commit(std::move(next));
                          emit finished(action, id);
                      } catch (const std::exception &e) {
                          fault(action, e);
                      }
                  });
}

void Session::downloadFile(const QString &id, const QString &uid, const QString &target) {
    if (!transferAction.isEmpty())
        return;
    try {
        ensure(current.has_value(), "locked");
        ensure(blobs && routeReady(), "offline");
        const auto info = current->chatOnNetwork(id).files.value(uid).toObject();
        ensure(attachment::valid(info), "file");
        transferAction = "download";
        emit transferring(true);
        blobs->download(info, [this, id, uid, target, info](const QByteArray &bytes) {
            completeTransfer();
            try {
                ensure(current && current->chatOnNetwork(id).files.value(uid).toObject() == info, "missing");
                ensure(!bytes.isNull(), "download");
                if (target.isEmpty()) {
                    emit media(bytes, info["mime"].toString(), id, uid);
                } else {
                    ensure(QFileInfo(target).isAbsolute() && !QFileInfo(target).isSymLink(), "file");
                    QSaveFile destination(target);
                    destination.setDirectWriteFallback(false);
                    ensure(destination.open(QIODevice::WriteOnly) &&
                               destination.setPermissions(QFile::ReadOwner | QFile::WriteOwner) &&
                               destination.write(bytes) == bytes.size() && destination.commit(),
                           "file");
                    emit finished("download", id);
                }
            } catch (const std::exception &e) {
                fault("download", e);
            }
        });
    } catch (const std::exception &e) {
        completeTransfer();
        fault("download", e);
    }
}

// A large MLS Welcome or commit may exceed the public relays' event limit.
// Keep its signed event in the durable queue until its encrypted blob is up.
void Session::syncTransport() {
    if (!routeReady())
        return;
    QJsonArray small;
    QList<QJsonObject> large;
    for (const auto entry : std::as_const(current->outbox)) {
        if (!current->canPublish(entry))
            continue;
        const auto event = entry.toObject()["event"].toObject();
        if (event.value("content").toString().size() <= attachment::InlineLimit)
            small.append(entry);
        else
            large.append(event);
    }
    transport->sync(current->subscriptions(), small);
    transport->recover(current->missing());
    if (!blobs)
        return;
    QSet<QString> valid;
    for (const auto &e : large)
        valid.insert(e["id"].toString());
    for (const auto &d : std::as_const(current->devices))
        for (const auto &key : d.jobs.keys())
            valid.insert(key);
    retries.removeIf([&](auto it) { return !valid.contains(it.key()); });
    for (const auto &event : large)
        relayUpload(event);
    syncDevices();
}

void Session::syncDevices() {
    if (!current || !blobs || pendingEvents.size() >= 4)
        return;
    for (const auto &[id, d] : std::as_const(current->devices).asKeyValueRange()) {
        if (!d.confirmed)
            continue;
        for (const auto &key : d.jobs.keys()) {
            if (pendingEvents.contains(key) || retries.value(key) > Account::now())
                continue;
            const auto job = d.jobs.value(key).toObject();
            if (!current->matchesNetwork(job["net"]))
                continue;
            retries.remove(key);
            pendingEvents.insert(key);
            try {
                if (job.contains("put")) {
                    const auto label = job["type"] == "book" ? "contacts" : "archive";
                    const QJsonObject meta{{"name", label}, {"mime", "application/octet-stream"}};
                    blobs->upload(
                        json(job["put"].toObject()), meta,
                        [this, id, key](const QJsonObject &info) { finishDeviceJob(id, key, info); });
                } else {
                    blobs->download(job["meta"].toObject(), [this, id, key](const QByteArray &clear) {
                        finishDeviceJob(id, key,
                                        clear.isEmpty() ? QJsonObject{}
                                                        : QJsonDocument::fromJson(clear).object());
                    });
                }
            } catch (const std::exception &e) {
                pendingEvents.remove(key);
                retries[key] = Account::now() + 60000;
                fault("link", e);
            }
            return;
        }
    }
}

void Session::finishDeviceJob(const QString &id, const QString &key, const QJsonObject &result) {
    pendingEvents.remove(key);
    if (!current || !current->devices.contains(id) || !current->devices[id].jobs.contains(key))
        return;
    try {
        ensure(!result.isEmpty(), "linkTransfer");
        auto next = *current;
        next.completeJob(id, key, result);
        commit(std::move(next));
    } catch (const std::exception &e) {
        retries[key] = Account::now() + 60000;
        fault("link", e);
    }
}

void Session::relayUpload(const QJsonObject &event) {
    const auto id = event["id"].toString();
    if (pendingEvents.contains(id) || retries.value(id) > Account::now())
        return;
    retries.remove(id);
    pendingEvents.insert(id);
    const QJsonObject info{{"name", "event"}, {"mime", "application/octet-stream"}};
    blobs->upload(event["content"].toString().toLatin1(), info, [this, id, event](const QJsonObject &result) {
        pendingEvents.remove(id);
        if (result.isEmpty()) {
            retries.insert(id, Account::now() + 60000);
            return;
        }
        if (!current)
            return;
        try {
            auto next = *current;
            for (int i = 0; i < next.outbox.size(); ++i) {
                auto item = next.outbox.at(i).toObject();
                if (item.value("event")["id"] != id || !next.canPublish(item))
                    continue;
                auto smaller =
                    nostr::packet(nostr::destination(event), "~blob " + json(result), event["kind"].toInt());
                item["event"] = smaller;
                const auto chat = item["chat"].toString();
                if (next.chats.contains(chat))
                    for (auto &m : next.chat(chat).history.items)
                        if (m.value("event") == id)
                            m["event"] = smaller["id"];
                next.outbox[i] = item;
                next.seen.append(smaller["id"].toString());
                commit(std::move(next));
                return;
            }
        } catch (const std::exception &e) {
            retries.insert(id, Account::now() + 60000);
            fault("receive", e);
        }
    });
}

void Session::relayDownload(const QJsonObject &event) {
    const auto id = event["id"].toString();
    if (pendingEvents.contains(id) || pendingEvents.size() >= 5)
        return;
    const auto info = QJsonDocument::fromJson(event["content"].toString().mid(6).toUtf8()).object();
    if (!attachment::valid(info, attachment::MaxEventBytes))
        return;
    const auto now = Account::now();
    fetchTimes.removeIf([now](auto then) { return now - then >= 600000; });
    if (fetchTimes.size() >= 30)
        return;
    fetchTimes.append(now);
    pendingEvents.insert(id);
    blobs->download(info, [this, id, event](const QByteArray &clear) {
        pendingEvents.remove(id);
        if (!clear.isEmpty())
            handleEvent(event, clear);
    });
}
} // namespace echo
