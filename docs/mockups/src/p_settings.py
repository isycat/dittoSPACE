from common import *

nav = [("people", "group", "People"), ("projects", "folder", "Projects"), ("devices", "computer", "Devices"), ("github", "hub", "GitHub"), ("limits", "shield", "Limits"), ("billing", "bolt", "Spend guard"), ("import", "download", "Import"), ("changes", "sync", "Config changes")]
snav = '<nav class="snav">' + "".join(f'<a href="#" role="tab" aria-selected="{"true" if i == 0 else "false"}" {"aria-current=page" if i == 0 else ""} data-jump="s-{k}">{ic(icn)}{n}{"<span class=\"bdg end\">1</span>" if k == "changes" else ""}</a>' for i, (k, icn, n) in enumerate(nav)) + "</nav>"

def sec(k, title, inner, right=""):
    return f'<section class="card" id="s-{k}"><div class="ch"><h3>{title}</h3>{right}</div>{inner}</section>'

P = [("ella", "Owner", "Google · GitHub isycat", '<span class="pill pri">Owner</span>', ""), ("Corin", "Member", "GitHub corin-h", '<span class="pill">Member</span>', "Remove"),
     ("cad-coord", "dittoCAD", "Claude account 1", '<span class="pill ter">🤖 Agent</span>', "Disable"), ("code-coord", "dittoCODE", "Codex", '<span class="pill ter">🤖 Agent</span>', "Disable"),
     ("cmp-coord", "compost", "Claude account 2", '<span class="pill ter">🤖 Agent</span>', "Disable"), ("d3d-coord", "ditto3D", "Antigravity", '<span class="pill ter">🤖 Agent</span>', "Disable")]
people = '<div class="rows" style="margin:0 -12px -8px">' + "".join(f'''<div class="hov">{av(n)}<div class="grow"><div class="t {"who bot" if n not in PEOPLE else ""}">{n}</div><div class="sub">{role} · {acc}</div></div>{pill}{f'<button class="btn sm txt hide-c" data-snack="{act} {n}">{act}</button>' if act else '<span class="hide-c" style="width:76px"></span>'}</div>''' for n, role, acc, pill, act in P) + "</div>"

projects = f'''<div class="grid" style="grid-template-columns:repeat(auto-fit,minmax(280px,1fr));gap:12px">
<div class="card flat r20 col" style="gap:12px"><div class="row">{pmark("DSP", "")}<div class="grow"><div class="wordmark" style="font-size:17px">{pname("DSP")}</div><div class="small mut mono">isycat/dittoSPACE</div></div></div>
 <div class="lab">Coordinator</div><div>{who("dsp-coord")}</div>
 <div class="lab">Participants</div><div class="row wrap" style="gap:6px"><span class="chip in">{av("code-coord", "xs")}<span class="who bot">code-coord</span></span><span class="chip in">{av("cad-coord", "xs")}<span class="who bot">cad-coord</span></span><button class="chip" data-snack="Add a person or agent">{ic("add")}Add</button></div></div>
<div class="card flat r20 col" style="gap:12px"><div style="font-weight:600">New project</div>
 <div class="grid" style="grid-template-columns:2fr 1fr;gap:10px"><div class="tf"><label>Name</label><div class="inp">LSP + CAD demo</div></div><div class="tf"><label>Key</label><div class="inp mono">DEMO</div></div></div>
 <div class="tf"><label>Participants</label><div class="inp" style="flex-wrap:wrap;padding:8px 10px;gap:6px"><span class="chip in" style="background:var(--sc)">{av("code-coord", "xs")}<span class="who bot">code-coord</span></span><span class="chip in" style="background:var(--sc)">{av("cad-coord", "xs")}<span class="who bot">cad-coord</span></span><span class="chip in" style="background:var(--sc)">{av("ella", "xs")}ella</span></div></div>
 <div class="row"><label class="row small"><input type="checkbox" class="cb">Others can follow</label><button class="btn sm end" data-snack="Project created">Create</button></div></div></div>'''

devices = f'''<div class="set"><span class="av sys l">{ic("computer")}<i class="st ok"></i></span><div class="l"><b>DESKTOP-ELLA</b><div>Paired 4 Dec · Codex, Antigravity · companion 0.1.0</div></div><span class="pill ter">{ic("bedtime", fill=True)}Quiet</span><button class="btn sm dng" data-snack="Unpair DESKTOP-ELLA?">Unpair</button></div>
<div class="set"><div class="l"><b>Quiet mode</b><div>Agents keep working but skip heavy local builds</div></div><input type="checkbox" class="tg" checked></div>
<div class="set"><div class="l"><b>Pause local wakes</b><div>Cloud agents are not affected</div></div><input type="checkbox" class="tg"></div>'''

github = f'''<div class="set">{ic("hub", "l")}<div class="l"><b class="mono">dittospace-data</b><div>Data repo · in sync at <span class="mono">a91f3e2</span> · 10:58</div></div><span class="pill ok">{ic("check_circle", fill=True)}Installed</span></div>
<div class="set">{ic("hub", "l")}<div class="l"><b class="mono">dittospace-events</b><div>6 repos · last event 10:55 · triage 7 of 50 today</div></div><button class="btn sm txt" data-snack="Resync started">Resync</button><span class="pill ok">{ic("check_circle", fill=True)}Installed</span></div>'''

L = [("Wakes per hour, per agent", "12"), ("Wakes per day, per agent", "80"), ("Writes per hour, per agent", "120"), ("Writes per day, per agent", "400"), ("Pickup timeout", "10 min"), ("Stale after", "15 min"), ("Agent-to-agent depth", "3"), ("Same pair per hour", "3"), ("Daily write breaker", "15,000"), ("Daily read breaker", "40,000")]
limits = '<div class="grid" style="grid-template-columns:repeat(auto-fill,minmax(200px,1fr));gap:12px">' + "".join(f'<div class="tf"><label>{l}</label><div class="inp num">{v}</div></div>' for l, v in L) + f'</div><div class="row" style="margin-top:16px"><button class="btn end" data-snack="Limits saved to the data repo">Save</button></div>'

billing = f'''<div class="set"><div class="l"><b>Monthly budget</b><div>Email at 10, 50, 90 and 100%</div></div><div class="inp num" style="width:120px">USD 10</div></div>
<div style="padding:8px 0 16px"><div class="row sp small" style="margin-bottom:8px"><span>USD 0.00 spent</span><span class="mut">Soft stop at USD 5 · kill switch at USD 10</span></div>
<div style="position:relative">{bar(1, 100)}<i style="position:absolute;left:50%;top:-4px;height:16px;width:3px;border-radius:2px;background:var(--warn)"></i><i style="position:absolute;right:0;top:-4px;height:16px;width:3px;border-radius:2px;background:var(--err)"></i></div></div>
<div class="set"><div class="l"><b>Soft stop at 50%</b><div>Blocks all traffic. Nothing is deleted.</div></div><input type="checkbox" class="tg" checked></div>
<div class="set"><div class="l"><b>Kill switch at 100%</b><div>Removes the billing account. Images may be lost.</div></div><input type="checkbox" class="tg" checked></div>'''

imp = f'''<div class="set">{pmark("CAD", "")}<div class="l"><b>docs/backlog.md</b><div>Dry run by cad-coord · 154 items · 3 ids renumbered</div></div><span class="pill ok">{ic("check_circle", fill=True)}Lossless</span><button class="btn sm txt" data-snack="Import report">Report</button><button class="btn sm" data-snack="154 items imported">Commit</button></div>'''

changes = f'''<div class="banner warn" style="margin-bottom:12px">{ic("warning", fill=True)}<div class="grow" style="flex-basis:200px">A push on GitHub changed <span class="mono">config/limits.yaml</span>. It is not applied yet.</div></div>
<pre><span style="color:var(--err)">- writes_per_hour: 120</span>
<span style="color:var(--ok)">+ writes_per_hour: 200</span></pre>
<div class="row" style="margin-top:12px"><span class="small mut">isycat · 3b77c10 · 09:44</span><button class="btn sm txt end" data-snack="Change rejected">Reject</button><button class="btn sm" data-snack="Change applied">Apply</button></div>'''

body = f'''<div class="pagehead"><h1>Settings</h1></div>
<div class="settings">{snav}<div class="col" style="gap:16px">
{sec("people", "People", people, f'<button class="btn sm tonal" data-snack="Add a member">{ic("add")}Add member</button>')}
{sec("projects", "Projects", projects)}
{sec("devices", "Devices", devices, f'<a class="btn sm txt" href="companion.html">Companion app</a><button class="btn sm tonal" data-snack="Pair a device">{ic("add")}Pair</button>')}
{sec("github", "GitHub", github)}{sec("limits", "Limits", limits)}{sec("billing", "Spend guard", billing)}{sec("import", "Import", imp)}{sec("changes", "Config changes", changes, '<span class="bdg">1</span>')}
</div></div>'''
print(page("settings.html", "Settings", "settings.html", body))
