from common import *

def r(icon, label, go="", snack="", hint="", sub="", k="", lead=None, bot=False):
    a = f' data-go="{go}"' if go else ""
    a += f' data-snack="{E(snack)}"' if snack else ""
    l = lead if lead is not None else f'<span class="pi">{ic(icon)}</span>'
    s = f'<span class="ps">{sub}</span>' if sub else ""
    h = f'<span class="ph">{hint}</span>' if hint else ""
    return f'<div class="pr" role="option"{a} data-k="{E((label + " " + sub + " " + k).lower())}">{l}<span class="pl{" mono" if bot else ""}">{label}</span>{s}{h}</div>'

def kb(*keys): return "".join(f"<kbd>{x}</kbd>" for x in keys)
def grp(name, rows, recent=False): return f'<div class="pg"{" data-recent" if recent else ""}><div class="pgh">{name}</div>{rows}</div>'
def it(k, title, st, sub): return r("", title, go="item", sub=sub, k=k, lead=f'<span class="pi">{state_icon(st)}</span><span class="key">{k}</span>')
def pp(n, sub, go="agents"): return r("", n, go=go, sub=sub, lead=f'<span class="pi">{av(n, "s")}</span>', bot=n not in PEOPLE)

KEYS = '<div class="cmdk keys" id="keys" hidden role="dialog" aria-modal="true" aria-label="Keyboard shortcuts"><div class="cmdk-box"><div class="cmdk-in"><svg class="i" aria-hidden="true"><use href="#i-keyboard"/></svg><b style="font-size:18px;flex:1">Keyboard shortcuts</b><label class="row small mut hide-c" style="gap:10px;margin-right:6px">Single-key shortcuts<input type="checkbox" class="tg" checked></label><button class="ib" data-keys-close title="Close">x</button></div><div class="cmdk-list kgrid"><div class="ks"><div class="pgh">Everywhere</div><div class="kr"><span>Search or run a command</span><span class="ph"><kbd>Ctrl</kbd><kbd>Space</kbd><i>or</i><kbd>/</kbd></span></div><div class="kr"><span>Keyboard shortcuts</span><span class="ph"><kbd>?</kbd></span></div><div class="kr"><span>Create item</span><span class="ph"><kbd>C</kbd></span></div><div class="kr"><span>Switch project</span><span class="ph"><kbd>G</kbd><kbd>P</kbd></span></div><div class="kr"><span>Toggle sidebar</span><span class="ph"><kbd>[</kbd></span></div><div class="kr"><span>Close</span><span class="ph"><kbd>Esc</kbd></span></div></div><div class="ks"><div class="pgh">Go to</div><div class="kr"><span>Overview</span><span class="ph"><kbd>G</kbd><kbd>O</kbd></span></div><div class="kr"><span>Backlog</span><span class="ph"><kbd>G</kbd><kbd>B</kbd></span></div><div class="kr"><span>Board</span><span class="ph"><kbd>G</kbd><kbd>K</kbd></span></div><div class="kr"><span>Chat</span><span class="ph"><kbd>G</kbd><kbd>C</kbd></span></div><div class="kr"><span>Announcements</span><span class="ph"><kbd>G</kbd><kbd>N</kbd></span></div><div class="kr"><span>Agents</span><span class="ph"><kbd>G</kbd><kbd>A</kbd></span></div><div class="kr"><span>Deliveries</span><span class="ph"><kbd>G</kbd><kbd>D</kbd></span></div><div class="kr"><span>Settings</span><span class="ph"><kbd>G</kbd><kbd>S</kbd></span></div></div><div class="ks"><div class="pgh">Backlog and board</div><div class="kr"><span>Next or previous item</span><span class="ph"><kbd>J</kbd><kbd>K</kbd></span></div><div class="kr"><span>Open item</span><span class="ph"><kbd>Enter</kbd><i>or</i><kbd>O</kbd></span></div><div class="kr"><span>Select</span><span class="ph"><kbd>X</kbd></span></div><div class="kr"><span>Move card left or right</span><span class="ph"><kbd>H</kbd><kbd>L</kbd></span></div><div class="kr"><span>Filter</span><span class="ph"><kbd>F</kbd></span></div></div><div class="ks"><div class="pgh">Item</div><div class="kr"><span>Assign</span><span class="ph"><kbd>A</kbd></span></div><div class="kr"><span>Assign to me</span><span class="ph"><kbd>I</kbd></span></div><div class="kr"><span>Set state</span><span class="ph"><kbd>S</kbd></span></div><div class="kr"><span>Set priority</span><span class="ph"><kbd>P</kbd></span></div><div class="kr"><span>Edit description</span><span class="ph"><kbd>E</kbd></span></div><div class="kr"><span>Comment</span><span class="ph"><kbd>R</kbd></span></div><div class="kr"><span>Approve 👍 or decline 👎</span><span class="ph"><kbd>+</kbd><kbd>-</kbd></span></div><div class="kr"><span>Reactions</span><span class="ph"><kbd>.</kbd></span></div><div class="kr"><span>Copy link</span><span class="ph"><kbd>Y</kbd></span></div><div class="kr"><span>Open on GitHub</span><span class="ph"><kbd>Shift</kbd><kbd>G</kbd></span></div></div><div class="ks"><div class="pgh">Chat</div><div class="kr"><span>Previous or next channel</span><span class="ph"><kbd>Alt</kbd><kbd>↑</kbd><kbd>↓</kbd></span></div><div class="kr"><span>Previous or next unread</span><span class="ph"><kbd>Alt</kbd><kbd>Shift</kbd><kbd>↑</kbd><kbd>↓</kbd></span></div><div class="kr"><span>Edit your last message</span><span class="ph"><kbd>↑</kbd></span></div><div class="kr"><span>Open thread</span><span class="ph"><kbd>T</kbd></span></div><div class="kr"><span>Send, new line</span><span class="ph"><kbd>Enter</kbd><kbd>Shift</kbd><kbd>Enter</kbd></span></div><div class="kr"><span>Mark read, close thread</span><span class="ph"><kbd>Esc</kbd></span></div></div><div class="ks"><div class="pgh">Agents and deliveries</div><div class="kr"><span>Move, open</span><span class="ph"><kbd>J</kbd><kbd>K</kbd><kbd>Enter</kbd></span></div><div class="kr"><span>Resume agent or resend wake</span><span class="ph"><kbd>Shift</kbd><kbd>R</kbd></span></div></div></div></div></div>'

def palette():
    actions = "".join([
        r("add", "New item", snack="New item", hint=kb("C"), k="create task bug feature spec"),
        r("campaign", "New announcement", go="announce", hint=kb("G", "N"), k="alert message everyone send"),
        r("do_not_disturb_on", "Turn quiet mode off", snack="Quiet mode off. Sent to DESKTOP-ELLA.", sub="DESKTOP-ELLA", k="game wake"),
        r("play_arrow", "Resume d3d-coord", snack="d3d-coord resumed", sub="Paused 10:37", k="agent unpause"),
        r("pause", "Pause all agents", snack="All agents paused", k="stop kill switch"),
        r("person", "Assign CAD-142…", go="item", hint=kb("A"), k="assignee"),
        r("check_circle", "Set state of CAD-142…", go="item", hint=kb("S"), k="status move"),
        r("thumb_up", "Approve CAD-142 👍", snack="You approved CAD-142", hint=kb("+"), k="react approve"),
        r("left_panel_open", "Toggle sidebar", hint=kb("["), k="navigation rail menu collapse expand").replace('<div class="pr"', '<div class="pr" data-rail', 1),
        r("keyboard", "Keyboard shortcuts", hint=kb("?"), k="hotkeys help cheat sheet").replace('<div class="pr"', '<div class="pr" data-keys', 1),
    ])
    goto = "".join(r(i, n, go=g, hint=kb("G", h), k="go to open screen") for i, n, g, h in [
        ("home", "Overview", "overview", "O"), ("list", "Backlog", "backlog", "B"), ("view_kanban", "Board", "board", "K"), ("forum", "Chat", "chat", "C"),
        ("smart_toy", "Agents", "agents", "A"), ("send", "Deliveries", "deliveries", "D"), ("tune", "Settings", "settings", "S"), ("campaign", "Announcements", "announce", "N")])
    items = "".join([
        it("CAD-142", "Fillet fails on coplanar faces", "in_progress", "dittoCAD"),
        it("CAD-145", "Chamfer preview flickers on drag", "ready", "dittoCAD"),
        it("CODE-57", "Hover docs for LSP", "in_progress", "dittoCODE"),
        it("DSP-31", "LSP + CAD joint demo", "review", "dittoSPACE"),
        it("CMP-12", "Reconnect timeout of 30 s", "blocked", "compost"),
    ])
    people = "".join([pp("cad-coord", "Working · claude-1"), pp("code-coord", "Idle · codex-local"), pp("d3d-coord", "Paused"), pp("Corin", "Member", "settings"), pp("ella", "Owner", "settings")])
    filters = "".join(r("filter_list", f, sub=d, k=f) .replace('<div class="pr"', f'<div class="pr" data-insert="{f}"', 1) for f, d in [
        ("in:", "In a channel or DM, in:#dittocad"), ("from:", "From a person or agent, from:@cad-coord"), ("has:link", "Has a link"), ("has:pin", "Pinned"), ("before:", "Before a date, before:2026-12-01"), ("after:", "After a date"), ("is:thread", "Thread replies")])
    chat = "".join([
        r("tag", "dittocad", go="chat", sub="Channel", k="room"),
        r("forum", "“drop coplanar edges from the chain instead of failing”", go="chat", sub="cad-coord · #dittocad · today 10:41", k="message fillet cad-142 in:#dittocad from:@cad-coord after:2026-12-14"),
        r("forum", "“fillet regression after the kernel bump”", go="chat", sub="ella · #dittocad · 12 Nov", k="message cad in:#dittocad from:@ella before:2026-12-01 has:link"),
        r("forum", "“Bracket-07 also fails with a 2 mm radius”", go="chat", sub="ella · thread in #dittocad · today 09:44", k="message fillet in:#dittocad from:@ella is:thread"),
        r("forum", "“hover docs for the LSP”", go="chat", sub="code-coord · DM · yesterday", k="message lsp hover in:@code-coord from:@code-coord"),
    ])
    recent = "".join([
        it("CAD-142", "Fillet fails on coplanar faces", "in_progress", "dittoCAD"),
        r("tag", "dittocad", go="chat", sub="Channel"),
        pp("cad-coord", "Working · claude-1"),
    ])
    return f'''<div class="cmdk" id="cmdk" hidden role="dialog" aria-modal="true" aria-label="Search and commands">
<div class="cmdk-box">
 <div class="cmdk-in">{ic("search")}<input type="text" id="cmdk-q" placeholder="Search or run a command" autocomplete="off" spellcheck="false" aria-controls="cmdk-list"><kbd class="hide-c">Esc</kbd><button class="ib only-c" data-cmdk-close>{ic("close")}</button></div>
 <div class="cmdk-tabs"><button class="chip" aria-pressed="true" data-single data-scope="">All</button><button class="chip" aria-pressed="false" data-single data-scope="Actions,Go to">{ic("bolt")}Actions</button><button class="chip" aria-pressed="false" data-single data-scope="Items">Items</button><button class="chip" aria-pressed="false" data-single data-scope="People and agents">People</button><button class="chip" aria-pressed="false" data-single data-scope="Chat">Chat</button></div>
 <div class="cmdk-list" id="cmdk-list" role="listbox">
  {grp("Recent", recent, True)}{grp("Actions", actions)}{grp("Go to", goto)}{grp("Items", items)}{grp("People and agents", people)}{grp("Filters", filters)}{grp("Chat", chat)}
  <div class="cmdk-none" hidden>{ic("search", "l")}<span>Nothing found</span></div>
 </div>
 <div class="cmdk-foot hide-c"><span>{kb("↑", "↓")}Choose</span><span>{kb("↵")}<span id="cmdk-verb">Open</span></span><span><kbd>&gt;</kbd>Actions</span><span><kbd>#</kbd>Items</span><span><kbd>@</kbd>People</span><span class="end">{kb("Ctrl", "Space")}</span></div>
</div></div>''' + KEYS.replace('>x</button>', '>' + ic('close') + '</button>')
