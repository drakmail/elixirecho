// Pasting and dropping a file into a conversation (Deno + headless Chrome, local relay).
const APP = Deno.args[0] || "http://127.0.0.1:8800/app/";
const TEST_RELAY = Deno.env.get("OC_TEST_RELAY");
const shots = Deno.env.get("PASTE_SHOTS") || "";
const chromePath = [Deno.env.get("CHROME"), "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome", "/usr/bin/google-chrome", "/usr/bin/chromium"].filter(Boolean).find((p) => { try { return Deno.statSync(p).isFile; } catch { return false; } });
if (!chromePath) { console.log("PASTE SKIPPED: no Chrome found (set CHROME)"); Deno.exit(0); }
if (!TEST_RELAY) { console.log("PASTE SKIPPED: needs the local test relay (OC_TEST_RELAY)"); Deno.exit(0); }
if (shots) Deno.mkdirSync(shots, { recursive: true });

const J = JSON.stringify;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function browser(name, port) {
  const profile = await Deno.makeTempDir();
  const proc = new Deno.Command(chromePath, { args: ["--headless=new", "--mute-audio", `--remote-debugging-port=${port}`, `--user-data-dir=${profile}`, "--no-first-run", "about:blank"], stdout: "null", stderr: "null" }).spawn();
  try {
    let target;
    for (let i = 0; i < 50 && !target; i++) { await sleep(200); try { target = (await (await fetch(`http://127.0.0.1:${port}/json`)).json()).find((t) => t.type === "page"); } catch {} }
    if (!target) throw new Error(`${name}: Chrome debugger not ready`);
    const ws = new WebSocket(target.webSocketDebuggerUrl); await new Promise((r) => { ws.onopen = r; });
    let id = 0; const pend = new Map();
    ws.onmessage = (e) => { const m = JSON.parse(e.data); if (pend.has(m.id)) { pend.get(m.id)(m.result); pend.delete(m.id); } };
    const send = (method, params = {}) => new Promise((res) => { const i = ++id; pend.set(i, res); ws.send(JSON.stringify({ id: i, method, params })); setTimeout(() => { if (pend.delete(i)) res(undefined); }, 20000); });
    const ev = async (expr) => (await send("Runtime.evaluate", { expression: expr, returnByValue: true, awaitPromise: true }))?.result?.value;
    const wait = async (expr, what, ms = 30000) => { const start = Date.now(); while (Date.now() - start < ms) { if (await ev(expr)) return; await sleep(100); } const text = await ev(`document.body.innerText.slice(0, 500)`); throw new Error(`timeout: ${what}; page: ${text}`); };
    const shot = async (file) => { if (!shots) return; await sleep(500); const r = await send("Page.captureScreenshot", { format: "png" }); await Deno.writeFile(`${shots}/${file}.png`, Uint8Array.from(atob(r.data), (c) => c.charCodeAt(0))); };
    await send("Page.enable"); await send("Runtime.enable");
    await send("Page.setBypassCSP", { enabled: true });
    await send("Page.addScriptToEvaluateOnNewDocument", { source: `globalThis.OC_TEST_RELAY = ${J(TEST_RELAY)}; try { localStorage.setItem("oc-lang", "fr"); } catch {}` });
    await send("Emulation.setDeviceMetricsOverride", { width: 393, height: 851, deviceScaleFactor: 2, mobile: true });
    await send("Page.navigate", { url: APP });
    await wait(`!!window.__echo?.client?.store && Array.isArray(window.__echo.client.convs)`, `${name} app`, 40000); // loaded: convs come at the end of the app's start
    return { name, send, ev, wait, shot, close: async () => { try { proc.kill("SIGKILL"); } catch {} await sleep(300); try { Deno.removeSync(profile, { recursive: true }); } catch {} } };
  } catch (e) {
    try { proc.kill("SIGKILL"); } catch {}
    throw e;
  }
}

const pasteImage = (b) => b.ev(`(async () => {
  const c = document.createElement("canvas"); c.width = c.height = 8; const x = c.getContext("2d"); x.fillStyle = "#f60"; x.fillRect(0, 0, 8, 8);
  const blob = await new Promise((r) => c.toBlob(r, "image/png")); const dt = new DataTransfer();
  dt.items.add(new File([blob], "p.png", { type: "image/png" }));
  const e = new ClipboardEvent("paste", { clipboardData: dt, bubbles: true, cancelable: true });
  document.getElementById("msg").dispatchEvent(e); return e.defaultPrevented;
})()`);
const pastePdf = (b) => b.ev(`(() => {
  const dt = new DataTransfer(); dt.items.add(new File([new Uint8Array([37, 80, 68, 70])], "p.pdf", { type: "application/pdf" }));
  const e = new ClipboardEvent("paste", { clipboardData: dt, bubbles: true, cancelable: true });
  document.getElementById("msg").dispatchEvent(e); return e.defaultPrevented;
})()`);
const pasteImageAndText = (b, text = "hello") => b.ev(`(async () => {
  const c = document.createElement("canvas"); c.width = c.height = 8; const blob = await new Promise((r) => c.toBlob(r, "image/png")); const dt = new DataTransfer();
  dt.items.add(${JSON.stringify(text)}, "text/plain"); dt.items.add(new File([blob], "mixed.png", { type: "image/png" }));
  const e = new ClipboardEvent("paste", { clipboardData: dt, bubbles: true, cancelable: true });
  document.getElementById("msg").dispatchEvent(e); return e.defaultPrevented;
})()`);
const dropImage = (b) => b.ev(`(async () => {
  const c = document.createElement("canvas"); c.width = c.height = 8; const blob = await new Promise((r) => c.toBlob(r, "image/png")); const dt = new DataTransfer();
  dt.items.add(new File([blob], "drop.png", { type: "image/png" })); const main = document.querySelector("main");
  for (const type of ["dragenter", "dragover"]) main.dispatchEvent(new DragEvent(type, { dataTransfer: dt, bubbles: true, cancelable: true }));
  const hint = document.querySelector(".composer-wrap")?.classList.contains("drop-hint") || false;
  main.dispatchEvent(new DragEvent("drop", { dataTransfer: dt, bubbles: true, cancelable: true })); return hint;
})()`);

let bob, carol;
try {
  bob = await browser("Bob", 9930);
  carol = await browser("Carol", 9931);
  await bob.ev(`window.__echo.client.setName("Bob").then(() => 1)`);
  const fragment = await bob.ev(`window.__echo.client.createInvite({ label: "Carol", text: "Coucou Carol" }).then((r) => r.fragment)`);
  if (!fragment) throw new Error("no invitation link");
  await carol.send("Page.navigate", { url: `${APP}#i=${fragment}` });
  await carol.wait(`!!document.getElementById("reply")`, "the invitation");
  await carol.ev(`(() => { const n = document.getElementById("name"); if (n) n.value = "Carol"; document.getElementById("reply").value = "Salut"; document.getElementById("reply").form.requestSubmit(); return 1; })()`);
  await carol.wait(`document.querySelector("main")?.className.includes("view-chat")`, "the conversation", 90000);
  await bob.wait(`!!window.__echo.client.convs.length`, "Bob's conversation");
  await bob.ev(`window.__echo.go({ name: "chat", id: window.__echo.client.convs[0].id }), 1`);
  await bob.wait(`!!document.getElementById("msg")`, "Bob's composer");

  await bob.ev(`document.getElementById("msg").value = "keep me", 1`);
  if (!(await pasteImage(bob))) throw new Error("image paste was not prevented");
  await bob.wait(`!!document.querySelector(".paste-ask img")`, "the paste dialog");
  if (!(await bob.ev(`document.querySelector(".paste-ask").innerText.includes("Envoyer à Carol ?")`))) throw new Error("wrong paste dialog title");
  await bob.shot("1-paste-dialog");
  await bob.ev(`document.querySelector(".paste-ask .muted").click(), 1`);
  await bob.wait(`!document.querySelector(".paste-ask")`, "the dialog closed");
  if (!(await bob.ev(`document.getElementById("msg").value === "keep me"`))) throw new Error("cancel lost the caption");

  await bob.ev(`document.getElementById("msg").value = "look", 1`);
  await pasteImage(bob);
  await bob.wait(`!!document.querySelector(".paste-ask img")`, "the second paste dialog");
  await bob.ev(`document.querySelector(".paste-send").click(), 1`);
  await carol.wait(`document.body.innerText.includes("look") && !!document.querySelector(".att-img")`, "the image and caption", 120000);
  await bob.wait(`document.getElementById("msg")?.value === ""`, "the caption leaves the message field once sent");

  const mixedPrevented = await pasteImageAndText(bob);
  if (mixedPrevented || await bob.ev(`!!document.querySelector(".paste-ask")`)) throw new Error("text plus image opened the attachment dialog");
  // A browser's "Copy image" may put the image's address next to it: that is still an image to send.
  if (!(await pasteImageAndText(bob, "https://example.org/photo.png"))) throw new Error("an image copied with its address was not taken as an image");
  await bob.wait(`!!document.querySelector(".paste-ask img")`, "the dialog for an image copied with its address");
  await bob.ev(`document.querySelector(".paste-ask .muted").click(), 1`);
  await bob.wait(`!document.querySelector(".paste-ask")`, "that dialog closed");

  const before = await carol.ev(`document.querySelectorAll(".att-img").length`);
  const hinted = await dropImage(bob);
  if (!hinted) throw new Error("dragging did not show the drop hint");
  await bob.wait(`!!document.querySelector(".paste-ask img")`, "the drop dialog");
  await bob.ev(`document.querySelector(".paste-send").click(), 1`);
  await carol.wait(`document.querySelectorAll(".att-img").length > ${before}`, "the dropped image", 120000);
  if (await bob.ev(`document.querySelector(".composer-wrap")?.classList.contains("drop-hint")`)) throw new Error("drop hint stayed on");

  await bob.ev(`window.__echo.go({ name: "newChannel" }), 1`);
  await bob.wait(`!!document.getElementById("cname")`, "the channel form");
  await bob.ev(`document.getElementById("cname").value = "Alertes", 1`);
  await bob.ev(`[...document.querySelectorAll("button")].find((b) => b.innerText.trim() === "Créer le canal").click(), 1`);
  await bob.wait(`document.body.innerText.includes("Informations du canal")`, "the channel info screen");
  await bob.ev(`window.__echo.go({ name: "chat", id: window.__echo.client.convs.find((c) => c.kind === "channel").id }), 1`);
  await bob.wait(`!!document.querySelector(".attach") && !!document.getElementById("msg")`, "the channel composer");
  if (await pastePdf(bob) || await bob.ev(`!!document.querySelector(".paste-ask")`)) throw new Error("a PDF opened the image-only channel dialog");
  const channelPastePrevented = await pasteImage(bob);
  if (!channelPastePrevented) throw new Error("channel image paste was not prevented");
  try {
    await bob.wait(`!!document.querySelector(".paste-ask img")`, "the channel image dialog");
  } catch (e) {
    const state = await bob.ev(`({ form: document.getElementById("msg")?.closest("form")?.className, composer: document.querySelector(".composer-wrap")?.className, attach: !!document.querySelector(".attach"), title: window.__echo.t("paste.title", { name: "" }) })`);
    throw new Error(String(e.message) + " " + JSON.stringify(state));
  }
  await bob.ev(`document.querySelector(".paste-ask .muted").click(), 1`);

  console.log("PASTE OK");
  await Promise.all([bob.close(), carol.close()]);
  Deno.exit(0);
} catch (e) {
  console.log("PASTE FAILED:", String(e.message || e));
  await Promise.allSettled([bob?.close(), carol?.close()]);
  Deno.exit(1);
}
