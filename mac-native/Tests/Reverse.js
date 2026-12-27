// The web client initiates, Mac accepts. Use a local relay for every host.
import { Client } from "../.reference/elixirecho/web/app/src/proto.js";
const wait = async (check) => {
  for (let i = 0; i < 400; i++) {
    if (check()) return;
    await new Promise((resolve) => setTimeout(resolve, 50));
  }
  throw Error("Expected a reply from macOS");
};
const store = new Map();
const c = new Client({
  get: (k) => store.get(k),
  set: (k, v) => store.set(k, v),
  del: (k) => store.delete(k),
});
await c.init();
c.blobsOff = true;
await c.setName("Web", "🪐");
const dir = Deno.args[0];
const offer = await c.createInvite({
  label: "Mac",
  text: "Invitation from web",
  pq: false,
});
Deno.writeTextFileSync(dir + "/invite", offer.fragment);
await wait(() =>
  c.convs.some((chat) => chat.messages.some((x) => x.text === "From Swift"))
);
const direct = c.convs[0];
const mac = direct.people.find((p) => !p.me);
await wait(() => direct.profiles?.[mac.person]?.a === "☕");
if (mac.avatar !== "☕") throw Error("Missing Mac avatar after joining");
await c.send(direct.id, "Web accepted");
const g = await c.createGroupConv("From web");
Deno.writeTextFileSync(dir + "/group", await c.groupLink(g.id));
await wait(() => g.messages.some((x) => x.text === "Joined group"));
await c.enqueue(() => c._commit(g));
await c.send(g.id, "After rotation");
await wait(() => g.messages.some((x) => x.text === "Still here"));
await c.send(g.id, "Verified");
Deno.exit(0);
