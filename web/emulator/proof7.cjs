// Headless check for spec §12 proof 7 against the emulators + dev-server.mjs.
//   node proof7.cjs [baseUrl] [outDir]
// Signs in through the emulator's id-token path (the popup needs apis.google.com, which headless CI may not reach;
// the popup itself must be checked by hand in Chrome and Edge). Exits non-zero on the first failed check.
const { chromium, devices } = require("playwright");
const base = process.argv[2] || "http://127.0.0.1:8787/";
const out = process.argv[3] || "proof7-shots";
require("fs").mkdirSync(out, { recursive: true });
const fails = [];
const check = (ok, what) => { console.log(`${ok ? "PASS" : "FAIL"}  ${what}`); if (!ok) fails.push(what); };

async function session(browser, ctxOpts, email, tag) {
  const ctx = await browser.newContext(ctxOpts);
  const p = await ctx.newPage();
  const errors = [];
  p.on("pageerror", (e) => errors.push(String(e)));
  await p.goto(base);
  await p.getByText("Continue with Google").waitFor();
  await p.screenshot({ path: `${out}/${tag}-signin.png` });
  await p.evaluate((e) => window.dsEmulatorSignIn(e), email);
  return { ctx, p, errors };
}

(async () => {
  const browser = await chromium.launch();
  for (const [tag, opts] of [["desktop", { viewport: { width: 1280, height: 800 } }], ["phone", { ...devices["Pixel 7"] }]]) {
    const { ctx, p, errors } = await session(browser, opts, "alex@example.com", tag);
    await p.getByText("Fillet fails on edges shared by coplanar faces").first().waitFor({ timeout: 15000 });
    const text = await p.evaluate(() => document.body.innerText);
    check(text.includes("Fillet fails on edges shared by coplanar faces") && text.includes("CAD-142"), `${tag}: board titles in document.body.innerText`);
    check(text.includes("Can't read"), `${tag}: invalid item row shown`);
    await p.screenshot({ path: `${out}/${tag}-backlog.png` });
    if (tag === "desktop") {
      await p.keyboard.press("j"); await p.keyboard.press("j"); await p.keyboard.press("Enter");
      await p.waitForURL(/#\/item\//);
      check(true, "desktop: j j Enter opens an item");
      await p.goto(base + "#/item/CAD-142");
    } else {
      await p.getByText("Fillet fails on edges shared by coplanar faces").first().click();
    }
    await p.getByText("Proposed fix").waitFor({ timeout: 10000 });
    const it = await p.evaluate(() => document.body.innerText);
    check(it.includes("kernel/fillet") && it.includes("cad-coord"), `${tag}: item view text readable`);
    await p.screenshot({ path: `${out}/${tag}-item.png`, fullPage: false });
    await p.goto(base + "#/board");
    await p.locator(".lane").first().waitFor();
    await p.screenshot({ path: `${out}/${tag}-board.png` });
    if (tag === "desktop") {
      await p.keyboard.press("Control+Space");
      await p.locator("#cmdk-q").waitFor();
      await p.keyboard.type("fillet");
      await p.screenshot({ path: `${out}/${tag}-palette.png` });
      check((await p.locator(".pr").count()) >= 2, "desktop: Ctrl+Space palette finds items");
      await p.keyboard.press("Escape");
      await p.locator(".cmdk").waitFor({ state: "detached" });
      await p.keyboard.press("[");
      await p.waitForTimeout(500);
      const cls = await p.locator(".app").getAttribute("class");
      check(/rail-open/.test(cls), `desktop: [ toggles the sidebar (${cls})`);
      await p.screenshot({ path: `${out}/${tag}-rail-open.png` });
      await p.click("button.ib[aria-haspopup=menu]");
      await p.screenshot({ path: `${out}/${tag}-menu.png` });
      await p.getByText("Light or dark").click();
      await p.keyboard.press("Escape");
      await p.screenshot({ path: `${out}/${tag}-light.png` });
      await p.evaluate(() => localStorage.removeItem("ds-theme"));
    } else {
      await p.locator(".top button.mark.logo").click();
      await p.waitForTimeout(500);
      await p.screenshot({ path: `${out}/${tag}-drawer.png` });
    }
    check(errors.length === 0, `${tag}: no page errors ${errors.join(" | ")}`);
    await ctx.close();
  }
  // Non-member
  const nm = await session(browser, { viewport: { width: 1280, height: 800 } }, "visitor@example.com", "nonmember");
  await nm.p.getByText("Not on the member list").waitFor({ timeout: 10000 });
  await nm.p.screenshot({ path: `${out}/nonmember.png` });
  check(true, "non-member refused");
  await browser.close();
  console.log(fails.length ? `${fails.length} check(s) failed` : "all checks passed");
  process.exit(fails.length ? 1 : 0);
})();
