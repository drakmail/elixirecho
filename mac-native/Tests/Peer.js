// An unmodified upstream Client with Deno WebCrypto and the upstream relay.
import { Client, decodeInvite } from "../.reference/elixirecho/web/app/src/proto.js";
const wait = async (test) => {
  for (let i = 0; i < 400; i++) {
    if (test()) return;
    await new Promise((r) => setTimeout(r, 50));
  }
  throw Error("Timed out waiting for native peer");
};
const map = new Map();
const c = new Client({ get: (k) => map.get(k), set: (k, v) => map.set(k, v), del: (k) => map.delete(k) });
await c.init();
c.blobsOff = true;
await c.setName("Béa", "🐙");
const inv = decodeInvite(Deno.args[0].split("#i=")[1]);
const peek = await c.peekInvite(inv);
await wait(() => peek.hello);
if (peek.hello.m.text !== "Привет 👋") throw Error("Wrong greeting");
await c.acceptInvite(inv, { reply: "Hello from upstream" });
await wait(() => c.convs.length);
const chat = c.convs[0];
await wait(() => chat.messages.some((m) => m.text === "Reply from macOS"));
const reply = chat.messages.find((m) => m.text === "Reply from macOS");
await c.react(chat.id, reply.id, "❤️");
await c.markRead(chat.id);
await c.send(chat.id, chat.codeEmoji.join(""));
await wait(() => chat.messages.some((m) => m.poll));
await c.vote(chat.id, chat.messages.find((m) => m.poll).id, [1]);
await c.send(chat.id, "Voted");
console.log("Upstream peer passed");
Deno.exit(0);
