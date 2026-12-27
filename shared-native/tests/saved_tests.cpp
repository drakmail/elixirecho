#include "core/mls.h"
#include "test.h"
#include <nlohmann/json.hpp>
#include <fstream>
#include <map>

using namespace echo::core;
using nlohmann::json;
using Kind = Received::Kind;

// The clients before the shared core saved these chats and then went on, see README.md. The
// core has to come to the same results and to write the same bytes after each step.
namespace {
Secret bytes(const json &value) {
    return unbase64(value.get_ref<const std::string &>());
}

std::string digest(const Secret &state) {
    return hex(sha256(state));
}

struct Device {
    bool android;
    uint32_t admin;
    std::optional<Group> group;
    std::map<uint64_t, Secret> readers;

    // The decisions of the clients about a message of another epoch.
    json receive(const json &step) {
        const auto message = bytes(step.at("receive"));
        const auto options = step.value("options", json::object());
        const Order order{!android, options.value("ordered", false), options.value("held", false)};
        const auto epoch = group->messageEpoch(message);
        if (epoch > group->epoch())
            return {{"result", "future"}};
        const bool late = epoch < group->epoch();
        if (late && !readers.contains(epoch))
            return {{"result", android ? "rejected" : "lost"}};
        const auto before = group->reader();
        const auto r =
            late ? group->receivePast(readers[epoch], message, order) : group->receive(message, admin, order);
        switch (r.kind) {
        case Kind::Message: {
            json result{{"result", "text"},
                        {"sender", r.sender},
                        {"text", std::string(r.plaintext.begin(), r.plaintext.end())}};
            if (android)
                result["skipped"] = r.skipped;
            if (late) {
                result["past"] = epoch;
                result["reader"] = digest(readers[epoch]);
            }
            return result;
        }
        case Kind::Commit:
            // Linux keeps the reader from before the commit.
            readers[epoch] = android ? r.reader : before;
            return {{"result", "commit"}, {"sender", r.sender}, {"reader", digest(readers[epoch])}};
        case Kind::Removed:
            return {{"result", "removed"}, {"readmitted", r.readmitted}};
        case Kind::Waiting:
            return {{"result", "waiting"}, {"generation", r.generation}};
        case Kind::Unreadable:
            return {{"result", "unreadable"}};
        case Kind::Obsolete:
            return android ? json{{"result", "obsolete"}} : json{{"result", "obsolete"}, {"past", epoch}};
        }
        return {};
    }
};

int replay(const std::string &name) {
    std::ifstream file(std::string(SAVED) + "/" + name);
    const auto saved = json::parse(file);
    const auto suite = Suite(saved.at("suite").get<int>());
    int steps = 0;
    for (const auto &tape : saved.at("devices")) {
        const auto where = name + ", " + tape.at("name").get<std::string>() + ", step ";
        Device d{tape.at("client") == "android", tape.at("admin"), {}, {}};
        std::optional<Identity> keys;
        if (tape.contains("keys")) {
            const auto &k = tape.at("keys");
            keys = Identity::load(suite, bytes(k.at("package")), bytes(k.at("privateKeys")));
            CHECK(keys->privateKeys == bytes(k.at("privateKeys")) &&
                  base64(keys->signingKey) == k.at("signingKey").get<std::string>());
        } else {
            const auto state = bytes(tape.at("state"));
            d.group = Group::restore(state);
            CHECK(d.group->snapshot() == state && d.group->suite() == suite);
            CHECK(d.group->epoch() == tape.at("epoch") && d.group->index() == tape.at("index"));
            for (const auto &[epoch, reader] : tape.at("readers").items())
                d.readers[std::stoull(epoch)] = bytes(reader);
        }
        for (size_t i = 0; i < tape.at("steps").size(); ++i, ++steps) {
            const auto &step = tape.at("steps")[i];
            json result;
            if (step.contains("join")) {
                d.group = Group::join(*keys, bytes(step.at("join")));
            } else if (step.contains("send")) {
                d.group->protect(view(step.at("send").get_ref<const std::string &>()));
            } else {
                try {
                    result = d.receive(step);
                } catch (const std::exception &) {
                    result = {{"result", "rejected"}};
                }
            }
            for (const auto &[key, value] : result.items())
                if (step.value(key, json()) != value)
                    test::fail(__FILE__, __LINE__, where + std::to_string(i) + ": " + result.dump());
            if (digest(d.group->snapshot()) != step.at("state").get<std::string>() ||
                step.value("epoch", d.group->epoch()) != d.group->epoch() ||
                step.value("members", d.group->members().size()) != d.group->members().size())
                test::fail(__FILE__, __LINE__, where + std::to_string(i) + ": another state");
        }
    }
    return steps;
}
} // namespace

TEST(savedClassicChats) {
    CHECK(replay("classic.json") > 60);
}

TEST(savedPostQuantumChats) {
    CHECK(replay("pq.json") > 25);
}
