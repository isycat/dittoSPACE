// Headless check: /chat/threads, /chat/mentions and /chat/announcements open their own views
// when loaded directly by URL (full page load) and from the sidebar. Same setup as chat-unread.cjs.
process.env.FIRESTORE_EMULATOR_HOST = "127.0.0.1:8080";
const req = require("module").createRequire(__dirname + "/package.json");
const { initializeApp } = req("firebase-admin/app"); const { getFirestore } = req("firebase-admin/firestore");
const { chromium } = require("playwright");
initializeApp({ projectId: "demo-dittospace" }); const db = getFirestore();
const fails = []; const check = (ok, w) => { console.log(`${ok ? "PASS" : "FAIL"}  ${w}`); if (!ok) fails.push(w); };
(async () => {
  for (const c of (await db.collection("channels").get()).docs) await c.ref.delete();
  const now = new Date();
  for (const id of ["general", "random"]) {
    await db.doc(`channels/${id}`).set({ kind: "channel", name: id, seq: 1, last_at: now, chunks: [{ n: 0, first_seq: 1, first_at: now }], created_by: "system", created_at: now });
    await db.doc(`channels/${id}/chunks/000000`).set({ msgs: [{ seq: 1, author: "corin", kind: "member", text: `${id} msg 1`, at: now, thread_of: 0 }] });
  }
  await db.doc("chat_state/ella").set({ channels: { general: { last_read_seq: 1 }, random: { last_read_seq: 1 } } });
  const at = now.toISOString();
  const b = await chromium.launch(); const p = await b.newPage({ viewport: { width: 1280, height: 800 }, deviceScaleFactor: 2 });
  // Hosting serves index.html for every app path; the dev server doesn't, so do it here.
  await p.route((u) => u.port === "8787" && /^\/chat\//.test(u.pathname), async (r) => {
    return r.continue({ url: "http://127.0.0.1:8787/" });
  });
  await p.route((u) => u.port === "8787" && u.pathname.startsWith("/api/") && u.pathname !== "/api/session", async (r) => {
    const u = new URL(r.request().url());
    if (u.pathname === "/api/chat/channels") {
      const docs = (await db.collection("channels").get()).docs.map((d) => ({ id: d.id, ...d.data(), last_at: undefined, created_at: undefined }));
      return r.fulfill({ json: { channels: docs.map((c) => ({ ...c, last_read_seq: 1 })) } });
    }
    if (u.pathname === "/api/chat/mentions") return r.fulfill({ json: { hits: [{ channel: "random", seq: 7, author: "cad-coord", at, snippet: "@ella the export is fixed" }] } });
    if (u.pathname === "/api/chat/threads") return r.fulfill({ json: { threads: [{ channel: "general", seq: 1, author: "ella", snippet: "release plan", replies: 3, last_reply_at: at, last_author: "cad-coord" }] } });
    if (u.pathname === "/api/announcements") return r.fulfill({ json: { announcements: [{ id: "a1", author: "ella", kind: "message", text: "Deploy at five", ack_required: true, recipients: [], counts: {}, at }] } });
    return r.fulfill({ json: { coordinators: [], people: [], items: [], projects: [] } });
  });
  await p.goto("http://127.0.0.1:8787/"); await p.getByText("Continue with Google").waitFor();
  await p.evaluate(() => window.dsEmulatorSignIn("ella@example.com"));
  await p.waitForFunction(() => !document.body.textContent.includes("Continue with Google"), null, { timeout: 20000 });
  const cases = [["mentions", "Mentions", "@ella the export is fixed"], ["threads", "Threads", "release plan"], ["announcements", "Announcements", "Deploy at five"]];
  for (const [v, title, text] of cases) {
    await p.goto(`http://127.0.0.1:8787/chat/${v}`);
    await p.getByText(text).waitFor({ timeout: 20000 }).catch(() => {});
    const h = await p.locator(".chat section.thread > header h3").textContent().catch(() => null);
    const cur = await p.locator("nav.rooms a[aria-current=page]").getAttribute("href").catch(() => null);
    check(h === title && cur === `/chat/${v}` && (await p.getByText(text).count()) > 0, `direct load /chat/${v} shows ${title} (header ${h}, sidebar ${cur})`);
    check(p.url().endsWith(`/chat/${v}`), `address stays /chat/${v} (${p.url()})`);
    await p.screenshot({ path: `${require("os").tmpdir()}/chat-view-${v}.png`, clip: { x: 0, y: 0, width: 1280, height: 420 } });
  }
  // Mention row opens its channel; then a sidebar entry returns to the view.
  await p.goto("http://127.0.0.1:8787/chat/mentions");
  await p.getByText("@ella the export is fixed").click();
  await p.getByText("random msg 1").waitFor({ timeout: 15000 }).catch(() => {});
  check((await p.evaluate(() => location.pathname)) === "/chat/random/7" && (await p.getByText("random msg 1").count()) > 0, "a mention opens its channel at the message");
  await p.locator("nav.rooms a[href='/chat/threads']").click();
  await p.getByText("release plan").waitFor({ timeout: 10000 }).catch(() => {});
  check((await p.evaluate(() => location.pathname)) === "/chat/threads" && (await p.getByText("3 replies, last by @cad-coord").count()) > 0, "sidebar Threads opens the view");
  await p.goBack(); await p.waitForTimeout(600);
  check((await p.evaluate(() => location.pathname)) === "/chat/random/7" && (await p.getByText("random msg 1").count()) > 0, "Back returns to the channel");
  await p.goto("http://127.0.0.1:8787/chat/general");
  await p.getByText("general msg 1").waitFor({ timeout: 15000 }).catch(() => {});
  check((await p.getByText("general msg 1").count()) > 0, "a plain channel URL still opens the channel");
  // notify is always sent; the bell turns it off for one message (owner 2026-12-16).
  const posts = [];
  await p.route((u) => u.port === "8787" && /\/api\/chat\/channels\/general\/messages$/.test(u.pathname), async (r) => {
    if (r.request().method() !== "POST") return r.fallback();
    const body = JSON.parse(r.request().postData()); posts.push(body);
    return r.fulfill({ status: 201, json: { message: { seq: 100 + posts.length, author: "ella", kind: "member", text: body.text, at: new Date().toISOString(), thread_of: 0 } } });
  });
  const box = p.locator(".send.main textarea");
  await box.fill("loud one"); await box.press("Enter"); await p.waitForTimeout(500);
  await p.locator(".send.main button[aria-label='Send quietly']").click();
  const bell = await p.locator(".send.main button[aria-label='Send quietly']").evaluate((e) => [e.className, e.getAttribute('aria-pressed'), e.title]); console.log(bell); check(bell[0].includes('quiet') && bell[1] === 'true', "bell shows quiet when off");
  await box.fill("quiet one"); await box.press("Enter"); await p.waitForTimeout(500);
  await box.fill("loud again"); await box.press("Enter"); await p.waitForTimeout(500);
  check(JSON.stringify(posts.map((x) => [x.text, x.notify])) === '[["loud one",true],["quiet one",false],["loud again",true]]', `notify sent on every post, off once (${JSON.stringify(posts)})`);
  await p.screenshot({ path: require("os").tmpdir() + "/chat-quiet.png", clip: { x: 560, y: 640, width: 720, height: 160 } });
  await b.close();
  console.log(fails.length ? `${fails.length} FAILED` : "ALL PASS"); process.exit(fails.length ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(2); });
