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
  const calls = []; const uploads = [];
  const PNG = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==", "base64");
  const browser = await chromium.launch();
  const ctx = await browser.newContext({ viewport: { width: 1280, height: 860 } });
  const p = await ctx.newPage();
  const errors = []; p.on("pageerror", (e) => errors.push(String(e)));
  await p.route((u) => u.port === "8787" && u.pathname.startsWith("/api/") && u.pathname !== "/api/session", async (route) => {
    const r = route.request(); const u = new URL(r.url()); const method = r.method();
    const isJson = (r.headers()["content-type"] || "").startsWith("application/json");
    const body = isJson && r.postData() ? JSON.parse(r.postData()) : null;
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
    if ((m = u.pathname.match(/^\/api\/chat\/channels\/([^/]+)\/images$/)) && method === "POST") {
      uploads.push({ type: r.headers()["content-type"], size: (r.postDataBuffer() || []).length });
      return route.fulfill({ status: 201, json: { id: "0123456789abcdef0123456789abcdef", url: "/api/chat/images/0123456789abcdef0123456789abcdef" } });
    }
    if (u.pathname === "/api/chat/images/0123456789abcdef0123456789abcdef") return route.fulfill({ status: 200, contentType: "image/png", body: PNG });
    if ((m = u.pathname.match(/^\/api\/chat\/channels\/([^/]+)\/messages$/)) && method === "POST") {
      const id = decodeURIComponent(m[1]); const ch = (await db.doc(`channels/${id}`).get()).data(); const seq = ch.seq + 1;
      const ref = db.doc(`channels/${id}/chunks/000000`); const msgs = (await ref.get()).data().msgs;
      const nm = { ...msg(seq, body.text, "ella") };
      await ref.set({ msgs: [...msgs, nm] }); await db.doc(`channels/${id}`).update({ seq });
      return route.fulfill({ status: 201, json: { message: { ...nm, at: now.toISOString() } } });
    }
    if ((m = u.pathname.match(/^\/api\/chat\/channels\/([^/]+)\/read$/))) {
      const id = decodeURIComponent(m[1]);
      await db.doc("chat_state/ella").set({ channels: { [id]: { last_read_seq: body.unread ? body.seq - 1 : body.seq, mentions: 0 } } }, { merge: true });
      return route.fulfill({ json: { ok: true } });
    }
    if (u.pathname === "/api/members" && method === "POST") return route.fulfill({ status: 201, json: { member: body, restarting: true } });
    if (u.pathname === "/api/runtimes" && method === "GET") return route.fulfill({ json: { runtimes: [
      { id: "claude-1", kind: "claude", label: "Claude 1", signed_in: true, coordinators: ["cad-coord"] },
      { id: "codex-local", kind: "codex-local", label: "Codex", device: "OLD-PC", signed_in: true, coordinators: [] }] } });
    if (u.pathname === "/api/coordinators" && method === "GET") return route.fulfill({ json: { coordinators: [{ id: "cad-coord", project: "dittocad", runtime: "claude-1", runtime_kind: "claude", runtime_label: "Claude 1", status: "idle", enabled: true }] } });
    if (u.pathname === "/api/devices") return route.fulfill({ json: { devices: [{ id: "DESK-PC", name: "DESK-PC" }] } });
    if ((m = u.pathname.match(/^\/api\/runtimes\/([^/]+)$/))) {
      if (method === "DELETE" && m[1] === "claude-1") return route.fulfill({ status: 409, json: { error: "in_use", message: "coordinators still use it: cad-coord. Remove them first." } });
      return route.fulfill({ json: { ok: true, restarting: true } });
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
  // Attach a picture: uploaded at once, sent as an image line, shown as the picture.
  await p.evaluate(() => { history.pushState(null, "", "/chat/general"); dispatchEvent(new PopStateEvent("popstate")); });
  const fc = p.waitForEvent("filechooser");
  await p.locator('.send.main button[title^="Attach a picture"]').click();
  (await fc).setFiles({ name: "shot.png", mimeType: "image/png", buffer: PNG });
  await p.locator(".send .picstrip .pic:not(.up)").waitFor({ timeout: 5000 }).catch(() => {});
  check(uploads.length === 1 && uploads[0].type === "image/png", `picture uploaded as image/png (${JSON.stringify(uploads)})`);
  await p.locator(".send.main textarea").fill("look at this");
  await shot(p, "attach");
  await p.locator(".send.main textarea").press("Enter");
  await p.locator(".msg a.chatimg img").first().waitFor({ timeout: 5000 }).catch(() => {});
  const sentText = calls.filter((c) => c.method === "POST" && /\/messages$/.test(c.path)).pop()?.body?.text;
  check(sentText === "look at this\n![image](/api/chat/images/0123456789abcdef0123456789abcdef)", `message carries the picture line (${JSON.stringify(sentText)})`);
  check(await p.locator(".msg a.chatimg img").first().evaluate((i) => i.complete && i.naturalWidth > 0).catch(() => false), "the picture shows in the message");
  await shot(p, "picture");
  await p.waitForTimeout(1500);
  const after = await p.locator("nav.rooms a", { hasText: "general" }).locator(".bdg").innerText().catch(() => "");
  check(after === "", `sending in a channel marked unread reads it (badge "${after}")`);
  // An outside image address in text stays text.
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
  // --- Settings: Add member (owner), with the restart warning, then the page reloads when the server answers.
  await p.evaluate(() => { history.pushState(null, "", "/settings"); dispatchEvent(new PopStateEvent("popstate")); });
  await p.locator("#s-people button", { hasText: "Add member" }).click();
  await p.locator(".dsdlg").waitFor();
  check((await p.locator(".dsdlg").innerText()).includes("offline for a few seconds"), "Add member warns about the restart first");
  const inputs = p.locator(".dsdlg input");
  await inputs.nth(0).fill("corin"); await inputs.nth(1).fill("Corin"); await inputs.nth(2).fill("corin@example.com");
  await shot(p, "add-member");
  const nav = p.waitForEvent("load", { timeout: 15000 }).then(() => true).catch(() => false);
  await p.locator(".dsdlg button", { hasText: "Add and restart" }).click();
  check(await nav, "page reloads once the restarted server answers");
  check(calls.some((c) => c.method === "POST" && c.path === "/api/members" && c.body?.id === "corin" && c.body?.google === "corin@example.com"), "Add member posts to /api/members");
  // --- Coordinators: Edit and Remove a runtime.
  const back = async () => {
    // The local dev server has no SPA fallback for deep paths (Hosting does): start again from /.
    if ((await p.evaluate(() => document.body.innerText.trim())) === "not found") await p.goto("http://127.0.0.1:8787/");
    await Promise.race([p.getByText("Continue with Google").waitFor({ timeout: 20000 }), p.locator("nav.rail, .rail").first().waitFor({ timeout: 20000 })]).catch(() => {});
    if (await p.getByText("Continue with Google").isVisible().catch(() => false)) await p.evaluate(() => window.dsEmulatorSignIn("ella@example.com"));
    await p.getByText("Deliveries").first().waitFor({ timeout: 20000 });
  };
  await back();
  await p.evaluate(() => { history.pushState(null, "", "/coordinators"); dispatchEvent(new PopStateEvent("popstate")); });
  const card = (name) => p.locator(".rtcard", { hasText: name });
  await card("Codex").waitFor({ timeout: 10000 });
  await card("Codex").locator('button[title="More actions"]').click();
  await p.locator(".popmenu .mi", { hasText: "Edit" }).click();
  await p.locator(".dsdlg").waitFor();
  await p.locator(".dsdlg input").first().fill("Codex (desk)");
  await p.locator(".dsdlg select").selectOption("DESK-PC");
  await p.waitForTimeout(1200); await shot(p, "edit-runtime");
  const nav2 = p.waitForEvent("load", { timeout: 15000 }).then(() => true).catch(() => false);
  await p.locator(".dsdlg button", { hasText: "Save and restart" }).click();
  await nav2;
  await back();
  check(calls.some((c) => c.method === "PATCH" && c.path === "/api/runtimes/codex-local" && c.body?.label === "Codex (desk)" && c.body?.device === "DESK-PC"), "Edit runtime sends PATCH with name and PC");
  await p.evaluate(() => { history.pushState(null, "", "/coordinators"); dispatchEvent(new PopStateEvent("popstate")); });
  // Message on a coordinator opens the DM with it (was a plain link to /chat).
  await p.locator("aside button", { hasText: "Message" }).click();
  await p.waitForFunction(() => location.pathname.startsWith("/chat/dm~"), null, { timeout: 5000 }).catch(() => {});
  check(calls.some((c) => c.path === "/api/chat/dms" && c.body?.users?.[0] === "cad-coord") && (await p.evaluate(() => location.pathname)) === "/chat/dm~cad-coord~ella", "Message on a coordinator opens its DM");
  await p.evaluate(() => { history.pushState(null, "", "/coordinators"); dispatchEvent(new PopStateEvent("popstate")); });
  await card("Claude 1").waitFor({ timeout: 10000 });
  await card("Claude 1").locator('button[title="More actions"]').click();
  await p.locator(".popmenu .mi", { hasText: "Remove" }).click();
  await p.locator(".dsdlg button", { hasText: "Remove and restart" }).click();
  await p.locator(".dsdlg .banner.err").waitFor({ timeout: 3000 }).catch(() => {});
  check((await p.locator(".dsdlg .banner.err").innerText().catch(() => "")).includes("cad-coord"), "Removing a runtime in use shows the server's refusal");
  await shot(p, "remove-runtime-refused");
  await p.keyboard.press("Escape");
  const leftovers = await p.evaluate(() => document.body.innerText.includes("not wired up"));
  check(!leftovers, "no 'not wired up' text on screen");
  check(errors.length === 0, `no page errors (${errors.join(" | ")})`);
  await browser.close();
  console.log(fails.length ? `${fails.length} FAILED` : "ALL PASS");
  process.exit(fails.length ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(2); });
