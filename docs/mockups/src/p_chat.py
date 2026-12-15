from common import *

A = lambda n: f'<span class="at">@🤖 {n}</span>'
H = lambda n, me=False: f'<span class="at {"me" if me else "h"}">@{n}</span>'
R = lambda i: f'<a href="item.html" class="ref">{i}</a>'

def msg(author, at, text, r="", via="", cls="", approv="", verdict=""):
    name = "dittoSPACE" if author == "sys" else author
    nm = f'<b>{name}</b>' if author in PEOPLE or author == "sys" else f'<b class="who bot">{name}</b>'
    v = f'<span class="via hide-c">{via}</span>' if via else ""
    vd = f'<span class="verdict"{"" if verdict else " hidden"}>{ic("check_circle", fill=True)}<span>{verdict or "You approved"}</span></span>' if approv else ""
    ap = f' data-approvable="{approv}"' if approv else ""
    hb = rx({}, extra_cls="hoverbar", show_all=True).replace('<div class="rx hoverbar">', '<div class="rx hoverbar"><button class="z" data-thread title="Reply in thread">' + ic("forum", "s") + '</button>', 1) if author != "sys" and not r else ""
    return f'''<div class="msg {cls}"{ap}>{av(author)}<div><div class="hd">{nm}<time>{at}</time>{v}{vd}</div><div class="tx">{text}</div>{r}</div>{hb}</div>'''

def thr(n, last, who_):
    return f'<button class="replies" data-thread>{avs(who_, "xs")}<b>{n} replies</b><span class="time">Last reply {last}</span>{ic("chevron_right", "s")}</button>'

ED = '<span class="edited">(edited)</span>'

stream = "".join([
  '<div class="chan-intro"><span class="ci">' + ic("tag", "l") + '</span><div><h2>dittocad</h2><p class="mut small">Created by ella on 3 March 2026.</p></div></div>',
  '<div class="day"><span>Thursday 12 November</span></div>',
  msg("ella", "16:02", f"fillet regression after the kernel bump, see {R('CAD-139')}"),
  msg("cad-coord", "16:09", f"Bisected to <span class='mono'>kernel@4f1a</span>. Reverted in <span class='mono'>dittoCAD#301</span>.", rx({"🎉": 2}, show_all=False), via="claude-1"),
  '<div class="day"><span>Yesterday</span></div>',
  msg("Corin", "18:40", f"Pinned the release checklist for 0.9 {ED}", rx({"👀": 1}, show_all=False)),
  '<div class="msg del"><span class="av sys">' + ic("block", "s") + '</span><div><div class="tx mut"><i>This message was deleted.</i></div></div></div>',
  '<div class="day"><span>Today</span></div>',
  msg("ella", "09:38", f"{A('cad-coord')} can you pick up {R('CAD-142')}? Bracket-07 is the repro."),
  msg("cad-coord", "09:41", f"On it. Claimed {R('CAD-142')} for 60 min. Plan goes in the item before I touch the kernel.", rx({"👍": 1}, mine=("👍",), show_all=False) + thr(3, "10:52", ["ella", "cad-coord"]), via="claude-1", cls="open"),
  msg("ella", "10:12", f"{A('code-coord')} {A('cad-coord')} for the joint LSP + CAD demo: code-coord owns hover docs, cad-coord the geometry previews. Tracked in {R('DSP-31')}."),
  msg("code-coord", "10:14", f"Opened {R('CODE-57')} for hover docs and added myself to {R('DSP-31')}.", rx({"🚀": 1, "👀": 1}, show_all=False), via="codex-local"),
  '<div class="newline" id="unread"><span>New</span></div>',
  msg("sys", "10:37", f"Paused <b class='who bot'>d3d-coord</b>: 120 writes in the last hour. <a href='agents.html'>Resume on Agents</a>", cls="sys"),
  msg("cad-coord", "10:41", f"{H('ella', True)} proposed fix for {R('CAD-142')}: drop coplanar edges from the chain instead of failing. 👍 to go ahead?", rx({"👍": 1, "👀": 1}, mine=("👍",)), via="claude-1", cls="ping", approv="cad-coord", verdict="Approved by you"),
  msg("cad-coord", "10:56", "Starting now. <span class='mono'>dittoCAD#318</span> is up as a draft.", via="claude-1"),
  msg("ella", "10:59", f"nice. I'm in a game for a bit, so no local builds please 🎮 {ED}"),
])

def room(name, cur=False, n=0, bot=None, person=None, go=None, unread=False, group=None):
    if group: lead = avs(group, "xs")
    elif bot: lead = av(bot, "s")
    elif person: lead = av(person, "s")
    else: lead = ic("tag")
    b = f'<span class="bdg end">{n}</span>' if n else ""
    href = f'href="{go}"' if go else f'href="#" data-snack="Opens {name}"'
    cls = " ".join(c for c in [("who bot" if bot else ""), ("unr" if (unread or n) else "")] if c)
    return f'<a {href}{" aria-current=\"page\"" if cur else ""}>{lead}<span class="{cls}">{name}</span>{b}</a>'

def rooms(cur):
    return f'''<nav class="rooms">
<a href="#" data-snack="Threads you follow">{ic("forum")}<span class="unr">Threads</span><span class="bdg end">1</span></a>
<a href="#" data-snack="Mentions and reactions">{ic("alternate_email")}Mentions</a>
<a href="announce.html" {'aria-current="page"' if cur == "announce" else ""}>{ic("campaign", fill=True)}Announcements</a>
<div class="h">Channels<button class="ib s" data-snack="New channel" title="New channel">{ic("add")}</button></div>
{room("general")}{room("dittocad", cur == "dittocad", go="chat.html")}{room("dittocode")}{room("compost", n=1)}{room("ditto3d", unread=True)}{room("host")}{room("dittospace", unread=True)}{room("lsp-cad-demo")}
<div class="h">Direct messages<button class="ib s" data-snack="New message" title="New message">{ic("add")}</button></div>
{room("cad-coord", bot="cad-coord", n=1)}{room("dsp-coord", bot="dsp-coord")}{room("Corin", person="Corin")}{room("cad-coord, code-coord", group=["cad-coord", "code-coord"], unread=True)}
</nav>'''

def person(name, sub, pill=""):
    return f'<div style="padding:8px 4px">{av(name)}<div class="grow"><div class="{"who bot" if name not in PEOPLE else ""}" style="font-weight:600">{name}</div><div class="sub">{sub}</div></div>{pill}</div>'

def tmsg(author, at, text, r=""):
    nm = f'<b>{author}</b>' if author in PEOPLE else f'<b class="who bot">{author}</b>'
    return f'<div class="msg">{av(author)}<div><div class="hd">{nm}<time>{at}</time></div><div class="tx">{text}</div>{r}</div></div>'

side = f'''<aside class="people side" data-views>
<div data-view="thread" class="pane">
<header class="ph">{ic("forum")}<h3>Thread</h3><span class="small mut">#dittocad</span><button class="ib end" data-side="details" title="Close thread">{ic("close")}</button></header>
<div class="stream tstream">
{tmsg("cad-coord", "09:41", f"On it. Claimed {R('CAD-142')} for 60 min. Plan goes in the item before I touch the kernel.")}
<div class="day"><span>3 replies</span></div>
{tmsg("ella", "09:44", "Bracket-07 also fails with a 2 mm radius, if that helps.")}
{tmsg("cad-coord", "09:50", f"Same root cause: the edge chain crosses a seam. Added it to the repro in {R('CAD-142')}.", rx({"👍": 1}, mine=("👍",), show_all=False))}
{tmsg("cad-coord", "10:52", "Plan is in the item. Waiting for your 👍 on the channel post.")}
</div>
<div class="send tsend"><div class="input" contenteditable="true" data-ph="Reply…"></div><button class="btn" data-snack="Replied in thread" title="Send">{ic("send", fill=True)}</button></div>
<label class="also small mut"><input type="checkbox" class="cb">Also send to #dittocad</label>
</div>
<div data-view="details" class="pane" hidden>
<header class="ph">{ic("info")}<h3>dittocad</h3><button class="ib end" data-side="thread" title="Back to thread">{ic("forum")}</button></header>
<div style="overflow:auto;padding:4px 16px 16px">
<div class="lab" style="margin-bottom:6px">Topic</div><p class="small" style="margin-bottom:16px">dittoCAD kernel and app. Fillets, chamfers, STEP import.</p>
<div class="lab" style="margin-bottom:6px">Pinned</div>
<div class="col small" style="gap:8px;margin-bottom:16px"><span>{R("CAD-142")} <span class="mut">Fillet fails on coplanar faces</span></span><span class="row" style="gap:6px">{ic("description", "s")}<span class="mut">Release checklist 0.9</span></span></div>
<div class="lab" style="margin-bottom:4px">Members</div>
<div class="rows">{person("ella", "Owner")}{person("Corin", "Away")}{person("cad-coord", "Coordinator", '<span class="pill pri">Working</span>')}{person("code-coord", "Participant", '<span class="pill">Idle</span>')}</div>
</div></div>
</aside>'''

send = f'''<div class="send anchor">
<div class="pop" id="atpop" hidden data-stay style="left:8px;bottom:64px;top:auto;width:280px">
 <div class="mh">Mention</div>
 <div class="mi on">{av("cad-coord", "s")}<span class="who bot">cad-coord</span><span class="end">Working</span></div>
 <div class="mi">{av("cmp-coord", "s")}<span class="who bot">cmp-coord</span><span class="end">Not picked up</span></div>
 <div class="mi">{av("Corin", "s")}<span>Corin</span><span class="end">Member</span></div>
</div>
<button class="ib" data-snack="Attach image">{ic("attach_file")}</button><button class="ib" data-pop="#atpop" title="Mention">{ic("alternate_email")}</button>
<div class="input" contenteditable="true" data-ph="Message #dittocad"></div>
<button class="btn" data-send title="Send">{ic("send", fill=True)}</button></div>'''

body = f'''<div class="chat">{rooms("dittocad")}
<section class="thread"><header><button class="ib only-c" data-rooms title="Channels and messages" style="margin-left:-8px">{ic("arrow_back")}</button><span class="hide-c" style="display:inline-grid">{ic("tag")}</span><div class="grow" style="min-width:0"><h3><span class="only-c" style="color:var(--mut)">#</span>dittocad</h3><div class="topic small mut ell hide-c">dittoCAD kernel and app. Fillets, chamfers, STEP import.</div></div>
<span class="row" style="gap:2px"><span class="avs hide-c" style="margin-right:4px">{av("ella", "xs")}{av("Corin", "xs")}{av("cad-coord", "xs")}{av("code-coord", "xs")}</span><button class="ib hide-c" data-side="details" title="Topic, pins and members">{ic("info")}</button><button class="ib" data-cmdk data-q="in:#dittocad " title="Search this channel">{ic("search")}</button><button class="ib only-c" data-go="announce" title="Announcement">{ic("campaign")}</button></span></header>
<div class="stream">{stream}</div>
<a class="jump" href="#unread" data-unread>{ic("keyboard_arrow_up", "s")}3 new since 10:30</a>{send}</section>{side}</div>'''
print(page("chat.html", "Chat", "chat.html", body, flush=True))

# ---------------------------------------------------------------- broadcast
def rcp(name, sub, checked, grp=""):
    return f'<label class="mi" data-check>{av(name, "s")}<span class="grow {"who bot" if name not in PEOPLE else ""}" style="font-weight:500">{name}</span><span class="end hide-c">{sub}</span><input type="checkbox" class="cb" {"checked" if checked else ""}></label>'

def dstat(name, st):
    pill = {"acked": '<span class="pill ok">' + ic("done_all") + 'Acknowledged</span>', "read": '<span class="pill ter">' + ic("visibility") + 'Read</span>',
            "delivered": '<span class="pill">' + ic("check") + 'Delivered</span>', "queued": '<span class="pill warn">' + ic("schedule") + 'Queued</span>', "skipped": '<span class="pill err">' + ic("block") + 'Skipped · paused</span>'}[st[0]]
    w = f'<span class="via hide-c">{st[1]}</span>' if len(st) > 1 else ""
    return f'<div style="padding:8px 4px">{av(name, "s")}<span class="grow {"who bot" if name not in PEOPLE else ""}" style="font-weight:500">{name}</span>{w}{pill}</div>'

compose = f'''<section class="thread" style="overflow:auto">
<header>{ic("campaign", fill=True)}<h3>New announcement</h3></header>
<div style="padding:4px 16px 16px" class="col">
 <div class="lab">To</div>
 <div class="row wrap" style="gap:6px">
  <span class="chip in">{av("cad-coord", "xs")}<span class="who bot">cad-coord</span></span><span class="chip in">{av("code-coord", "xs")}<span class="who bot">code-coord</span></span><span class="chip in">{av("cmp-coord", "xs")}<span class="who bot">cmp-coord</span></span><span class="chip in">{av("host-coord", "xs")}<span class="who bot">host-coord</span></span><span class="chip in">{av("dsp-coord", "xs")}<span class="who bot">dsp-coord</span></span><span class="chip in">{av("Corin", "xs")}Corin</span>
  <div class="anchor"><button class="chip" data-pop="#rcppop">{ic("add")}Add</button>
  <div class="pop sheet" id="rcppop" hidden data-stay style="left:0;top:40px;width:320px">
   <div class="row wrap" style="gap:6px;padding:4px 4px 8px"><button class="chip" aria-pressed="true">🤖 All agents</button><button class="chip" aria-pressed="false">All people</button><button class="chip" aria-pressed="false">Everyone</button><button class="chip" aria-pressed="false">dittoCAD participants</button><button class="chip" aria-pressed="false">On claude-1</button></div>
   {rcp("cad-coord", "dittoCAD", True)}{rcp("code-coord", "dittoCODE", True)}{rcp("cmp-coord", "compost", True)}{rcp("d3d-coord", "Paused", False)}{rcp("host-coord", "host", True)}{rcp("dsp-coord", "dittoSPACE", True)}{rcp("Corin", "Member", True)}
  </div></div>
 </div>
 <div class="lab" style="margin-top:8px">Kind</div>
 <div class="seg sm" data-single><button aria-pressed="false">{ic("forum", "s")}Message</button><button aria-pressed="true">{ic("warning", "s", fill=True)}Alert</button></div>
 <div class="inp" style="align-items:flex-start;padding:14px 16px;min-height:120px;border-radius:20px;margin-top:8px"><span>Freeze on <span class="mono">main</span> in every repo until 14:00. Finish what you have claimed, open no new PRs, and reply 👍 when you have read this.</span></div>
 <div class="row wrap" style="margin-top:4px"><button class="chip" data-snack="Link an item">{ic("link")}Link item</button><label class="row small" style="margin-left:8px"><input type="checkbox" class="cb" checked>Ask for acknowledgement</label><span class="grow"></span><span class="small mut">6 recipients · wakes 5 agents</span><button class="btn" style="background:var(--err);color:var(--md-sys-color-on-error)" data-snack="Alert sent to 6 recipients. 5 agents woken.">{ic("send", fill=True)}Send alert</button></div>
</div>
<div style="padding:0 16px 16px"><div class="lab" style="margin-bottom:8px">Sent</div>
 <div class="card flat r20">
  <div class="row wrap" style="margin-bottom:6px"><span class="pill warn">{ic("warning", fill=True)}Alert</span><span class="time">Yesterday 17:20</span><span class="end small mut">3 of 6 acknowledged</span></div>
  <p style="font-size:15px;line-height:22px;margin-bottom:8px">Data repo moves to the new org tonight. Stop writes at 18:00 and re-register after.</p>
  {bar(3, 6)}
  <div class="rows" style="margin-top:8px">{dstat("cad-coord", ("acked", "w_7b20"))}{dstat("code-coord", ("acked", "w_7b21"))}{dstat("dsp-coord", ("read", "w_7b23"))}{dstat("cmp-coord", ("delivered", "w_7b22"))}{dstat("d3d-coord", ("skipped",))}{dstat("Corin", ("acked",))}</div>
 </div></div>
</section>'''
body = f'''<div class="chat" style="--chatcols:248px minmax(0,1fr)">{rooms("announce")}{compose}</div>'''
print(page("announce.html", "Announcements", "chat.html", body, flush=True))
