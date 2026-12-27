#pragma once
#include <openssl/crypto.h>
#include <cstdint>
#include <memory>
#include <span>
#include <string>
#include <string_view>
#include <vector>

namespace echo::core {
// Zeroes memory before it is freed, also when a vector grows.
template <class T> struct WipingAllocator {
    using value_type = T;

    WipingAllocator() = default;

    template <class U> WipingAllocator(const WipingAllocator<U> &) noexcept {}

    T *allocate(size_t n) { return std::allocator<T>().allocate(n); }

    void deallocate(T *p, size_t n) noexcept {
        OPENSSL_cleanse(p, n * sizeof(T));
        std::allocator<T>().deallocate(p, n);
    }

    template <class U> bool operator==(const WipingAllocator<U> &) const noexcept { return true; }
};

using Bytes = std::vector<uint8_t>;
using Secret = std::vector<uint8_t, WipingAllocator<uint8_t>>;
using View = std::span<const uint8_t>;

inline View view(std::string_view s) {
    return {reinterpret_cast<const uint8_t *>(s.data()), s.size()};
}

// Every error of the core is a std::exception and leaves all objects as they were.
void check(bool ok);

Bytes sha256(View data);
std::string hex(View data);
std::string base64(View data);
// Accepts only what base64() writes for at least one byte.
Secret unbase64(std::string_view text);
} // namespace echo::core
