// Scrolls a board with long columns with the middle mouse button: every column goes up and down, also when the hand starts
// a little sideways, and the board goes sideways.
//   node web/test/scroll.mjs [picture-file]
import { writeFileSync } from "node:fs";
import { answer, project } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const SCREEN = { width: 1240, height: 900, mobile: false };
const STATES = ["inbox", "ready", "in_progress", "review", "blocked"];
const items = STATES.flatMap((state) => Array.from({ length: 30 }, (_, i) => ({
  id: `${state.toUpperCase()}-${i + 1}`, project, title: `Task ${state} ${i + 1}`, kind: "task", state, priority: "P2", assignees: [],
  updated: new Date().toISOString(), rank: String(i).padStart(3, "0"),
})));
const api = async (method, path) => (path === "items" ? { items } : answer(path));

/** The way of the pointer from where the button went down, and what has to scroll. */
const WAYS = [
  { name: "straight down", path: [[0, 90]], column: true },
  { name: "a little to the right, then down", path: [[25, 0], [25, 90]], column: true },
  { name: "right, then down", path: [[50, 0], [50, 90]], column: true, board: true },
  { name: "left, then down", path: [[-50, 0], [-50, 90]], column: true, board: true },
  { name: "right", path: [[90, 0]], board: true },
];

const chrome = await startChrome();
const { origin, stop } = await startSite({ local: true, firebase: {} }, api);
let checks = 0;
const problems = await inTab(chrome, SCREEN, async ({ tab, run, shows, open, problems }) => {
  const mouse = (type, x, y, button = "none", buttons = 0) => tab("Input.dispatchMouseEvent", { type, x, y, button, buttons, clickCount: button === "none" ? 0 : 1 });
  const at = () => run(`({ x: document.querySelector(".board").scrollLeft, y: [...document.querySelectorAll(".board .hintlist")].map((l) => l.scrollTop) })`);
  const expect = (what, fine, is) => { checks++; if (!fine) problems.push(`${what}: ${JSON.stringify(is)}`); };
  const press = async (x, y, button = "middle") => {
    await mouse("mousePressed", x, y, button, button === "middle" ? 4 : 1);
    await mouse("mouseReleased", x, y, button);
  };
  await open(`${origin}/p/${project}/board`);
  // The board comes to rest on a column at once instead of gliding there.
  await tab("Emulation.setEmulatedMedia", { features: [{ name: "prefers-reduced-motion", value: "reduce" }] });
  await shows("Task inbox 1");
  await sleep(500);
  const count = (await at()).y.length;
  expect("columns", count >= STATES.length, count);

  for (const hold of [false, true]) for (const way of WAYS) for (let i = 0; i < count; i++) {
    const what = `column ${i + 1}, ${hold ? "held" : "clicked"}, ${way.name}`;
    // In the middle of its way where it can, so that the board can go both ways.
    await run(`(() => {
      const board = document.querySelector(".board");
      board.querySelectorAll(".hintlist").forEach((l) => { l.scrollTop = 0; });
      // From the second column on the board can go both ways.
      board.scrollLeft = ${i ? 250 : 0};
    })()`);
    await sleep(200);
    const { x, y } = await run(`(() => { const b = document.querySelectorAll(".board .hintlist")[${i}].getBoundingClientRect(); return { x: b.left + b.width / 2, y: 400 }; })()`);
    const from = await at();
    await mouse("mouseMoved", x, y);
    await mouse("mousePressed", x, y, "middle", 4);
    if (!hold) await mouse("mouseReleased", x, y, "middle");
    let px = 0, py = 0;
    for (const [tx, ty] of way.path) {
      for (let k = 1; k <= 8; k++) { await mouse("mouseMoved", x + px + ((tx - px) * k) / 8, y + py + ((ty - py) * k) / 8, hold ? "middle" : "none", hold ? 4 : 0); await sleep(8); }
      [px, py] = [tx, ty];
    }
    await sleep(120);
    const to = await at();
    if (hold) await mouse("mouseReleased", x + px, y + py, "middle"); else await press(x + px, y + py);
    await sleep(20);
    expect(`${what}: the column`, way.column ? to.y[i] > 20 : to.y[i] === 0, to);
    expect(`${what}: the board`, way.board && (i || way.path[0][0] > 0) ? (to.x - from.x) * way.path[0][0] > 0 : Math.abs(to.x - from.x) < 10, [from.x, to.x]);
    expect(`${what}: the others`, to.y.every((v, k) => k === i || v === 0), to.y);
    const ended = await at();
    await sleep(40);
    expect(`${what}: ended`, (await at()).y[i] === ended.y[i] && !(await run(`!!document.querySelector(".middlemark")`)), ended.y[i]);
  }

  // The focus ring of a card shows whole, also on the first and the last card of a column.
  const rings = await run(`[...document.querySelectorAll(".board .hintlist")].flatMap((l) => {
    const cards = l.querySelectorAll(".tc");
    return [cards[0], cards[cards.length - 1]].map((c) => {
      c.focus({ focusVisible: true });
      const s = getComputedStyle(c), ring = parseFloat(s.outlineWidth) + parseFloat(s.outlineOffset);
      const r = c.getBoundingClientRect(), b = l.getBoundingClientRect();
      return s.outlineStyle !== "none" && parseFloat(s.outlineWidth) > 0 && r.left - ring >= b.left && r.right + ring <= b.right && r.top - ring >= b.top - .5 && r.bottom + ring <= b.bottom + .5;
    });
  })`);
  expect("focus rings", rings.length === count * 2 && rings.every(Boolean), rings);
  await run(`(() => { document.activeElement.blur(); document.querySelectorAll(".board .hintlist").forEach((l) => { l.scrollTop = 0; }); })()`);

  // It goes up again, and a click on a card or Escape ends it without doing anything else.
  const card = await run(`(() => { const l = document.querySelectorAll(".board .hintlist")[3]; l.scrollTop = 900; const r = l.getBoundingClientRect(); return { x: r.left + r.width / 2, y: 500 }; })()`);
  await press(card.x, card.y);
  await mouse("mouseMoved", card.x, card.y - 90);
  await sleep(200);
  expect("up again", (await at()).y[3] < 900, await at());
  if (process.argv[2]) writeFileSync(process.argv[2], Buffer.from((await tab("Page.captureScreenshot", { format: "png" })).data, "base64"));
  await press(card.x, card.y - 90, "left");
  await sleep(150);
  expect("a click ends it", !(await run(`!!document.querySelector(".middlemark")`)) && (await run("location.pathname + location.search")) === `/p/${project}/board`, await run("location.href"));
  await press(card.x, card.y);
  await tab("Input.dispatchKeyEvent", { type: "keyDown", key: "Escape" });
  await sleep(50);
  expect("Escape ends it", !(await run(`!!document.querySelector(".middlemark")`)), "still there");
  // The next click works as always.
  await sleep(200);
  const top = await run(`(() => { const l = document.querySelectorAll(".board .hintlist")[3]; l.scrollTop = 0; const r = l.querySelector(".tc").getBoundingClientRect(); return { x: r.left + 40, y: r.top + r.height / 2 }; })()`);
  await press(top.x, top.y, "left");
  await sleep(300);
  expect("a click opens the card", (await run("location.search")).includes("item="), await run("location.href"));
});
stop();
await chrome.stop();
problems.slice(0, 10).forEach((p) => console.error(p));
console.log(`${checks - Math.min(checks, problems.length)} of ${checks} scroll checks are fine`);
process.exit(problems.length || !checks ? 1 : 0);
