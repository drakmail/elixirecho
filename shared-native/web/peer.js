// The web client as a partner for the tests of the native clients: one request per line on the
// standard input, one answer per line on the output. The test carries the signed events between the
// two clients. Start it without any permissions, then Deno itself refuses the network:
//   deno run --no-prompt --config=bots/deno.json shared-native/web/peer.js clear|tor|tor-browser
// Tor Browser reaches only the .onion relays. The web client has all relays where its shell uses Tor.
import { decodeInvite, decodeLinkOffer } from "../../web/app/src/proto.js";
import { verifyEvent } from "../../web/app/src/nostr.js";
import * as media from "../../web/app/src/media.js";
import { webClient } from "./client.js";

// A relay that accepts everything and never sends anything on its own.
const out = new Map();
globalThis.WebSocket = class {
  constructor() {
    this.readyState = 1;
    queueMicrotask(() => this.onopen?.());
  }
  send(data) {
    const [type, arg] = JSON.parse(data);
    if (type === "REQ") {
      queueMicrotask(() => this.onmessage({ data: JSON.stringify(["EOSE", arg]) }));
    }
    if (type === "EVENT") {
      out.set(arg.id, arg);
      queueMicrotask(() => this.onmessage({ data: JSON.stringify(["OK", arg.id, true, ""]) }));
    }
  }
  close() {
    this.readyState = 3;
  }
};

// File servers in memory.
const blobs = {};
globalThis.fetch = async (url, options) => {
  if (!media.BLOSSOM_SERVERS.some((server) => url.startsWith(server + "/"))) {
    throw new Error("Unexpected server");
  }
  if (options.method === "PUT") {
    const bytes = new Uint8Array(options.body);
    const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)).toHex();
    blobs[digest] = bytes.toBase64();
    return new Response("{}");
  }
  const data = blobs[url.split("/").at(-1)];
  return data
    ? new Response(Uint8Array.fromBase64(data))
    : new Response(null, { status: 404 });
};

console.info = () => {}; // The answers go to the same output.
const [mode] = Deno.args;
if (!["clear", "tor", "tor-browser"].includes(mode)) throw Error("Unknown mode");
const tor = mode !== "clear";
globalThis.OC_TOR_PROXIED = mode === "tor";
const client = await webClient("Zoë", "🐸", tor ? { prefs: { tor } } : {});
let pressed;
client.onPress = (event) => pressed = event.data;

/** Receives a file of the native client and sends it back. */
async function resend({ meta, data }) {
  blobs[meta.x] = data;
  const clear = await media.downloadAndDecrypt(meta);
  const sent = await media.encryptAndUpload(clear, { name: "test.bin" }, { retryMs: 0 });
  return { meta: sent, ciphertext: blobs[sent.x] };
}

async function answer(req) {
  if (req.file) return resend(req.file);
  Object.assign(blobs, req.blobs);
  if (req.newLink) await client.startLink("Web");
  if (req.oldLink) await client.acceptLink(decodeLinkOffer(req.oldLink), "Web");
  if (req.group) await client.createGroupConv("Readers", { pq: req.pq });
  if (req.invite) await client.peekInvite(decodeInvite(req.invite));
  for (const event of req.events || []) {
    if (!verifyEvent(event)) throw new Error("Invalid Nostr signature");
    await client.enqueue(() => client.onEvent(event));
  }
  let fragment;
  if (req.bot) {
    await client.setBot(req.bot);
    fragment = await client.botLink();
  }
  if (req.create) {
    ({ fragment } = await client.createInvite({ label: "Alex", text: "Hola!", pq: req.pq }));
  }
  if (req.accept) await client.acceptInvite(decodeInvite(req.accept));
  if (req.confirm) await client.confirmLink(client.links[0].id);
  await client.queue;

  const chat = client.convs.at(-1);
  if (req.groupLink) fragment = await client.groupLink(chat.id);
  if (req.privateInvite) await client.dmInvite(chat.id, req.privateInvite);
  if (req.post) await client.publishPost(chat.id, req.post);
  if (req.take) await client.takePost(chat.id, req.take.id, req.take.word);
  if (req.reply) await client.replyPost(chat.id, req.reply.id, req.reply.text);
  if (req.report) await client.reportPost(chat.id, req.report.id, req.report.reason);
  if (req.say) await client.send(chat.id, req.say, { mn: req.mn });
  if (req.card) await client.sendCard(chat.id, req.card);
  if (req.pay) await client.sendPay(chat.id, req.pay);
  if (req.loc) await client.sendLocation(chat.id, req.loc);
  if (req.paid) {
    const request = chat.messages.find((m) => m.pay && m.from === "peer");
    await client.markPaid(chat.id, request.id, true);
  }
  if (req.rotate) await client.enqueue(() => client._commit(chat));
  if (req.renew) await client.enqueue(() => client._requestRekey(chat));
  await client.queue;
  if (req.waitPress) await new Promise((done) => setTimeout(done, 5));

  const texts = (filter) => chat?.messages.filter(filter).map((m) => m.text);
  const reply = {
    pressed,
    fragment,
    events: [...out.values()],
    tag: chat?.tag,
    code: chat?.code,
    emoji: chat?.codeEmoji,
    epoch: chat?.epoch,
    net: chat && client.netOf(chat),
    active: chat && client.onNet(chat),
    offer: client.links[0]?.offer,
    linkCode: client.links[0]?.code,
    blobs,
    members: chat?.members?.length,
    hello: [...client.peeks.values()][0]?.hello?.m?.text,
    dm: chat?.messages.find((m) => m.kind === "dm-invite")?.inv,
    posts: chat?.posts,
    payments: chat?.messages.filter((m) => m.pay).map((m) => m.pay),
    places: chat?.messages.filter((m) => m.loc).map((m) => m.loc),
    mentions: texts((m) => m.mentionsMe),
    texts: texts((m) => !m.kind),
  };
  out.clear();
  return reply;
}

let input = "";
for await (const part of Deno.stdin.readable.pipeThrough(new TextDecoderStream())) {
  const lines = (input + part).split("\n");
  input = lines.pop();
  for (const line of lines) {
    let reply;
    try {
      reply = await answer(JSON.parse(line));
    } catch (error) {
      reply = { error: String(error.stack || error) };
    }
    console.log(JSON.stringify(reply));
  }
}
Deno.exit(0);
