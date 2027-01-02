// Opens the page on which feedback is reviewed, in the production website in Chrome, and checks the types it offers and what it sends.
//   node web/test/feedback.mjs
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
import { answer, reportToken } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const TYPES = '[...document.querySelectorAll(`[aria-label="Type of feedback, required"] button`)]';
const chrome = await startChrome();
let failed = 0;

/** [type] is what the application sent, [selected] what the page starts with and [sent] what it submits. */
async function check(name, { type, selected, sent, mobile = false }) {
  const submitted = [];
  const site = await startSite({ local: true, firebase: {} }, async (method, path, text) => {
    if (path.endsWith("/submit")) {
      submitted.push(JSON.parse(text).type);
      return { id: "CAD-1", project: "example-cad", title: "Example", approved: true, state: "inbox", created_by: "alex", url: "/p/example-cad/items/CAD-1" };
    }
    const data = structuredClone(answer(path));
    if (path.startsWith("reports/stage/")) data.type = type;
    return data;
  });
  const size = mobile ? { width: 390, height: 800, mobile: true } : { width: 1100, height: 900, mobile: false };
  const problems = await inTab(chrome, size, async ({ tab, run, open }) => {
    const until = async (condition) => {
      for (const end = Date.now() + 8000; Date.now() < end; await sleep(50)) if (await run(`!!(${condition})`)) return;
      throw new Error(`never came true: ${condition}`);
    };
    const equal = (what, got, want) => { if (JSON.stringify(got) !== JSON.stringify(want)) throw new Error(`${what}: ${JSON.stringify(got)} instead of ${JSON.stringify(want)}`); };
    await open(`${site.origin}/report/${reportToken}`);
    await until(`${TYPES}.length`);
    equal("types", await run(`${TYPES}.map((b) => b.innerText.trim())`), ["Bug", "Feature request", "General"]);
    equal("icons", await run(`${TYPES}.map((b) => b.querySelector(".kind svg") && b.querySelector(".kind").className)`), ["kind bug", "kind feature", "kind task"]);
    equal("different colors", await run(`new Set(${TYPES}.map((b) => getComputedStyle(b.querySelector(".kind")).color)).size`), 3);
    equal("selected", await run(`${TYPES}.filter((b) => b.ariaPressed === "true").map((b) => b.innerText.trim())`), selected);
    if (process.env.SHOT) { const { data } = await tab("Page.captureScreenshot", { format: "png" }); (await import("node:fs")).writeFileSync(`${process.env.SHOT}/${name.replace(/\W+/g, "-")}.png`, Buffer.from(data, "base64")); }
    if (!selected.length) await run(`${TYPES}[1].click()`);
    const submit = '[...document.querySelectorAll(".report button")].find((b) => b.innerText.includes("Submit as"))';
    await until(`${submit} && !${submit}.disabled`);
    await run(`${submit}.click()`);
    await until('document.querySelector(".report").innerText.includes("Feedback submitted")');
    equal("sent", submitted, [sent]);
  });
  site.stop();
  if (problems.length) failed++;
  console.log(`${problems.length ? "FAIL" : "ok  "} ${name}${problems.map((p) => `\n     ${p}`).join("")}`);
}

await Promise.all([
  check("a bug", { type: "bug", selected: ["Bug"], sent: "bug" }),
  check("a question from an older application is general", { type: "question", selected: ["General"], sent: "general" }),
  check("no type, one is chosen here", { type: null, selected: [], sent: "feature" }),
  check("on a phone", { type: "feature", selected: ["Feature request"], sent: "feature", mobile: true }),
]);
await chrome.stop();
console.log(failed ? `${failed} failed` : "all passed");
process.exit(failed ? 1 : 0);
