#pragma once
#include <openssl/crypto.h>

namespace echo {
// Zeroes a QByteArray or std::string at the end of the scope, also after an
// exception. The buffer must be the only owner of its bytes: a shared
// QByteArray detaches in data(), and only the new copy would be zeroed. Never
// guard a variable that the function returns.
template <class Buffer> class Wipe {
public:
    explicit Wipe(Buffer &b) : buffer(b) {}

    ~Wipe() {
        if (buffer.size() > 0)
            OPENSSL_cleanse(buffer.data(), buffer.size());
    }

    Wipe(const Wipe &) = delete;
    Wipe &operator=(const Wipe &) = delete;

private:
    Buffer &buffer;
};
} // namespace echo
