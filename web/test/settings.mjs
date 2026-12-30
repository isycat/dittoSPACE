// Edits, removes and restores a person, and does the same with a project, in Settings of the production website in Chrome,
// against a server that remembers it. Checks what each question says, that all of it can be undone, and that somebody
// without the permissions is offered none of it.
//   node web/test/settings.mjs [picture-directory]
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
import { writeFileSync } from "node:fs";
import { join } from "node:path";
import { answer } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const pictures = process.argv[2];
const NEW = ["PROJECTS_DELETE", "MEMBERS_WRITE", "MEMBERS_REMOVE"];

/**
 * A server that keeps people and projects. `may` is whether the signed-in person has the permissions to change them. With
 * `problem`, "gone" or "trusted", that is what is wrong with the visitor role, and anyone may sign in at first.
 */
function server(may, problem) {
  const at = new Date().toISOString();
  let members = [
    { id: "alex", name: "Alex", role: "owner" },
    { id: "corin", name: "Corin", role: "contributor", can_edit: may, can_remove: may },
  ];
  let removed = [], deleted = [], { projects } = structuredClone(answer("projects"));
  projects = projects.slice(0, 3);
  const signIn = { google: "corin@example.com", github_id: "" };
  const sent = [];
  let open = !!problem;
  const api = async (method, path, text) => {
    const body = text ? JSON.parse(text) : {};
    if (method !== "GET") sent.push(`${method} ${path} ${text}`);
    const [kind, id, action] = path.split("/");
    if (kind === "members" && id) {
      const who = [...members, ...removed].find((m) => m.id === id);
      if (method === "PATCH") { who.name = body.name; Object.assign(signIn, { google: body.google, github_id: body.github_id }); }
      if (action === "remove") { members = members.filter((m) => m !== who); removed = [{ ...who, removed_at: at, removed_by: "alex" }]; }
      if (action === "restore") { removed = []; members = [...members, who]; }
      if (method === "DELETE") removed = [];
      return { id, name: who.name, ...signIn };
    }
    if (kind === "projects" && id) {
      const p = [...projects, ...deleted].find((x) => x.id === id);
      if (method === "PATCH") Object.assign(p, body);
      if (method === "DELETE") { projects = projects.filter((x) => x !== p); deleted = [{ ...p, deleted_at: at, deleted_by: "alex" }]; }
      if (action === "restore") { deleted = []; projects = [...projects, p]; }
      return p;
    }
    if (path === "access/sign-in") { open = body.open; return { open }; }
    if (method !== "GET") return { ok: true };
    if (path === "members") return { members };
    if (path === "removed-members") return may ? { members: removed } : null;
    if (path === "projects") return { projects };
    if (path === "deleted-projects") return { projects: deleted };
    const data = structuredClone(answer(path));
    if (path === "github/status") data.events_app_configured = false;
    if (path === "access") data.config.actors = Object.fromEntries(members.map((m) => [m.id, [m.role]]));
    if (path === "access") {
      Object.assign(data.config.roles, { reader: ["PROJECTS_READ"], sender: ["ITEMS_CREATE"] });
      data.config.roles.contributor.push("ITEMS_CREATE_APPROVED");
      data.grantable_roles = Object.keys(data.config.roles).filter((r) => r !== "reader");
    }
    if (path === "access" && may) { data.open_sign_in = open; if (problem) data.open_sign_in_problem = problem; }
    if (path === "access" && !may) data.permissions = data.permissions.filter((p) => p !== "ADMIN" && !NEW.includes(p));
    return data;
  };
  return { api, sent };
}

const named = (label) => `document.querySelector('[aria-label="${label}"]')`;
const button = (text) => `[...document.querySelectorAll("button")].find((b) => b.innerText.trim() === "${text}")`;
const starts = (text) => `[...document.querySelectorAll(".set-proj-head")].find((b) => b.querySelector(".set-name-main").innerText.trim() === "${text}")`;
const dialog = `document.querySelector(".dsdlg")`;
const ok = `${dialog}?.querySelector(".dlgfoot .btn:not(.out)")`;
const saysAll = (...texts) => `${JSON.stringify(texts)}.every((t) => ${dialog}?.innerText.includes(t))`;

const TESTS = {
  "a person is edited, removed, restored and deleted for good": [true, "s-people", "Corin", async ({ until, click, enter, picture, sent }) => {
    await picture("people");
    await click(named("Edit Corin"));
    await until(`${dialog}?.innerText.includes("Edit @corin")`);
    await until(`[...${dialog}.querySelectorAll("input")].some((i) => i.value === "corin@example.com")`);
    await picture("edit-person");
    await enter(`${dialog}.querySelector("input")`, "Corin Doe");
    await click(ok);
    await until(named("Edit Corin Doe"));

    await click(named("Remove Corin Doe"));
    await until(saysAll("can't sign in any more", "stay", "For 30 days you can restore them", "deleted for good"));
    await picture("remove-person");
    await click(ok);
    await until(`!${named("Remove Corin Doe")} && ${starts("Removed people")}`);
    await click(button("Undo"));
    await until(`${named("Remove Corin Doe")} && !${starts("Removed people")}`);

    await click(named("Remove Corin Doe"));
    await click(ok);
    await click(starts("Removed people"));
    await until(named("Restore Corin Doe"));
    await picture("removed-people");
    await click(named("Restore Corin Doe"));
    await until(named("Remove Corin Doe"));

    await click(named("Remove Corin Doe"));
    await click(ok);
    await click(starts("Removed people"));
    await click(named("Delete Corin Doe for good"));
    await until(saysAll("can't be undone"));
    await click(ok);
    await until(`!${starts("Removed people")} && !${named("Remove Corin Doe")}`);
    if (!sent.some((s) => s.startsWith("DELETE members/corin"))) throw new Error(`sent ${sent}`);
  }],
  "anyone can be let in, and kept out again": [true, "s-people", "Corin", async ({ run, until, click, picture, sent }) => {
    const row = `[...document.querySelectorAll('[role="switch"]')].find((b) => b.innerText.trim() === "Anyone can sign in")`;
    const is = (on) => `${row}?.getAttribute("aria-checked") === "${on}"`;
    await until(is(false));
    await picture("sign-in-closed");
    await click(row);
    await until(saysAll("Let anyone sign in?", "Google or GitHub account can then sign in as a visitor", "They can read 2 of your 3 projects, with items, comments and roadmaps, the public wiki pages, and the names and pictures of your team.", "What they send in waits for approval.", "no Privacy link yet"));
    if (sent.length) throw new Error(`sent before the answer: ${sent}`);
    await picture("let-anyone-in");
    await click(ok);
    await until(is(true));
    if (!sent.some((s) => s.startsWith("PUT access/sign-in") && s.includes('"open":true'))) throw new Error(`sent ${sent}`);
    await picture("sign-in-open");
    await click(row);
    await until(is(false));
    await until(`document.body.innerText.includes("Those who already joined keep their account.")`);
    if (await run(`!!${dialog}`)) throw new Error("turning it off asks");
  }],
  "a visitor role that lets nobody in is named": [true, "s-people", "Corin", async ({ run, until, click, picture, sent }) => {
    const row = `document.querySelector(".set-open .set-switch")`;
    const warning = `document.querySelector(".set-open").innerText.includes("Nobody new can get in: the Visitor role is trusted.")`;
    await until(warning);
    await picture("sign-in-stuck");
    await click(row);
    await until(`${row}.getAttribute("aria-disabled") === "true" && !(${warning})`);
    await picture("sign-in-dimmed");
    const before = sent.length;
    await click(row);
    if ((await run(`!!${dialog}`)) || sent.length !== before) throw new Error("it can be turned on");
  }, "trusted"],
  "a person is added as a visitor": [true, "s-people", "Corin", async ({ run, until, click, enter, picture, sent }) => {
    await click(button("Add member"));
    await until(saysAll("Role", "Contributor"));
    if (await run(saysAll("waits for approval"))) throw new Error("an ordinary role has a hint");
    const inputs = `${dialog}.querySelectorAll("input")`;
    await enter(`${inputs}[0]`, "vera");
    await enter(`${inputs}[1]`, "Vera");
    await enter(`${inputs}[2]`, "vera@example.com");
    await click(`[...${dialog}.querySelectorAll("button")].find((b) => b.innerText.includes("Contributor"))`);
    await until(`[...document.querySelectorAll('[role="option"], [role="menuitem"], [role="menuitemradio"]')].some((e) => e.innerText.includes("Visitor"))`);
    if (await run(`[...document.querySelectorAll('[role="option"], [role="menuitem"], [role="menuitemradio"]')].some((e) => e.innerText.includes("Robot"))`)) throw new Error("a person can be added as a robot");
    await click(`[...document.querySelectorAll('[role="option"], [role="menuitem"], [role="menuitemradio"]')].find((e) => e.innerText.includes("Visitor"))`);
    await until(saysAll("From outside: can see projects that aren't private. What they send in waits for approval."));
    await picture("add-person");
    await click(ok);
    await until(`!${dialog}`);
    if (!sent.some((s) => s.startsWith("POST members ") && s.includes('"id":"vera"') && s.includes('"role":"visitor"'))) throw new Error(`sent ${sent}`);
  }],
  "only roles that may be given are offered": [true, "s-people", "Corin", async ({ run, until, click, picture }) => {
    const options = `[...document.querySelectorAll('[role="option"], [role="menuitem"], [role="menuitemradio"]')]`;
    const pick = async (from, to) => {
      await click(`[...${dialog}.querySelectorAll("button")].find((b) => b.innerText.includes("${from}"))`);
      await until(`${options}.some((e) => e.innerText.includes("${to}"))`);
    };
    await click(button("Add member"));
    await pick("Contributor", "Visitor");
    if (await run(`${options}.some((e) => e.innerText.includes("Reader"))`)) throw new Error("a role that may not be given is offered");
    await click(`${options}.find((e) => e.innerText.includes("Owner"))`);
    await until(saysAll("Can do everything."));
    await picture("add-owner");
    await pick("Owner", "Sender");
    await click(`${options}.find((e) => e.innerText.includes("Sender"))`);
    await until(saysAll("What they send in waits for approval."));
    if (await run(saysAll("From outside"))) throw new Error("says that somebody who can't read projects sees them");
  }],
  "a project's repositories change, and it is deleted and restored": [true, "s-projects", "Example IDE", async ({ run, until, click, enter, picture, sent }) => {
    await click(starts("Example CAD"));
    await until(named("Remove repository example/cad"));
    await enter(named("Add repository for Example CAD"), "example/docs");
    await click(`${named("Add repository for Example CAD")}.parentElement.querySelector("button")`);
    await until(named("Remove repository example/docs"));
    await click(named("Remove repository example/cad"));
    await until(`!${named("Remove repository example/cad")}`);
    await click(button("Undo"));
    await until(named("Remove repository example/cad"));
    if (!sent.at(-1).includes('"example/docs","example/cad"')) throw new Error(`sent ${sent.at(-1)}`);

    await run(`${button("Delete project")}.scrollIntoView({ block: "center" })`);
    await picture("project");
    await click(button("Delete project"));
    await until(saysAll("Example CAD", "items, chat, wiki pages and roadmap", "Nothing is erased"));
    await picture("delete-project");
    await click(ok);
    await until(`!${starts("Example CAD")} && ${starts("Deleted projects")}`);
    await click(button("Undo"));
    await until(`${starts("Example CAD")} && !${starts("Deleted projects")}`);
    if (!(await run(`!!${button("Delete project")}`))) await click(starts("Example CAD"));
    await click(button("Delete project"));
    await click(ok);
    await click(starts("Deleted projects"));
    await until(named("Restore Example CAD"));
    await run(`${named("Restore Example CAD")}.scrollIntoView({ block: "center" })`);
    await picture("deleted-projects");
    await click(named("Restore Example CAD"));
    await until(`${starts("Example CAD")} && !${starts("Deleted projects")}`);
  }],
  "a project's failed build alerts and merges are set": [true, "s-projects", "Example IDE", async ({ run, until, click, enter, picture, sent }) => {
    const merge = named("Merged pull request for Example CAD");
    await click(starts("Example CAD"));
    await until(`${named("Remove branch dev")} && ${merge}`);
    if (await run(`!!${named("Remove branch Default branch")}`)) throw new Error("the default branch can be removed");
    await enter(named("Add branch for Example CAD"), "release/2");
    await click(`${named("Add branch for Example CAD")}.parentElement.querySelector("button")`);
    await until(named("Remove branch release/2"));
    if (!sent.at(-1).includes('"tracked_branches":["dev","release/2"]')) throw new Error(`sent ${sent.at(-1)}`);
    await click(named("Remove branch dev"));
    await until(`!${named("Remove branch dev")}`);
    await click(button("Undo"));
    await until(named("Remove branch dev"));
    await enter(named("Add release tag for Example CAD"), "v*");
    await click(`${named("Add release tag for Example CAD")}.parentElement.querySelector("button")`);
    await until(named("Remove release tag v*"));
    if (!sent.at(-1).includes('"tracked_tags":["v*"]')) throw new Error(`sent ${sent.at(-1)}`);
    await click(merge);
    await click(`[...document.querySelectorAll('[role="option"], [role="menuitem"], [role="menuitemradio"]')].find((e) => e.innerText.includes("Marks its items done"))`);
    await until(`${merge}.innerText.includes("Marks its items done")`);
    if (!sent.at(-1).includes('"pr_merge_closes":true')) throw new Error(`sent ${sent.at(-1)}`);
    await run(`${merge}.scrollIntoView({ block: "center" })`);
    await picture("project-github");
  }],
  "a missing GitHub App says what doesn't work without it": [true, "s-github", "Example CAD", async ({ run, until, picture }) => {
    await until(`document.getElementById("s-github")?.innerText.includes("only pull requests by a repository's owner")`);
    await until(button("Connect GitHub App"));
    await run(`document.getElementById("s-github").scrollIntoView()`);
    await picture("github");
  }],
  "somebody without the permissions is offered none of it": [false, "s-people", "Corin", async ({ run, until, click, compact }) => {
    if (compact) return;
    await click(starts("Example CAD"));
    await until(named("Add repository for Example CAD"));
    for (const what of [named("Edit Corin"), named("Remove Corin"), `document.querySelector(".set-open")`, button("Add member"), button("Delete project"), starts("Deleted projects")]) {
      if (await run(`!!${what}`)) throw new Error(`offered: ${what}`);
    }
  }],
};

const chrome = await startChrome();
let failed = 0;
const screens = { wide: { width: 1300, height: 900, mobile: false }, phone: { width: 390, height: 844, mobile: true } };
await Promise.all(Object.entries(screens).flatMap(([size, screen]) => Object.entries(TESTS).map(async ([name, [may, section, text, test, problem]]) => {
  const { api, sent } = server(may, problem);
  const site = await startSite({ demo: true, demoApi: true, firebase: {} }, api);
  const problems = await inTab(chrome, screen, async ({ tab, run, shows, open }) => {
    const until = async (condition) => {
      for (const end = Date.now() + 10_000; Date.now() < end; await sleep(50)) if (await run(`!!(${condition})`)) return;
      throw new Error(`never came true: ${condition}; sent ${sent}`);
    };
    const click = async (element) => { await until(element); await run(`(${element}).click()`); await sleep(150); };
    const enter = async (element, value) => { await run(`(() => { const e = ${element}; e.focus(); e.select(); })()`); await tab("Input.insertText", { text: value }); await sleep(100); };
    const picture = async (part) => {
      if (!pictures) return;
      await sleep(400);
      writeFileSync(join(pictures, `settings-${size}-${part}.png`), Buffer.from((await tab("Page.captureScreenshot")).data, "base64"));
    };
    await open(`${site.origin}/settings`);
    if (size === "phone") await click(`[...document.querySelectorAll(".snav-row")].find((b) => b.innerText.includes("${{ "s-people": "People", "s-projects": "Projects", "s-github": "GitHub" }[section]}"))`);
    await shows(text);
    await run(`document.getElementById("${section}")?.scrollIntoView()`);
    try {
      await test({ run, until, click, enter, picture, sent, compact: size === "phone" });
      const wide = await run(`document.documentElement.scrollWidth - innerWidth`);
      if (wide > 0) throw new Error(`the page is ${wide} pixels too wide`);
    } catch (e) { await picture(`failed-${name.replace(/\W+/g, "-")}`); throw e; }
  });
  site.stop();
  if (problems.length) failed++;
  console.log(`${problems.length ? "FAIL" : "ok  "} ${size}: ${name}${problems.map((p) => `\n     ${p}`).join("")}`);
})));
await chrome.stop();
console.log(failed ? `${failed} failed` : "all passed");
process.exit(failed ? 1 : 0);
