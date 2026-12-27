#include "codec.h"
#include "core/nostr.h"
#include <ctime>
#include <limits>

namespace mobile {
Json nostrRequest(const Json &r) {
    namespace nostr = echo::core::nostr;
    auto e = r.at("event");
    check(e.at("created_at").is_number_unsigned() && e.at("kind").is_number_unsigned() &&
          e.at("created_at").get<uint64_t>() <= uint64_t(std::numeric_limits<int64_t>::max()) &&
          e.at("kind").get<uint64_t>() <= uint64_t(std::numeric_limits<int>::max()));
    nostr::Event event{.createdAt = e.at("created_at"),
                       .kind = e.at("kind"),
                       .tags = e.at("tags"),
                       .content = e.at("content")};
    if (r.at("op") == "nostrSign") {
        std::optional<nostr::Mark> mark;
        if (r.contains("wake"))
            mark = {field(r, "wake"), r.value("quiet", false)};
        nostr::sign(event, mark);
        e["id"] = event.id;
        e["pubkey"] = event.pubkey;
        e["sig"] = event.sig;
        return e;
    }
    check(r.at("op") == "nostrVerify");
    event.id = e.at("id");
    event.pubkey = e.at("pubkey");
    event.sig = e.at("sig");
    check(nostr::verify(event, std::time(nullptr)));
    return {{"ok", true}};
}
} // namespace mobile
