// Works the workspace buttons of the production website in Chrome, on Overview and in Settings, against a server that
// remembers them, and shows and edits a roadmap entry's description. Checks what is sent, and that people who may not
// change something are not offered it.
//   node web/test/buttons.mjs [picture-directory]
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
import { writeFileSync } from "node:fs";
import { join } from "node:path";
import { answer, project } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const pictures = process.argv[2];

function server(may, first) {
  let saved = { sha: "b1", buttons: first ?? answer("overview/buttons").buttons.slice(0, 4) }, version = 1;
  const roadmap = structuredClone(answer(`roadmap/${project}`));
  // The sample data adds odd copies of the first entry, for the pages test.
  roadmap.entries = [roadmap.entries.find((e) => e.slug === "panels"), roadmap.entries.find((e) => e.slug === "touch")];
  const sent = [];
  const api = async (method, path, text) => {
    const body = text ? JSON.parse(text) : {};
    if (method !== "GET") sent.push({ method, path, ...body });
    if (path === "overview/buttons") {
      if (method === "PUT") {
        if (body.base_sha !== saved.sha) return { refused: 409, error: "stale", message: "Somebody else changed the buttons." };
        saved = { sha: `b${++version}`, buttons: body.buttons };
      }
      return saved;
    }
    if (path.startsWith("roadmap/")) {
      if (method === "PATCH") return Object.assign(roadmap.entries.find((e) => path.endsWith(`/${e.slug}`)), body);
      return roadmap;
    }
    if (method !== "GET") return { ok: true };
    const data = structuredClone(answer(path));
    if (path === "overview") data.workspace_buttons = saved;
    if (path === "access" && !may) data.permissions = data.permissions.filter((p) => p !== "ADMIN" && p !== "ROADMAP_WRITE");
    return data;
  };
  const elsewhere = () => { saved = { sha: `b${++version}`, buttons: [...saved.buttons, { name: "Menu", url: "https://example.org/menu", icon: "" }] }; };
  return { api, sent, elsewhere, names: () => saved.buttons.map((b) => b.name).join(", ") };
}

const same = (what, found, wanted) => { if (JSON.stringify(found) !== JSON.stringify(wanted)) throw new Error(`${what}: ${JSON.stringify(found)}, not ${JSON.stringify(wanted)}`); };
const named = (label) => `document.querySelector('[aria-label="${label}"]')`;
const says = (css, text) => `[...document.querySelectorAll('${css}')].find((e) => e.innerText.trim() === "${text}")`;
const ROW = `[...document.querySelectorAll(".wbtns > a:not(.over)")].map((a) => a.innerText.trim())`;
const REST = `[...document.querySelectorAll(".wbtns > a.over")].map((a) => a.textContent.trim())`;
const LIST = `[...document.querySelectorAll("#s-buttons [data-drag] .set-name")].map((e) => e.innerText.trim()).join(", ")`;
const SWITCH = `document.querySelector("#s-buttons [role=switch]")`;
const OK = `document.querySelector(".dsdlg .dlgfoot .btn:not(.out)")`;
const field = (n) => `document.querySelectorAll(".dsdlg .imbody input")[${n}]`;
const many = Array.from({ length: 12 }, (_, i) => ({ name: `Team page ${i + 1}`, url: `https://example.org/${i + 1}`, icon: "" }));

const TESTS = {
  "on Overview": [{ may: true }, "/", async ({ run, until, click, picture, menu, small, enter, site }) => {
    await until(`document.querySelector(".wbtns")`);
    await picture("overview");
    const [row, rest] = [await run(ROW), await run(REST)];
    same("all buttons", [...row, ...rest], ["Handbook", "Team calendar", "Support inbox", "Time in phase"]);
    if (small ? !rest.length : rest.length) throw new Error(`in the row: ${row}, in the menu: ${rest}`);
    same("one row, 40 high", await run(`document.querySelector(".wbtns").offsetHeight`), 40);
    same("another site opens in a new tab", await run(`document.querySelector(".wbtns a").target + document.querySelector(".wbtns a").rel`), "_blanknoopener noreferrer");
    if (small) {
      await click(named("More"));
      await until(says(".pop .mi", "Time in phase"));
      await picture("overview-more");
      await click(says(".pop .mi", "Time in phase"));
    } else await click(says(".wbtns a", "Time in phase"));
    await until(`location.pathname === "/activity"`);
    await run("history.back()");
    await until(says(".wbtns a", "Handbook"));

    await menu(says(".wbtns a", "Handbook"));
    await click(says(".pop .mi", "Edit"));
    await enter(field(0), "Team handbook");
    await click(OK);
    await until(says(".wbtns a", "Team handbook"));
    same("saved", site.sent.at(-1).buttons[0], { name: "Team handbook", url: "https://example.org/handbook", icon: "menu_book" });

    await menu(says(".wbtns a", "Team handbook"));
    await picture("overview-menu");
    await click(says(".pop .mi", "Hide workspace buttons"));
    await until(`!document.querySelector(".wbtns")`);
    await picture("overview-hidden");
    await click(says("button", "Undo"));
    await until(`document.querySelector(".wbtns")`);
  }],
  "more than fit": [{ may: true, first: many }, "/", async ({ run, until, picture, tab }) => {
    await until(named("More"));
    const [row, rest] = [await run(ROW), await run(REST)];
    same("all buttons", [...row, ...rest], many.map((b) => b.name));
    await picture("overview-many");
    const inside = await run(`(() => { const r = document.querySelector(".wbtns").getBoundingClientRect(); return document.querySelector(".wbmore").getBoundingClientRect().right <= r.right + 1; })()`);
    if (!inside) throw new Error("the button for the rest is outside the row");
    await tab("Emulation.setDeviceMetricsOverride", { width: 700, height: 900, deviceScaleFactor: 1, mobile: false });
    await until(`${ROW}.length !== ${row.length}`);
  }],
  "none": [{ may: true, first: [] }, "/", async ({ run, until }) => {
    await until(says("h3", "Projects"));
    same("nothing on Overview", await run(`!!document.querySelector(".wbtns")`), false);
  }],
  "in Settings": [{ may: true }, "/settings", async ({ run, until, click, enter, picture, section, site, drag }) => {
    await section();
    await until(`${LIST} === "Handbook, Team calendar, Support inbox, Time in phase"`);
    await picture("settings");
    await click(named("New workspace button"));
    await enter(field(0), "Roster");
    await enter(field(1), "not an address");
    await click(OK);
    await until(`document.querySelector(".dsdlg [role=alert]")`);
    await enter(field(1), "roster.example.org/week");
    await click(named("People"));
    await picture("settings-new");
    await click(OK);
    await until(`!document.querySelector(".dsdlg")`);
    same("added", site.sent.at(-1).buttons.at(-1), { name: "Roster", url: "https://roster.example.org/week", icon: "group" });

    await click(`document.querySelectorAll("#s-buttons button.set-wb")[1]`);
    await enter(field(0), "Calendar");
    await click(OK);
    await until(`${LIST}.startsWith("Handbook, Calendar")`);

    await drag(4, 0);
    await until(`${LIST}.startsWith("Roster, Handbook")`);
    await until(`!document.querySelector(".lifted")`);
    same("order saved", site.names(), "Roster, Handbook, Calendar, Support inbox, Time in phase");

    await click(named("Remove Calendar"));
    await until(`${says("button", "Undo")}`);
    same("removed", site.names(), "Roster, Handbook, Support inbox, Time in phase");
    await click(says("button", "Undo"));
    await until(`${LIST} === "Roster, Handbook, Calendar, Support inbox, Time in phase"`);

    site.elsewhere();
    await click(named("Remove Calendar"));
    await until(`${LIST}.endsWith("Calendar, Support inbox, Time in phase, Menu")`);
    same("someone else's change stays", site.names(), "Roster, Handbook, Calendar, Support inbox, Time in phase, Menu");

    await click(SWITCH);
    await until(`${SWITCH}.getAttribute("aria-checked") === "false"`);
    await picture("settings-hidden");
  }],
  "without the permission": [{ may: false }, "/settings", async ({ run, until, section, picture }) => {
    await section();
    await until(says("#s-buttons .set-name", "Handbook"));
    await picture("settings-read-only");
    same("offered", await run(`document.querySelectorAll("#s-buttons button").length`), 1);
  }],
  "a roadmap entry's description": [{ may: true }, `/p/${project}/roadmap`, async ({ run, until, click, menu, picture, enter, site }) => {
    await until(says(".rmtitle", "Panels fold and dock"));
    same("folded", await run(`!!document.querySelector(".rmbody")`), false);
    await click(says(".rmhead", "Panels fold and dock") + ` ?? document.querySelector(".rmhead")`);
    await until(`document.querySelector(".rmbody strong")?.innerText === "fold"`);
    same("without the log", await run(`document.querySelector(".rmbody").innerText.trim()`), "Every panel can fold.");
    await picture("roadmap");
    await click(`document.querySelectorAll(".rmhead")[1]`);
    same("none for the other", await run(`document.querySelectorAll(".rmbody").length`), 1);

    await menu(`document.querySelector(".rmentry")`);
    await click(says(".pop .mi", "Edit"));
    await until(`document.querySelector(".dsdlg [contenteditable=true]")?.innerText.trim() === "Every panel can fold."`);
    await picture("roadmap-edit");
    await enter(field(0), "Panels fold");
    await click(OK);
    await until(`!document.querySelector(".dsdlg")`);
    same("a text left alone isn't sent", "body_md" in site.sent.at(-1), false);

    await menu(`document.querySelector(".rmentry")`);
    await click(says(".pop .mi", "Edit"));
    await until(`document.querySelector(".dsdlg [contenteditable=true]")`);
    await enter(`document.querySelector(".dsdlg [contenteditable=true]")`, "Every panel folds and docks.");
    await click(OK);
    await until(`document.querySelector(".rmbody")?.innerText.trim() === "Every panel folds and docks."`);
    same("the log stays", site.sent.at(-1).body_md, "Every panel folds and docks.\n\n## Log\n- c0 · 2026-01-02T03:04:05Z · alex · created");
  }],
};

const chrome = await startChrome();
let failed = 0;
const screens = { wide: { width: 1300, height: 900, mobile: false }, phone: { width: 390, height: 844, mobile: true } };
await Promise.all(Object.entries(screens).flatMap(([size, screen]) => Object.entries(TESTS).map(async ([name, [{ may, first }, path, test]]) => {
  const small = size === "phone", site = server(may, first);
  const web = await startSite({ demo: true, demoApi: true, firebase: {} }, site.api);
  const problems = await inTab(chrome, screen, async ({ tab, run, open }) => {
    const until = async (condition) => {
      for (const end = Date.now() + 10_000; Date.now() < end; await sleep(50)) if (await run(`!!(${condition})`)) return;
      throw new Error(`never came true: ${condition}`);
    };
    const click = async (element) => { await until(element); await run(`(${element}).click()`); await sleep(150); };
    const enter = async (element, value) => {
      await until(element);
      await run(`(() => { const e = ${element}; e.focus(); e.select ? e.select() : getSelection().selectAllChildren(e); })()`);
      await tab("Input.insertText", { text: value });
      await sleep(100);
    };
    const menu = async (element) => {
      await until(element);
      await run(`(() => { const e = ${element}, r = e.getBoundingClientRect(); e.dispatchEvent(new MouseEvent("contextmenu", { bubbles: true, cancelable: true, clientX: r.left + 20, clientY: r.top + 10 })); })()`);
      await sleep(150);
    };
    const drag = async (from, to) => {
      const at = (n, part) => run(`(() => { const r = document.querySelectorAll("#s-buttons [data-drag]")[${n}].getBoundingClientRect(); return [r.left + 60, r.top + r.height * ${part}]; })()`);
      await run(`document.getElementById("s-buttons").scrollIntoView({ block: "center" })`);
      await sleep(300);
      const [x, y] = await at(from, 0.5), [, end] = await at(to, 0.1);
      const mouse = (type, my, buttons) => tab("Input.dispatchMouseEvent", { type, x, y: my, button: type === "mouseMoved" && !buttons ? "none" : "left", buttons, clickCount: 1 });
      await mouse("mouseMoved", y, 0);
      await mouse("mousePressed", y, 1);
      for (let i = 1; i <= 8; i++) { await mouse("mouseMoved", y + ((end - y) * i) / 8, 1); await sleep(30); }
      await sleep(150);
      await mouse("mouseReleased", end, 0);
    };
    const section = async () => {
      if (small) await click(`[...document.querySelectorAll(".snav-row")].find((b) => b.innerText.includes("Workspace buttons"))`);
      await until(`document.getElementById("s-buttons")`);
      await run(`document.getElementById("s-buttons").scrollIntoView()`);
    };
    const picture = async (part) => {
      if (!pictures) return;
      await sleep(700);
      writeFileSync(join(pictures, `buttons-${size}-${part}.png`), Buffer.from((await tab("Page.captureScreenshot")).data, "base64"));
    };
    await open(`${web.origin}${path}`);
    try {
      await test({ tab, run, until, click, enter, menu, drag, section, picture, small, site });
      const wide = await run(`document.documentElement.scrollWidth - innerWidth`);
      if (wide > 0) throw new Error(`the page is ${wide} pixels too wide`);
    } catch (e) { await picture(`failed-${name.replace(/\W+/g, "-")}`); throw e; }
  });
  web.stop();
  if (problems.length) failed++;
  console.log(`${problems.length ? "FAIL" : "ok  "} ${size}: ${name}${problems.map((p) => `\n     ${p}`).join("")}`);
})));
await chrome.stop();
console.log(failed ? `${failed} failed` : "all passed");
process.exit(failed ? 1 : 0);
