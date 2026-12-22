#pragma once
#include "application/location.h"
#include <QDBusObjectPath>

namespace echo {
class PortalLocation final : public LocationPort {
    Q_OBJECT
public:
    ~PortalLocation() override;
    void start() override;
    void stop() override;
private slots:
    void response(uint code, const QVariantMap &);
    void updated(const QDBusObjectPath &handle, const QVariantMap &location);
    void closed(const QVariantMap &);

private:
    QString session, request;
    int generation = 0;
    bool approved = false;
    QJsonObject first;
    void startSession(int attempt);
    void disconnectRequest();
};
} // namespace echo
