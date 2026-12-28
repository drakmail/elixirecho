// The web client initiates, Mac accepts. Use a local relay for every host.
import { until, webClient } from "../../shared-native/web/client.js";
const c = await webClient("Web", "🪐");
c.blobsOff = true;
const dir = Deno.args[0];
const offer = await c.createInvite({
  label: "Mac",
  text: "Invitation from web",
  pq: false,
});
Deno.writeTextFileSync(dir + "/invite", offer.fragment);
await until(() =>
  c.convs.some((chat) => chat.messages.some((x) => x.text === "From Swift"))
);
const direct = c.convs[0];
const mac = direct.people.find((p) => !p.me);
await until(() => direct.profiles?.[mac.person]?.a === "☕");
if (mac.avatar !== "☕") throw Error("Missing Mac avatar after joining");
await c.send(direct.id, "Web accepted");
const g = await c.createGroupConv("From web");
Deno.writeTextFileSync(dir + "/group", await c.groupLink(g.id));
await until(() => g.messages.some((x) => x.text === "Joined group"));
await c.enqueue(() => c._commit(g));
await c.send(g.id, "After rotation");
await until(() => g.messages.some((x) => x.text === "Still here"));
await c.send(g.id, "Verified");
Deno.exit(0);
