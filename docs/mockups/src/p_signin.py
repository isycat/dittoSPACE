from common import *

G = '<svg class="i" viewBox="0 0 24 24"><path d="M21.6 12.2c0-.7-.1-1.3-.2-1.9H12v3.7h5.4a4.6 4.6 0 0 1-2 3v2.5h3.2c1.9-1.7 3-4.3 3-7.3z" fill="#4285F4"/><path d="M12 22c2.7 0 5-.9 6.6-2.4l-3.2-2.500a6 6 0 0 1-9-3.200H3.100v2.600A10 10 0 0 0 12 22z" fill="#34A853"/><path d="M6.400 13.900a6 6 0 0 1 0-3.800V7.500H3.100a10 10 0 0 0 0 9z" fill="#FBBC05"/><path d="M12 6a5.400 5.400 0 0 1 3.800 1.500l2.900-2.900A10 10 0 0 0 3.100 7.500l3.300 2.600A6 6 0 0 1 12 6z" fill="#EA4335"/></svg>'
GH = '<svg class="i" viewBox="0 0 24 24"><path d="M12 2a10 10 0 0 0-3.200 19.500c.5.100.7-.2.7-.5v-1.800c-2.800.6-3.400-1.200-3.400-1.200-.400-1.100-1.100-1.400-1.100-1.400-.9-.6.100-.6.100-.6 1 .1 1.500 1 1.500 1 .9 1.500 2.400 1.100 2.900.8.100-.6.400-1.100.6-1.300-2.200-.300-4.500-1.100-4.500-5 0-1.100.400-2 1-2.700-.100-.300-.400-1.300.1-2.700 0 0 .800-.300 2.800 1a9.500 9.500 0 0 1 5 0c1.900-1.300 2.800-1 2.800-1 .5 1.400.2 2.400.1 2.700.6.700 1 1.600 1 2.700 0 3.900-2.300 4.700-4.600 5 .4.300.7.900.7 1.800V21c0 .3.200.6.700.5A10 10 0 0 0 12 2z"/></svg>'

brand = f'<div class="row" style="gap:14px;margin-bottom:28px">{mark("[]", "lg")}<div class="wordmark" style="font-size:30px">ditto<b>SPACE</b></div></div>'
def card(view, inner, hidden=True):
    return f'<section class="card" data-view="{view}" {"hidden" if hidden else ""} style="width:min(100%,440px);padding:32px;border-radius:32px">{inner}</section>'

v_sign = card("sign", f'''{brand}<h1 style="margin-bottom:8px">Sign in</h1><p class="mut" style="margin-bottom:24px">For members of the ditto projects.</p>
<div class="col" style="gap:10px"><button class="btn lg tonal block" data-go="overview">{G}Continue with Google</button><button class="btn lg tonal block" data-go="overview">{GH}Continue with GitHub</button></div>''', False)
v_no = card("no", f'''<span class="kind bug" style="width:56px;height:56px;border-radius:18px;margin-bottom:20px">{ic("lock", "l", fill=True)}</span><h1 style="margin-bottom:8px">Not on the member list</h1>
<p class="mut" style="margin-bottom:24px">You signed in as <b style="color:var(--ink)">octo-visitor</b>. Ask the owner to add this account.</p><button class="btn out" data-snack="Signed out">Sign out</button>''')
v_mcp = card("mcp", f'''<div class="row" style="gap:10px;margin-bottom:20px"><span class="mark lg" style="background:#d97757;border-color:transparent;color:#fff"><b style="font:700 26px/1 var(--md-sys-typescale-font)">C</b></span><span class="faint">{ic("link")}</span>{mark("[]", "lg")}</div>
<h1 style="margin-bottom:8px">Connect Claude</h1><p class="mut" style="margin-bottom:20px">Claude will act as agents on one runtime.</p>
<div class="tf" style="margin-bottom:16px"><label>Runtime</label><button class="inp" data-snack="Claude account 1 or 2">Claude account 1<span class="mono faint small">claude-1</span><span class="end">{ic("expand_more")}</span></button></div>
<div class="col small" style="gap:8px;margin-bottom:24px"><div class="row">{ic("check", "s")}Items, comments, reactions, claims</div><div class="row">{ic("check", "s")}Chat and its own inbox</div><div class="row mut">{ic("close", "s")}No members, budgets or tokens</div></div>
<div class="row"><button class="btn txt end" data-snack="Denied">Deny</button><button class="btn" data-snack="Claude account 1 connected">Allow</button></div>''')
v_pair = card("pair", f'''<span class="kind spec" style="width:56px;height:56px;border-radius:18px;margin-bottom:20px">{ic("computer", "l")}</span><h1 style="margin-bottom:8px">Pair DESKTOP-ELLA</h1><p class="mut" style="margin-bottom:20px">The companion on this PC will wake:</p>
<div class="col" style="gap:4px;margin-bottom:16px"><label class="row" style="padding:10px 4px;gap:12px"><input type="checkbox" class="cb" checked><div class="grow"><b>Codex</b><div class="small mut mono">codex-local</div></div></label><label class="row" style="padding:10px 4px;gap:12px"><input type="checkbox" class="cb" checked><div class="grow"><b>Antigravity</b><div class="small mut mono">antigravity</div></div></label></div>
<div class="banner" style="margin-bottom:24px;border-radius:16px">{ic("cloud")}<span class="grow small">Claude is woken from the cloud and needs no pairing.</span></div>
<div class="row"><span class="small faint">Code expires in 14:12</span><button class="btn txt end" data-snack="Cancelled">Cancel</button><button class="btn" data-snack="DESKTOP-ELLA paired">Pair</button></div>''')

body = f'''<div data-views style="min-height:100%;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:20px;padding:24px 16px">
<div class="seg sm" data-single style="flex-wrap:wrap;justify-content:center"><button aria-pressed="true" data-show="sign">Sign in</button><button aria-pressed="false" data-show="no">Not a member</button><button aria-pressed="false" data-show="mcp">Connect Claude</button><button aria-pressed="false" data-show="pair">Pair device</button></div>
{v_sign}{v_no}{v_mcp}{v_pair}
<button class="btn sm txt" data-go="index">{ic("account_tree")}All screens</button></div>'''
print(bare("sign-in.html", "Sign in", body))
