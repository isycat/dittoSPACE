// Headless check: project channels sit under "Projects" in chat, link to the backlog, and project pages link to chat).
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
  const mk = async (id, project, n) => {
    await db.doc(`channels/${id}`).set({ kind: "channel", name: id, ...(project ? { project } : {}), seq: n, last_at: now, chunks: [{ n: 0, first_seq: 1, first_at: now }], created_by: "system", created_at: now });
    await db.doc(`channels/${id}/chunks/000000`).set({ msgs: Array.from({ length: n }, (_, i) => ({ seq: i + 1, author: "corin", kind: "member", text: `${id} msg ${i + 1}`, at: now, thread_of: 0 })) });
  };
  await mk("general", "", 1); await mk("random", "", 1); await mk("examplecad", "examplecad", 2); await mk("exampleengine", "exampleengine", 1);
  await db.doc("chat_state/alex").set({ channels: { general: { last_read_seq: 1 }, random: { last_read_seq: 1 }, examplecad: { last_read_seq: 1 }, exampleengine: { last_read_seq: 1 } } });
  const b = await chromium.launch(); const p = await b.newPage({ viewport: { width: 1280, height: 800 }, deviceScaleFactor: 2 });
  await p.route((u) => u.port === "8787" && u.pathname.startsWith("/api/") && u.pathname !== "/api/session", async (r) => {
    const u = new URL(r.request().url());
    if (u.pathname === "/api/projects") return r.fulfill({ json: { projects: [{ id: "examplecad", key: "CAD", name: "Example CAD" }, { id: "exampleengine", key: "MS", name: "example-engine" }] } });
    if (u.pathname === "/api/chat/channels") {
      const docs = (await db.collection("channels").get()).docs.map((d) => ({ id: d.id, ...d.data(), last_at: undefined, created_at: undefined }));
      return r.fulfill({ json: { channels: docs.map((c) => ({ ...c, last_read_seq: 1 })) } });
    }
    return r.fulfill({ json: { coordinators: [], people: [], items: [] } });
  });
  await p.goto("http://127.0.0.1:8787/"); await p.getByText("Continue with Google").waitFor();
  await p.evaluate(() => window.dsEmulatorSignIn("alex@example.com"));
  await p.getByText("Chat").first().waitFor({ timeout: 20000 });
  const link = await p.locator("a.projchat").getAttribute("href").catch(() => null);
  check(link === "/chat/examplecad", `backlog page has a project chat link (${link})`);
  await p.screenshot({ path: require("os").tmpdir() + "/proj-backlog.png", clip: { x: 0, y: 0, width: 760, height: 72 } });
  await p.locator("a.projchat").click();
  await p.getByText("examplecad msg 2").waitFor({ timeout: 15000 });
  await p.waitForTimeout(600);
  const side = await p.evaluate(() => { const out = []; let sec = ""; for (const el of document.querySelector("nav.rooms").children) { if (el.classList.contains("h")) sec = el.textContent.trim(); else if (el.tagName === "A" && el.getAttribute("href") !== "/chat") out.push(sec + ":" + el.textContent.trim()); } return out; });
  console.log(side);
  check(side.includes("Channels:general") && side.includes("Channels:random") && !side.some((s) => s.startsWith("Channels:examplecad")), "plain channels under Channels");
  check(side.some((s) => s.startsWith("Projects:") && s.includes("Example CAD")) && side.some((s) => s.startsWith("Projects:") && s.includes("example-engine")), "project channels under Projects with project names");
  const hl = await p.locator(".chat .thread > header .projlink").getAttribute("href").catch(() => null);
  check(hl === "/p/examplecad/items", `channel header links to the backlog (${hl})`);
  await p.screenshot({ path: require("os").tmpdir() + "/proj-chat.png", clip: { x: 0, y: 0, width: 1280, height: 560 } });
  // Wake setting in the channel info pane (backend a868687).
  const patches = [];
  await p.route((u) => u.port === "8787" && /^\/api\/chat\/channels\/[^/]+$/.test(u.pathname), async (r) => {
    if (r.request().method() !== "PATCH") return r.fallback();
    const body = JSON.parse(r.request().postData()); patches.push(body);
    await db.doc("channels/examplecad").update({ wake_on: body.wake_on });
    return r.fulfill({ json: {} });
  });
  await p.locator("button[title=\"Topic, pins and members\"]").click();
  const seg = p.locator("[aria-label=\"Wake coordinators on\"] button");
  check((await seg.nth(0).getAttribute("aria-pressed")) === "true", "wake setting starts on every message");
  await seg.nth(1).click();
  await p.waitForTimeout(800);
  check(JSON.stringify(patches) === '[{"wake_on":"mentions"}]' && (await seg.nth(1).getAttribute("aria-pressed")) === "true", `mentions-only sent and shown (${JSON.stringify(patches)})`);
  check((await db.doc("channels/examplecad").get()).data().wake_on === "mentions", "stays on mentions after the live update");
  await p.screenshot({ path: require("os").tmpdir() + "/proj-wake.png", clip: { x: 640, y: 80, width: 640, height: 400 } });
  await p.locator(".chat .thread > header .projlink").click();
  await p.waitForTimeout(800);
  check((await p.evaluate(() => location.pathname)) === "/p/examplecad/items", "header link opens the backlog");
  await b.close();
  console.log(fails.length ? `${fails.length} FAILED` : "ALL PASS"); process.exit(fails.length ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(2); });
