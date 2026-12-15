// Headless check of chat unread badges (owner 15:53): Firestore emulator with backend/deploy/firestore.rules for
// channel docs + chat_state, /api/chat stubbed in the page. Run the emulators with those rules, then dev-server.mjs, then
//   NODE_PATH=$(npm root -g) node chat-unread.cjs
process.env.FIRESTORE_EMULATOR_HOST = "127.0.0.1:8080";
const req = require("module").createRequire(__dirname + "/package.json");
const { initializeApp } = req("firebase-admin/app");
const { getFirestore, FieldValue } = req("firebase-admin/firestore");
const { chromium } = require("playwright");
initializeApp({ projectId: "demo-dittospace" });
const db = getFirestore();
const fails = []; const check = (ok, w) => { console.log(`${ok ? "PASS" : "FAIL"}  ${w}`); if (!ok) fails.push(w); };
const now = new Date();
const msg = (seq, text, author = "corin") => ({ seq, author, kind: "member", text, at: now, thread_of: 0 });
async function chan(id, kind, name, seq, extra = {}) {
  await db.doc(`channels/${id}`).set({ kind, name, seq, last_at: now, chunks: [{ n: 0, first_seq: 1, first_at: now }], created_by: "ella", created_at: now, ...extra });
  await db.doc(`channels/${id}/chunks/000000`).set({ msgs: Array.from({ length: seq }, (_, i) => msg(i + 1, `${name} message ${i + 1}`)) });
}
async function post(id, seq, text) {
  await db.doc(`channels/${id}/chunks/000000`).update({ msgs: FieldValue.arrayUnion(msg(seq, text)) });
  await db.doc(`channels/${id}`).update({ seq, last_at: new Date() });
}
(async () => {
  await chan("general", "channel", "general", 5);
  await chan("random", "channel", "random", 3);
  await chan("alpha", "channel", "alpha", 1);
  await chan("dm~corin~ella", "dm", "corin", 2, { members: ["corin", "ella"] });
  await db.doc("chat_state/ella").set({ channels: { alpha: { last_read_seq: 1, mentions: 0 }, general: { last_read_seq: 5, mentions: 0 }, random: { last_read_seq: 3, mentions: 0 }, "dm~corin~ella": { last_read_seq: 2, mentions: 0 } } });
  const reads = [];
  const browser = await chromium.launch();
  const ctx = await browser.newContext({ viewport: { width: 1280, height: 800 } });
  const p = await ctx.newPage();
  const errors = []; p.on("pageerror", (e) => errors.push(String(e)));
  await p.route((u) => u.port === "8787" && u.pathname.startsWith("/api/") && u.pathname !== "/api/session", async (route) => {
    const u = new URL(route.request().url());
    if (u.pathname === "/api/session") return route.fallback();
    if (u.pathname === "/api/chat/channels" && route.request().method() === "GET") {
      const st = (await db.doc("chat_state/ella").get()).data().channels;
      const docs = (await db.collection("channels").get()).docs.map((d) => ({ id: d.id, ...d.data(), last_at: undefined, created_at: undefined }));
      return route.fulfill({ json: { channels: docs.map((c) => ({ ...c, last_read_seq: st[c.id]?.last_read_seq ?? 0, unread: c.seq - (st[c.id]?.last_read_seq ?? 0) })) } });
    }
    const m = u.pathname.match(/^\/api\/chat\/channels\/([^/]+)\/read$/);
    if (m) {
      const id = decodeURIComponent(m[1]); const seq = JSON.parse(route.request().postData()).seq;
      reads.push({ id, seq, t: Date.now() });
      await db.doc("chat_state/ella").set({ channels: { [id]: { last_read_seq: seq, mentions: 0 } } }, { merge: true });
      return route.fulfill({ json: {} });
    }
    return route.fulfill({ json: { coordinators: [], runtimes: [], items: [], people: [] } });
  });
  await p.goto("http://127.0.0.1:8787/");
  await p.getByText("Continue with Google").waitFor();
  await p.evaluate(() => window.dsEmulatorSignIn("ella@example.com"));
  await p.getByText("Chat").first().waitFor({ timeout: 20000 });
  await p.evaluate(() => { history.pushState(null, "", "/chat/general"); dispatchEvent(new PopStateEvent("popstate")); });
  await p.getByText("general message 5").waitFor({ timeout: 20000 });
  const badge = (name) => p.evaluate((n) => {
    const a = [...document.querySelectorAll("nav.rooms a")].find((x) => [...x.querySelectorAll("span")].some((s) => s.textContent === n));
    if (!a) return null;
    const s = [...a.querySelectorAll("span")].find((x) => x.textContent === n);
    return { bold: !!s?.classList.contains("unr"), count: a.querySelector(".bdg")?.textContent ?? "" };
  }, name);
  const first = await p.evaluate(() => [...document.querySelectorAll("nav.rooms a[href^=\"/chat/\"]")].map((a) => a.getAttribute("href")).filter((h) => !["/chat/threads", "/chat/mentions", "/chat/announcements"].includes(h))[0]);
  check(first === "/chat/general", `#general is first in the channel list (${first})`);
  check(JSON.stringify(await badge("random")) === JSON.stringify({ bold: false, count: "" }), "all read at start");
  // 1. A message in another channel: bold + count, live.
  await post("random", 4, "hello from corin");
  await p.waitForFunction(() => [...document.querySelectorAll("nav.rooms a")].some((a) => a.textContent.includes("random") && a.querySelector(".bdg")?.textContent === "1"), null, { timeout: 5000 }).catch(() => {});
  const r1 = await badge("random"); check(r1?.bold && r1.count === "1", `other channel shows bold + 1 (${JSON.stringify(r1)})`);
  await post("random", 5, "again");
  await p.waitForTimeout(800);
  const r2 = await badge("random"); check(r2?.count === "2", `count goes to 2 (${JSON.stringify(r2)})`);
  // 2. DM from someone else.
  await post("dm~corin~ella", 3, "psst");
  await p.waitForTimeout(800);
  const d1 = await badge("corin"); check(d1?.bold && d1.count === "1", `DM shows bold + 1 (${JSON.stringify(d1)})`);
  await p.screenshot({ path: require("os").tmpdir() + "/chat-unread-unread.png" });
  // 3. New message in the open channel: never shows a badge, and one read mark goes to the server.
  const seen = [];
  const poll = setInterval(async () => { try { seen.push((await badge("general"))?.count); } catch {} }, 40);
  const before = reads.length;
  await post("general", 6, "while you watch");
  await p.getByText("while you watch").waitFor({ timeout: 5000 });
  await p.waitForTimeout(1800);
  clearInterval(poll);
  check(seen.every((c) => !c), `open channel never shows a badge (${seen.length} samples: ${[...new Set(seen)].join(",") || "none"})`);
  const gr = reads.slice(before).filter((r) => r.id === "general");
  check(gr.length === 1 && gr[0].seq === 6, `open channel marked read once at seq 6 (${JSON.stringify(gr)})`);
  // 4. Burst of 5 while open = one debounced write.
  const b2 = reads.length;
  for (let i = 7; i <= 11; i++) await post("general", i, `burst ${i}`);
  await p.getByText("burst 11").waitFor({ timeout: 5000 });
  await p.waitForTimeout(1800);
  const gb = reads.slice(b2).filter((r) => r.id === "general");
  check(gb.length >= 1 && gb.length <= 2 && gb[gb.length - 1].seq === 11, `burst of 5 = ${gb.length} read write(s), last at seq 11`);
  // 5. Opening random clears its badge at once, and it stays cleared.
  await p.locator("nav.rooms a", { hasText: "random" }).click();
  await p.getByText("again").waitFor({ timeout: 5000 });
  const r3 = await badge("random"); check(r3 && !r3.bold && r3.count === "", `opening a channel clears it at once (${JSON.stringify(r3)})`);
  await p.waitForTimeout(1800);
  const r4 = await badge("random"); check(r4 && r4.count === "", `still clear after the server write (${JSON.stringify(r4)})`);
  const st = (await db.doc("chat_state/ella").get()).data().channels.random.last_read_seq;
  check(st === 5, `server read mark for random = 5 (${st})`);
  // 6. Hidden tab: messages count up; coming back clears.
  await p.evaluate(() => { Object.defineProperty(document, "visibilityState", { value: "hidden", configurable: true }); document.dispatchEvent(new Event("visibilitychange")); });
  await post("random", 6, "while away");
  await p.waitForTimeout(1000);
  const h1 = await badge("random"); check(h1?.count === "1", `hidden tab: open channel counts unread (${JSON.stringify(h1)})`);
  await p.evaluate(() => { Object.defineProperty(document, "visibilityState", { value: "visible", configurable: true }); document.dispatchEvent(new Event("visibilitychange")); });
  await p.waitForTimeout(300);
  const h2 = await badge("random"); check(h2?.count === "", `back to the tab clears it (${JSON.stringify(h2)})`);
  await p.screenshot({ path: require("os").tmpdir() + "/chat-unread-after.png" });
  check(errors.length === 0, `no page errors (${errors.join(" | ")})`);
  await browser.close();
  console.log(fails.length ? `${fails.length} FAILED` : "ALL PASS");
  process.exit(fails.length ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(2); });
