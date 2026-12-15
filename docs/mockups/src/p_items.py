from common import *

# key, kind, title, state, prio, area, assignees, updated, extras
ITEMS = [
 ("CAD-152", "bug", "Sketch snaps to hidden geometry", "inbox", 2, "sketch", [], "4 min", {"by": "ella"}),
 ("CAD-151", "task", "STEP import drops colours on assemblies", "inbox", 3, "io/step", [], "11 min", {"issue": 322, "by": "jmk-dev"}),
 ("CAD-145", "bug", "Shell command leaves sliver faces on thin walls", "ready", 1, "kernel/shell", ["cad-coord"], "1 h", {"c": 2}),
 ("CAD-109", "task", "Document the fillet edge-chain rules", "ready", 4, "docs", [], "4 d", {}),
 ("CAD-142", "bug", "Fillet fails on edges shared by coplanar faces", "in_progress", 1, "kernel/fillet", ["ella", "cad-coord"], "2 min", {"pr": 318, "c": 5, "claim": "38 min", "up": 2, "issue": 311}),
 ("CAD-131", "task", "Port boolean regression suite to golden files", "in_progress", 2, "tests", ["ella"], "3 h", {"c": 1}),
 ("CAD-139", "feature", "Variable-radius fillets", "review", 2, "kernel/fillet", ["ella", "cad-coord"], "58 min", {"pr": 316, "c": 8}),
 ("CAD-120", "bug", "Undo after fillet restores the wrong edge selection", "blocked", 0, "editor/undo", ["ella", "cad-coord"], "1 d", {"issue": 298, "c": 4}),
 ("CAD-148", "spec", "Constraint solver v2: degrees-of-freedom report", "backlog", 2, "sketch/solver", [], "5 h", {"c": 3}),
 ("CAD-117", "feature", "Measure tool: distance between two faces", "backlog", 3, "editor/measure", [], "2 d", {}),
]

def side(x, assignees):
    out = []
    if x.get("claim"): out.append(f'<span class="claim hide-c" title="Claimed by cad-coord">{ic("lock", fill=True)}{x["claim"]}</span>')
    if x.get("pr"): out.append(f'<span class="cnt" title="Pull request">{ic("merge", "s")}#{x["pr"]}</span>')
    elif x.get("issue"): out.append(f'<span class="cnt" title="GitHub issue">{ic("adjust", "s")}#{x["issue"]}</span>')
    if x.get("up"): out.append(f'<span class="cnt">👍 {x["up"]}</span>')
    if x.get("c"): out.append(f'<span class="cnt">{ic("forum", "s")}{x["c"]}</span>')
    if assignees: out.append(avs(assignees))
    return "".join(out)

def head(view):
    return f'''<div class="pagehead" style="gap:10px">
<div class="seg" data-single>
 <a href="backlog.html" {'aria-current="page"' if view == "list" else ""}>{ic("list")}List</a>
 <a href="board.html" {'aria-current="page"' if view == "board" else ""}>{ic("view_kanban")}Board</a>
</div>
<div class="inp" style="flex:1 1 260px;min-height:40px;border-radius:999px;max-width:520px">{ic("filter_list")}<span class="mono" style="font-size:13px"><span class="mut">is:</span>open <span class="mut">goal:</span>G3</span></div>
<span class="grow hide-c"></span>
<button class="btn hide-c" data-snack="New item">{ic("add")}New item</button>
</div>
<div class="row wrap chips-x" style="margin:0 4px 14px;gap:6px">
 <button class="chip" aria-pressed="true">Open <b class="num">38</b></button><button class="chip" aria-pressed="false">Done <b class="num mut">412</b></button>
 <span style="width:8px"></span>
 <button class="chip" aria-pressed="false">{ic("person")}Assigned to me</button><button class="chip" aria-pressed="false">🤖 Agents</button>
 <button class="chip" data-snack="Kind">Kind{ic("expand_more")}</button><button class="chip" data-snack="Priority">Priority{ic("expand_more")}</button><button class="chip" data-snack="Area">Area{ic("expand_more")}</button>
</div>'''

# ---------------------------------------------------------------- list
order = ["inbox", "ready", "in_progress", "review", "blocked", "backlog"]
groups = []
def irow(k, kd, t, s, p, area, asg, upd, x):
    return f'''<a class="it" href="item.html">{kind(kd)}
<div class="ttl"><span>{E(t)}</span><span class="lbl">{area}</span></div>
<div class="meta"><span class="key">{k}</span>{prio(p)}<span>updated {upd} ago</span></div>
<div class="side">{side(x, asg)}</div></a>'''
for st in order:
    its = sorted([i for i in ITEMS if i[3] == st], key=lambda i: i[4])
    rows = "".join(irow(*i) for i in its)
    n = len(its)
    if st == "backlog":
        n += 1
        rows += f'''<div class="it bad">{'<span class="kind bug">' + ic("error", fill=True) + '</span>'}
<div class="ttl"><span class="mono" style="font-size:13px">items/dittocad/CAD-97.md</span><span class="pill err">Can't read</span></div>
<div class="meta" style="color:var(--err)">YAML line 6: mapping values are not allowed here · edited on GitHub 09:40</div>
<div class="side"><a href="#" data-snack="Opens the file on GitHub">Open file</a></div></div>'''
    groups.append(f'''<section class="igroup"><header>{state(st)}<span class="small mut num">{n}</span><button class="ib s end" data-snack="New item in {STATES[st][0]}" title="New item in {STATES[st][0]}">{ic("add")}</button></header><div class="ilist">{rows}</div></section>''')
body = head("list") + f'<div class="igroups">{"".join(groups)}</div>'
print(page("backlog.html", "Backlog · dittoCAD", "backlog.html", body, top_left=project_switch("CAD")))

# ---------------------------------------------------------------- board
lanes = []
for st in ["inbox", "ready", "in_progress", "review", "blocked"]:
    its = sorted([i for i in ITEMS if i[3] == st], key=lambda i: i[4])
    cards = []
    for (k, kd, t, s, p, area, asg, upd, x) in its:
        cl = f'<span class="claim">{ic("lock", fill=True)}cad-coord · {x["claim"]}</span>' if x.get("claim") else ""
        ext = []
        if x.get("pr"): ext.append(f'<span class="row" style="gap:3px">{ic("merge", "s")}#{x["pr"]}</span>')
        if x.get("up"): ext.append(f'<span>👍 {x["up"]}</span>')
        if x.get("c"): ext.append(f'<span class="row" style="gap:3px">{ic("forum", "s")}{x["c"]}</span>')
        cards.append(f'''<a class="tc" href="item.html" draggable="true" data-key="{k}">
<div class="row">{kind(kd)}<span class="key">{k}</span><span class="end">{prio(p, False)}</span></div>
<div class="ttl">{E(t)}</div>{cl}
<footer><span class="lbl">{area}</span>{"".join(ext)}<span class="end">{avs(asg) if asg else ""}</span></footer></a>''')
    lanes.append(f'''<section class="lane" data-name="{STATES[st][0]}"><header>{state(st)}<span class="small mut num cnt">{len(its)}</span><button class="ib s end" data-snack="New item in {STATES[st][0]}">{ic("add")}</button></header>{"".join(cards)}</section>''')
lanes.append(f'''<section class="lane" data-name="Done" style="min-height:0"><header>{state("done")}<span class="small mut num cnt">9</span><span class="small faint end" style="padding-right:8px">this week</span></header></section>''')
body = head("board") + f'<div class="board">{"".join(lanes)}</div>'
print(page("board.html", "Board · dittoCAD", "board.html", body, top_left=project_switch("CAD")))
