#pragma once
#include "account.h"

namespace echo {
// Only these application actions may cross the UI boundary. MLS data,
// private identity keys, signatures and relay envelopes stay in C++.
QString perform(Account &a, const QString &operation, const QJsonObject &input);
} // namespace echo
