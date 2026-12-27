// In-memory file service for the attachment and history-transfer tests. Only sees ciphertext.
const store = new Map();
Deno.serve({ hostname: "127.0.0.1", port: 17778 }, async (req) => {
  const path = new URL(req.url).pathname;
  if (path === "/slow") await new Promise((resolve) => setTimeout(resolve, 800));
  if (path === "/upload" && req.method === "PUT") {
    const data = new Uint8Array(await req.arrayBuffer());
    const hash = new Uint8Array(await crypto.subtle.digest("SHA-256", data)).toHex();
    store.set("/" + hash, data);
    return Response.json({ sha256: hash });
  }
  if (req.method === "GET" && store.has(path)) return new Response(store.get(path));
  return new Response(null, { status: 404 });
});
