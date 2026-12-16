// Headless check of the web actions that used to say "not wired up yet" (owner 21:03): chat delete (with confirm),
// edit, mark unread, new channel, new DM, and the backlog Open / Done toggle. Firestore emulator with
// backend/deploy/firestore.rules, seed.mjs run, dev-server.mjs serving the bundle; /api/* is stubbed in the page with
// the backend's request and answer shapes, writing the same Firestore docs the backend writes. Run:
//   NODE_PATH=$(npm root -g) node web-actions.cjs
process.env.FIRESTORE_EMULATOR_HOST = "127.0.0.1:8080";
const req = require("module").createRequire(__dirname + "/package.json");
const { initializeApp } = req("firebase-admin/app");
const { getFirestore } = req("firebase-admin/firestore");
const { chromium } = require("playwright");
initializeApp({ projectId: "demo-dittospace" });
const db = getFirestore();
const fails = []; const check = (ok, w) => { console.log(`${ok ? "PASS" : "FAIL"}  ${w}`); if (!ok) fails.push(w); };
const now = new Date();
const msg = (seq, text, author) => ({ seq, author, kind: "member", text, at: now, thread_of: 0 });
async function chan(id, kind, name, msgs, extra = {}) {
  await db.doc(`channels/${id}`).set({ kind, name, seq: msgs.length, last_at: now, chunks: [{ n: 0, first_seq: 1, first_at: now }], created_by: "ella", created_at: now, ...extra });
  await db.doc(`channels/${id}/chunks/000000`).set({ msgs: msgs.map((m, i) => msg(i + 1, m[1], m[0])) });
}
async function changeMsg(id, seq, f) {
  const ref = db.doc(`channels/${id}/chunks/000000`);
  const msgs = (await ref.get()).data().msgs.map((m) => (m.seq === seq ? f(m) : m));
  await ref.set({ msgs });
  return msgs.find((m) => m.seq === seq);
}
const shot = (p, n) => p.screenshot({ path: require("os").tmpdir() + `/web-actions-${n}.png` });

(async () => {
  for (const d of (await db.collection("channels").get()).docs) await db.recursiveDelete(d.ref);
  await chan("general", "channel", "general", [["corin", "morning"], ["ella", "my first message"], ["ella", "a message to delete"], ["corin", "last one"]]);
  await db.doc("chat_state/ella").set({ channels: { general: { last_read_seq: 4, mentions: 0 } } });
  const calls = [];
  const browser = await chromium.launch();
  const ctx = await browser.newContext({ viewport: { width: 1280, height: 860 } });
  const p = await ctx.newPage();
  const errors = []; p.on("pageerror", (e) => errors.push(String(e)));
  await p.route((u) => u.port === "8787" && u.pathname.startsWith("/api/") && u.pathname !== "/api/session", async (route) => {
    const r = route.request(); const u = new URL(r.url()); const method = r.method();
    const body = r.postData() ? JSON.parse(r.postData()) : null;
    calls.push({ method, path: u.pathname + u.search, body });
    let m;
    if (u.pathname === "/api/chat/channels" && method === "GET") {
      const st = (await db.doc("chat_state/ella").get()).data().channels;
      const docs = (await db.collection("channels").get()).docs.map((d) => ({ id: d.id, ...d.data(), last_at: undefined, created_at: undefined }));
      return route.fulfill({ json: { channels: docs.map((c) => ({ ...c, last_read_seq: st[c.id]?.last_read_seq ?? 0 })) } });
    }
    if (u.pathname === "/api/chat/channels" && method === "POST") {
      const id = body.name.toLowerCase();
      await chan(id, "channel", id, [], { topic: body.topic });
      return route.fulfill({ status: 201, json: { id, kind: "channel", name: id, topic: body.topic } });
    }
    if (u.pathname === "/api/chat/dms" && method === "POST") {
      const members = [...body.users, "ella"].sort(); const id = "dm~" + members.join("~");
      await chan(id, "dm", body.users.join(", "), [], { members });
      return route.fulfill({ json: { id, kind: "dm", members } });
    }
    if ((m = u.pathname.match(/^\/api\/chat\/channels\/([^/]+)\/messages\/(\d+)$/))) {
      const id = decodeURIComponent(m[1]); const seq = +m[2];
      if (method === "PATCH") { const saved = await changeMsg(id, seq, (x) => ({ ...x, text: body.text, edited_at: new Date() })); return route.fulfill({ json: { ...saved, at: now.toISOString(), edited_at: new Date().toISOString() } }); }
      if (method === "DELETE") { await changeMsg(id, seq, (x) => ({ ...x, text: "", deleted: true, reactions: {} })); return route.fulfill({ json: { ok: true } }); }
    }
    if ((m = u.pathname.match(/^\/api\/chat\/channels\/([^/]+)\/read$/))) {
      const id = decodeURIComponent(m[1]);
      await db.doc("chat_state/ella").set({ channels: { [id]: { last_read_seq: body.unread ? body.seq - 1 : body.seq, mentions: 0 } } }, { merge: true });
      return route.fulfill({ json: { ok: true } });
    }
    if (u.pathname === "/api/items" && u.searchParams.get("state") === "done") {
      return route.fulfill({ json: { total: 7, head_sha: "x", rows: [{ id: "CAD-90", kind: "bug", title: "Done thing one", state: "done", priority: "P2", tags: [], assignees: [], enum_tags: {}, updated: "2026-12-16T10:00:00Z" }] } });
    }
    return route.fulfill({ json: { coordinators: [], runtimes: [], items: [], people: [], rows: [] } });
  });
  await p.goto("http://127.0.0.1:8787/");
  await p.getByText("Continue with Google").waitFor();
  await p.evaluate(() => window.dsEmulatorSignIn("ella@example.com"));
  await p.getByText("Chat").first().waitFor({ timeout: 20000 });

  // --- Backlog: Open / Done is a real toggle with the true count from the API.
  await p.locator(".seg.openseg").waitFor({ timeout: 20000 });
  await p.waitForFunction(() => document.querySelector(".seg.openseg button:last-child")?.textContent.includes("7"), null, { timeout: 5000 }).catch(() => {});
  const segText = await p.locator(".seg.openseg").innerText();
  check(/Done\s*7/.test(segText), `Done shows the real count from the API (${segText.replace(/\s+/g, " ")})`);
  await p.locator(".seg.openseg button", { hasText: "Done" }).click();
  await p.getByText("Done thing one").waitFor({ timeout: 5000 }).catch(() => {});
  check(await p.getByText("Done thing one").isVisible(), "Done shows done items");
  await shot(p, "done");
  await p.locator(".seg.openseg button", { hasText: "Open" }).click();
  await p.waitForTimeout(300);
  check(!(await p.getByText("Done thing one").isVisible()), "Open goes back to open items");

  // --- Chat.
  await p.evaluate(() => { history.pushState(null, "", "/chat/general"); dispatchEvent(new PopStateEvent("popstate")); });
  await p.getByText("a message to delete").waitFor({ timeout: 20000 });
  const more = async (text) => {
    const row = p.locator(".msg", { hasText: text }).first();
    await row.hover();
    await row.locator('button[title="More"]').click();
  };
  // Delete asks first; Cancel keeps the message.
  await more("a message to delete");
  await p.locator(".popmenu .mi", { hasText: "Delete message" }).click();
  await p.locator(".dsdlg").waitFor({ timeout: 3000 });
  check(await p.locator(".dsdlg").getByText("Delete this message?").isVisible(), "Delete opens a confirm dialog");
  await shot(p, "delete-confirm");
  await p.locator(".dsdlg button", { hasText: "Cancel" }).click();
  check(!calls.some((c) => c.method === "DELETE"), "Cancel sends nothing");
  await more("a message to delete");
  await p.locator(".popmenu .mi", { hasText: "Delete message" }).click();
  await p.locator(".dsdlg button", { hasText: "Delete" }).click();
  await p.getByText("This message was deleted.").waitFor({ timeout: 5000 }).catch(() => {});
  await p.waitForTimeout(300);
  await shot(p, "deleted");
  check(calls.some((c) => c.method === "DELETE" && c.path === "/api/chat/channels/general/messages/3"), "Delete calls DELETE /api/chat/channels/general/messages/3");
  check(await p.getByText("This message was deleted.").isVisible() && !(await p.getByText("a message to delete").isVisible()), "deleted message shows as deleted");
  // Edit in place.
  await more("my first message");
  await p.locator(".popmenu .mi", { hasText: "Edit message" }).click();
  const ed = p.locator(".editbox textarea");
  await ed.waitFor({ timeout: 3000 });
  await ed.fill("my first message, edited");
  await shot(p, "edit");
  await ed.press("Enter");
  await p.getByText("my first message, edited").waitFor({ timeout: 5000 }).catch(() => {});
  check(calls.some((c) => c.method === "PATCH" && c.body?.text === "my first message, edited"), "Edit sends PATCH with the new text");
  check(await p.locator(".msg", { hasText: "my first message, edited" }).getByText("(edited)").isVisible(), "edited message shows (edited)");
  // Others' messages: no edit or delete.
  await p.mouse.move(5, 5);
  await more("morning");
  await p.locator(".popmenu .mi").first().waitFor({ timeout: 3000 }).catch(() => {});
  const items = await p.locator(".popmenu .mi").allInnerTexts();
  check(items.length > 0 && !items.some((t) => /Edit|Delete/.test(t)), `someone else's message has no edit/delete (${items.join(", ")})`);
  // Mark unread from "morning" (seq 1): badge 4, and it stays while the channel is open.
  await p.locator(".popmenu .mi", { hasText: "Mark unread" }).click();
  await p.waitForTimeout(2500);
  const st = (await db.doc("chat_state/ella").get()).data().channels.general.last_read_seq;
  check(st === 0, `server read mark moved back to 0 (${st})`);
  const bdg = await p.locator("nav.rooms a", { hasText: "general" }).locator(".bdg").innerText().catch(() => "");
  check(bdg === "4", `general shows 4 unread and stays that way while open (${bdg})`);
  // New channel.
  await p.locator('nav.rooms button[title="New channel"]').click();
  await p.locator(".dsdlg input").first().fill("releases");
  await p.locator(".dsdlg input").nth(1).fill("Release notes");
  await shot(p, "new-channel");
  await p.locator(".dsdlg button", { hasText: "Create" }).click();
  await p.waitForFunction(() => location.pathname === "/chat/releases", null, { timeout: 5000 }).catch(() => {});
  check(calls.some((c) => c.method === "POST" && c.path === "/api/chat/channels" && c.body?.name === "releases"), "New channel posts to /api/chat/channels");
  check(await p.evaluate(() => location.pathname) === "/chat/releases", "and opens it");
  check(await p.evaluate(() => (document.querySelector("nav.rooms")?.textContent ?? "").includes("releases")), "new channel is in the list");
  // Going back to general clears the held unread badge.
  // New DM.
  await p.locator('nav.rooms button[title="New message"]').click();
  await p.locator(".dsdlg").waitFor();
  const chips = await p.locator(".dsdlg .chip").allInnerTexts();
  check(chips.length > 0 && !chips.some((c) => /^ella$/i.test(c.trim())), `DM picker lists people, not me (${chips.join(", ")})`);
  await p.locator(".dsdlg .chip").first().click();
  await p.locator(".dsdlg button", { hasText: "Open" }).click();
  await p.waitForFunction(() => location.pathname.startsWith("/chat/dm~"), null, { timeout: 5000 }).catch(() => {});
  check(calls.some((c) => c.method === "POST" && c.path === "/api/chat/dms" && c.body?.users?.length === 1), "New message posts to /api/chat/dms");
  check((await p.evaluate(() => location.pathname)).startsWith("/chat/dm~"), "and opens the DM");
  // A failure is shown in the dialog, not swallowed.
  await p.route("**/api/chat/channels", (r) => r.request().method() === "POST" ? r.fulfill({ status: 400, json: { error: "invalid", message: "channel name taken" } }) : r.fallback());
  await p.locator('nav.rooms button[title="New channel"]').click();
  await p.locator(".dsdlg input").first().fill("general");
  await p.locator(".dsdlg button", { hasText: "Create" }).click();
  await p.locator(".dsdlg .banner.err").waitFor({ timeout: 3000 }).catch(() => {});
  check((await p.locator(".dsdlg .banner.err").innerText().catch(() => "")).includes("channel name taken"), "server refusal shows in the dialog");
  await p.keyboard.press("Escape");
  await p.waitForTimeout(300);
  check(!(await p.locator(".dsdlg").isVisible()), "Esc closes the dialog");
  const leftovers = await p.evaluate(() => document.body.innerText.includes("not wired up"));
  check(!leftovers, "no 'not wired up' text on screen");
  check(errors.length === 0, `no page errors (${errors.join(" | ")})`);
  await browser.close();
  console.log(fails.length ? `${fails.length} FAILED` : "ALL PASS");
  process.exit(fails.length ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(2); });
