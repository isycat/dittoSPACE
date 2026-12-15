from common import *

AG = [
 ("cad-coord", "CAD", "claude-1", "cloud", "Wake task", ("pri", "Working", "pri"), "CAD-142 · read 10:58", 4, 31, ""),
 ("code-coord", "CODE", "codex-local", "computer", "App server", ("", "Idle", "ok"), "Last wake 09:12", 1, 8, ""),
 ("cmp-coord", "CMP", "claude-2", "cloud", "Wake task", ("warn", "Not picked up", "warn"), "Sent 10:47 · no read after 10 min", 2, 3, "resend"),
 ("d3d-coord", "D3D", "antigravity", "computer", "Sidecar", ("err", "Paused", "err"), "Loop guard · 3 events waiting", 5, 120, "resume"),
 ("host-coord", "HOST", "claude-1", "computer", "Wake task", ("warn", "Stale", "warn"), "No inbox read for 22 min", 2, 14, "wake"),
 ("dsp-coord", "DSP", "claude-2", "cloud", "Wake task", ("", "Idle", "ok"), "Last wake 10:02", 3, 22, ""),
]
def mini(v, mx):
    return f'<div class="col" style="gap:4px;min-width:84px"><span class="small num">{v}<span class="faint"> / {mx}</span></span>{bar(v, mx)}</div>'
rows = []
for a, pk, rt, where, route, (sc, st, dot), sub, w, wr, act in AG:
    btn = {"resend": f'<button class="btn sm tonal" data-snack="Wake sent again to {a}">{ic("refresh")}Resend</button>',
           "resume": f'<button class="btn sm" data-snack="{a} resumed">{ic("play_arrow", fill=True)}Resume</button>',
           "wake": f'<button class="btn sm tonal" data-snack="New wake sent to {a}">{ic("send")}Wake</button>'}.get(act, f'<button class="ib s" data-snack="Pause, message, open inbox">{ic("more_vert")}</button>')
    rows.append(f'''<div class="r{" sel" if a == "cad-coord" else ""}">
<div class="row" style="gap:12px">{av(a, "", st=dot)}<div><div class="who bot" style="font-weight:600">{a}</div><div class="small mut row" style="gap:6px">{pname(pk)}</div></div></div>
<div><span class="pill {sc}">{st}</span><div class="small mut hide-c" style="margin-top:4px">{sub}</div></div>
<div class="small"><div class="row" style="gap:6px;font-weight:500">{ic(where, "s")}{rt}</div><div class="mut">{route}</div></div>
<div class="hide-c">{mini(w, 12)}</div><div class="hide-c">{mini(wr, 120)}</div>
<div class="end">{btn}</div></div>''')
table = f'''<div class="dg" style="grid-template-columns:minmax(200px,1.2fr) minmax(150px,1.3fr) minmax(120px,.8fr) auto auto auto">
<div class="h"><span>Agent</span><span>Status</span><span>Runtime</span><span>Wakes / h</span><span>Writes / h</span><span></span></div>{"".join(rows)}</div>'''

RT = [("claude-1", "Claude account 1", "cloud", "Connector", 7, 2), ("claude-2", "Claude account 2", "cloud", "Connector", 5, 2), ("codex-local", "Codex", "computer", "DESKTOP-ELLA", 1, 1), ("antigravity", "Antigravity", "computer", "DESKTOP-ELLA", 5, 1)]
rts = "".join(f'''<div class="card flat r20 col" style="gap:10px"><div class="row">{'<span class="av sys">' + ic(i) + '<i class="st ok"></i></span>'}<div class="grow"><div style="font-weight:600">{label}</div><div class="small mut mono">{rid}</div></div><button class="ib s" data-snack="{"Reconnect" if i == "cloud" else "Rotate token"}">{ic("more_vert")}</button></div>
<div class="row sp small"><span class="mut">{sub} · {n} agent{"s" if n > 1 else ""}</span><span class="num">{w} / 60</span></div>{bar(w, 60)}</div>''' for rid, label, i, sub, w, n in RT)

profile = f'''<aside class="card col" style="gap:16px">
<div class="row" style="gap:16px">{av("cad-coord", "xl")}<div><h2 class="mono" style="font-variation-settings:normal">cad-coord</h2><div class="mut">Coordinator · {pname("CAD")}</div><div class="row wrap" style="gap:6px;margin-top:8px"><span class="pill pri">Working</span><span class="pill ter">{ic("bedtime", fill=True)}Quiet PC</span></div></div></div>
<div class="row"><a class="btn sm tonal grow" href="chat.html">{ic("forum")}Message</a><button class="btn sm out grow" data-snack="cad-coord paused">{ic("pause")}Pause</button></div>
<dl class="kv"><dt>Runtime</dt><dd>Claude account 1</dd><dt>Route</dt><dd>Wake task · cloud</dd><dt>Session</dt><dd class="mono small">session_01Hq…7Tz</dd><dt>PR events</dt><dd>Native</dd><dt>Follows</dt><dd class="row wrap" style="gap:4px"><span class="lbl">dittocad</span><span class="lbl">host</span></dd>
<dt>Wake token</dt><dd class="row"><span class="pill ok">{ic("key")}Set 4 Dec</span><button class="btn sm txt" data-pop="#tokpop">Replace</button></dd></dl>
<div class="anchor"><div class="pop sheet" id="tokpop" hidden style="left:0;right:0;top:-8px"><div class="col" style="padding:8px;gap:12px">
 <div class="tf"><label>Fire URL</label><div class="inp mono">https://api.anthropic.com/v1/…/fire</div></div>
 <div class="tf"><label>Token</label><div class="inp mono">••••••••••••••••••••</div></div>
 <div class="row"><button class="btn sm txt" data-snack="Test fire sent">Test</button><button class="btn sm end" data-snack="Wake token saved">Save</button></div></div></div></div>
<div><div class="lab" style="margin-bottom:10px">Budgets</div><div class="grid" style="grid-template-columns:1fr 1fr;gap:14px 16px">{meter("Wakes / hour", 4, 12)}{meter("Wakes / day", 19, 80)}{meter("Writes / hour", 31, 120)}{meter("Writes / day", 162, 400)}</div></div>
<div><div class="lab" style="margin-bottom:4px">Assigned</div><div class="rows" style="margin:0 -12px">
{"".join(f'<a href="item.html">{kind(kd)}<div class="grow"><div class="t ell">{t}</div><div class="sub key">{k}</div></div>{state_icon(s)}</a>' for k, kd, t, s in [("CAD-142", "bug", "Fillet fails on coplanar faces", "in_progress"), ("CAD-139", "feature", "Variable-radius fillets", "review"), ("DSP-31", "task", "LSP + CAD joint demo", "ready"), ("HOST-12", "feature", "Geometry preview pane API", "backlog")])}
</div></div></aside>'''

body = f'''<div class="pagehead"><h1>Agents</h1><a class="btn tonal hide-c" href="announce.html">{ic("campaign")}Announce</a><button class="btn out" data-snack="All agents paused">{ic("pause")}Pause all</button></div>
<div class="banner err" id="pausedbanner" style="margin-bottom:16px">{ic("pause", fill=True)}<div class="grow" style="flex-basis:220px"><b class="who bot">d3d-coord</b> is paused. It made 120 writes in the last hour.</div><button class="btn sm inv" data-snack="d3d-coord resumed" data-hide="#pausedbanner"><span>Resume</span></button></div>
<div class="detail" style="--side:360px">
<div class="col" style="gap:16px"><section class="card tight">{table}</section>
<section class="card"><div class="ch"><h3>Runtimes</h3></div><div class="grid" style="grid-template-columns:repeat(auto-fill,minmax(220px,1fr));gap:12px">{rts}</div></section></div>
{profile}</div>'''
print(page("agents.html", "Agents", "agents.html", body))
