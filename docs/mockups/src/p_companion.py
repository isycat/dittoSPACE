from common import *

css = '''
.desk { height: 100%; background: radial-gradient(1100px 700px at 70% 10%, #2a2750 0%, #15141f 55%, #0b0a10 100%); display: flex; flex-direction: column; font-family: "Segoe UI Variable", "Segoe UI", var(--md-sys-typescale-font); color: #f1f0f7; }
.desk .stage { flex: 1; min-height: 0; overflow: auto; display: flex; gap: 20px; align-items: flex-end; justify-content: flex-end; padding: 20px 16px 12px; flex-wrap: wrap-reverse; }
.wmenu { background: rgba(38,37,50,.96); backdrop-filter: blur(30px); border: 1px solid rgba(255,255,255,.09); border-radius: 8px; box-shadow: 0 12px 40px rgba(0,0,0,.55); padding: 4px; width: 308px; font-size: 14px; line-height: 20px; }
.wmi { display: flex; align-items: center; gap: 12px; padding: 7px 12px; border-radius: 4px; min-height: 34px; cursor: default; position: relative; }
.wmi:hover, .wmi.on { background: rgba(255,255,255,.08); }
.wmi .k { margin-left: auto; color: #aeacc4; font-size: 12px; white-space: nowrap; }
.wmi .ico { width: 18px; display: grid; place-items: center; color: #c9c7dc; flex: none; }
.wmi .i { width: 16px; height: 16px; }
.wsep { height: 1px; background: rgba(255,255,255,.09); margin: 4px 0; }
.wsub { color: #aeacc4; font-size: 12px; line-height: 16px; }
.wchk { width: 18px; color: #bcb1f1; text-align: center; flex: none; }
.toast { width: min(364px, 100%); background: rgba(36,35,48,.97); border: 1px solid rgba(255,255,255,.09); border-radius: 8px; box-shadow: 0 12px 40px rgba(0,0,0,.5); padding: 14px 16px; font-size: 14px; line-height: 20px; }
.toast .tapp { display: flex; gap: 8px; align-items: center; font-size: 12px; color: #bdbbd0; margin-bottom: 10px; }
.toast .t { font-weight: 600; } .toast .b { color: #cfcde0; font-size: 13px; }
.toast .acts { display: grid; grid-auto-flow: column; grid-auto-columns: 1fr; gap: 8px; margin-top: 12px; }
.toast .acts button { background: rgba(255,255,255,.08); border-radius: 4px; padding: 6px 0; font-size: 13px; color: inherit; }
.toast .acts button:hover { background: rgba(255,255,255,.14); }
.tico { width: 18px; height: 18px; border-radius: 5px; background: #1d1c28; border: 1px solid #363545; color: #bcb1f1; font: 700 11px/16px "Segoe UI", sans-serif; text-align: center; position: relative; display: inline-block; flex: none; }
.tico svg { position: absolute; inset: 0; width: 100%; height: 100%; }
.tico i { position: absolute; right: -5px; bottom: -5px; width: 11px; height: 11px; border-radius: 50%; border: 1.5px solid #1c1b26; display: grid; place-items: center; font: 700 7px/1 sans-serif; font-style: normal; }
.tico.off { color: #76748d; }
.taskbar { height: 48px; background: rgba(28,27,38,.9); backdrop-filter: blur(20px); border-top: 1px solid rgba(255,255,255,.07); display: flex; align-items: center; padding: 0 10px; gap: 2px; flex: none; }
.taskbar .ti { min-width: 34px; height: 40px; display: grid; place-items: center; border-radius: 4px; padding: 0 6px; }
.taskbar .ti:hover, .taskbar .ti.hl { background: rgba(255,255,255,.08); }
.taskbar .clock { font-size: 12px; line-height: 16px; text-align: right; padding: 0 8px; }
.cgrid { display: grid; grid-template-columns: repeat(auto-fit, minmax(84px, 1fr)); gap: 8px; }
.cstate { display: flex; flex-direction: column; align-items: center; gap: 8px; padding: 14px 6px; border-radius: 8px; background: rgba(255,255,255,.05); font-size: 12px; text-align: center; color: #cfcde0; }
.clbl { font-size: 12px; font-weight: 600; color: #aeacc4; margin: 0 0 8px; }
'''
def tico(k="ok"):
    b = {"ok": "", "quiet": '<i style="background:#1e4652;color:#c7ecf9">☾</i>', "paused": '<i style="background:#4a3b12;color:#f2c14e">Ⅱ</i>', "err": '<i style="background:#f2b8b5"></i>', "off": '<i style="background:#3a3948;color:#ddd">×</i>'}[k]
    return f'<span class="tico{" off" if k == "off" else ""}"><svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M6.2 3.5H4v9h2.2M9.8 3.5H12v9H9.8"/></svg>{b}</span>'

menu = f'''<div class="wmenu" id="traymenu">
 <div class="wmi" style="padding:10px 12px">{tico("quiet")}<div><div style="font-weight:600">dittoSPACE</div><div class="wsub"><span style="color:#a8dab5">●</span> Connected · DESKTOP-ELLA</div></div></div>
 <div class="wsep"></div>
 <div class="wmi"><span class="ico">🤖</span><span class="mono" style="font-size:13px">code-coord</span><span class="k">Codex · idle</span></div>
 <div class="wmi"><span class="ico">🤖</span><span class="mono" style="font-size:13px">d3d-coord</span><span class="k" style="color:#f2b8b5">Antigravity · paused</span></div>
 <div class="wsep"></div>
 <div class="wmi on" data-pop="#quietsub"><span class="ico">{ic("bedtime", fill=True)}</span><span>Quiet mode</span><span class="k">On · Factorio ›</span></div>
 <div class="wmi" data-snack="Local wakes paused"><span class="ico">{ic("pause")}</span><span>Pause local wakes</span></div>
 <div class="wmi" data-pop="#rtsub"><span class="ico">{ic("computer")}</span><span>Apps</span><span class="k">›</span></div>
 <div class="wsep"></div>
 <div class="wmi" data-go="overview"><span class="ico">{ic("open_in_new")}</span><span>Open dittoSPACE</span></div>
 <div class="wmi" data-snack="Opens the log folder"><span class="ico"></span><span>Open logs</span></div>
 <div class="wmi" data-snack="Unpair this PC?"><span class="ico"></span><span>Unpair…</span></div>
 <div class="wmi" data-snack="Companion closed"><span class="ico"></span><span>Quit</span></div>
</div>'''
quiet = '''<div class="wmenu" id="quietsub" data-stay style="width:280px">
 <div class="wmi"><span class="wchk"></span><span>Off</span></div>
 <div class="wmi"><span class="wchk"></span><span>On until I turn it off</span></div>
 <div class="wmi"><span class="wchk"></span><span>On for 1 hour</span></div>
 <div class="wmi"><span class="wchk"></span><span>On for 3 hours</span></div>
 <div class="wsep"></div>
 <div class="wmi on"><span class="wchk">✓</span><span>When a Steam game runs</span><span class="k">Active</span></div>
 <div class="wmi"><span class="wchk">✓</span><span>When my listed games run</span></div>
 <div class="wmi"><span class="wchk"></span><span>Edit game list…</span></div>
</div>'''
rts = '''<div class="wmenu" id="rtsub" data-stay hidden style="width:280px">
 <div class="wmi"><span class="wchk" style="color:#a8dab5">●</span><span>Claude 1</span><span class="k">✓ Keep running</span></div>
 <div class="wmi"><span class="wchk" style="color:#76748d">○</span><span>Claude 2</span><span class="k">Start</span></div>
 <div class="wmi"><span class="wchk" style="color:#a8dab5">●</span><span>Codex</span><span class="k">✓ Keep running</span></div>
 <div class="wmi"><span class="wchk" style="color:#a8dab5">●</span><span>Antigravity</span><span class="k">✓ Keep running</span></div>
</div>'''
def toast(k, t, b, acts):
    return f'<div class="toast"><div class="tapp">{tico(k)}<span>dittoSPACE</span><span style="margin-left:auto">now</span></div><div class="t">{t}</div><div class="b">{b}</div><div class="acts">{"".join(f"<button data-snack=\"{a}\">{a}</button>" for a in acts)}</div></div>'
toasts = "".join([
  toast("err", "Alert from Corin", "CI runners are down until 12:00. Don't merge to main.", ["Acknowledge", "Open"]),
  toast("paused", "🤖 d3d-coord is paused", "120 writes in the last hour. 3 events are waiting.", ["Resume", "Open agent"]),
  toast("quiet", "🤖 cmp-coord mentioned you", "The sensor fix needs a decision on the reconnect timeout. 👍 for 30 s?", ["👍 Approve", "Open chat"]),
  toast("quiet", "Quiet mode on", "Factorio is running. Agents skip heavy local builds.", ["Turn off"]),
])
states = "".join(f'<div class="cstate">{tico(k)}<span>{n}</span></div>' for k, n in [("ok", "Connected"), ("quiet", "Quiet"), ("paused", "Paused"), ("err", "Problem"), ("off", "Offline")])

body = f'''<div class="desk"><div class="stage">
 <div class="col" style="gap:16px;flex:1 1 300px;max-width:460px;margin-right:auto;align-self:flex-start">
  <div class="row"><button class="ib" data-go="index" style="color:#f1f0f7" title="All screens">{ic("arrow_back")}</button><b style="font-size:18px">Companion for Windows</b></div>
  <div><p class="clbl">Tray icon</p><div class="cgrid">{states}</div></div>
  <div><p class="clbl">Notifications</p><div class="col" style="gap:10px">{toasts}</div></div>
 </div>
 <div class="row" style="align-items:flex-end;align-self:flex-end;gap:6px;flex-wrap:wrap-reverse;justify-content:flex-end"><div class="col" style="gap:6px">{quiet}{rts}</div>{menu}</div>
</div>
<div class="taskbar"><span style="margin:0 auto" class="row hide-c"><span class="ti">⊞</span><span class="ti hl">🌐</span><span class="ti">📁</span><span class="ti hl">🎮</span></span>
<span class="ti end" style="margin-left:auto">˄</span><button class="ti hl" title="dittoSPACE · connected · quiet: Factorio · last wake 10:39 code-coord" data-snack="dittoSPACE · connected · quiet: Factorio · last wake 10:39">{tico("quiet")}</button><span class="ti">🔊</span><div class="clock">10:59<br>15/12/2026</div></div></div>'''
print(bare("companion.html", "Companion", body, css))
