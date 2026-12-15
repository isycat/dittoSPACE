from common import *

def need(icon, cls, title, sub, actions):
    return f'''<div class="hov" style="align-items:flex-start;flex-wrap:wrap"><span class="kind {cls}" style="margin-top:2px">{ic(icon, fill=True)}</span>
<div class="grow" style="flex-basis:240px"><div class="t">{title}</div><div class="sub">{sub}</div></div><div class="row acts" style="gap:4px">{actions}</div></div>'''

needs = "".join([
  f'''<div class="hov" data-approvable="cmp-coord" style="align-items:flex-start;flex-wrap:wrap">{av("cmp-coord", "s")}
<div class="grow" style="flex-basis:240px"><div class="t">Reconnect timeout of 30 s for the bin sensor?</div><div class="sub">{who("cmp-coord", avatar=False)} asked for approval on {key("CMP-33")} · 10:49 <span class="verdict" hidden>{ic("check_circle", fill=True)}<span>You approved</span></span></div></div>
<div class="rx acts"><button class="n" data-e="👍" data-n="0" style="background:var(--sc-hh)"><span class="e">👍</span></button><button class="n" data-e="👎" data-n="0" style="background:var(--sc-hh)"><span class="e">👎</span></button></div></div>''',
  need("pause", "bug", f'{who("d3d-coord", avatar=False)} is paused', "Loop guard: 120 writes in the last hour · 3 events waiting", '<button class="btn sm" data-snack="d3d-coord resumed">Resume</button>'),
  need("schedule", "task", f'{who("cmp-coord", avatar=False)} has not picked up a wake', "Sent 10:47 · no inbox read after 10 min", '<button class="btn sm tonal" data-snack="Wake sent again">Resend</button>'),
  need("adjust", "spec", "STEP import drops colours on assemblies", f'<span class="mono">dittoCAD#322</span> by jmk-dev, not a collaborator · triage', '<button class="btn sm tonal" data-snack="Approved. cad-coord will be woken.">Approve</button><button class="btn sm txt" data-snack="Dismissed">Dismiss</button>'),
  need("merge", "spec", "Bump three-mesh-bvh to 0.8.3", f'<span class="mono">ditto3D#88</span> by dependabot · triage', '<button class="btn sm tonal" data-snack="Approved">Approve</button><button class="btn sm txt" data-snack="Dismissed">Dismiss</button>'),
])

PR = [
 # key, split (ready, prog, review, blocked, backlog), open, agent, status pill, sub
 ("CAD", (6, 5, 3, 2, 22), 38, "cad-coord", ("pri", "Working"), "CAD-142 · 4 min"),
 ("CODE", (4, 3, 2, 0, 15), 24, "code-coord", ("", "Idle"), "last wake 09:12"),
 ("CMP", (2, 1, 1, 1, 12), 17, "cmp-coord", ("warn", "Not picked up"), "woken 12 min ago"),
 ("D3D", (7, 6, 4, 3, 21), 41, "d3d-coord", ("err", "Paused"), "loop guard"),
 ("HOST", (2, 1, 0, 0, 9), 12, "host-coord", ("warn", "Stale"), "no read for 22 min"),
 ("DSP", (5, 4, 2, 1, 17), 29, "dsp-coord", ("", "Idle"), "last wake 10:02"),
]
cols = ["var(--ter)", "var(--pri)", "var(--warn)", "var(--err)", "var(--sec-c)"]
def split(v):
    return '<div class="split">' + "".join(f'<i style="flex:{n};background:{c}"></i>' for n, c in zip(v, cols) if n) + "</div>"
projects = "".join(f'''<a href="backlog.html">{pmark(k, "")}
<div class="grow"><div class="row sp" style="margin-bottom:8px"><span class="wordmark" style="font-size:17px">{pname(k)}</span><span class="small mut num">{op} open</span></div>{split(sp)}</div>
<div class="row hide-c" style="width:230px;justify-content:flex-end">{who(a)}<span class="pill {sc}">{st}</span></div>
<span class="only-c" style="display:none">{av(a, "s", st={"pri":"pri","warn":"warn","err":"err"}.get(sc,""))}</span>
{ic("chevron_right")}</a>''' for k, sp, op, a, (sc, st), sub in PR)
legend = '<div class="row wrap small mut" style="gap:6px 16px;padding:4px 12px 0">' + "".join(f'<span class="row" style="gap:6px"><i class="dot" style="background:{c}"></i>{n}</span>' for n, c in zip(["Ready", "In progress", "In review", "Blocked", "Backlog"], cols)) + "</div>"

def act(a, text, at):
    return f'<div style="align-items:flex-start">{av(a, "s")}<div class="grow"><span class="mut">{who(a, avatar=False)} {text}</span></div><span class="time">{at}</span></div>'
activity = "".join([
  act("cad-coord", f'moved {key("CAD-142")} to <b style="color:var(--ink)">In progress</b>', "10:58"),
  act("ella", f'approved comment on {key("CAD-142")} 👍', "10:55"),
  act("code-coord", f'opened <span class="mono">dittoCODE#204</span> for {key("CODE-57")}', "10:41"),
  act("sys", "paused d3d-coord: write budget reached", "10:37"),
  act("ella", f'created {key("CMP-33")}', "10:20"),
  act("github", f'<span class="mono">dittoCAD#318</span> merged, linked to {key("CAD-139")}', "10:02"),
])

body = f'''
<div class="pagehead"><h1>Overview</h1></div>
<div class="grid cols-2">
<div class="col" style="gap:16px">
 <section class="card"><div class="ch"><h3>Needs you</h3><span class="bdg">5</span></div><div class="rows" style="margin:0 -12px -8px">{needs}</div></section>
 <section class="card"><div class="ch"><h3>Projects</h3><button class="btn sm txt" data-snack="New project">{ic("add")}New</button></div><div class="rows" style="margin:0 -12px">{projects}</div>{legend}</section>
</div>
<div class="col" style="gap:16px">
 <section class="card"><div class="ch"><h3>Activity</h3></div><div class="rows" style="margin:0 -12px -8px">{activity}</div></section>
 <section class="card"><div class="ch"><h3>Today</h3><span class="small mut">resets 00:00 UTC</span></div>
  <div class="col" style="gap:16px">{meter("Database writes", 2140, 15000)}{meter("Database reads", 3910, 40000)}{meter("Wakes", 47, 400)}{meter("Spend this month", 0, 10, " USD")}</div></section>
 <section class="card"><div class="ch"><h3>Devices</h3></div>
  <div class="row" style="gap:12px">{'<span class="av sys l">' + ic("computer") + '<i class="st ok"></i></span>'}<div class="grow"><div style="font-weight:600">DESKTOP-ELLA</div><div class="small mut">Online · last ack 10:58</div></div><span class="pill ter">{ic("bedtime", fill=True)}Quiet</span></div>
  <div class="row wrap" style="gap:6px;margin-top:12px"><span class="pill ok"><i class="dot ok"></i>Codex</span><span class="pill ok"><i class="dot ok"></i>Antigravity</span><span class="pill ok"><i class="dot ok"></i>Claude 1</span><span class="pill line"><i class="dot"></i>Claude 2</span></div></section>
</div>
</div>'''
print(page("overview.html", "Overview", "overview.html", body))
