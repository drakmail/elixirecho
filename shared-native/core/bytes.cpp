#include "bytes.h"
#include <openssl/evp.h>
#include <openssl/sha.h>
#include <stdexcept>

namespace echo::core {
void check(bool ok) {
    if (!ok)
        throw std::invalid_argument("Rejected Echo packet");
}

Bytes sha256(View data) {
    Bytes hash(SHA256_DIGEST_LENGTH);
    check(SHA256(data.data(), data.size(), hash.data()) != nullptr);
    return hash;
}

std::string hex(View data) {
    static constexpr char digits[] = "0123456789abcdef";
    std::string s;
    s.reserve(2 * data.size());
    for (const uint8_t v : data) {
        s += digits[v >> 4];
        s += digits[v & 15];
    }
    return s;
}

std::string base64(View data) {
    const auto n = data.size();
    check(n <= 16 * 1024 * 1024);
    std::string s(4 * ((n + 2) / 3), '\0');
    if (n)
        check(EVP_EncodeBlock(reinterpret_cast<unsigned char *>(s.data()), data.data(), int(n)) ==
              int(s.size()));
    return s;
}

Secret unbase64(std::string_view s) {
    check(!s.empty() && s.size() % 4 == 0 && s.size() <= 24 * 1024 * 1024);
    Secret b(3 * s.size() / 4);
    auto n = EVP_DecodeBlock(b.data(), reinterpret_cast<const unsigned char *>(s.data()), int(s.size()));
    check(n > 0);
    if (s.ends_with("="))
        --n;
    if (s.ends_with("=="))
        --n;
    check(n > 0);
    b.resize(size_t(n));
    // OpenSSL also accepts spaces and unused bits.
    check(base64(b) == s);
    return b;
}
} // namespace echo::core
