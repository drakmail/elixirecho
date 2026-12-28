// Pinned conversations stay at the top of the list (Deno + headless Chrome, local relay).
const APP = Deno.args[0] || "http://127.0.0.1:8800/app/";
const TEST_RELAY = Deno.env.get("OC_TEST_RELAY");
const shots = Deno.env.get("PIN_SHOTS") || "";
const chromePath = [Deno.env.get("CHROME"), "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome", "/usr/bin/google-chrome", "/usr/bin/chromium"].filter(Boolean).find((p) => { try { return Deno.statSync(p).isFile; } catch { return false; } });
if (!chromePath) { console.log("PIN SKIPPED: no Chrome found (set CHROME)"); Deno.exit(0); }
if (!TEST_RELAY) { console.log("PIN SKIPPED: needs the local test relay (OC_TEST_RELAY)"); Deno.exit(0); }

const J = JSON.stringify;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const until = async (p, what, ms = 30000) => { const t = Date.now(); while (!(await p())) { if (Date.now() - t > ms) throw new Error("timeout: " + what); await sleep(100); } };
const check = (ok, what) => { console.log(`${ok ? "ok  " : "FAIL"} ${what}`); if (!ok) throw new Error(what); };

const profile = await Deno.makeTempDir();
const port = 9400 + Math.floor(Math.random() * 400);
const proc = new Deno.Command(chromePath, { args: ["--headless=new", "--mute-audio", `--remote-debugging-port=${port}`, `--user-data-dir=${profile}`, "--no-first-run", "about:blank"], stdout: "null", stderr: "null" }).spawn();
const done = async (code) => { try { proc.kill("SIGKILL"); } catch {} await sleep(300); try { Deno.removeSync(profile, { recursive: true }); } catch {} Deno.exit(code); };
setTimeout(() => { console.log("PIN FAILED: still running after 6 minutes"); done(1); }, 360000);

const logs = [];
try {
  let target;
  for (let i = 0; i < 50 && !target; i++) { await sleep(200); try { target = (await (await fetch(`http://127.0.0.1:${port}/json`)).json()).find((t) => t.type === "page"); } catch {} }
  if (!target) throw new Error("Chrome debugger not ready");
  const ws = new WebSocket(target.webSocketDebuggerUrl); await new Promise((r) => { ws.onopen = r; });
  let id = 0; const pend = new Map();
  ws.onmessage = (e) => { const m = JSON.parse(e.data); if (pend.has(m.id)) { pend.get(m.id)(m.result); pend.delete(m.id); } else if (m.method === "Log.entryAdded") logs.push(m.params.entry); };
  const send = (method, params = {}) => new Promise((res) => { const i = ++id; pend.set(i, res); ws.send(JSON.stringify({ id: i, method, params })); setTimeout(() => { if (pend.delete(i)) res(undefined); }, 20000); });
  const ev = async (expr) => {
    const r = await send("Runtime.evaluate", { expression: expr, returnByValue: true, awaitPromise: true });
    if (r?.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description || r.exceptionDetails.text);
    return r?.result?.value;
  };
  const wait = async (expr, what, ms = 30000) => { const start = Date.now(); while (Date.now() - start < ms) { if (await ev(expr)) return; await sleep(100); } const text = await ev(`document.body.innerText.slice(0, 500)`); throw new Error(`timeout: ${what}; page: ${text}`); };
  const T = async (key) => await ev(`window.__echo.t(${J(key)})`);
  const shot = async (file) => { if (!shots) return; await sleep(500); const r = await send("Page.captureScreenshot", { format: "png" }); await Deno.writeFile(`${shots}/${file}.png`, Uint8Array.from(atob(r.data), (c) => c.charCodeAt(0))); };
  const rows = async () => await ev(`[...document.querySelectorAll("main button.row")].map((b) => b.querySelector(".row-title")?.innerText.trim())`);
  const order = async () => (await rows()).filter(Boolean).slice(0, 3);
  const marks = async (name) => await ev(`(() => { const b = [...document.querySelectorAll("main button.row")].find((x) => x.innerText.includes(${J(name)})); return !!b?.querySelector(".pinned-mark"); })()`);
  const hold = async (name) => {
    const r = await ev(`(() => { const b = [...document.querySelectorAll("main button.row")].find((x) => x.innerText.includes(${J(name)})); const q = b.getBoundingClientRect(); return { x: q.x + q.width / 2, y: q.y + q.height / 2 }; })()`);
    await send("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: [{ x: r.x, y: r.y }] });
    await sleep(700);
    await send("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
    await wait(`!!document.querySelector(".sheet")`, `the actions for ${name}`, 5000);
  };
  const clickSheet = async (text) => { await ev(`(() => { const b = [...document.querySelectorAll(".sheet button")].find((x) => x.innerText.trim() === ${J(text)}); if (!b) throw new Error(${J(text)}); b.click(); return 1; })()`); await wait(`!document.querySelector(".sheet")`, "the sheet to close", 5000); };
  const convId = async (name) => await ev(`window.__echo.client.convs.find((c) => c.name === ${J(name)})?.id`);
  const addMessage = async (name, text) => {
    await ev(`window.__echo.client.convs.find((c) => c.name === ${J(name)}).messages.push({ id: crypto.randomUUID(), from: window.__echo.client.id, ts: Date.now(), text: ${J(text)} }); window.__echo.client.save().then(() => { window.__echo.go({ name: "home" }); return 1; })`);
  };

  await send("Page.enable"); await send("Runtime.enable");
  await send("Log.enable");
  await send("Page.setBypassCSP", { enabled: true });
  await send("Page.addScriptToEvaluateOnNewDocument", { source: `globalThis.OC_TEST_RELAY = ${J(TEST_RELAY)}; try { localStorage.setItem("oc-lang", "fr"); } catch {}` });
  await send("Emulation.setDeviceMetricsOverride", { width: 393, height: 851, deviceScaleFactor: 2, mobile: true });
  await send("Emulation.setTouchEmulationEnabled", { enabled: true, maxTouchPoints: 5 });
  await send("Page.navigate", { url: APP });
  await wait(`!!window.__echo?.client?.store && Array.isArray(window.__echo.client.convs)`, "the app", 40000); // loaded: convs come at the end of the app's start
  await ev(`window.__echo.client.setName("Pin Tester").then(() => { window.__echo.go({ name: "home" }); return 1; })`);

  let n = 0;
  for (const name of ["Conversation A", "Conversation B", "Conversation C"]) {
    n++;
    await ev(`window.__echo.client.convs.push({ id: "pin-${n}", kind: "group", name: ${J(name)}, created: Date.now() - ${4000 - n * 1000}, messages: [{ id: "pin-m-${n}", from: window.__echo.client.id, ts: Date.now() - ${4000 - n * 1000}, text: "Message ${n}" }], role: "creator", relays: [${J(TEST_RELAY)}], members: {}, codeVersion: 2, codeEmoji: [], people: [] }); window.__echo.client.save().then(() => { window.__echo.go({ name: "home" }); return 1; })`);
    await wait(`!!window.__echo.client.convs.find((c) => c.name === ${J(name)})`, `conversation ${name}`);
  }
  await wait(`[...document.querySelectorAll("main button.row")].length >= 3`, "the three rows");
  check(JSON.stringify(await order()) === JSON.stringify(["Conversation C", "Conversation B", "Conversation A"]), `activity order: ${(await order()).join(" · ")}`);

  await hold("Conversation A");
  await shot("pin-sheet");
  await clickSheet(await T("conv.pin"));
  await wait(`[...document.querySelectorAll("main button.row")][0]?.innerText.includes("Conversation A") && !!document.querySelector("main button.row .pinned-mark")`, "A pinned first");
  check(await marks("Conversation A"), "A has the pin mark");
  await hold("Conversation B");
  await clickSheet(await T("conv.pin"));
  await wait(`[...document.querySelectorAll("main button.row")][0]?.innerText.includes("Conversation B") && [...document.querySelectorAll("main button.row")][1]?.innerText.includes("Conversation A")`, "B and A pinned first");
  check(JSON.stringify(await order()) === JSON.stringify(["Conversation B", "Conversation A", "Conversation C"]), `pinned order: ${(await order()).join(" · ")}`);
  await shot("pin-list");

  await addMessage("Conversation A", "A new message");
  await wait(`document.body.innerText.includes("A new message")`, "A's new message");
  check(JSON.stringify(await order()) === JSON.stringify(["Conversation B", "Conversation A", "Conversation C"]), "a new message in A does not move pinned rows");
  await addMessage("Conversation C", "C new message");
  await wait(`document.body.innerText.includes("C new message")`, "C's new message");
  check(JSON.stringify(await order()) === JSON.stringify(["Conversation B", "Conversation A", "Conversation C"]), "a new message in C does not move pinned rows");

  await ev(`location.reload(), 1`);
  await wait(`!!window.__echo?.client?.store && [...document.querySelectorAll("main button.row")].length >= 3`, "the list after a reload", 40000);
  check(JSON.stringify(await order()) === JSON.stringify(["Conversation B", "Conversation A", "Conversation C"]), "pins and order survive a reload");
  check(await marks("Conversation B") && await marks("Conversation A"), "both pin marks survive a reload");

  await hold("Conversation A");
  await clickSheet(await T("conv.unpin"));
  await wait(`[...document.querySelectorAll("main button.row")][0]?.innerText.includes("Conversation B") && [...document.querySelectorAll("main button.row")][1]?.innerText.includes("Conversation C") && [...document.querySelectorAll("main button.row")][2]?.innerText.includes("Conversation A")`, "A back by activity");
  check(!(await marks("Conversation A")), "A has no pin mark after unpinning");

  await hold("Conversation B");
  await clickSheet(await T("conv.archive"));
  await wait(`![...document.querySelectorAll("main button.row")].some((b) => b.innerText.includes("Conversation B"))`, "B archived");
  await ev(`[...document.querySelectorAll("button")].find((b) => b.innerText.includes("Archivées (1)"))?.click(), 1`);
  await wait(`[...document.querySelectorAll("main button.row")].some((b) => b.innerText.includes("Conversation B"))`, "the archived list");
  check(!(await marks("Conversation B")), "archiving removes the pin mark");
  await hold("Conversation B");
  const archivedActions = await ev(`[...document.querySelectorAll(".sheet button")].map((b) => b.innerText.trim())`);
  check(!archivedActions.includes(await T("conv.pin")) && !archivedActions.includes(await T("conv.unpin")), `no pin action on an archived row: ${archivedActions.join(" · ")}`);
  await clickSheet(await T("conv.unarchive"));
  await wait(`!window.__echo.client.convs.find((c) => c.name === "Conversation B").archived`, "B unarchived");
  await ev(`window.__echo.go({ name: "home" }), 1`);
  await wait(`[...document.querySelectorAll("main button.row")].some((b) => b.innerText.includes("Conversation B"))`, "B back on the main list");
  check(!(await marks("Conversation B")), "unarchiving does not restore the pin");

  await ev(`window.__echo.client.createChannel("Alertes").then(() => 1)`);
  await wait(`!!window.__echo.client.convs.find((c) => c.kind === "channel" && c.name === "Alertes")`, "the information channel");
  await hold("Alertes");
  await clickSheet(await T("conv.pin"));
  await wait(`[...document.querySelectorAll("main button.row")][0]?.innerText.includes("Alertes") && [...document.querySelectorAll("main button.row")][0]?.querySelector(".pinned-mark")`, "the channel pinned first");
  check(await marks("Alertes"), "an information channel can be pinned");

  console.log("\nPIN OK");
  await done(0);
} catch (e) {
  console.log("PIN FAILED:", String(e.message || e));
  for (const l of logs.slice(-10)) console.log("browser:", l.text, l.url || "");
  await done(1);
}
