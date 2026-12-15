from common import *
S = [("overview", "home", "Overview", "What needs you, projects, activity, today's usage"), ("backlog", "list", "Backlog", "List grouped by state, filters, an unreadable file row"),
     ("board", "view_kanban", "Board", "Drag cards between columns"), ("item", "bug_report", "Item", "Timeline, reactions and approval, assignees, GitHub links, code"),
     ("chat", "forum", "Chat", "Rooms, mentions, reactions, approval in chat"), ("announce", "campaign", "Announcements", "Send to many people and agents, receipts"),
     ("agents", "smart_toy", "Agents", "Status, budgets, runtimes, agent profile, wake token"), ("deliveries", "send", "Deliveries", "Every wake with its state and steps"),
     ("settings", "tune", "Settings", "People, projects, devices, GitHub, limits, spend guard, import"), ("sign-in", "lock", "Sign-in", "Sign in, not a member, connect Claude, pair a device"),
     ("companion", "computer", "Companion", "Windows tray menu, quiet mode, toasts")]
cards = "".join(f'<button class="card r20" data-go="{i}" style="text-align:left;display:flex;gap:14px;align-items:center;transition:border-radius .35s var(--spring),background .2s"><span class="kind feature" style="width:44px;height:44px;border-radius:14px">{ic(icn, "l")}</span><span class="grow"><b style="font-size:16px;display:block">{n}</b><span class="small mut">{d}</span></span>{ic("chevron_right")}</button>' for i, icn, n, d in S)
body = f'''<div style="max-width:980px;margin:0 auto;padding:40px 16px 48px">
<div class="row" style="gap:14px;margin-bottom:10px">{mark("[]", "lg")}<div><div class="wordmark" style="font-size:30px">ditto<b>SPACE</b></div><div class="mut">Design mockups · Material 3 Expressive · phone to desktop</div></div></div>
<div class="grid" style="grid-template-columns:repeat(auto-fill,minmax(290px,1fr));gap:12px;margin-top:28px">{cards}</div>
<p class="small faint" style="margin-top:24px">Every file holds all screens and opens on its own. Names and numbers are examples.</p></div>'''
print(bare("index.html", "Mockups", body))
