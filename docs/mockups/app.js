(function () {
  var doc = document, root = doc.documentElement;
  function $(s, r) { return (r || doc).querySelector(s); }
  function $$(s, r) { return Array.prototype.slice.call((r || doc).querySelectorAll(s)); }
  // theme
  try { if (localStorage.getItem('ds-theme') === 'light') root.dataset.theme = 'light'; } catch (e) {}
  function theme() { var l = root.dataset.theme === 'light'; if (l) delete root.dataset.theme; else root.dataset.theme = 'light'; try { localStorage.setItem('ds-theme', l ? 'dark' : 'light'); } catch (e) {} }
  // snackbar
  var snackT;
  function snack(t) { var s = $('#snack'); if (!s) return; s.textContent = t; s.classList.add('on'); clearTimeout(snackT); snackT = setTimeout(function () { s.classList.remove('on'); }, 2600); }
  function closePops(except) { $$('.pop:not([hidden])').forEach(function (p) { if (p !== except && !p.hasAttribute('data-stay')) p.hidden = true; }); }

  doc.addEventListener('click', function (e) {
    var t = e.target, el;
    if ((el = t.closest('[data-theme-toggle]'))) { theme(); return; }
    // reactions
    if ((el = t.closest('.rx button[data-e]'))) {
      var n = parseInt(el.dataset.n || '0', 10), me = el.classList.toggle('me');
      n += me ? 1 : -1; el.dataset.n = n;
      el.classList.toggle('z', n === 0); el.classList.toggle('n', n > 0 && !me);
      el.innerHTML = '<span class="e">' + el.dataset.e + '</span>' + (n ? n : '');
      var host = el.closest('[data-approvable]');
      if (host && (el.dataset.e === '👍' || el.dataset.e === '👎')) {
        var v = $('.verdict', host);
        if (v) { v.hidden = !me; v.classList.toggle('no', el.dataset.e === '👎'); $('span', v).textContent = el.dataset.e === '👍' ? 'You approved' : 'You declined'; }
        if (me) snack(el.dataset.e === '👍' ? 'Approved. ' + (host.dataset.approvable || 'The agent') + ' will be woken.' : 'Declined. ' + (host.dataset.approvable || 'The agent') + ' will be woken.');
      }
      return;
    }
    // popovers
    if ((el = t.closest('[data-pop]'))) { var p = $(el.dataset.pop); if (p) { var open = p.hidden; closePops(p); p.hidden = !open; } e.preventDefault(); return; }
    if (!t.closest('.pop')) closePops();
    // toggles
    if ((el = t.closest('[aria-pressed]'))) {
      var grp = el.closest('[data-single]');
      if (grp) $$('[aria-pressed]', grp).forEach(function (b) { b.setAttribute('aria-pressed', b === el); });
      else el.setAttribute('aria-pressed', el.getAttribute('aria-pressed') !== 'true');
      if (el.dataset.show) { $$('[data-view]', el.closest('[data-views]') || doc).forEach(function (v) { v.hidden = v.dataset.view !== el.dataset.show; }); }
    }
    if ((el = t.closest('[role=tab]'))) {
      $$('[role=tab]', el.parentNode).forEach(function (b) { b.setAttribute('aria-selected', b === el); });
      if (el.dataset.show) $$('[data-view]', el.closest('[data-views]') || doc).forEach(function (v) { v.hidden = v.dataset.view !== el.dataset.show; });
    }
    if ((el = t.closest('[data-jump]'))) { e.preventDefault(); $$('[data-jump]').forEach(function (b) { if (b === el) b.setAttribute('aria-current', 'page'); else b.removeAttribute('aria-current'); }); var sct = doc.getElementById(el.dataset.jump); if (sct) sct.scrollIntoView({ behavior: 'smooth', block: 'start' }); }
    if ((el = t.closest('[data-snack]'))) { snack(el.dataset.snack); if (el.dataset.hide) { var h = $(el.dataset.hide); if (h) h.hidden = true; } if (el.tagName === 'A' && el.getAttribute('href') === '#') e.preventDefault(); }
    if ((el = t.closest('.pop .mi[data-check]'))) { var c = $('.cb', el); if (c && t !== c) c.checked = !c.checked; }
  });
  // search and commands popup (Ctrl+Space)
  var gPend = false;
  // sidebar: the [ ] mark toggles the rail (desktop) or opens the drawer (phone)
  var shellEl = $('#shell');
  function railSet(open) {
    if (!shellEl) return;
    if (window.innerWidth < 600) shellEl.classList.toggle('drawer', open);
    else { shellEl.classList.toggle('rail-closed', !open); try { localStorage.setItem('ds-rail', open ? '1' : '0'); } catch (e) {} }
    $$('[data-rail]').forEach(function (b) { b.setAttribute('aria-expanded', open); });
  }
  function railOpen() { return window.innerWidth < 600 ? shellEl.classList.contains('drawer') : !shellEl.classList.contains('rail-closed'); }
  function railToggle() { shellEl.classList.remove('toggled'); void shellEl.offsetWidth; shellEl.classList.add('toggled'); railSet(!railOpen()); }
  try { if (localStorage.getItem('ds-rail') === '0' && window.innerWidth >= 600) railSet(false); } catch (e) {}
  doc.addEventListener('click', function (e) {
    if (e.target.closest('[data-rail]')) { railToggle(); return; }
    if (e.target.closest('[data-rail-close]') || (shellEl && shellEl.classList.contains('drawer') && e.target.closest('.rail .dest'))) shellEl.classList.remove('drawer');
  });
  doc.addEventListener('click', function (e) { if (e.target.closest('[data-keys]')) { var k = $('#keys'); if (k) setTimeout(function () { k.hidden = false; }, 0); } if (e.target.closest('[data-keys-close]') || e.target.id === 'keys') $('#keys').hidden = true; });
  var ck = $('#cmdk'), cq = $('#cmdk-q'), cscope = '';
  function ckRows() { return $$('.pr', ck).filter(function (r) { return !r.hidden && !r.parentNode.hidden; }); }
  function ckSel(r) { $$('.pr.on', ck).forEach(function (x) { x.classList.remove('on'); }); if (!r) return; r.classList.add('on'); r.scrollIntoView({ block: 'nearest' });
    var g = $('.pgh', r.parentNode).textContent, v = $('#cmdk-verb'); if (v) v.textContent = g === 'Actions' ? 'Run' : 'Open'; }
  function ckFilter() {
    var raw = cq.value.trim().toLowerCase(), pre = raw.charAt(0), pmap = { '>': 'Actions,Go to', '#': 'Items', '@': 'People and agents' }; var q = pmap[pre] ? raw.slice(1).trim() : raw, words = q.split(/\s+/).filter(Boolean), any = false, scopes = pmap[pre] ? pmap[pre].split(',') : (cscope ? cscope.split(',') : null);
    $$('.pg', ck).forEach(function (g) {
      var name = $('.pgh', g).textContent, shown = 0, rec = g.hasAttribute('data-recent');
      $$('.pr', g).forEach(function (r) {
        var ok = words.every(function (w) { return r.dataset.k.indexOf(w) >= 0; });
        r.hidden = !ok; if (ok) shown++;
        var l = $('.pl', r); if (!l.dataset.t) l.dataset.t = l.textContent;
        var t = l.dataset.t, h = t.replace(/[<>&]/g, function (c) { return { '<': '&lt;', '>': '&gt;', '&': '&amp;' }[c]; });
        if (words.length) h = h.replace(new RegExp('(' + words.map(function (w) { return w.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'); }).join('|') + ')', 'ig'), '<mark>$1</mark>');
        l.innerHTML = h;
      });
      var filt = name === 'Filters', last = words.length ? words[words.length - 1] : '';
      if (filt) { shown = 0; $$('.pr', g).forEach(function (r) { var ok = !last || last.indexOf(':') < 0 && r.dataset.insert.indexOf(last) === 0 || (scopes && scopes.indexOf('Chat') >= 0 && !q); r.hidden = !ok; if (ok) shown++; }); }
      g.hidden = !shown || (rec ? !!(q || scopes) : false) || (scopes && scopes.indexOf(filt ? 'Chat' : name) < 0) || (!q && !scopes && !rec && name !== 'Actions');
      if (filt && !g.hidden && !(scopes && !q) && !(last && last.length >= 2 && !/:/.test(last))) g.hidden = true;
      if (!g.hidden) any = true;
    });
    $('.cmdk-none', ck).hidden = any; ckSel(ckRows()[0]);
  }
  function ckOpen() { if (!ck) return; closePops(); ck.hidden = false; cq.value = ''; cscope = ''; $$('.cmdk-tabs .chip', ck).forEach(function (c, i) { c.setAttribute('aria-pressed', i === 0); }); ckFilter(); cq.focus(); }
  function ckClose() { if (ck) ck.hidden = true; }
  if (ck) {
    cq.addEventListener('input', ckFilter);
    ck.addEventListener('click', function (e) {
      var c = e.target.closest('.cmdk-tabs .chip');
      if (c) { setTimeout(function () { cscope = c.dataset.scope; ckFilter(); cq.focus(); }, 0); return; }
      if (e.target === ck || e.target.closest('[data-cmdk-close]') || (e.target.closest('.pr') && !e.target.closest('[data-insert]'))) ckClose();
    });
    ck.addEventListener('mousemove', function (e) { var r = e.target.closest('.pr'); if (r && !r.classList.contains('on')) { $$('.pr.on', ck).forEach(function (x) { x.classList.remove('on'); }); r.classList.add('on'); } });
  }
  doc.addEventListener('click', function (e) {
    var el = e.target.closest('[data-cmdk]');
    if (el) { ckOpen(); if (el.dataset.q) { cq.value = el.dataset.q; ckFilter(); } return; }
    // chat side panel: thread / channel details (full screen on phone)
    var chat = e.target.closest('.chat');
    if ((el = e.target.closest('[data-thread], [data-side]')) && chat) {
      e.preventDefault();
      var v = el.dataset.side || 'thread', sd = $('.side', chat);
      if (v === 'close' || (el.dataset.side && el.closest('.side') && window.innerWidth < 840 && v === 'details' && el.title === 'Close thread')) { chat.classList.remove('side-open'); return; }
      $$('[data-view]', sd).forEach(function (p) { p.hidden = p.dataset.view !== v; });
      chat.classList.add('side-open');
    }
    if (chat && e.target.closest('[data-rooms]')) { chat.classList.add('rooms-open'); return; }
    if (chat && e.target.closest('.rooms a')) chat.classList.remove('rooms-open');
    if ((el = e.target.closest('[data-unread]'))) { e.preventDefault(); var u = $('#unread'); if (u) u.scrollIntoView({ behavior: 'smooth', block: 'center' }); el.hidden = true; }
    if ((el = e.target.closest('.pr[data-insert]'))) { e.stopPropagation(); cq.value = (cq.value.replace(/\S*$/, '') + el.dataset.insert); ckFilter(); cq.focus(); }
  }, true);
  function toBottom() { $$('.thread > .stream').forEach(function (s) { s.scrollTop = s.scrollHeight; }); }
  window.addEventListener('hashchange', function () { setTimeout(toBottom, 0); });
  setTimeout(toBottom, 0);
  doc.addEventListener('keydown', function (e) {
    if ((e.ctrlKey || e.metaKey) && (e.code === 'Space' || e.key === 'k')) { e.preventDefault(); if (ck && ck.hidden) ckOpen(); else ckClose(); return; }
    if (ck && !ck.hidden) {
      var rows = ckRows(), i = rows.indexOf($('.pr.on', ck));
      if (e.key === 'Escape') { ckClose(); }
      else if (e.key === 'ArrowDown' || e.key === 'ArrowUp') { e.preventDefault(); if (rows.length) ckSel(rows[(i + (e.key === 'ArrowDown' ? 1 : rows.length - 1)) % rows.length]); }
      else if (e.key === 'Enter') { e.preventDefault(); if (rows[i]) rows[i].click(); }
      else if (e.key === 'Tab' && false) { e.preventDefault(); var cs = $$('.cmdk-tabs .chip', ck), ci = cs.findIndex(function (c) { return c.getAttribute('aria-pressed') === 'true'; }); cs[(ci + (e.shiftKey ? cs.length - 1 : 1)) % cs.length].click(); }
      return;
    }
    var kp = $('#keys');
    if (kp && !kp.hidden) { if (e.key === 'Escape' || e.key === '?') { kp.hidden = true; e.preventDefault(); } return; }
    if (!e.target.closest('input,textarea,[contenteditable]') && !e.ctrlKey && !e.metaKey && !e.altKey) {
      if (gPend) { gPend = false; var gm = { o: 'overview', b: 'backlog', k: 'board', c: 'chat', n: 'announce', a: 'agents', d: 'deliveries', s: 'settings' }[e.key.toLowerCase()]; if (e.key === 'p') { e.preventDefault(); var ps = $('[data-pop="#projpop"]:not([hidden])'); if (ps && ps.offsetParent) ps.click(); else ckOpen(); return; } if (gm) { e.preventDefault(); go(gm, true); } return; }
      if (e.key === '?') { e.preventDefault(); closePops(); if (kp) kp.hidden = false; return; }
      if (e.key === 'g') { gPend = true; setTimeout(function () { gPend = false; }, 1200); return; }
      if (e.key === 'c') { snack('New item'); return; }
      if (e.key === '/') { e.preventDefault(); ckOpen(); return; }
      if (e.key === '[') { e.preventDefault(); railToggle(); return; }
    }
    if (e.target.closest('input,textarea,[contenteditable]')) {
      if (e.key === 'Enter' && !e.shiftKey && e.target.closest('.send')) { e.preventDefault(); sendChat(); }
      return;
    }
    if (e.key === 'Escape') { closePops(); if (shellEl) shellEl.classList.remove('drawer'); }
  });
  // chat send
  function sendChat() {
    var inp = $('.send .input'), st = $('.stream'); if (!inp || !st || !inp.textContent.trim()) return;
    var d = doc.createElement('div'); d.className = 'msg';
    var txt = inp.textContent.replace(/[<>&]/g, function (c) { return { '<': '&lt;', '>': '&gt;', '&': '&amp;' }[c]; }).replace(/@([a-z0-9-]+)/g, '<span class="at">@$1</span>');
    d.innerHTML = '<span class="av">E</span><div><div class="hd"><b>ella</b><time>now</time></div><div class="tx">' + txt + '</div></div>';
    st.appendChild(d); inp.textContent = ''; st.scrollTop = st.scrollHeight;
    if (/@/.test(txt)) snack('Mention sent. That agent will be woken.');
  }
  doc.addEventListener('click', function (e) { if (e.target.closest('[data-send]')) sendChat(); });
  // board drag and drop
  var dragging;
  doc.addEventListener('dragstart', function (e) { var c = e.target.closest && e.target.closest('.tc'); if (!c) return; dragging = c; c.classList.add('drag'); e.dataTransfer.effectAllowed = 'move'; try { e.dataTransfer.setData('text/plain', c.dataset.key || ''); } catch (x) {} });
  doc.addEventListener('dragend', function () { if (dragging) dragging.classList.remove('drag'); dragging = null; $$('.lane.over').forEach(function (l) { l.classList.remove('over'); }); });
  doc.addEventListener('dragover', function (e) { var l = e.target.closest && e.target.closest('.lane'); if (!l || !dragging) return; e.preventDefault(); $$('.lane.over').forEach(function (x) { if (x !== l) x.classList.remove('over'); }); l.classList.add('over'); });
  doc.addEventListener('drop', function (e) {
    var l = e.target.closest && e.target.closest('.lane'); if (!l || !dragging) return; e.preventDefault();
    var from = dragging.closest('.lane'); l.appendChild(dragging);
    [from, l].forEach(function (x) { var c = $('.cnt', x); if (c) c.textContent = $$('.tc', x).length; });
    if (from !== l) snack((dragging.dataset.key || 'Item') + ' moved to ' + l.dataset.name);
  });
  // in-page navigation: every screen lives in this file
  function go(id, push) {
    var target = $('[data-screen="' + id + '"]'); if (!target) return;
    $$('[data-screen]').forEach(function (s) { s.hidden = s !== target; });
    var shell = $('#shell'), inShell = shell.contains(target);
    shell.hidden = !inShell;
    var nav = target.dataset.nav || '';
    $$('.dest').forEach(function (d) { if (d.dataset.go === nav) d.setAttribute('aria-current', 'page'); else d.removeAttribute('aria-current'); });
    var tops = $$('[data-top]'), custom = false;
    tops.forEach(function (t) { t.hidden = t.dataset.top !== id; if (!t.hidden) custom = true; });
    var def = $('[data-top-default]'); if (def) def.hidden = custom;
    doc.title = (target.dataset.title || id) + ' · dittoSPACE';
    var fx = $('.fabx'); if (fx) fx.hidden = ['overview', 'backlog', 'board'].indexOf(id) < 0;
    setTimeout(toBottom, 0); var ch = $('.chat.side-open'); if (ch && window.innerWidth < 840) ch.classList.remove('side-open');
    closePops(); target.scrollTop = 0; window.scrollTo(0, 0);
    try { if (push !== false) history.replaceState(null, '', '#' + id); } catch (e) {}
    var st = $('.stream', target); if (st) st.scrollTop = st.scrollHeight;
  }
  doc.addEventListener('click', function (e) { var a = e.target.closest('[data-go]'); if (!a) return; e.preventDefault(); go(a.dataset.go); });
  window.addEventListener('hashchange', function () { var h = location.hash.slice(1); if (h) go(h, false); });
  var first = (location.hash || '').slice(1);
  go($('[data-screen="' + first + '"]') ? first : doc.body.dataset.start, false);
})();
