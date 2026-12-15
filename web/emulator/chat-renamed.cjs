// Headless check: a renamed coordinator's old messages and @mentions show its current id (owner 16:28).
// Same setup as chat-unread.cjs.
process.env.FIRESTORE_EMULATOR_HOST = "127.0.0.1:8080";
const req = require("module").createRequire(__dirname + "/package.json");
const { initializeApp } = req("firebase-admin/app"); const { getFirestore } = req("firebase-admin/firestore");
const { chromium } = require("playwright");
initializeApp({ projectId: "demo-dittospace" }); const db = getFirestore();
const fails = []; const check = (ok, w) => { console.log(`${ok ? "PASS" : "FAIL"}  ${w}`); if (!ok) fails.push(w); };
(async () => {
  for (const c of (await db.collection("channels").get()).docs) await c.ref.delete();
  const now = new Date();
  await db.doc("channels/general").set({ kind: "channel", name: "general", seq: 2, last_at: now, chunks: [{ n: 0, first_seq: 1, first_at: now }], created_by: "system", created_at: now });
  await db.doc("channels/general/chunks/000000").set({ msgs: [
    { seq: 1, author: "ella", kind: "member", text: "ping @old-coord please", at: now, thread_of: 0 },
    { seq: 2, author: "old-coord", kind: "coordinator", text: "Confirmed, received", at: new Date(+now + 60000), thread_of: 0 },
  ] });
  await db.doc("chat_state/ella").set({ channels: { general: { last_read_seq: 2 } } });
  const b = await chromium.launch(); const p = await b.newPage({ viewport: { width: 1280, height: 800 } });
  await p.route((u) => u.port === "8787" && u.pathname.startsWith("/api/") && u.pathname !== "/api/session", async (r) => {
    const u = new URL(r.request().url());
    if (u.pathname === "/api/coordinators") return r.fulfill({ json: { coordinators: [{ id: "new-antigravity", project: "x", runtime: "antigravity", runtime_kind: "antigravity", aliases: ["old-coord"] }] } });
    if (u.pathname === "/api/chat/channels") return r.fulfill({ json: { channels: [{ id: "general", kind: "channel", name: "general", seq: 2, chunks: [{ n: 0 }], last_read_seq: 2 }] } });
    return r.fulfill({ json: { people: [], items: [], projects: [] } });
  });
  await p.goto("http://127.0.0.1:8787/"); await p.getByText("Continue with Google").waitFor();
  await p.evaluate(() => window.dsEmulatorSignIn("ella@example.com"));
  await p.getByText("Chat").first().waitFor({ timeout: 20000 });
  await p.evaluate(() => { history.pushState(null, "", "/chat/general"); dispatchEvent(new PopStateEvent("popstate")); });
  await p.getByText("Confirmed, received").waitFor({ timeout: 15000 });
  await p.waitForTimeout(800);
  const text = await p.evaluate(() => document.querySelector(".stream").innerText);
  check(!text.includes("old-coord"), "old id not shown anywhere in the stream");
  check((text.match(/new-antigravity/g) || []).length >= 2, "author and mention show the current id");
  const pid = await p.evaluate(() => [...document.querySelectorAll(".stream .msg .hd b")].map((b) => b.getAttribute("data-pid")));
  check(pid.includes("new-antigravity"), `author profile link uses the current id (${pid})`);
  // A link to a message (activity, notification) opens the channel at that message and flashes it.
  await p.evaluate(() => { history.pushState(null, "", "/overview"); dispatchEvent(new PopStateEvent("popstate")); });
  await p.waitForTimeout(500);
  await p.evaluate(() => { history.pushState(null, "", "/chat/general/1"); dispatchEvent(new PopStateEvent("popstate")); });
  const flashed = await p.waitForSelector("#m-1.flash", { timeout: 5000 }).then(() => true).catch(() => false);
  check(flashed, "/chat/general/1 opens the message and flashes it");
  await p.screenshot({ path: require("os").tmpdir() + "/chat-renamed.png", clip: { x: 360, y: 280, width: 700, height: 220 } });
  await b.close();
  console.log(fails.length ? `${fails.length} FAILED` : "ALL PASS"); process.exit(fails.length ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(2); });
