// Presses beside an open menu in the production website with a real mouse and a finger in Chrome: a press on another
// button with a menu goes there at once, and any other press only closes the menu.
//   node web/test/menus.mjs [picture-directory]
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
import { writeFileSync } from "node:fs";
import { join } from "node:path";
import { answer, project } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const pictures = process.argv[2];
const LIST = `/p/${project}/items`, BOARD = `/p/${project}/board`, SHOWN = "One picker for every reference";
const DESKTOP = { width: 1300, height: 900, mobile: false }, PHONE = { width: 390, height: 800, mobile: true };

const button = (name) => `[...document.querySelectorAll(".page button, main button, .app button")].find((b) => (b.getAttribute("aria-label") ?? b.innerText).trim().startsWith(${JSON.stringify(name)}) && b.getClientRects().length)`;
const chip = (name) => `[...document.querySelectorAll("button.chip[aria-haspopup]")].find((b) => (b.getAttribute("aria-label") ?? b.innerText).trim().startsWith(${JSON.stringify(name)}) && b.getClientRects().length)`;
const opened = (element) => `${element}.getAttribute("aria-expanded") === "true" && document.querySelectorAll(".pop").length === 1`;
const closed = `!document.querySelector(".pop")`;
const PRIORITY = chip("Priority"), TAGS = chip("Tags"), SORT = `document.querySelector(".sortbtn")`;
const ACCOUNT = `document.querySelector('.top .anchor > button.ib[aria-haspopup="menu"]')`, PROJECT = `document.querySelector(".projpill")`;
const CARD = `[...document.querySelectorAll(".tc")].find((c) => c.innerText.includes(${JSON.stringify(SHOWN)}))`;

const TESTS = {
  "one press goes from one filter's menu to the next, which lights up": [LIST, DESKTOP, async ({ run, until, press, point, color, picture }) => {
    await press(PRIORITY);
    await until(opened(PRIORITY));
    const before = await color(TAGS);
    await point(TAGS);
    await until(`${TAGS}.matches(":hover")`);
    await sleep(300);
    await picture("next-lights-up");
    if (await color(TAGS) === before) throw new Error("the next button does not light up");
    await press(TAGS);
    await until(`${opened(TAGS)} && ${PRIORITY}.getAttribute("aria-expanded") === "false"`);
    await press(PRIORITY);
    await until(opened(PRIORITY));
  }],
  "a right click on a row or a card opens the item's own menu": [LIST, DESKTOP, async ({ run, until, press, key }) => {
    const row = `[...document.querySelectorAll(".it.rowlink")].find((r) => r.innerText.includes(${JSON.stringify(SHOWN)}))`;
    const menu = `[...document.querySelectorAll('.popmenu [role^="menuitem"]')].map((e) => e.innerText.trim()).join()`;
    const entry = (name) => `[...document.querySelectorAll('.popmenu [role^="menuitem"]')].find((e) => e.innerText.trim() === "${name}")`;
    const rightClick = (e) => run(`(() => { const e = ${e}, r = e.getBoundingClientRect(); e.dispatchEvent(new MouseEvent("contextmenu", { bubbles: true, cancelable: true, clientX: r.left + 90, clientY: r.top + 20 })); })()`);
    for (const path of ["items", "board"]) {
      const at = path === "items" ? row : CARD;
      if (path === "board") { await press(`document.querySelector('a[href$="/board"]')`); }
      await until(`!!${at}`);
      await rightClick(at);
      await until(`${menu} === "Edit,Copy link,Delete item"`);
      await press(entry("Delete item"));
      await until(`document.querySelector('[role="alertdialog"]')?.innerText.includes(${JSON.stringify(SHOWN)})`);
      await key("Escape");
      await until(`!document.querySelector('[role="alertdialog"]')`);
      await rightClick(at);
      await until(`!!${entry("Edit")}`);
      await press(entry("Edit"));
      await until(`document.querySelector('.itemmodal [aria-label="Edit title"]')?.value === ${JSON.stringify(SHOWN)}`);
      await key("Escape"); await key("Escape");
      await until(`!document.querySelector(".itemmodal")`);
    }
  }],
  "a press on the menu's own button closes it": [LIST, DESKTOP, async ({ until, press }) => {
    for (const own of [PRIORITY, SORT, PROJECT, ACCOUNT]) {
      await press(own);
      await until(`document.querySelectorAll(".pop").length === 1`);
      await press(own);
      await until(closed);
      await sleep(150);
      await until(closed);
    }
  }],
  "one press goes between menus of every kind": [LIST, DESKTOP, async ({ until, press }) => {
    const sorting = `document.querySelectorAll(".pop").length === 1 && !!document.querySelector(".popmenu:not(.projmenu)")`;
    await press(PRIORITY);
    await until(opened(PRIORITY));
    await press(SORT);
    await until(sorting);
    await press(PROJECT);
    await until(`${opened(PROJECT)} && !!document.querySelector(".projmenu")`);
    await press(ACCOUNT);
    await until(opened(ACCOUNT));
    await press(TAGS);
    await until(opened(TAGS));
    await press(`document.querySelector(".asgbtn")`);
    await until(`document.querySelectorAll(".pop").length === 1 && !!document.querySelector(".assignpick")`);
    await press(SORT);
    await until(sorting);
  }],
  "a press on a row beside a menu only closes the menu": [LIST, DESKTOP, async ({ run, until, press, point }) => {
    const row = `[...document.querySelectorAll("[data-row]")].at(-1)`, path = await run("location.href");
    await press(PRIORITY);
    await until(opened(PRIORITY));
    await point(row);
    if (await run(`${row}.matches(":hover")`)) throw new Error("the row lights up");
    await press(row);
    await until(closed);
    await sleep(200);
    if (await run(`location.href !== ${JSON.stringify(path)}`)) throw new Error("the row opened");
    await press(row);
    await until(`location.search.includes("item=")`);
  }],
  "a press on a card or a plain button beside a menu only closes the menu": [BOARD, DESKTOP, async ({ run, until, press, point }) => {
    const path = await run("location.href"), plain = `document.querySelector(".rail a, .rail button")`;
    for (const beside of [CARD, plain, button("New item") + ` ?? ${button("New")}`]) {
      await until(`!!(${beside})`);
      await press(PRIORITY);
      await until(opened(PRIORITY));
      await point(TAGS);
      await point(beside);
      if (await run(`(${beside}).matches(":hover")`)) throw new Error(`lights up beside the menu: ${beside}`);
      await press(beside);
      await until(closed);
      await sleep(200);
      if (await run(`location.href !== ${JSON.stringify(path)} || !!document.querySelector(".itemmodal, .newitem")`)) throw new Error("the press did more than close the menu");
    }
  }],
  "Escape gives the focus to the button of the menu that is open": [LIST, DESKTOP, async ({ until, press, key }) => {
    await press(PRIORITY);
    await until(opened(PRIORITY));
    await press(TAGS);
    await until(opened(TAGS));
    await key("Escape");
    await until(`${closed} && document.activeElement === ${TAGS}`);
    await press(`document.querySelector(".asgbtn")`);
    await until(`!!document.querySelector(".assignpick")`);
    await key("Escape");
    await until(`${closed} && document.activeElement === document.querySelector(".asgbtn")`);
  }],
  "in a dialog its own menus follow each other, and those under it stay blocked": [LIST, DESKTOP, async ({ run, until, press, key }) => {
    const [first, second] = [0, 1].map((i) => `document.querySelectorAll('.newitem [aria-haspopup="menu"]')[${i}]`);
    await key("c");
    await until(`!!(${second})`);
    await sleep(300);
    const text = `document.querySelector(".popmenu")?.innerText`;
    await press(first);
    await until(`!!document.querySelector(".popmenu")`);
    const was = await run(text);
    await press(second);
    await until(`!!document.querySelector(".popmenu") && ${text} !== ${JSON.stringify(was)}`);
    await press(ACCOUNT);
    await until(`${closed} && !!document.querySelector(".newitem")`);
    await sleep(200);
    await until(closed);
    // The date picker has menus of its own, and another menu of the dialog takes its place.
    const date = `document.querySelector('.newitem [aria-haspopup="dialog"]')`, month = `document.querySelectorAll('.datepop [aria-haspopup="menu"]')`;
    await press(date);
    await until(`!!document.querySelector(".datepop")`);
    await press(`${month}[0]`);
    await until(`!!document.querySelector(".popmenu")`);
    await press(`${month}[1]`);
    await until(`/20\\d\\d/.test(${text}) && !!document.querySelector(".datepop")`);
    await press(`${month}[1]`);
    await until(`!document.querySelector(".popmenu") && !!document.querySelector(".datepop")`);
    await press(first);
    await until(`!document.querySelector(".datepop") && !!document.querySelector(".popmenu")`);
  }],
  "a finger goes from one menu to the next with one tap, also just beside the button": [LIST, PHONE, async ({ run, until, tap }) => {
    await tap(PRIORITY);
    await until(opened(PRIORITY));
    await tap(TAGS);
    await until(opened(TAGS));
    await tap(PRIORITY, { above: 4 });
    await until(opened(PRIORITY));
    const path = await run("location.href");
    await tap(`document.querySelectorAll("[data-row]")[2]`);
    await until(closed);
    await tap(PRIORITY);
    await until(opened(PRIORITY));
    // The bars at the top and bottom lie over the page and its menus.
    await tap(`document.querySelector(".bottom a, .bottom button")`);
    await until(closed);
    await sleep(200);
    if (await run(`location.href !== ${JSON.stringify(path)}`)) throw new Error("the tap did more than close the menu");
    await tap(PRIORITY);
    await until(opened(PRIORITY));
    await tap(ACCOUNT);
    await until(opened(ACCOUNT));
  }],
  "a menu that a long press opened stays when the finger lifts": [`/p/${project}/roadmap`, PHONE, async ({ until, tap }) => {
    await tap(`document.querySelector("[data-menu] .rmhead")`, { hold: 900 });
    await sleep(300);
    await until(`!!document.querySelector(".popmenu")`);
  }, "Panels fold and dock"],
};

const chrome = await startChrome();
let failed = 0;
for (const [name, [path, screen, test, text = SHOWN]] of Object.entries(TESTS)) {
  const site = await startSite({ local: true, firebase: {} }, async (method, path) => (method === "GET" ? answer(path) : { ok: true }));
  const problems = await inTab(chrome, screen, async ({ tab, run, shows, open }) => {
    const until = async (condition) => {
      for (const end = Date.now() + 5_000; Date.now() < end; await sleep(50)) if (await run(`!!(${condition})`)) return;
      throw new Error(`never came true: ${condition}; menus: ${await run(`[...document.querySelectorAll(".pop")].map((p) => p.className + ": " + p.innerText.slice(0, 60)).join(" | ")`)}; focus on ${await run("document.activeElement?.outerHTML.slice(0, 160)")}`);
    };
    const middle = async (element) => {
      const at = await run(`(() => { const e = ${element}; if (!e) return null; const b = e.getBoundingClientRect(); return { x: b.left + b.width / 2, y: b.top + b.height / 2, top: b.top }; })()`);
      if (!at) throw new Error(`not there: ${element}`);
      return at;
    };
    const mouse = (type, { x, y }, more) => tab("Input.dispatchMouseEvent", { type, x, y, ...more });
    const point = async (element) => { await mouse("mouseMoved", await middle(element)); await sleep(80); };
    const press = async (element) => {
      const at = await middle(element);
      await mouse("mouseMoved", at);
      await mouse("mousePressed", at, { button: "left", buttons: 1, clickCount: 1 });
      await mouse("mouseReleased", at, { button: "left", clickCount: 1 });
      await sleep(80);
    };
    const tap = async (element, { above = 0, hold = 40 } = {}) => {
      const { x, y, top } = await middle(element);
      await tab("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: [{ x, y: above ? top - above : y }] });
      await sleep(hold);
      await tab("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
      await sleep(150);
    };
    const key = async (name) => {
      const text = name.length === 1 ? name : undefined, windowsVirtualKeyCode = text ? name.toUpperCase().charCodeAt(0) : { Escape: 27 }[name];
      await tab("Input.dispatchKeyEvent", { type: text ? "keyDown" : "rawKeyDown", key: name, windowsVirtualKeyCode, text });
      await tab("Input.dispatchKeyEvent", { type: "keyUp", key: name, windowsVirtualKeyCode });
      await sleep(80);
    };
    const color = (element) => run(`(() => { const s = getComputedStyle(${element}); return s.backgroundColor + s.backgroundImage + s.boxShadow + s.filter + getComputedStyle(${element}, "::before").opacity + getComputedStyle(${element}, "::before").backgroundColor; })()`);
    const picture = async (part) => { if (pictures) writeFileSync(join(pictures, `menus-${part}.png`), Buffer.from((await tab("Page.captureScreenshot")).data, "base64")); };
    await open(site.origin + path);
    await shows(text);
    await sleep(300);
    try { await test({ run, until, press, point, tap, key, color, picture }); } catch (e) { await picture(`failed-${name.replace(/\W+/g, "-")}`); throw e; }
  });
  site.stop();
  if (problems.length) failed++;
  console.log(`${problems.length ? "FAIL" : "ok  "} ${name}${problems.map((p) => `\n     ${p}`).join("")}`);
}
await chrome.stop();
console.log(failed ? `${failed} failed` : "all passed");
process.exit(failed ? 1 : 0);
