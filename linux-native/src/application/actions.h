#pragma once
#include "account.h"
#include <stdexcept>

namespace echo {
class ActionError final : public std::runtime_error {
public:
    explicit ActionError(const char *code) : std::runtime_error(code) {}
};

inline void ensure(bool ok, const char *code = "unavailable") {
    if (!ok)
        throw ActionError(code);
}

inline QString keyId(const QByteArray &key) {
    return QString::fromLatin1(key.left(8).toHex());
}

inline Author pendingAuthor(const Conversation &c, const QString &name) {
    const auto key = c.prefs["key"].toString();
    return {key, key, name, true, false};
}

inline void put(QJsonArray &items, int index, const QJsonObject &o) {
    if (index == -1)
        items.append(o);
    else
        items[index] = o;
}

inline constexpr qint64 Day = 86400000;
} // namespace echo
