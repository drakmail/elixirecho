#pragma once
#include "core/bytes.h"
#include <nlohmann/json.hpp>

namespace mobile {
using Json = nlohmann::json;
using echo::core::check;

inline echo::core::Secret field(const Json &v, const char *key) {
    return echo::core::unbase64(v.at(key).get_ref<const std::string &>());
}

Json mlsRequest(const Json &req);
Json nostrRequest(const Json &req);
Json torRequest(const Json &req); // Android only
} // namespace mobile
