#include "test.h"

using namespace echo::core;

TEST(base64IsStrict) {
    const Bytes data{0, 1, 2, 250, 251, 252, 255};
    for (size_t n = 1; n <= data.size(); ++n) {
        const auto part = test::cut(data, n);
        const auto back = unbase64(base64(part));
        CHECK(std::ranges::equal(back, part));
    }
    CHECK(base64({}).empty());
    CHECK(hex(data) == "000102fafbfcff");
    for (const char *bad :
         {"", "A", "AA", "AAA", "AAAA=", "A===", "====", "AA=A", "AAAA\n", " AAA", "AA-_", "AB=="})
        REJECTS(unbase64(bad));
}
