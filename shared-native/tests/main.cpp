#include "test.h"
#include <chrono>
#include <cstring>

// The optional argument is a part of a file name or of a test name.
int main(int argc, char **argv) {
    int run = 0, failed = 0;
    for (const auto *c = test::Case::first; c; c = c->next) {
        if (argc > 1 && !std::strstr(c->file, argv[1]) && !std::strstr(c->name, argv[1]))
            continue;
        ++run;
        const auto start = std::chrono::steady_clock::now();
        std::string error;
        try {
            c->run();
        } catch (const std::exception &e) {
            error = e.what();
            ++failed;
        }
        const std::chrono::duration<double> time = std::chrono::steady_clock::now() - start;
        std::printf("%s %s (%.2f s)%s%s\n", error.empty() ? "ok  " : "FAIL", c->name, time.count(),
                    error.empty() ? "" : "\n    ", error.c_str());
        std::fflush(stdout);
    }
    std::printf("%d tests, %d failed\n", run, failed);
    return failed || !run;
}
