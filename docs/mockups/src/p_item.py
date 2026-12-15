from common import *

top = f'''<div class="row" style="gap:4px"><a class="ib" href="backlog.html" title="Back">{ic("arrow_back")}</a>
<a href="backlog.html" class="row hide-c" style="gap:8px;color:inherit;text-decoration:none">{pmark("CAD")}<span class="wordmark" style="font-size:18px">{pname("CAD")}</span></a>
<span class="faint hide-c">/</span><span class="key" style="font-size:14px">CAD-142</span></div>'''

snippet = f'''<div class="snip"><header>{ic("code", "s")}<span class="ell">kernel/fillet/edge.go</span><span class="faint nw">88–92 · 4e1c9a0</span><a class="end" href="#" data-snack="Opens the permalink on GitHub">{ic("open_in_new", "s")}</a></header>
<div class="code">
<div class="ln"><span>88</span><span><span class="kw">func</span> (r *<span class="ty">RollingBall</span>) <span class="fn">Solve</span>(e <span class="ty">Edge</span>, rad <span class="ty">float64</span>) (<span class="ty">Patch</span>, <span class="ty">error</span>) {{</span></div>
<div class="ln"><span>89</span><span>    f0, f1 := e.<span class="fn">Faces</span>()</span></div>
<div class="ln hl"><span>90</span><span>    <span class="kw">if</span> f0.<span class="fn">Normal</span>().<span class="fn">Parallel</span>(f1.<span class="fn">Normal</span>(), tol.Angular) {{</span></div>
<div class="ln hl"><span>91</span><span>        <span class="kw">return</span> <span class="ty">Patch</span>{{}}, ErrDegenerateRollingBall <span class="cm">// coplanar after boolean</span></span></div>
<div class="ln"><span>92</span><span>    }}</span></div>
</div></div>'''

figure = '''<figure style="margin:10px 0 0;border-radius:16px;background:var(--sc-lo);display:grid;place-items:center;padding:20px;position:relative">
<svg viewBox="0 0 300 150" style="width:min(100%,320px)"><path d="M40 112 L150 132 L260 102 L260 56 L150 76 L40 56 Z" fill="#322e63" stroke="#bcb1f1" stroke-width="1.5" stroke-linejoin="round"/><path d="M40 56 L150 28 L260 56 L150 76 Z" fill="#37364b" stroke="#bcb1f1" stroke-width="1.5" stroke-linejoin="round"/><path d="M150 76 L150 132" stroke="#f2c14e" stroke-width="3" stroke-linecap="round"/><circle cx="150" cy="104" r="7" fill="none" stroke="#f2c14e" stroke-width="2"/></svg>
<figcaption class="small faint" style="position:absolute;left:14px;bottom:10px">bracket-07.png</figcaption></figure>'''

def comment(author, when, body, reactions, cid, via="", approvable="", verdict="", tag=""):
    v = f'<span class="via hide-c">{via}</span>' if via else ""
    vd = f'<span class="verdict"{"" if verdict else " hidden"}>{ic("check_circle", fill=True)}<span>{verdict or "You approved"}</span></span>'
    ap = f' data-approvable="{approvable}"' if approvable else ""
    return f'''<article class="cmt"{ap}>{av(author).replace('class="av', 'class="tav av')}
<header><span class="only-c" style="display:none">{av(author, "s")}</span>{who(author, avatar=False)}{tag}<span class="time">{when}</span>{v}{vd}<span class="mono faint small end">{cid}</span><button class="ib s" data-snack="Copy link, edit, quote">{ic("more_horiz")}</button></header>
<div class="body">{body}</div><footer>{reactions}</footer></article>'''

def ev(icon, cls, html_, when):
    return f'<div class="ev"><span class="evi {cls}">{ic(icon)}</span>{html_}<span class="time">{when}</span></div>'

desc = f'''<p>Filleting an edge whose two faces are coplanar after a boolean throws <code>ErrDegenerateRollingBall</code>. Repro: <code>tests/fillet/regress/bracket-07.ditto</code>.</p>
<p>The edge is not a real crease, so it should be dropped from the chain instead of failing the whole fillet.</p>{figure}'''

timeline = "".join([
  comment("ella", "30 Nov", desc, rx({"👍": 2, "🚀": 1}, mine=("👍",)), "c0", tag='<span class="pill line" style="height:20px">Author</span>'),
  ev("person", "", f'{who("ella", avatar=False)} assigned {who("cad-coord")}', "09:41"),
  ev("lock", "pri", f'{who("cad-coord", avatar=False)} claimed this for 60 min', "09:41"),
  ev("merge", "", f'{who("cad-coord", avatar=False)} opened <a href="#" class="mono" data-snack="Opens on GitHub">dittoCAD#318</a>', "10:39"),
  comment("cad-coord", "10:41", f'<p>Proposed fix: in <code>Solve</code>, when the two faces are coplanar within <code>tol.Angular</code>, drop the edge from the chain and carry on. I will add bracket-07 as a regression case.</p><p>OK to go ahead?</p>',
          rx({"👍": 1, "👀": 1}, mine=("👍",)), "c3", via="claude-1 · w_7d10", approvable="cad-coord", verdict="Approved by ella"),
  ev("thumb_up", "ok", f'{who("ella", avatar=False)} <b>approved</b> c3', "10:55"),
  ev("pending", "pri", f'{who("cad-coord", avatar=False)} moved this from <b>Ready</b> to <b>In progress</b> <span class="via hide-c">claude-1 · w_8f2c</span>', "10:58"),
])

composer = f'''<div class="composer" style="position:relative">{av("ella").replace('class="av', 'class="tav av')}
<div class="area">Comment, paste an image, or @mention someone</div>
<div class="tools"><button class="ib s" data-snack="Attach image">{ic("image")}</button><button class="ib s" data-snack="Mention">{ic("alternate_email")}</button><button class="ib s" data-snack="Code reference">{ic("code")}</button><button class="ib s" data-snack="Emoji">{ic("add_reaction")}</button>
<span class="end row"><button class="btn sm" data-snack="Comment added">Comment</button></span></div></div>'''

def picker_row(name, sub, checked):
    return f'<label class="mi" data-check>{av(name, "s")}<span class="grow">{who(name, avatar=False)}</span><span class="end hide-c">{sub}</span><input type="checkbox" class="cb" {"checked" if checked else ""}></label>'

sidebar = f'''<aside class="card r20 sb" style="padding:4px 16px">
<section><h4>Assignees<button class="ib s" data-pop="#asgpop" title="Edit assignees">{ic("edit", "s")}</button></h4>
 <div class="col anchor" style="gap:10px">
  <div class="row">{av("ella", "s")}<span class="grow" style="font-weight:500">ella</span></div>
  <a class="row" href="agents.html" style="color:inherit;text-decoration:none">{av("cad-coord", "s")}<span class="grow who bot">cad-coord</span><span class="pill pri">Working</span></a>
  <span class="claim">{ic("lock", fill=True)}Claimed until 11:36</span>
  <div class="pop sheet" id="asgpop" hidden style="right:0;top:-8px;width:300px">
   <div class="inp" style="min-height:40px;border-radius:999px;margin-bottom:6px">{ic("search")}<span class="mut">People and agents</span></div>
   {picker_row("ella", "Owner", True)}{picker_row("cad-coord", "dittoCAD", True)}{picker_row("code-coord", "dittoCODE", False)}{picker_row("host-coord", "host", False)}{picker_row("Corin", "Member", False)}
  </div>
 </div></section>
<section><h4>Details</h4>
 <dl class="kv"><dt>Priority</dt><dd>{prio(1)} <span class="mut">High</span></dd><dt>Kind</dt><dd class="row">{kind("bug")}Bug</dd><dt>Area</dt><dd><span class="lbl">kernel/fillet</span></dd><dt>Goal</dt><dd>G3 Robust modelling</dd></dl></section>
<section><h4>Roadmap</h4><div class="row sp" style="margin-bottom:8px"><span style="font-weight:500">0.9 Fillets and shells</span><span class="small mut num">7 / 12</span></div>{bar(7, 12, cls="ok").replace("bar ok", "bar")}</section>
<section><h4>Done when</h4><p style="font-size:13.5px">Fillet succeeds on all 12 parts in <code>tests/fillet/regress</code></p></section>
<section><h4>Development<button class="ib s" data-snack="Link an issue, PR, commit or code">{ic("add", "s")}</button></h4>
 <a class="dev" href="#" data-snack="Opens on GitHub" style="color:inherit;text-decoration:none"><span style="color:var(--ok)">{ic("merge")}</span><div class="grow"><div style="font-weight:500">Drop coplanar edges from fillet chains</div><div class="small mut"><span class="mono">dittoCAD#318</span> · draft · +142 −18</div><div class="row" style="margin-top:6px;gap:6px"><span class="pill warn">{ic("sync")}Checks running</span></div></div></a>
 <a class="dev" href="#" data-snack="Opens on GitHub" style="color:inherit;text-decoration:none"><span style="color:var(--ok)">{ic("adjust")}</span><div class="grow"><div style="font-weight:500">Fillet on coplanar edges throws</div><div class="small mut"><span class="mono">dittoCAD#311</span> · open · 3 comments</div></div></a>
 <a class="dev" href="#" data-snack="Opens on GitHub" style="color:inherit;text-decoration:none"><span class="mut">{ic("commit")}</span><div class="grow"><div style="font-weight:500">Add bracket-07 regression case</div><div class="small mut"><span class="mono">4e1c9a0</span> · cad-coord · 10:52</div></div></a></section>
<section><h4>Code</h4>{snippet}</section>
<section><div class="row"><button class="btn sm txt" data-snack="Raw markdown: /items/CAD-142.md" style="margin-left:-12px">{ic("description")}Raw markdown</button><button class="btn sm txt" data-snack="History on GitHub">{ic("history")}History</button></div></section>
</aside>'''

body = f'''<div style="margin:4px 4px 18px">
<h1 style="margin-bottom:12px">Fillet fails on edges shared by coplanar faces</h1>
<div class="row wrap" style="gap:8px 10px"><div class="anchor"><button data-pop="#statepop">{state("in_progress", big=True).replace("</span>", ic("expand_more") + "</span>", 1) if False else state("in_progress", big=True)}</button>
<div class="pop sheet" id="statepop" hidden style="left:0;top:40px">{"".join(f'<div class="mi{" on" if s == "in_progress" else ""}" data-snack="State set to {STATES[s][0]}">{state_icon(s)}<span>{STATES[s][0]}</span></div>' for s in ["inbox", "backlog", "ready", "in_progress", "review", "blocked", "done", "dropped"])}</div></div>
{kind("bug")}<span class="mut">opened by <b style="color:var(--ink);font-weight:600">ella</b> on 30 Nov · updated 2 min ago · 5 comments</span></div>
</div>
<div class="detail"><div class="col" style="gap:14px"><div class="tl">{timeline}{composer}</div></div>{sidebar}</div>'''
print(page("item.html", "CAD-142 Fillet fails on edges shared by coplanar faces", "backlog.html", body, top_left=top))
