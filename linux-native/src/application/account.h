#pragma once
#include "protocol/handshake.h"
#include "protocol/roster.h"
#include "device.h"
#include <QMap>
#include <optional>

namespace echo {

inline QString networkName(bool viaTor) {
    return viaTor ? QStringLiteral("tor") : QStringLiteral("clear");
}

inline bool validOptionalNetwork(const QJsonValue &net) {
    return net.isUndefined() || net == "clear" || net == "tor";
}

struct Conversation {
    QString id;
    QString name;
    QString avatar;
    QString tag;
    qint64 created = 0;
    qint64 rotated = 0;
    bool group = false;
    bool viaTor = false;
    quint32 admin = 0;
    std::optional<MlsGroup> mls;
    Roster roster;
    History history;
    QJsonObject prefs;
    QJsonObject files;
    QJsonArray scheduled;
    QJsonArray buffered; // packets of later epochs, not authenticated yet
    QJsonArray evicted;  // IDs that did not fit into the buffer
    QJsonArray adminCerts;
    QJsonArray renewals;
    QJsonArray outbound;
    QJsonObject rejoin;
    QMap<quint64, QByteArray> receivers;
    void retainReceiver();

    bool isAdmin() const { return mls && mls->index() == admin; }

    bool canReceive() const;
    bool revoking() const;

    bool canSend() const { return canReceive() && !revoking(); }

    bool canForward(const QJsonObject &message) const;
    QJsonArray sealFor(const QString &person, const QByteArray &label, const QJsonObject &body) const;
    QJsonObject openFrom(const Participant &sender, const QByteArray &label, const QJsonArray &boxes) const;
    void installRotation(MlsGroup next, quint32 nextAdmin);
    void updateRoster() { updateRoster(Roster::read(*mls, admin)); }
    void updateRoster(Roster next);
    QJsonObject serialize() const;
    static Conversation load(const QJsonObject &object);
    QJsonObject view(bool paused = false) const;
};

// One invitation record owns the unconsumed key package. Once accepted,
// only a digest and the rendezvous secret remain for signed reuse refusals.
struct Offer {
    Invitation invite;
    QString chat;
    bool outgoing = false;
    qint64 created = 0;
    std::optional<Identity> keys;
    QString used;
    bool approve = false;
    QStringList usedPackages;
    QJsonArray requests;
    QJsonObject first;
    QJsonObject dm;
    QJsonObject serialize() const;
    static Offer load(const QJsonObject &object);
};

struct Preview {
    Invitation invite;
    std::optional<Hello> hello;
    bool viaTor = false;
};

// A transaction produces a candidate Account. The session persists the whole
// candidate, including signed, unsent events, before publishing a single byte.
class Account {
public:
    QString name, avatar;
    QJsonObject preferences;
    bool torForced = false; // Command-line override, never stored in the profile.
    QJsonArray contacts;
    QMap<QString, Conversation> chats;
    QMap<QString, Offer> offers;
    QMap<QString, Device> devices;
    std::optional<Preview> preview;
    QJsonArray outbox;
    QJsonArray callSignals; // transient, omitted from storage and the UI projection
    QStringList seen;

    QJsonObject serialize() const;
    static Account load(const QJsonObject &data);
    QJsonObject view() const;

    bool usesTor() const { return torForced || preferences.value("torOnly").toBool(); }

    bool onNetwork(const Conversation &c) const { return c.viaTor == usesTor(); }

    bool matchesNetwork(const QJsonValue &net) const {
        return net.isUndefined() ? !usesTor() : net == networkName(usesTor());
    }

    bool onNetwork(const QString &id) const;
    Conversation &chat(const QString &id);
    Conversation &chatOnNetwork(const QString &id);
    void setProfile(const QString &name, const QString &avatar, const QString &photo = {});
    void setGroupPicture(const QString &id, const QString &avatar, const QString &photo);
    QString linkDevice(const QString &label, const QString &url = {});
    void confirmDevice(const QString &id, bool history);
    void unlinkDevice(const QString &id, bool inform = true);
    void shareContacts(const QString &id);
    void completeJob(const QString &id, const QString &jobId, const QJsonObject &result);
    QString invite(const QString &contact, const QString &text, const QString &phone = {},
                   const QString &email = {});
    QString inspect(const QString &url);
    QString accept(const QString &reply = {});
    QString createGroup(const QString &name, const QString &avatar, const QStringList &contacts = {});
    QString groupInvite(const QString &chat, bool shared, bool approve = false);
    QString privateInvite(const QString &group, const QString &person);
    void answerRequest(const QString &chat, const QString &hash, bool allow);
    void removeMember(const QString &chat, const QString &person);
    void handOver(const QString &chat, const QString &person, bool leave);
    void leaveGroup(const QString &chat);
    void rename(const QString &chat, const QString &name);
    void forget(const QString &chat);
    void send(const QString &chat, const QString &text, const QString &replyUid = {}, bool forwarded = false,
              const QJsonArray &mentions = {});
    void sendPayload(const QString &chat, QJsonObject payload);
    void sharePost(const QString &source, const QString &uid, const QString &target);
    void call(const QString &chat, const QJsonObject &signal);
    void control(const QString &chat, const QString &uid, const QString &type, const QJsonValue &value = {});
    void setStrict(const QString &chat, bool on, int ttl = 300);
    void schedule(const QString &chat, const QString &text, qint64 at);
    void cancelScheduled(const QString &chat, const QString &id, bool sendNow = false);
    void markRead(const QString &chat);
    void acknowledge(const QString &eventId);
    bool canPublish(const QJsonValue &entry) const;
    QStringList subscriptions() const;
    bool incoming(const QJsonObject &event, const QByteArray &unpacked = {});
    // Processed or already waiting. A dropped packet is neither.
    bool known(const QString &eventId) const;
    // Dropped packets that can be authenticated by now, in the order of delivery.
    QStringList missing() const;
    bool maintain(qint64 now);
    static QString randomId();
    static qint64 now();

private:
    Identity generate(Suite suite) const;
    Device &device(const QString &id);
    bool shareConversations(Device &device);
    bool devicePacket(const QString &tag, const QByteArray &content);
    bool receiveWelcome(const QString &id, const QByteArray &content);
    bool joinWelcome(const QString &id, const QJsonObject &body);
    void tryWelcomes(const QString &id);
    Conversation &newChat(const QString &title, bool group);
    void activate(Conversation &chat, MlsGroup group, const QString &tag, quint32 admin = 0);
    void flushQueue(Conversation &chat);
    void queue(const QString &chat, const QJsonObject &event);
    void transmit(Conversation &chat, QJsonObject payload, bool display);
    void transmitReferences(Conversation &chat, QJsonObject payload, const QJsonArray &refs);
    bool publishProfile(Conversation &chat);
    void postAction(Conversation &chat, const QString &uid, const QString &kind, const QJsonValue &value);
    void postReport(Conversation &chat, const QJsonObject &post, const QString &id, const QString &reason);
    void receivePost(Conversation &chat, const Participant &sender, const QJsonObject &payload);
    void forgetCopies(const QString &chat, const QString &uid);
    void prunePosts(Conversation &chat);
    void acceptJoin(Offer &offer, const QJsonObject &join, bool approved = false);
    void acceptWelcome(Offer &offer, const QJsonObject &welcome);
    void publishPrivateInvite(Conversation &group, const Offer &offer);
    void receivePrivateInvite(Conversation &group, const Participant &sender, const QJsonObject &payload);
    void receive(Conversation &chat, const QByteArray &message);
    bool hold(Conversation &chat, const QJsonObject &event, const QByteArray &message);
    static void dropForgedEpochs(Conversation &chat, quint64 epoch, qint64 requested);
    void drain(Conversation &chat);
    void requestChange(Conversation &chat, QJsonObject request);
    void applyChange(Conversation &chat, const QJsonObject &body, std::optional<quint32> rejoinSender = {});
    void afterRotation(Conversation &chat);
    void publishRequest(Conversation &chat, const QJsonObject &request);
    void refreshLeaf(Conversation &chat, qint64 time, bool rejoin = false);
    void readUpdate(Conversation &chat, const QByteArray &body, bool rejoin = false);
    void receivePayload(Conversation &chat, const Participant &sender, const QJsonObject &payload);
    void remember(const QString &eventId);
    void addFirst(Conversation &chat, const QJsonObject &message);
};
} // namespace echo
