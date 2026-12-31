// The gaps in the row with the views, the filter and the sort button, in the production website in Chrome:
// what is seen in it stands equally far apart, on a phone and on wider screens, with no, one or several robots.
//   node web/test/filter-row.mjs [picture-directory]
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
import { writeFileSync } from "node:fs";
import { join } from "node:path";
import { answer, project } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const pictures = process.argv[2], GAP = 10;
// A button without a border begins where its content does.
const GAPS = `(() => {
  const seen = [...document.querySelector(".boardhead").children].map((e) => e.querySelector(":scope > .onerobot") ?? e).filter((e) => e.getClientRects().length && e.getBoundingClientRect().width).map((e) => {
    const box = e.getBoundingClientRect(), style = getComputedStyle(e), bare = e.matches(".onerobot");
    return { left: box.left + (bare ? parseFloat(style.paddingLeft) : 0), right: box.right - (bare ? parseFloat(style.paddingRight) : 0) };
  });
  return seen.slice(1).map((b, i) => Math.round(b.left - seen[i].right));
})()`;

const chrome = await startChrome();
let failed = 0;
for (const robots of [0, 1, 3]) {
  const site = await startSite({ local: true, firebase: {} }, async (method, path) => {
    const data = method === "GET" ? await answer(path) : { ok: true };
    return path === "coordinators" ? { coordinators: data.coordinators.slice(0, robots).map((c) => ({ ...c, project })) } : data;
  });
  for (const [view, width] of [["items", 360], ["board", 360], ["items", 700], ["items", 1300]]) {
    const phone = width < 600, name = `${view}, ${width} px, ${robots} robots`;
    const problems = await inTab(chrome, { width, height: 500, mobile: phone }, async ({ tab, run, shows, open }) => {
      await open(`${site.origin}/p/${project}/${view}`);
      await shows("STEP export drops part names");
      const robotButton = `document.querySelector(".boardhead > .anchor > button")`;
      for (const end = Date.now() + 5_000; Date.now() < end && !await run(`!!${robotButton}`); await sleep(50));
      if (!await run(`!!${robotButton}`)) throw new Error("the robots never loaded");
      await sleep(300);
      if (pictures) writeFileSync(join(pictures, `filter-row-${view}-${width}-${robots}.png`), Buffer.from((await tab("Page.captureScreenshot")).data, "base64"));
      const gaps = await run(GAPS);
      if (gaps.length !== (phone ? 2 : 3) || gaps.some((g) => g !== GAP)) throw new Error(`gaps of ${gaps.join(", ")} px`);
    });
    if (problems.length) failed++;
    console.log(`${problems.length ? "FAIL" : "ok  "} ${name}${problems.map((p) => `\n     ${p}`).join("")}`);
  }
  site.stop();
}
await chrome.stop();
console.log(failed ? `${failed} failed` : "all passed");
process.exit(failed ? 1 : 0);
