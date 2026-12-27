#pragma once
#include "core/bytes.h"
#include <cstdio>
#include <stdexcept>

// A test is a function that throws. No framework, so the tests also build for Android and iOS.
namespace test {
struct Case {
    const char *file, *name;
    void (*run)();
    const Case *next;

    Case(const char *f, const char *n, void (*r)()) : file(f), name(n), run(r), next(first) { first = this; }

    static inline const Case *first = nullptr;
};

[[noreturn]] inline void fail(const char *file, int line, const std::string &what) {
    throw std::logic_error(std::string(file) + ":" + std::to_string(line) + ": " + what);
}

// Changed or cut copies of a valid value.
template <class T> T flipped(T value, size_t at) {
    value.at(at) ^= 1;
    return value;
}

template <class T> T cut(const T &value, size_t size) {
    return T(value.begin(), value.begin() + ptrdiff_t(size));
}

template <class T> T longer(T value, size_t by = 1) {
    value.resize(value.size() + by);
    return value;
}
} // namespace test

#define TEST(name)                                                                                           \
    static void name();                                                                                      \
    static const test::Case case_##name(__FILE__, #name, name);                                              \
    static void name()

#define CHECK(condition)                                                                                     \
    do {                                                                                                     \
        if (!(condition))                                                                                    \
            test::fail(__FILE__, __LINE__, #condition);                                                      \
    } while (false)

#define REJECTS(expression)                                                                                  \
    do {                                                                                                     \
        bool rejected = false;                                                                               \
        try {                                                                                                \
            (void)(expression);                                                                              \
        } catch (const std::exception &) {                                                                   \
            rejected = true;                                                                                 \
        }                                                                                                    \
        if (!rejected)                                                                                       \
            test::fail(__FILE__, __LINE__, "accepted: " #expression);                                        \
    } while (false)
