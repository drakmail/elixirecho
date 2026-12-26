#pragma once
#include <nlohmann/json.hpp>
#include <openssl/evp.h>
#include <stdexcept>
#include <string>
#include <string_view>
#include <vector>

namespace mobile {
using Json = nlohmann::json;
using Bytes = std::vector<uint8_t>;

inline void check(bool ok) {
    if (!ok)
        throw std::invalid_argument("Rejected Echo packet");
}

inline std::string hex(const auto &b) {
    static constexpr char digits[] = "0123456789abcdef";
    std::string s;
    s.reserve(2 * b.size());
    for (uint8_t v : b) {
        s += digits[v >> 4];
        s += digits[v & 15];
    }
    return s;
}

inline std::string encode(const auto &data) {
    const auto n = data.size();
    check(n <= 16 * 1024 * 1024);
    std::string s(4 * ((n + 2) / 3), '\0');
    if (n)
        check(EVP_EncodeBlock(reinterpret_cast<unsigned char *>(s.data()), data.data(), int(n)) ==
              int(s.size()));
    return s;
}

inline Bytes decode(const std::string &s) {
    check(!s.empty() && s.size() % 4 == 0 && s.size() <= 24 * 1024 * 1024);
    Bytes b(3 * s.size() / 4);
    auto n = EVP_DecodeBlock(b.data(), reinterpret_cast<const unsigned char *>(s.data()), int(s.size()));
    check(n > 0);
    if (s.ends_with("="))
        --n;
    if (s.ends_with("=="))
        --n;
    check(n > 0);
    b.resize(size_t(n));
    check(encode(b) == s);
    return b;
}

inline Bytes field(const Json &v, const char *key) {
    return decode(v.at(key).get_ref<const std::string &>());
}

Json mlsRequest(const Json &req);
Json nostrRequest(const Json &req);
Json torRequest(const Json &req); // Android only
} // namespace mobile
