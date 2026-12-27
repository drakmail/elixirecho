#pragma once
#include "core/bytes.h"
#include <QByteArray>

namespace echo {
// The core has no Qt types.
inline core::View view(const QByteArray &data) {
    return {reinterpret_cast<const uint8_t *>(data.constData()), size_t(data.size())};
}

inline QByteArray binary(core::View data) {
    return QByteArray(reinterpret_cast<const char *>(data.data()), qsizetype(data.size()));
}

inline core::Bytes raw(const QByteArray &data) {
    return core::Bytes(data.begin(), data.end());
}
} // namespace echo
