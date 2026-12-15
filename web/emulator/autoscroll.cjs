// Headless check of middle-mouse autoscroll (owner 15:59-16:03): drags on a backlog link row, the chat stream, the board
// lanes (sideways) and Settings, again after a profile popover opens and closes, sticky mode, then a wear run of 48
// navigations + autoscrolls that must not pile up listeners. Serve a demo build (config demo:true) at BASE, then
//   BASE=http://localhost:8799 NODE_PATH=$(npm root -g) node autoscroll.cjs
const BASE = process.env.BASE || "http://localhost:8799";
// Middle-mouse autoscroll on several areas, before and after a profile popover opens and closes.
const { chromium } = require('playwright');
async function scrollerTop(p, sel) { return p.evaluate(s => { let el = document.querySelector(s); while (el && el !== document.documentElement) { const cs = getComputedStyle(el); if (/(auto|scroll)/.test(cs.overflowY) && el.scrollHeight > el.clientHeight + 1) return el.scrollTop; el = el.parentElement; } return document.scrollingElement.scrollTop; }, sel); }
async function scrollerLeft(p, sel) { return p.evaluate(s => { let el = document.querySelector(s); while (el && el !== document.documentElement) { const cs = getComputedStyle(el); if (/(auto|scroll)/.test(cs.overflowX) && el.scrollWidth > el.clientWidth + 1) return el.scrollLeft; el = el.parentElement; } return document.scrollingElement.scrollLeft; }, sel); }
async function drag(p, sel, dx, dy) { const bb = await p.locator(sel).first().boundingBox(); const x = bb.x + Math.min(40, bb.width/2), y = bb.y + bb.height/2;
  await p.mouse.move(x, y); await p.mouse.down({ button: 'middle' }); await p.mouse.move(x + dx, y + dy, { steps: 5 }); await p.waitForTimeout(600); await p.mouse.up({ button: 'middle' }); await p.waitForTimeout(100); }
(async () => { const b = await chromium.launch(); const p = await b.newPage({ viewport: { width: 1280, height: 700 } });
 const errs=[]; p.on('pageerror', e => errs.push(e.message)); let pass = true;
 const check = async (name, path, sel, dx, dy, horiz) => {
   if (path) { await p.goto('' + BASE + '' + path); await p.waitForTimeout(1200); }
   const f = horiz ? scrollerLeft : scrollerTop; const a = await f(p, sel); await drag(p, sel, dx, dy); const z = await f(p, sel);
   const ok = (dy < 0 || dx < 0) ? z < a : z > a; pass = pass && ok; console.log((ok ? 'ok  ' : 'FAIL') + ' ' + name + ': ' + a + ' -> ' + z); };
 await check('backlog row (link)', '/p/dittocad/items', 'a.it, .igroup a', 0, 150);
 await check('chat stream', '/chat/dittocad', '.stream', 0, -150);
 await check('board lanes (horizontal)', '/p/dittocad/board', '.tc', 200, 0, true);
 await check('settings', '/settings', '#s-people', 0, 150);
 // open and close a profile popover, then try again
 await p.goto('' + BASE + '/chat/dittocad'); await p.waitForTimeout(1000);
 await p.locator('.msg .hd b[data-pid]').first().click(); await p.waitForTimeout(200); await p.keyboard.press('Escape'); await p.waitForTimeout(200);
 await p.evaluate(() => document.querySelector('.stream').scrollTop = 150);
 await check('chat after popover', null, '.stream', 0, -150);
 await check('chat after popover, down', null, '.stream', 0, 150);
 await p.evaluate(() => document.querySelector('.stream').scrollTop = 0); await p.waitForTimeout(100); await p.locator('.msg .av[data-pid]').nth(2).click(); console.log('    popover open:', await p.locator('.personpop').count()); await p.waitForTimeout(200); await p.mouse.click(5, 690); await p.waitForTimeout(200);
 await p.evaluate(() => document.querySelector('.stream').scrollTop = 0);
 await check('chat after popover (click away)', null, '.stream', 0, 150);
 // sticky mode: press+release without moving, then move, then click to stop
 await p.goto('' + BASE + '/p/dittocad/items'); await p.waitForTimeout(1000);
 const bb = await p.locator('a.it, .igroup a').first().boundingBox(); await p.mouse.move(bb.x + 40, bb.y + 10);
 const a0 = await scrollerTop(p, 'a.it, .igroup a'); await p.mouse.down({ button: 'middle' }); await p.mouse.up({ button: 'middle' });
 await p.mouse.move(bb.x + 40, bb.y + 160, { steps: 4 }); await p.waitForTimeout(500); const a1 = await scrollerTop(p, 'a.it, .igroup a');
 const url0 = p.url(); await p.mouse.click(bb.x + 40, bb.y + 160); await p.waitForTimeout(400); const after = await p.locator('.asmark').count();
 const okS = a1 > a0 && after === 0 && p.url() === url0; pass = pass && okS; console.log((okS ? 'ok  ' : 'FAIL') + ' sticky mode: ' + a0 + ' -> ' + a1 + ', ended by click without navigating');
 console.log(pass ? 'ALL PASS' : 'SOME FAILED', 'errors', errs); await b.close(); if (!pass) process.exit(1); await wear(); })();

async function wear() {
 const b = await chromium.launch(); const p = await b.newPage({ viewport: { width: 1280, height: 700 } });
 const errs = []; p.on('pageerror', e => errs.push(e.message));
 await p.goto(BASE + '/p/dittocad/items'); await p.waitForTimeout(1200);
 const cdp = await p.context().newCDPSession(p);
 const count = async () => { const { result } = await cdp.send('Runtime.evaluate', { expression: 'document' }); const d = await cdp.send('DOMDebugger.getEventListeners', { objectId: result.objectId }); const w = await cdp.send('Runtime.evaluate', { expression: 'window' }); const dw = await cdp.send('DOMDebugger.getEventListeners', { objectId: w.result.objectId }); globalThis.L = [...d.listeners.map(l => "doc:" + l.type), ...dw.listeners.map(l => "win:" + l.type)]; return d.listeners.length + dw.listeners.length; };
 const before = await count(); const L0 = globalThis.L.slice();
 const routes = ['/p/dittocad/board', '/chat/dittocad', '/overview', '/coordinators', '/settings', '/p/dittocad/items'];
 for (let i = 0; i < 8; i++) { if (i === 2) { await count(); globalThis.mid = globalThis.L.length; } for (const r of routes) { await p.evaluate(r => { history.pushState(null, '', r); dispatchEvent(new PopStateEvent('popstate')); }, r); await p.waitForTimeout(120);
   const bb = await p.locator('main').first().boundingBox().catch(() => null); if (bb) { await p.mouse.move(bb.x + 200, bb.y + 200); await p.mouse.down({ button: 'middle' }); await p.mouse.move(bb.x + 200, bb.y + 320, { steps: 3 }); await p.waitForTimeout(60); await p.mouse.up({ button: 'middle' }); } } }
 const after = await count();
 await p.evaluate(() => { history.pushState(null, '', '/p/dittocad/items'); dispatchEvent(new PopStateEvent('popstate')); }); await p.waitForTimeout(800);
 const top = () => p.evaluate(() => { let el = document.querySelector('a.it, .igroup a'); while (el && el !== document.documentElement) { const cs = getComputedStyle(el); if (/(auto|scroll)/.test(cs.overflowY) && el.scrollHeight > el.clientHeight + 1) return el.scrollTop; el = el.parentElement; } return document.scrollingElement.scrollTop; });
 await p.evaluate(() => { document.scrollingElement.scrollTop = 0; document.querySelectorAll('*').forEach(e => { if (e.scrollTop) e.scrollTop = 0; }); });
 const bb = await p.locator('a.it, .igroup a').first().boundingBox(); const a = await top();
 await p.mouse.move(bb.x + 40, bb.y + 10); await p.mouse.down({ button: 'middle' }); await p.mouse.move(bb.x + 40, bb.y + 160, { steps: 4 }); await p.waitForTimeout(600); await p.mouse.up({ button: 'middle' });
 const z = await top(); const leftovers = await p.locator('.asmark').count(); const cls = await p.evaluate(() => document.documentElement.className);
 const ok = after - globalThis.mid <= 0 && z > a && leftovers === 0 && !cls.includes('autoscrolling');
 console.log(`listeners on document+window: ${before} at start, ${globalThis.mid} after 2 rounds, ${after} after 8 rounds after 48 navigations + autoscrolls; scroll ${a} -> ${z}; marks left ${leftovers}; html class "${cls}"`);
 console.log(ok ? 'WEAR PASS' : 'WEAR FAIL', 'errors', errs); await b.close(); process.exit(ok ? 0 : 1); }
