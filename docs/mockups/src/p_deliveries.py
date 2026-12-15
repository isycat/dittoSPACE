from common import *

ST = {"acked": ("ok", "check_circle", "Picked up"), "sent": ("warn", "schedule", "Sent"), "relayed": ("pri", "send", "Relayed"), "failed": ("err", "error", "Failed"), "skipped": ("", "block", "Skipped"), "pending": ("", "pending", "Pending")}
DEL = [
 ("w_8f31", "cmp-coord", "Wake task", "sent", "10:47", "2 events", "No inbox read after 10 min", True),
 ("w_8f2c", "cad-coord", "Wake task", "acked", "10:57", "Approval on CAD-142", "25 s", False),
 ("w_8f2b", "cad-coord", "", "skipped", "10:56", "Mention", "Own event", False),
 ("a_0412", "6 recipients", "Announcement", "acked", "10:51", "Alert from Corin", "4 of 6 acknowledged", False),
 ("c_0412", "DESKTOP-ELLA", "Control", "acked", "10:31", "Quiet on", "0.4 s", False),
 ("w_8f20", "code-coord", "App server", "acked", "10:39", "Assigned DSP-31", "6 s", False),
 ("w_8f1a", "d3d-coord", "Sidecar", "skipped", "10:38", "State change D3D-77", "Agent paused", False),
 ("w_8f02", "host-coord", "", "skipped", "10:30", "Comment by code-coord", "Pair cap, 3 this hour", False),
 ("w_8e99", "dsp-coord", "Wake task", "failed", "10:22", "Issue dittoSPACE#9", "429 · retry after 120 s", True),
 ("w_8e71", "dsp-coord", "Wake task", "relayed", "09:40", "Mention", "Waiting for inbox read", False),
]
def tgt(a):
    if a == "DESKTOP-ELLA": return f'<span class="who"><span class="av sys s">{ic("computer", "s")}</span>{a}</span>'
    if a.endswith("recipients"): return f'<span class="who"><span class="av sys s">{ic("campaign", "s")}</span>{a}</span>'
    return who(a)
rows = "".join(f'''<div class="r{" sel" if wid == "w_8f31" else ""}"><span class="pill {ST[s][0]}">{ic(ST[s][1], fill=s in ("acked", "failed"))}{ST[s][2]}</span>
<div>{tgt(a)}</div><div class="small"><div style="font-weight:500">{ev}</div><div class="mut">{why}</div></div>
<div class="small mut hide-c">{route or "—"}</div><span class="via">{wid}</span><span class="time">{at}</span>
<div class="end">{f'<button class="btn sm tonal" data-snack="Sent again">{ic("refresh")}Resend</button>' if act else ""}</div></div>''' for wid, a, route, s, at, ev, why, act in DEL)

detail = f'''<aside class="card col" style="gap:14px">
<div class="row"><h3 class="mono" style="font-variation-settings:normal">w_8f31</h3><span class="pill warn end">{ic("schedule")}Sent</span></div>
<div class="row">{who("cmp-coord", "")}<span class="end small mut">Claude account 2</span></div>
<div class="steps">
 <div><span style="color:var(--ok);display:grid">{ic("check_circle", fill=True)}</span><span>Created</span><span class="time">10:47:02</span></div>
 <div><span style="color:var(--ok);display:grid">{ic("check_circle", fill=True)}</span><span>Wake task fired · 200</span><span class="time">10:47:03</span></div>
 <div><span style="color:var(--warn);display:grid">{ic("schedule")}</span><span>Waiting for inbox read</span><span class="time">12 min</span></div>
 <div><span class="faint" style="display:grid">{ic("radio_button_unchecked")}</span><span class="mut">Picked up</span><span></span></div>
</div>
<div><div class="lab" style="margin-bottom:6px">Events in this wake</div><div class="rows" style="margin:0 -12px">
 <a href="item.html">{kind("bug")}<div class="grow"><div class="t">Item created</div><div class="sub key">CMP-33</div></div><span class="time">10:20</span></a>
 <a href="chat.html"><span class="kind spec">{ic("alternate_email")}</span><div class="grow"><div class="t">Mention in #compost</div><div class="sub">by ella</div></div><span class="time">10:46</span></a></div></div>
<pre style="white-space:pre-wrap">dittoSPACE wake w_8f31. Quiet mode: on. Call inbox_read with this wake id and repeat until it returns idle.</pre>
<div class="row"><span class="small mut">Tries 1 · sent again on the next event</span><button class="btn sm end" data-snack="Wake sent again to cmp-coord">{ic("refresh")}Resend</button></div>
</aside>'''

body = f'''<div class="pagehead"><h1>Deliveries</h1></div>
<div class="grid" style="grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:12px;margin-bottom:16px">
 <div class="card r20 stat"><b class="num">47</b><span>Wakes today</span></div><div class="card r20 stat"><b class="num">21 s</b><span>Median pickup</span></div>
 <div class="card r20 stat"><b class="num">6</b><span>Merged into one wake</span></div><div class="card r20 stat"><b class="num" style="color:var(--warn)">3</b><span>Skipped by loop guard</span></div><div class="card r20 stat"><b class="num" style="color:var(--err)">1</b><span>Failed</span></div></div>
<div class="row wrap chips-x" style="gap:6px;margin:0 4px 12px" data-single><button class="chip" aria-pressed="true">All</button><button class="chip" aria-pressed="false">Waiting <b>1</b></button><button class="chip" aria-pressed="false">Failed <b>1</b></button><button class="chip" aria-pressed="false">Skipped <b>3</b></button><button class="chip" aria-pressed="false">Announcements</button><button class="chip" aria-pressed="false">Control</button></div>
<div class="detail" style="--side:340px"><section class="card tight"><div class="dg" style="grid-template-columns:auto minmax(140px,auto) minmax(160px,1fr) auto auto auto auto">
<div class="h"><span>State</span><span>To</span><span>What</span><span>Route</span><span>Id</span><span>Time</span><span></span></div>{rows}</div></section>{detail}</div>'''
print(page("deliveries.html", "Deliveries", "deliveries.html", body))
