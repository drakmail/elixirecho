#pragma once

#include <QJsonObject>
#include <QJsonArray>

namespace echo::content {
QJsonObject position(const QJsonObject &input);
QJsonObject payment(const QJsonObject &input);
qint64 cents(QString amount);
QString epcText(const QJsonObject &payment);
QJsonArray mentions(const QJsonArray &entries);
QString photo(const QJsonValue &value);
} // namespace echo::content
