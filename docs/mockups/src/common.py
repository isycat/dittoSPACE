import os, re, html

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "out")
os.makedirs(OUT, exist_ok=True)
E = html.escape
_rd = lambda n: open(os.path.join(HERE, n), encoding="utf-8").read()

_icon_cache = {}
def _path(name, fill):
    k = (name, fill)
    if k not in _icon_cache:
        s = _rd(f"icons/{name}.{'fill1' if fill else 'default'}.svg")
        _icon_cache[k] = re.search(r'<path d="([^"]+)"', s).group(1)
    return _icon_cache[k]

_used = set()
def ic(name, cls="", fill=False):
    _used.add((name, fill))
    return f'<svg class="i {cls}" aria-hidden="true"><use href="#i-{name}{"-f" if fill else ""}"/></svg>'

def sprite():
    out = ['<svg width="0" height="0" style="position:absolute" aria-hidden="true">']
    for name, fill in sorted(_used):
        out.append(f'<symbol id="i-{name}{"-f" if fill else ""}" viewBox="0 -960 960 960"><path d="{_path(name, fill)}"/></symbol>')
    out.append("</svg>")
    return "".join(out)

# ---------------------------------------------------------------- people
PEOPLE = {"ella": ("E", ""), "Corin": ("C", "c2")}
def av(who, size="", st=""):
    s = f'<i class="st {st}"></i>' if st else ""
    if who in PEOPLE:
        ini, c = PEOPLE[who]
        return f'<span class="av {size} {c}" title="{who}">{ini}{s}</span>'
    if who == "sys":
        return f'<span class="av sys {size}">{ic("shield", "s")}</span>'
    if who == "github":
        return f'<span class="av sys {size}">{ic("hub", "s")}</span>'
    return f'<span class="av bot {size}" title="{who} (agent)">🤖{s}</span>'

def who(name, size="s", avatar=True):
    bot = name not in PEOPLE
    a = av(name, size) if avatar else ""
    return f'<span class="who{" bot" if bot else ""}">{a}{name}</span>'

def avs(names, size="s"):
    return '<span class="avs">' + "".join(av(n, size) for n in names) + "</span>"

# ---------------------------------------------------------------- item bits
STATES = {
    "inbox": ("Inbox", "inbox", "line"), "backlog": ("Backlog", "radio_button_unchecked", ""),
    "ready": ("Ready", "adjust", "ter"), "in_progress": ("In progress", "pending", "pri"),
    "review": ("In review", "visibility", "warn"), "blocked": ("Blocked", "block", "err"),
    "done": ("Done", "check_circle", "ok"), "dropped": ("Dropped", "cancel", "line"),
}
def state(s, big=False):
    n, i, c = STATES[s]
    return f'<span class="pill {c}{" big" if big else ""}">{ic(i, fill=s in ("done", "in_progress"))}{n}</span>'
def state_icon(s):
    n, i, c = STATES[s]
    col = {"pri": "var(--pri)", "ter": "var(--ter)", "warn": "var(--warn)", "err": "var(--err)", "ok": "var(--ok)"}.get(c, "var(--mut)")
    return f'<span title="{n}" style="color:{col};display:inline-grid">{ic(i, fill=s in ("done",))}</span>'

PRIO = {0: ("keyboard_double_arrow_up", "Urgent"), 1: ("keyboard_arrow_up", "High"), 2: ("drag_handle", "Medium"), 3: ("keyboard_arrow_down", "Low"), 4: ("keyboard_arrow_down", "Lowest")}
def prio(p, label=True):
    i, n = PRIO[p]
    return f'<span class="prio p{p}" title="P{p} {n}">{ic(i)}{f"P{p}" if label else ""}</span>'

KIND = {"bug": "bug_report", "task": "task_alt", "feature": "star", "spec": "description"}
def kind(k):
    return f'<span class="kind {k}" title="{k}">{ic(KIND[k], fill=k in ("bug", "feature"))}</span>'

def key(k, href="item.html"):
    return f'<a class="key" href="{href}">{k}</a>'

RX = ["👍", "👎", "😄", "🎉", "😕", "❤️", "🚀", "👀"]
def rx(counts=None, mine=(), extra_cls="", show_all=True):
    """Counted reactions first as pills, then the rest of the default row as quiet glyphs."""
    counts = counts or {}
    a, b = [], []
    for e in RX:
        n = counts.get(e, 0)
        cls = "me" if e in mine else ("n" if n else "z")
        btn = f'<button class="{cls}" data-e="{e}" data-n="{n}" title="{e}"><span class="e">{e}</span>{n or ""}</button>'
        (a if n else b).append(btn)
    sep = '<span class="sepv"></span>' if a and b and show_all else ""
    return f'<div class="rx {extra_cls}">{"".join(a)}{sep}{"".join(b) if show_all else ""}<button class="z" title="More reactions" data-snack="Emoji picker">{ic("add_reaction", "s")}</button></div>'

def bar(v, mx, cls=""):
    pct = max(2, min(100, round(100 * v / mx)))
    c = cls or ("err" if v >= mx else ("warn" if v / mx >= .75 else ""))
    return f'<div class="bar {c}"><i style="width:{pct}%"></i>{"<i class=rest></i>" if pct < 100 else ""}</div>'

def meter(label, v, mx, unit=""):
    return f'<div class="col" style="gap:6px"><div class="row sp small"><span>{label}</span><span class="mut num">{v:,} / {mx:,}{unit}</span></div>{bar(v, mx)}</div>'

LOGO = '<svg viewBox="0 0 24 24" aria-hidden="true" fill="none" stroke="currentColor" stroke-width="2.6" stroke-linecap="round" stroke-linejoin="round"><path class="bl" d="M9 4.5H5.5v15H9"/><path class="br" d="M15 4.5h3.5v15H15"/></svg>'
FAV = "data:image/svg+xml," + __import__("urllib.parse").parse.quote('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 32 32"><rect x="1" y="1" width="30" height="30" rx="7" fill="#1D1C28" stroke="#363545"/><path d="M13 8H9v16h4M19 8h4v16h-4" fill="none" stroke="#BCB1F1" stroke-width="3" stroke-linecap="round" stroke-linejoin="round"/></svg>')
def mark(letters="S", size="", color=""):
    if letters == "[]": return f'<span class="mark logo {size}" title="dittoSPACE">{LOGO}</span>'
    st = f' style="color:{color}"' if color else ""
    fs = {"": 22, "sm": 12, "xs": 10, "lg": 28}[size]
    return f'<span class="mark {size}"{st}><b style="font:700 {fs}px/1 var(--md-sys-typescale-font)">{letters}</b></span>'

PROJECTS = {
    "CAD": ("ditto", "CAD", "C", ""), "CODE": ("ditto", "CODE", "C", "var(--ditto-code)"), "CMP": ("", "compost", "c", "var(--ter)"),
    "D3D": ("ditto", "3D", "3", ""), "HOST": ("", "host", "h", "var(--mut)"), "DSP": ("ditto", "SPACE", "[]", ""),
}
def pmark(k, size="sm"):
    return mark(PROJECTS[k][2], size, PROJECTS[k][3])
def pname(k):
    a, b, _, col = PROJECTS[k]
    return f'<span class="nw">{a}<b style="color:{col or "var(--pri)"}">{b}</b></span>' if a else f'<span class="nw" style="font-weight:600">{b}</span>'

# ---------------------------------------------------------------- shell
NAV = [("overview.html", "home", "Overview"), ("backlog.html", "list", "Backlog"), ("board.html", "view_kanban", "Board"),
       ("chat.html", "forum", "Chat"), ("agents.html", "smart_toy", "Agents"), ("deliveries.html", "send", "Deliveries")]
BADGE = {"chat.html": 2, "deliveries.html": 1}

def dest(f, i, n, active):
    cur = ' aria-current="page"' if f == active else ""
    b = f'<span class="bdg">{BADGE[f]}</span>' if f in BADGE else ""
    return f'<a class="dest" href="{f}" title="{n}"{cur}><span class="ind">{ic(i, "l line")}{ic(i, "l fill", fill=True)}</span><span class="dl">{n}</span>{b}</a>'

SCREENS = []   # dicts: id, title, nav, body, top, flush, shell, css

def page(fname, title, active, body, top_left="", flush=False, fab=("add", "New item"), quiet=True, extra_css=""):
    SCREENS.append(dict(id=fname.replace(".html", ""), title=title, nav=active.replace(".html", ""), body=body, top=top_left, flush=flush, shell=True, css=extra_css))
    return len(body)

def bare(fname, title, body, extra_css=""):
    """A full-window screen without the app shell (sign-in, companion, index)."""
    SCREENS.append(dict(id=fname.replace(".html", ""), title=title, nav="", body=body, top="", flush=False, shell=False, css=extra_css))
    return len(body)

def _links(s):
    ids = "|".join(x["id"] for x in SCREENS)
    return re.sub(r'href="(%s)\.html"' % ids, lambda m: f'href="#{m.group(1)}" data-go="{m.group(1)}"', s)

def build():
    """Every output file is the whole app (all screens, CSS, JS, font, icons inline); only the start screen differs.
    Navigation is in-page, so it works where sibling files cannot be loaded."""
    rail = f'''<nav class="rail" aria-label="Main">
<div class="rhead"><button class="mark logo" data-rail title="Toggle sidebar  [" aria-label="Toggle sidebar" aria-expanded="true">{LOGO}</button><a class="wordmark rw" href="overview.html">ditto<b>SPACE</b></a></div>
<button class="fab" title="New item  C" data-snack="New item">{ic("add", "l")}<span class="fabl">New item</span></button>
{"".join(dest(f, i, n, "") for f, i, n in NAV)}
<span class="gap"></span>
{dest("settings.html", "tune", "Settings", "")}
</nav>'''
    bottom = '<nav class="bottom" aria-label="Main">' + "".join(dest(f, i, n, "") for f, i, n in [NAV[0], NAV[1], NAV[3], NAV[4]]) + dest("settings.html", "more_horiz", "More", "") + "</nav>"
    tops = "".join(f'<div data-top="{s["id"]}" hidden>{s["top"]}</div>' for s in SCREENS if s["top"])
    top = f'''<header class="top">
<button class="mark logo" data-rail title="Toggle sidebar  [" aria-label="Toggle sidebar">{LOGO}</button><a class="wordmark" data-top-default href="overview.html">ditto<b>SPACE</b></a>{tops}
<div class="searchbar" role="search" tabindex="0" data-cmdk title="Search and commands (Ctrl+Space)">{ic("search")}<span class="grow">Search or run a command</span><span class="kbds"><kbd>Ctrl</kbd><kbd>Space</kbd></span></div>
<div class="anchor row" style="gap:4px">
<button class="pill ter big hide-c" data-pop="#quietpop" title="Quiet mode">{ic("bedtime", fill=True)}Quiet</button><button class="ib only-c" style="color:var(--ter)" data-pop="#quietpop">{ic("bedtime", fill=True)}</button>
<div class="pop sheet" id="quietpop" hidden style="right:0;top:48px;width:320px">
 <div class="mh">Quiet mode · DESKTOP-ELLA</div>
 <div class="mi on">{ic("sports_esports")}<div class="grow"><div>On, automatic</div><div class="small mut">Factorio running since 10:31</div></div>{ic("check")}</div>
 <div class="mi" data-snack="Quiet mode off. Sent to DESKTOP-ELLA.">{ic("do_not_disturb_on")}<span>Turn off</span></div>
 <div class="mi" data-snack="Quiet for 1 hour">{ic("schedule")}<span>On for 1 hour</span></div>
</div>
<a class="ib hide-c" href="announce.html" title="New announcement">{ic("campaign")}</a>

<button class="ib" title="Inbox" data-pop="#inboxpop">{ic("notifications")}<span class="bdg" style="position:absolute;top:2px;right:0">3</span></button>
<div class="pop sheet" id="inboxpop" hidden style="right:0;top:48px;width:360px">
 <div class="mh">Inbox</div>
 <div class="card flat r20" style="margin:0 4px 8px;padding:14px"><div class="row" style="margin-bottom:6px"><span class="pill err">{ic("warning", fill=True)}Alert</span><span class="who">{av("Corin", "xs")}Corin</span><span class="time end">10:51</span></div>
 <p style="margin-bottom:10px">CI runners are down until 12:00. Don't merge to <span class="mono">main</span>.</p><button class="btn sm block" data-snack="Acknowledged">{ic("done_all")}Acknowledge</button></div>
 <a class="mi" href="chat.html" style="color:inherit;text-decoration:none">{av("cad-coord", "s")}<div class="grow"><div>Mentioned you in #dittocad</div><div class="small mut">Proposed fix for CAD-142…</div></div><span class="time">10:41</span></a>
 <a class="mi" href="overview.html" style="color:inherit;text-decoration:none">{av("cmp-coord", "s")}<div class="grow"><div>Asked for approval</div><div class="small mut">Reconnect timeout of 30 s?</div></div><span class="time">10:49</span></a>
</div>
<button class="ib" title="ella" data-pop="#mepop">{av("ella")}</button>
<div class="pop sheet" id="mepop" hidden style="right:0;top:48px;width:280px">
 <div class="row" style="padding:8px 12px 12px;gap:12px">{av("ella", "l")}<div><div style="font-weight:600">ella</div><div class="small mut">Owner</div></div></div>
 <div class="mi" data-theme-toggle>{ic("dark_mode")}<span>Light or dark</span></div>
 <a class="mi" href="announce.html" style="color:inherit;text-decoration:none">{ic("campaign")}<span>New announcement</span></a>
 <div class="mi" data-keys>{ic("keyboard")}<span>Keyboard shortcuts</span><kbd class="end">?</kbd></div>
 <a class="mi" href="companion.html" style="color:inherit;text-decoration:none">{ic("computer")}<span>Companion app</span></a>
 <a class="mi" href="index.html" style="color:inherit;text-decoration:none">{ic("account_tree")}<span>All mockup screens</span></a>
 <a class="mi" href="sign-in.html" style="color:inherit;text-decoration:none">{ic("logout")}<span>Sign out</span></a>
</div></div>
</header>'''
    mains = "".join(f'<main class="page{" flush" if s["flush"] else ""}" data-screen="{s["id"]}" data-nav="{s["nav"]}" data-title="{E(s["title"])}" hidden>{s["body"]}</main>' for s in SCREENS if s["shell"])
    bares = "".join(f'<div class="bare" data-screen="{s["id"]}" data-title="{E(s["title"])}" hidden>{s["body"]}</div>' for s in SCREENS if not s["shell"])
    fabx = f'<button class="fabx only-c" data-snack="New item">{ic("add", "l")}New item</button>'
    from palette import palette
    body = _links(f'<div class="app" id="shell">{rail}<div class="scrim" data-rail-close></div>{top}{mains}{bottom}{fabx}</div>{bares}{palette()}')
    css = "\n".join(s["css"] for s in SCREENS if s["css"])
    spr = sprite()
    sizes = {}
    for s in SCREENS:
        doc = f'''<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<title>{E(s["title"])} · dittoSPACE</title>
<link rel="icon" href="{FAV}">
<style>
{_rd("font.css")}
{_rd("tokens.css")}
{_rd("app.css")}
{css}
</style>
</head>
<body data-start="{s["id"]}">
{spr}
{body}
<div class="snack" id="snack" role="status"></div>
<script>
{_rd("app.js")}
</script>
</body>
</html>
'''
        with open(os.path.join(OUT, s["id"] + ".html"), "w", encoding="utf-8") as fh:
            fh.write(doc)
        sizes[s["id"]] = len(doc)
    return sizes

def project_switch(k="CAD"):
    return f'''<div class="anchor"><button class="row" data-pop="#projpop" style="gap:10px;padding:4px 10px 4px 4px;border-radius:999px;background:var(--sc-h);min-height:44px">{pmark(k)}<span class="wordmark" style="font-size:18px">{pname(k)}</span>{ic("expand_more")}</button>
<div class="pop sheet" id="projpop" hidden style="left:0;top:52px;width:280px">
<div class="mh">Projects</div>
{"".join(f'<a class="mi{" on" if p == k else ""}" href="backlog.html" style="color:inherit;text-decoration:none">{pmark(p)}<span class="grow" style="font-size:15px">{pname(p)}</span><span class="end mono">{p}</span></a>' for p in PROJECTS)}
</div></div>'''
