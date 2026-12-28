// The web client of this repository without a browser. Run it with --config=bots/deno.json, which
// maps its libraries to web/app/vendor, so nothing is downloaded.
import { Client } from "../../web/app/src/proto.js";

/** Keeps everything in memory. `saved` can hold values from the start, like the preferences. */
export async function webClient(name, avatar, saved = {}) {
  const memory = new Map(Object.entries(saved));
  const client = new Client({
    get: (key) => memory.get(key),
    set: (key, value) => memory.set(key, value),
    del: (key) => memory.delete(key),
  });
  await client.init();
  await client.setName(name, avatar);
  return client;
}

/** Waits for the native client on the other side. */
export async function until(check) {
  for (let i = 0; i < 400; i++) {
    if (check()) return;
    await new Promise((resolve) => setTimeout(resolve, 50));
  }
  throw Error("The native client did not answer");
}
