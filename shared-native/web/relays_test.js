// relays.txt must stay equal to the list of the web client:
//   deno test --no-prompt --allow-read --config=bots/deno.json shared-native/web
import {
  decodeInvite,
  DEFAULT_RELAYS,
  encodeInvite,
  KNOWN_RELAYS,
  ONION_RELAYS,
} from "../../web/app/src/proto.js";

const hosts = Deno.readTextFileSync(new URL("../relays.txt", import.meta.url))
  .split("\n").filter((line) => line && !line.startsWith("#"));
const isOnion = (host) => host.endsWith(".onion");

function same(actual, expected) {
  if (JSON.stringify(actual) !== JSON.stringify(expected)) {
    throw Error(`relays.txt and the web client differ:\n${actual}\n${expected}`);
  }
}

Deno.test("the native clients use the relays of the web client", () => {
  same(hosts.filter((host) => !isOnion(host)).map((host) => "wss://" + host), DEFAULT_RELAYS);
  same(hosts.filter(isOnion).map((host) => "ws://" + host), ONION_RELAYS);
  same([...KNOWN_RELAYS].sort(), [...DEFAULT_RELAYS, ...ONION_RELAYS].sort());
});

Deno.test("the position of a relay is its bit in links", () => {
  const link = { v: 1, n: "Test", s: "A".repeat(22), f: "A".repeat(22) };
  const mask = (r) => Uint8Array.fromBase64(encodeInvite({ ...link, r }), { alphabet: "base64url" })[33];
  same(hosts.map((host) => mask([host])), hosts.map((_, i) => 1 << i));
  same(mask(hosts), 255);
  same(decodeInvite(encodeInvite({ ...link, r: hosts })).r, hosts);
});
