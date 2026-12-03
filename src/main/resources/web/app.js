'use strict';
/* jconsole-web UI. No build step, no innerHTML: every value from a JVM goes through textContent. */
(function () {
  const $ = (id) => document.getElementById(id);
  const state = { info: {}, vm: null, tab: 'overview', es: null, samples: [], mbean: null, thread: null, poll: null, sort: { key: 'id', dir: 1 }, stateFilter: null, gcEvents: [] };
  const MAX_POINTS = 120;

  function el(tag, props, ...kids) {
    const e = document.createElement(tag);
    if (props) {
      for (const [k, v] of Object.entries(props)) {
        if (k === 'class') e.className = v;
        else if (k === 'text') e.textContent = v;
        else if (k.startsWith('on')) e.addEventListener(k.slice(2), v);
        else if (v !== false && v != null) e.setAttribute(k, v === true ? '' : v);
      }
    }
    for (const k of kids) if (k != null) e.append(k);
    return e;
  }
  function clear(node) { while (node.firstChild) node.removeChild(node.firstChild); }

  async function api(path, opts) {
    const o = Object.assign({ headers: {} }, opts);
    if (o.body !== undefined) {
      o.headers['Content-Type'] = 'application/json';
      o.body = JSON.stringify(o.body);
    }
    const r = await fetch('api/' + path, o);
    if (r.status === 401) { location.reload(); throw new Error('signed out'); }
    const text = await r.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch (_) { data = text; }
    if (!r.ok) throw new Error((data && data.error) || r.statusText);
    return data;
  }

  function bytes(n) {
    if (n == null || n < 0) return 'n/a';
    n = Number(n);
    const u = ['B', 'KiB', 'MiB', 'GiB', 'TiB'];
    let i = 0;
    while (n >= 1024 && i < u.length - 1) { n /= 1024; i++; }
    return (i ? n.toFixed(1) : n) + ' ' + u[i];
  }
  const num = (n) => (n == null ? 'n/a' : Number(n).toLocaleString());
  /** "98.4 / 256.0 MiB": one unit when both sides share it. */
  function bytesOf(used, max) {
    const a = bytes(used), b = bytes(max), ua = a.split(' ')[1], ub = b.split(' ')[1];
    return ua && ua === ub ? a.split(' ')[0] + ' / ' + b : a + ' / ' + b;
  }
  function dur(ms) {
    let s = Math.floor(ms / 1000);
    const d = Math.floor(s / 86400); s %= 86400;
    const h = Math.floor(s / 3600); s %= 3600;
    const m = Math.floor(s / 60); s %= 60;
    return (d ? d + 'd ' : '') + (h || d ? h + 'h ' : '') + m + 'm ' + s + 's';
  }
  const DOT_TEXT = { ok: 'connected', bad: 'disconnected', wait: 'connecting' };
  function setDot(k) { const d = $('dot'); d.className = 'dot ' + k; d.setAttribute('aria-label', 'Connection state: ' + (DOT_TEXT[k] || 'idle')); }
  function banner(msg) {
    const b = $('banner');
    b.hidden = !msg;
    b.textContent = msg || '';
  }

  // ---- charts -----------------------------------------------------------

  function css(name) { return getComputedStyle(document.documentElement).getPropertyValue(name).trim(); }

  function drawChart(canvas, series, opts, ts) {
    const dpr = window.devicePixelRatio || 1;
    const w = canvas.clientWidth, h = canvas.clientHeight;
    if (!w || !h) return;
    canvas.width = Math.round(w * dpr);
    canvas.height = Math.round(h * dpr);
    const g = canvas.getContext('2d');
    g.scale(dpr, dpr);
    g.clearRect(0, 0, w, h);
    const left = 68, bottom = 34, top = 8, right = 8;
    const pw = w - left - right, ph = h - top - bottom;
    let max = opts.max;
    if (max == null) {
      max = 0;
      for (const s of series) for (const v of s.data) if (v != null && v > max) max = v;
      max = niceMax(max);
    }
    const n = series[0].data.length;
    const xAt = (i) => left + pw * (MAX_POINTS - n + i) / (MAX_POINTS - 1);
    const yAt = (v) => top + ph - (ph * Math.min(v, max)) / (max || 1);
    g.font = '11px system-ui, sans-serif';
    g.textBaseline = 'middle';
    g.lineWidth = 1;
    for (let i = 0; i <= 4; i++) {
      const y = Math.round(top + ph - (ph * i) / 4) + 0.5;
      g.strokeStyle = css('--grid');
      g.beginPath(); g.moveTo(left, y); g.lineTo(w - right, y); g.stroke();
      g.fillStyle = css('--muted');
      g.textAlign = 'right';
      g.fillText(opts.fmt(max * i / 4), left - 6, y);
    }
    if (ts && ts.length) {
      g.textBaseline = 'top';
      g.fillStyle = css('--muted');
      // the first label only when it does not run into the last one
      if (xAt(n - 1) - xAt(0) > 150) {
        g.textAlign = 'left';
        g.fillText(clock(ts[0]), xAt(0), top + ph + 4);
      }
      g.textAlign = 'right';
      g.fillText(clock(ts[ts.length - 1]), xAt(n - 1) + 4, top + ph + 4);
    }
    series.forEach((s, idx) => {
      const col = css('--c' + (idx + 1));
      g.beginPath();
      let started = false;
      s.data.forEach((v, i) => {
        if (v == null) { started = false; return; }
        if (!started) { g.moveTo(xAt(i), yAt(v)); started = true; } else g.lineTo(xAt(i), yAt(v));
      });
      g.strokeStyle = col; g.lineWidth = 1.8; g.lineJoin = 'round'; g.stroke();
      if (idx === 0 && n > 1 && s.data.every((v) => v != null)) {
        g.lineTo(xAt(n - 1), top + ph); g.lineTo(xAt(0), top + ph); g.closePath();
        const grad = g.createLinearGradient(0, top, 0, top + ph);
        grad.addColorStop(0, col + '55'); grad.addColorStop(1, col + '00');
        g.fillStyle = grad; g.fill();
      }
      // legend
      g.textBaseline = 'top';
      const lx = left + idx * 110;
      g.fillStyle = col; g.fillRect(lx, h - 12, 10, 3);
      g.fillStyle = css('--muted'); g.textAlign = 'left';
      g.fillText(s.name, lx + 14, h - 16);
    });
    canvas._chart = { series, ts, opts, left, pw, n, xAt };
  }
  const clock = (t) => new Date(t).toLocaleTimeString([], { hour12: false });

  function attachTooltips() {
    for (const c of document.querySelectorAll('canvas')) attachTooltip(c);
  }

  function attachTooltip(c) {
    const tip = $('tip');
    c.addEventListener('mousemove', (e) => {
      const ch = c._chart;
      if (!ch) return;
      const r = c.getBoundingClientRect();
      const x = e.clientX - r.left;
      let best = 0, bd = Infinity;
      for (let i = 0; i < ch.n; i++) { const d = Math.abs(ch.xAt(i) - x); if (d < bd) { bd = d; best = i; } }
      if (bd > 30) { tip.hidden = true; return; }
      clear(tip);
      tip.append(el('div', { class: 'muted', text: ch.ts ? clock(ch.ts[best]) : '' }));
      ch.series.forEach((s, i) => {
        const v = s.data[best];
        tip.append(el('div', null, el('span', { class: 'sw sw' + (i + 1) }), s.name + ': ' + (v == null ? 'n/a' : ch.opts.fmt(v))));
      });
      tip.hidden = false;
      tip.style.left = Math.min(e.clientX + 14, window.innerWidth - tip.offsetWidth - 8) + 'px';
      tip.style.top = (e.clientY + 14) + 'px';
    });
    c.addEventListener('mouseleave', () => { tip.hidden = true; });
  }

  function niceMax(v) {
    if (v <= 0) return 1;
    const p = Math.pow(10, Math.floor(Math.log10(v)));
    for (const m of [1, 2, 5, 10]) if (v <= m * p) return m * p;
    return v;
  }

  function redraw() {
    const s = state.samples;
    if (!s.length) return;
    const ts = s.map((x) => x.ts);
    const last = s[s.length - 1];
    $('v-heap').textContent = bytes(last.heap.used) + ' of ' + bytes(last.heap.committed) + ' committed';
    $('v-threads').textContent = last.threads.live + ' live, peak ' + last.threads.peak;
    $('v-classes').textContent = num(last.classes.loaded) + ' loaded, ' + num(last.classes.unloaded) + ' unloaded';
    $('v-cpu').textContent = last.cpu.process == null ? 'n/a' : (last.cpu.process * 100).toFixed(1) + '%';
    $('s-uptime').textContent = dur(last.uptime);
    const hmax = last.heap.max > 0 ? last.heap.max : last.heap.committed;
    $('s-heap').textContent = bytesOf(last.heap.used, hmax);
    $('s-heap').title = bytes(last.heap.used) + ' used of ' + bytes(hmax);
    $('m-heap').style.width = Math.min(100, (last.heap.used / hmax) * 100).toFixed(1) + '%';
    $('s-nonheap').textContent = bytes(last.nonHeap.used);
    $('s-threads').textContent = last.threads.live + ' (' + last.threads.daemon + ' daemon)';
    $('s-cpu').textContent = last.cpu.process == null ? 'n/a' : (last.cpu.process * 100).toFixed(1) + '%';
    $('m-cpu').style.width = ((last.cpu.process || 0) * 100).toFixed(1) + '%';
    // short enough for the card: seconds past 1 s, the exact figure in the tooltip
    const gcT = last.gc.timeMs == null ? 'n/a' : last.gc.timeMs >= 1000 ? (last.gc.timeMs / 1000).toFixed(1) + ' s' : last.gc.timeMs + ' ms';
    $('s-gc').textContent = num(last.gc.count) + ' runs · ' + gcT;
    $('s-gc').title = num(last.gc.count) + ' collections, ' + num(last.gc.timeMs) + ' ms in all';
    drawChart($('c-heap'), [
      { name: 'used', data: s.map((x) => x.heap.used) },
      { name: 'committed', data: s.map((x) => x.heap.committed) },
    ], { fmt: bytes }, ts);
    drawChart($('c-threads'), [
      { name: 'live', data: s.map((x) => x.threads.live) },
      { name: 'daemon', data: s.map((x) => x.threads.daemon) },
    ], { fmt: (v) => Math.round(v) }, ts);
    drawChart($('c-classes'), [{ name: 'loaded', data: s.map((x) => x.classes.loaded) }], { fmt: (v) => Math.round(v) }, ts);
    drawChart($('c-cpu'), [
      { name: 'process', data: s.map((x) => x.cpu.process) },
      { name: 'system', data: s.map((x) => x.cpu.system) },
    ], { max: 1, fmt: (v) => Math.round(v * 100) + '%' }, ts);
    // GC time per sample interval (every JVM), and the longest pause in it when the JVM sends GC notifications
    const gcSeries = [{ name: 'GC time', data: s.map((x, i) => (i === 0 ? null : Math.max(0, x.gc.timeMs - s[i - 1].gc.timeMs))) }];
    if (s.some((x) => x.gcEvents != null)) {
      gcSeries.push({ name: 'longest pause', data: s.map((x) => (x.gcEvents == null ? null
        : x.gcEvents.reduce((m, e) => (e.pause && e.durationMs != null ? Math.max(m, e.durationMs) : m), 0))) });
    }
    drawChart($('c-gc'), gcSeries, { fmt: (v) => fmtMs(v) }, ts);
    const lastPause = state.gcEvents.slice().reverse().find((e) => e.pause && e.durationMs != null);
    $('v-gc').textContent = num(last.gc.count) + ' runs' + (lastPause ? ', last pause ' + fmtPause(lastPause.durationMs) : '');
    drawWatches();
  }

  /** Milliseconds for display; a GC duration of 0 is a pause shorter than the JVM's 1 ms resolution. */
  const fmtMs = (v) => (v == null ? 'n/a' : v >= 10000 ? (v / 1000).toFixed(1) + ' s' : (v < 10 && v % 1 ? v.toFixed(1) : num(Math.round(v))) + ' ms');
  const fmtPause = (v) => (v === 0 ? '< 1 ms' : fmtMs(v));

  function renderGcRecent() {
    const ev = state.gcEvents;
    $('gcRecent').hidden = !ev.length;
    $('gcRecentCount').textContent = ev.length ? '(last ' + ev.length + ')' : '';
    const tb = $('gcTable').tBodies[0];
    clear(tb);
    for (const e of ev.slice().reverse()) {
      tb.append(el('tr', null, el('td', { text: clock(e.at) }), el('td', { text: e.name }), el('td', { text: e.action }),
        el('td', { text: e.cause || '' }),
        el('td', { class: 'num', text: e.durationMs == null ? 'n/a' : fmtPause(e.durationMs) + (e.pause ? '' : ' (concurrent)') }),
        el('td', { class: 'num', text: e.before == null ? 'n/a' : bytes(e.before) + ' → ' + bytes(e.after) })));
    }
  }

  // ---- live stream ------------------------------------------------------

  function stopStream() {
    if (state.es) { state.es.close(); state.es = null; }
    if (state.poll) { clearInterval(state.poll); state.poll = null; }
  }

  function startStream() {
    stopStream();
    state.samples = [];
    state.gcEvents = [];
    renderGcRecent();
    redraw();
    if (!state.vm) return;
    $('status').textContent = 'connecting…'; setDot('wait');
    const es = new EventSource('api/vms/' + encodeURIComponent(state.vm) + '/stream');
    state.es = es;
    es.onmessage = (ev) => {
      banner('');
      $('status').textContent = ''; setDot('ok');
      const smp = JSON.parse(ev.data);
      state.samples.push(smp);
      if (state.samples.length > MAX_POINTS) state.samples.shift();
      if (smp.gcEvents && smp.gcEvents.length) {
        state.gcEvents.push(...smp.gcEvents);
        if (state.gcEvents.length > 30) state.gcEvents.splice(0, state.gcEvents.length - 30);
        renderGcRecent();
      }
      redraw();
    };
    es.addEventListener('lost', (ev) => {
      es.close();
      let msg = 'connection lost';
      try { msg += ': ' + JSON.parse(ev.data).error; } catch (_) { /* keep default */ }
      banner(msg + '. Pick the JVM again to reconnect.');
      $('status').textContent = 'disconnected'; setDot('bad');
    });
    es.onerror = () => {
      if (es.readyState === EventSource.CLOSED) {
        $('status').textContent = 'disconnected'; setDot('bad');
        // the browser gave up (e.g. HTTP error): look at the reason
        api('vms/' + encodeURIComponent(state.vm) + '/sample').catch((e) => banner(e.message));
      }
    };
  }

  // ---- tabs -------------------------------------------------------------

  function showTab(name) {
    markTab(name);
    writeRoute();
    loadTab();
  }

  /** Shows the tab (buttons and panel) without loading it. */
  function markTab(name) {
    state.tab = name;
    for (const b of document.querySelectorAll('#tabs button')) {
      const on = b.dataset.tab === name;
      b.classList.toggle('active', on);
      b.setAttribute('aria-selected', String(on));
      b.tabIndex = on ? 0 : -1;
    }
    for (const s of document.querySelectorAll('main > section')) s.hidden = s.id !== 'tab-' + name;
    // on a phone the tab bar scrolls: a tab opened by a link or the keyboard must not stay off screen
    // (scrolls the bar only: scrollIntoView would move the page too, a layout shift)
    const btn = document.querySelector('#tabs button[data-tab="' + name + '"]'), bar = $('tabs');
    if (btn && bar.scrollWidth > bar.clientWidth) {
      const left = btn.offsetLeft - bar.offsetLeft, right = left + btn.offsetWidth;
      if (left < bar.scrollLeft) bar.scrollLeft = left;
      else if (right > bar.scrollLeft + bar.clientWidth) bar.scrollLeft = right - bar.clientWidth;
    }
  }

  // ---- URL routes (routes.js): #<vm>/<tab>/<item> ------------------------

  const Routes = window.JcwRoutes;
  const TAB_TITLES = { overview: 'Overview', memory: 'Memory', threads: 'Threads', mbeans: 'MBeans', summary: 'VM Summary', dcmd: 'Diagnostics', jfr: 'Flight Recorder', dashboard: 'All JVMs' };

  /** The route of what the page shows now. */
  function currentRoute() {
    const item = state.tab === 'mbeans' ? state.mbean : state.tab === 'threads' ? state.thread : null;
    return { vm: state.vm, tab: state.tab, item };
  }

  /**
   * Puts the view in the URL: a new history entry (Back returns to the view before), or the current one replaced.
   * pushState fires no hashchange, so this never re-applies what it records.
   */
  function writeRoute(replace) {
    const h = Routes.format(currentRoute());
    setTitle();
    if (h === location.hash || (!h && !location.hash)) return;
    const url = h || location.pathname + location.search;
    if (replace) history.replaceState(null, '', url); else history.pushState(null, '', url);
  }

  /** The tab and JVM in the window title: history entries and bookmarks say which view they are. */
  function setTitle() {
    const vmName = state.vm && $('vm').selectedOptions[0] ? $('vm').selectedOptions[0].textContent : '';
    document.title = [TAB_TITLES[state.tab], vmName, 'jconsole-web'].filter(Boolean).join(' · ');
  }

  /** Whether the tab exists for this user (Flight Recorder is for writers only). */
  const tabAllowed = (t) => { const b = $('tabbtn-' + t); return !!b && !b.hidden; };

  /**
   * Shows the view the URL names (on load, Back, Forward, an edited or followed link). Unknown JVMs, tabs and items
   * fall back to what is shown; the URL is then corrected in place.
   */
  async function applyRoute() {
    const r = Routes.parse(location.hash);
    const vmKnown = r.vm && [...$('vm').options].some((o) => o.value && o.value === r.vm);
    const vm = vmKnown ? r.vm : state.vm;
    const tab = r.tab && tabAllowed(r.tab) ? r.tab : r.vm || r.tab ? 'overview' : state.tab;
    const vmChanged = vm !== state.vm;
    const tabChanged = tab !== state.tab;
    if (tabChanged) markTab(tab);
    if (vmChanged) { $('vm').value = vm || ''; selectVm(vm, true); }
    if (tab === 'mbeans' && vm) {
      if (r.item && r.item !== state.mbean) {
        await loadMBeans().catch((e) => banner(e.message));
        if (vm === state.vm && state.tab === 'mbeans') await showMBean(r.item, true);
      } else if (vmChanged || tabChanged) loadTab();
    } else if (tab === 'threads' && vm) {
      if (r.item != null && r.item !== state.thread) state.thread = r.item;
      if (vmChanged || tabChanged || r.item != null) loadTab();
    } else if (vmChanged || tabChanged) loadTab();
    // a JVM or tab that is not there (or a fragment that is no route) is corrected in place; a route without an item
    // keeps the one shown (Back to it must not rewrite the entry it came back to)
    const corrected = Routes.format({ vm: state.vm, tab: state.tab, item: r.item }) !== location.hash;
    if (corrected) writeRoute(true); else setTitle();
  }

  window.addEventListener('hashchange', () => { applyRoute().catch((e) => banner(e.message)); });

  // ---- scroll regions ------------------------------------------------------

  /**
   * A table or text block that scrolls (sideways on phones, or a long stack) must be reachable with the keyboard to scroll it
   * (WCAG 2.1.1): focusable while it overflows, out of the tab order otherwise.
   */
  let scrollCheck = 0;
  function markScrollers() {
    scrollCheck = 0;
    for (const e of document.querySelectorAll('main table, main pre, main .scroll')) {
      const cs = getComputedStyle(e);
      const scrolls = (e.scrollWidth > e.clientWidth + 1 && cs.overflowX !== 'visible')
        || (e.scrollHeight > e.clientHeight + 1 && cs.overflowY !== 'visible');
      if (scrolls && !e.hasAttribute('tabindex')) { e.tabIndex = 0; e.dataset.scrollFocus = '1'; }
      else if (!scrolls && e.dataset.scrollFocus) { e.removeAttribute('tabindex'); delete e.dataset.scrollFocus; }
    }
  }
  const queueScrollCheck = () => { if (!scrollCheck) scrollCheck = requestAnimationFrame(markScrollers); };
  new MutationObserver(queueScrollCheck).observe(document.querySelector('main'), { childList: true, subtree: true, characterData: true, attributes: true, attributeFilter: ['hidden', 'open'] });
  window.addEventListener('resize', queueScrollCheck);

  function loadTab() {
    if (!state.vm && state.tab !== 'dashboard') return;
    const run = { overview: redraw, memory: loadMemory, threads: loadThreads, mbeans: loadMBeans, summary: loadSummary, dcmd: loadDcmd, jfr: loadJfr, dashboard: loadDashboard }[state.tab];
    Promise.resolve(run()).catch((e) => banner(e.message));
  }

  const vmPath = (p) => 'vms/' + encodeURIComponent(state.vm) + '/' + p;

  async function loadMemory() {
    const pools = await api(vmPath('memory'));
    const tb = $('poolTable').tBodies[0];
    clear(tb);
    for (const p of pools) {
      const u = p.usage;
      const pct = u && u.max > 0 ? Math.min(100, (u.used / u.max) * 100) : u && u.committed > 0 ? Math.min(100, (u.used / u.committed) * 100) : 0;
      const meter = el('div', { class: 'meter' }, el('span'));
      meter.firstChild.style.width = pct.toFixed(1) + '%';
      tb.append(el('tr', null,
        el('td', { text: p.name }), el('td', { text: p.type }),
        el('td', { class: 'num', text: u ? bytes(u.used) : 'n/a' }),
        el('td', { class: 'num', text: u ? bytes(u.committed) : 'n/a' }),
        el('td', { class: 'num', text: u ? bytes(u.max) : 'n/a' }),
        el('td', { class: 'num', text: p.peak ? bytes(p.peak.used) : 'n/a' }),
        el('td', { class: 'bar' }, meter)));
    }
    const last = state.samples[state.samples.length - 1];
    if (last) {
      $('gcInfo').textContent = last.gc.collectors.map((c) => c.name + ': ' + num(c.count) + ' runs, ' + num(c.timeMs) + ' ms').join(' · ');
    }
  }

  let lastThreads = null;
  /** CPU time per thread at the previous load: the CPU % column is the difference over the wall time in between. */
  let cpuPrev = null;

  const THREAD_STATES = ['RUNNABLE', 'BLOCKED', 'WAITING', 'TIMED_WAITING', 'NEW', 'TERMINATED'];

  async function loadThreads() {
    const vm = state.vm;
    const d = await api(vmPath('threads'));
    if (vm !== state.vm) return;
    const at = d.ts || Date.now(); // the server's clock: the request's own latency does not skew the CPU %
    if (cpuPrev && cpuPrev.vm === vm && at - cpuPrev.at > 500) {
      const dt = at - cpuPrev.at;
      for (const t of d.threads) {
        const p = cpuPrev.cpu.get(t.id);
        t.cpuPct = t.cpuMs != null && p != null ? Math.max(0, ((t.cpuMs - p) / dt) * 100) : null;
      }
    }
    cpuPrev = { vm, at, cpu: new Map(d.threads.map((t) => [t.id, t.cpuMs])) };
    lastThreads = d;
    renderThreads();
    if (state.thread != null) showThread(state.thread, true);
  }

  function renderThreads() {
    const d = lastThreads;
    if (!d) return;
    const filter = $('threadFilter').value.toLowerCase();
    const dead = new Set(d.deadlocked.map(String));
    let info = d.threads.length + ' live, peak ' + d.peak;
    const busiest = d.threads.reduce((b, t) => (t.cpuPct != null && (!b || t.cpuPct > b.cpuPct) ? t : b), null);
    if (busiest && busiest.cpuPct >= 1) info += ' · busiest: ' + busiest.name + ' (' + busiest.cpuPct.toFixed(0) + '% of a core)';
    else if (!d.cpuTime) info += ' · no CPU time per thread on this JVM';
    else if (!busiest) info += ' · CPU % after the next refresh';
    $('threadInfo').textContent = info;
    const dl = $('deadlock');
    dl.hidden = dead.size === 0;
    dl.textContent = dead.size ? 'Deadlock detected between thread IDs: ' + [...dead].join(', ') : '';
    const counts = {};
    for (const t of d.threads) counts[t.state] = (counts[t.state] || 0) + 1;
    const chips = $('stateChips');
    clear(chips);
    // every state, always in the same place (a state with no thread is disabled): the bar never reflows as counts change
    for (const st of THREAD_STATES) {
      const n = counts[st] || 0, on = state.stateFilter === st;
      const c = el('button', { type: 'button', class: 'chip st-' + st + (on ? ' on' : ''), text: st + ' ' + n, 'aria-pressed': String(on) });
      c.disabled = !n && !on;
      c.addEventListener('click', () => { state.stateFilter = on ? null : st; renderThreads(); });
      chips.append(c);
    }
    const k = state.sort.key, dir = state.sort.dir;
    const rows = d.threads.filter((t) => (!state.stateFilter || t.state === state.stateFilter)
      && (!filter || t.name.toLowerCase().includes(filter) || t.state.toLowerCase().includes(filter)));
    rows.sort((a, b) => {
      const x = a[k], y = b[k];
      if (x == null && y == null) return 0;
      if (x == null) return 1;
      if (y == null) return -1;
      return (typeof x === 'string' ? x.localeCompare(y) : x - y) * dir;
    });
    for (const th of $('threadTable').tHead.rows[0].cells) {
      th.classList.toggle('sorted', th.dataset.sort === k);
      th.dataset.dir = th.dataset.sort === k ? (dir > 0 ? '▲' : '▼') : '';
    }
    const tb = $('threadTable').tBodies[0];
    clear(tb);
    for (const t of rows) {
      const tr = el('tr', { 'data-tid': t.id, class: (dead.has(String(t.id)) ? 'dead ' : '') + (state.thread === t.id ? 'sel' : '') },
        el('td', { class: 'num', text: t.id }), el('td', { text: t.name }),
        el('td', null, el('span', { class: 'badge st-' + t.state, text: t.state })),
        el('td', { class: 'num', text: t.cpuMs == null ? '' : num(t.cpuMs) }),
        el('td', { class: 'num', text: t.cpuPct == null ? '' : t.cpuPct.toFixed(1) }),
        el('td', { class: 'num', text: num(t.blockedCount) }), el('td', { class: 'num', text: num(t.waitedCount) }));
      tr.tabIndex = 0;
      tr.addEventListener('click', () => showThread(t.id));
      tr.addEventListener('keydown', (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); showThread(t.id); } });
      tb.append(tr);
    }
    $('threadDump').href = 'api/' + vmPath('threads/dump');
  }

  async function showThread(id, quiet) {
    const picked = state.thread !== id;
    state.thread = id;
    if (picked && !quiet) writeRoute();
    for (const tr of $('threadTable').tBodies[0].rows) tr.classList.toggle('sel', tr.dataset.tid === String(id));
    const pre = $('threadStack');
    try {
      const t = await api(vmPath('threads/' + id));
      let s = '"' + t.name + '" #' + t.id + '\n  ' + t.state;
      if (t.lock) s += ' on ' + t.lock + (t.lockOwnerName ? ' owned by "' + t.lockOwnerName + '"' : '');
      s += '\n' + t.stack.map((l) => '\tat ' + l).join('\n');
      if (t.lockedMonitors.length) s += '\n\nLocked monitors:\n' + t.lockedMonitors.map((l) => '\t- ' + l).join('\n');
      pre.textContent = s;
    } catch (e) {
      if (!quiet) pre.textContent = e.message;
    }
  }

  // ---- compare thread dumps ---------------------------------------------

  let compareRun = 0;

  /** Shows the thread in the table (clearing filters that hide it) and its stack. */
  function pickThread(id) {
    const known = lastThreads && lastThreads.threads.some((t) => t.id === id);
    if (!known) { $('compareMsg').textContent = 'Thread ' + id + ' has ended.'; return; }
    if (state.stateFilter || $('threadFilter').value) { state.stateFilter = null; $('threadFilter').value = ''; renderThreads(); }
    showThread(id);
    const tr = [...$('threadTable').tBodies[0].rows].find((r) => r.dataset.tid === String(id));
    if (tr) { tr.scrollIntoView({ block: 'nearest' }); tr.focus(); }
  }

  function threadLink(t) {
    return el('button', { type: 'button', class: 'link', title: 'Select thread ' + t.id + ' in the table', text: t.name, onclick: () => pickThread(t.id) });
  }

  function compareTable(caption, head, rows) {
    const tb = el('tbody');
    for (const r of rows) tb.append(r);
    return el('table', { class: 'compare-table' }, el('caption', { text: caption }),
      el('thead', null, el('tr', null, ...head.map((h) => el('th', { class: h.num ? 'num' : null, scope: 'col', text: h.text })))), tb);
  }

  const frameCell = (f) => el('td', { class: 'frame' }, f == null ? el('span', { class: 'muted', text: 'no stack' }) : el('code', { text: f }));
  const stateCell = (s) => el('td', null, el('span', { class: 'badge st-' + s, text: s }));

  function renderCompare(r, count, intervalMs) {
    const a = r.analysis;
    const body = $('compareBody');
    clear(body);
    let sum = count + ' samples, ' + (intervalMs / 1000) + ' s apart · ' + a.common + ' threads in all of them';
    if (a.ignored) sum += ', ' + a.ignored + ' came or went (ignored)';
    if (r.samples.some((s) => s.truncated)) sum += ' · samples were cut to the size limits';
    $('compareSummary').textContent = sum;
    const more = (n, shown) => (n > shown ? ' (first ' + shown + ' of ' + n + ')' : '');

    if (a.stuck.length) {
      body.append(compareTable('Stuck: RUNNABLE or BLOCKED on the same top frame in every sample' + more(a.stuckCount, a.stuck.length),
        [{ text: 'Thread' }, { text: 'State' }, { text: 'Top frame and common stack' }],
        a.stuck.map((t) => {
          const cell = frameCell(t.frame);
          if (t.native) cell.append(el('span', { class: 'muted note', text: ' native code: may be waiting (I/O, a signal), not spinning' }));
          if (t.frames.length > 1) {
            cell.append(el('details', null, el('summary', { text: 'Common stack (' + t.frames.length + ' frames)' }),
              el('pre', { text: t.frames.map((f) => 'at ' + f).join('\n') })));
          }
          return el('tr', null, el('td', null, threadLink(t)), stateCell(t.state), cell);
        })));
    } else body.append(el('p', { class: 'muted', text: 'Stuck: no thread stayed RUNNABLE or BLOCKED on the same frame.' }));

    if (a.hot.length) {
      body.append(compareTable('Hot: most CPU time between the first and the last sample',
        [{ text: 'Thread' }, { text: 'CPU ms', num: true }, { text: '% of a core', num: true }, { text: 'State' }, { text: 'Top frame and stack (last sample)' }],
        a.hot.map((t) => {
          const cell = frameCell(t.frame);
          if (t.frames && t.frames.length > 1) {
            cell.append(el('details', null, el('summary', { text: 'Stack (' + t.frames.length + ' frames)' }),
              el('pre', { text: t.frames.map((f) => 'at ' + f).join('\n') })));
          }
          return el('tr', null, el('td', null, threadLink(t)), el('td', { class: 'num', text: num(t.cpuMs) }),
            el('td', { class: 'num', text: a.elapsedMs > 0 ? ((t.cpuMs / a.elapsedMs) * 100).toFixed(1) : '' }), stateCell(t.state), cell);
        })));
    } else body.append(el('p', { class: 'muted', text: a.cpuTime ? 'Hot: no thread used CPU time in between.' : 'Hot: this JVM does not report CPU time per thread.' }));

    if (a.blocked.length) {
      body.append(compareTable('Blocked in every sample' + more(a.blockedCount, a.blocked.length),
        [{ text: 'Thread' }, { text: 'Waiting for' }, { text: 'Top frame (last sample)' }],
        a.blocked.map((t) => el('tr', null, el('td', null, threadLink(t)),
          el('td', { text: (t.lock || '?') + (t.lockOwner ? ' held by ' + t.lockOwner : '') }), frameCell(t.frame)))));
    } else body.append(el('p', { class: 'muted', text: 'Blocked: no thread was BLOCKED in every sample.' }));
    $('compareOut').hidden = false;
  }

  async function compareDumps(e) {
    e.preventDefault();
    if (!state.vm) return;
    const f = new FormData($('compareForm'));
    const count = Number(f.get('count')), intervalMs = Number(f.get('intervalMs'));
    if (!(count >= 2 && count <= 5)) { $('compareMsg').textContent = 'Samples: 2 to 5.'; return; }
    const run = ++compareRun;
    const btn = $('compareBtn');
    btn.disabled = true;
    const t0 = Date.now();
    // one request: the progress is the clock's guess of which sample the server is taking
    const tick = () => { $('compareMsg').textContent = 'Sampling ' + Math.min(count, Math.floor((Date.now() - t0) / intervalMs) + 1) + '/' + count + '…'; };
    tick();
    const timer = setInterval(tick, 250);
    try {
      const r = await api(vmPath('threads/samples?count=' + count + '&intervalMs=' + intervalMs));
      if (run !== compareRun) return;
      renderCompare(r, count, intervalMs);
      $('compareMsg').textContent = 'Done: ' + r.analysis.stuck.length + ' stuck, ' + r.analysis.hot.length + ' hot, ' + r.analysis.blocked.length + ' blocked.';
      loadThreads().catch(() => {});
    } catch (err) {
      if (run === compareRun) $('compareMsg').textContent = err.message;
    } finally {
      clearInterval(timer);
      if (run === compareRun) btn.disabled = false;
    }
  }

  function resetCompare() {
    compareRun++;
    $('compareBtn').disabled = false;
    $('compareMsg').textContent = '';
    $('compareOut').hidden = true;
    clear($('compareBody'));
  }

  async function loadSummary() {
    const s = await api(vmPath('summary'));
    const body = $('summaryBody');
    clear(body);
    const kv = (title, rows) => {
      body.append(el('h3', { text: title }));
      const dl = el('dl', { class: 'kv' });
      for (const [k, v] of rows) { dl.append(el('dt', { text: k }), el('dd', { text: v == null ? 'n/a' : String(v) })); }
      body.append(dl);
    };
    kv('Virtual machine', [
      ['VM', s.vmName + ' ' + s.vmVersion], ['Vendor', s.vmVendor], ['Process', s.name],
      ['Started', new Date(s.startTime).toLocaleString()], ['Uptime', dur(s.uptime)],
      ['Spec version', s.specVersion]]);
    kv('Operating system', [
      ['OS', [s.os.name, s.os.version, s.os.arch].filter(Boolean).join(' ')], ['Processors', s.os.processors],
      ['Physical memory', bytes(s.os.physicalMemory)], ['Free physical memory', bytes(s.os.freePhysicalMemory)],
      ['Committed virtual memory', bytes(s.os.committedVirtualMemory)],
      ['Open file descriptors', s.os.openFileDescriptors == null ? null : num(s.os.openFileDescriptors) + ' of ' + num(s.os.maxFileDescriptors)]]);
    kv('Memory', [
      ['Heap', bytes(s.heap.used) + ' used, ' + bytes(s.heap.committed) + ' committed, ' + bytes(s.heap.max) + ' max'],
      ['Non-heap', bytes(s.nonHeap.used) + ' used, ' + bytes(s.nonHeap.committed) + ' committed'],
      ['Pending finalization', num(s.pendingFinalization)]]);
    kv('Threads and classes', [
      ['Live threads', s.threads.live], ['Peak', s.threads.peak], ['Daemon', s.threads.daemon], ['Started in total', num(s.threads.started)],
      ['Classes loaded', num(s.classes.loaded)], ['Classes unloaded', num(s.classes.unloaded)], ['Classes in total', num(s.classes.total)]]);
    kv('JVM arguments', s.inputArguments.length ? s.inputArguments.map((a, i) => [i + 1, a]) : [['', '(none)']]);
    kv('Paths', [['Class path', s.classPath], ['Library path', s.libraryPath]]);
    body.append(el('h3', { text: 'System properties' }));
    const t = el('table', null, el('thead', null, el('tr', null, el('th', { text: 'Name' }), el('th', { text: 'Value' }))));
    const tb = el('tbody');
    for (const [k, v] of Object.entries(s.systemProperties)) tb.append(el('tr', null, el('td', { text: k }), el('td', { class: 'val', text: v })));
    t.append(tb);
    body.append(t);
  }

  // ---- MBeans -----------------------------------------------------------

  let mbeanData = null;

  async function loadMBeans() {
    if (!mbeanData || mbeanData.vm !== state.vm) {
      mbeanData = { vm: state.vm, tree: await api(vmPath('mbeans')) };
    }
    renderTree();
  }

  const unquote = (v) => (v.length > 1 && v[0] === '"' && v[v.length - 1] === '"' ? v.slice(1, -1).replace(/\\(.)/g, '$1') : v);
  const openGroups = new Set();

  /** domain > one group per key (in the order written in the name) > the last key is the leaf. */
  function buildTree(mbeans, filter) {
    const root = { children: new Map(), leaves: [], count: 0 };
    for (const m of mbeans) {
      if (filter && !m.name.toLowerCase().includes(filter)) continue;
      let node = root;
      // type first (the JConsole convention), then the other keys in the order they were written
      const raw = m.keys.length ? m.keys : [['name', m.name]];
      const keys = raw.filter((k) => k[0] === 'type').concat(raw.filter((k) => k[0] !== 'type'));
      keys.forEach(([k, v], i) => {
        const last = i === keys.length - 1;
        const label = k === 'type' ? unquote(v) : k + '=' + unquote(v);
        if (last) { node.leaves.push({ m, label: k === 'type' ? unquote(v) : unquote(v) }); }
        else {
          if (!node.children.has(label)) node.children.set(label, { children: new Map(), leaves: [], count: 0 });
          node = node.children.get(label);
        }
      });
    }
    const count = (n) => { n.count = n.leaves.length; for (const c of n.children.values()) n.count += count(c); return n.count; };
    count(root);
    return root;
  }

  function renderNode(node, path, filter) {
    const ul = el('ul');
    const kids = [...node.children.entries()].sort((a, b) => a[0].localeCompare(b[0], undefined, { numeric: true }));
    for (const [label, child] of kids) {
      const p = path + '/' + label;
      const det = el('details', { 'data-path': p });
      // a single leaf with the same name as its group is shown as the group itself would be redundant
      det.open = !!filter || openGroups.has(p) || (state.mbean && child.hasSel);
      det.addEventListener('toggle', () => { if (det.open) openGroups.add(p); else openGroups.delete(p); });
      det.append(el('summary', null, el('span', { text: label }), el('span', { class: 'count', text: String(child.count) })));
      det.append(renderNode(child, p, filter));
      ul.append(el('li', null, det));
    }
    const leaves = node.leaves.slice().sort((a, b) => a.label.localeCompare(b.label, undefined, { numeric: true }));
    for (const l of leaves) {
      const li = el('li', { class: 'leaf' + (state.mbean === l.m.name ? ' sel' : '') },
        el('button', { type: 'button', class: 'leaf-btn', text: l.label, title: l.m.name, 'aria-current': state.mbean === l.m.name ? 'true' : false }));
      li.addEventListener('click', () => showMBean(l.m.name));
      ul.append(li);
    }
    return ul;
  }

  function markSelected(node) {
    let has = node.leaves.some((l) => l.m.name === state.mbean);
    for (const c of node.children.values()) has = markSelected(c) || has;
    node.hasSel = has;
    return has;
  }

  function renderTree() {
    const f = $('mbeanFilter').value.toLowerCase();
    const root = $('mbeanTree');
    clear(root);
    let shown = 0;
    for (const d of mbeanData.tree) {
      const tree = buildTree(d.mbeans, f);
      if (!tree.count) continue;
      shown += tree.count;
      markSelected(tree);
      const p = d.domain;
      const det = el('details', { 'data-path': p, class: 'domain' });
      det.open = !!f || openGroups.has(p) || (state.mbean && tree.hasSel);
      det.addEventListener('toggle', () => { if (det.open) openGroups.add(p); else openGroups.delete(p); });
      det.append(el('summary', null, el('span', { text: d.domain }), el('span', { class: 'count', text: String(tree.count) })), renderNode(tree, p, f));
      root.append(el('li', null, det));
    }
    $('mbeanCount').textContent = shown + ' MBeans';
  }

  function setAllGroups(open) {
    for (const d of $('mbeanTree').querySelectorAll('details')) d.open = open;
  }

  async function showMBean(name, fromRoute) {
    state.mbean = name;
    if (!fromRoute) writeRoute();
    const hadFocus = $('mbeanTree').contains(document.activeElement);
    renderTree();
    if (hadFocus) { const b = $('mbeanTree').querySelector('.leaf.sel .leaf-btn'); if (b) b.focus(); }
    const box = $('mbeanDetail');
    clear(box);
    box.append(el('p', { class: 'muted', text: 'Loading…' }));
    let d;
    try {
      d = await api(vmPath('mbean?name=' + encodeURIComponent(name)));
    } catch (e) {
      clear(box);
      box.append(el('p', { class: 'error', text: e.message }));
      return;
    }
    clear(box);
    box.append(el('h3', { text: d.name }), el('p', { class: 'muted', text: d.className || '' }));
    const writable = state.info.allowWrite;
    if (d.attributes.length) {
      box.append(el('h3', { text: 'Attributes' }));
      const tb = el('tbody');
      for (const a of d.attributes) {
        const valCell = el('td', { class: 'val' });
        if (a.error) {
          valCell.append(el('span', { class: 'error', text: a.error }));
        } else if (a.readable) {
          valCell.append(renderValue(a.value, a.name));
        } else {
          valCell.textContent = '(write-only)';
        }
        if (a.editable && writable && a.allowed !== false) {
          const input = el('input', { value: a.readable && a.value != null && typeof a.value !== 'object' ? String(a.value) : '', 'aria-label': 'new value of ' + a.name });
          const msg = el('span', { class: 'muted' });
          const btn = el('button', { type: 'button', text: 'Set' });
          btn.addEventListener('click', async () => {
            try {
              const r = await api(vmPath('attribute'), { method: 'POST', body: { name: d.name, attribute: a.name, value: input.value } });
              if (valCell.firstChild) valCell.replaceChild(renderValue(r.value, a.name), valCell.firstChild);
              msg.textContent = ' saved';
            } catch (e) { msg.textContent = ' ' + e.message; }
          });
          valCell.append(el('div', { class: 'row' }, input, btn, msg));
        }
        const nameCell = el('td', null, el('span', { class: 'attr-name', text: a.name }), el('div', { class: 'muted', text: a.type + (a.description ? ' · ' + a.description : '') }));
        const keys = a.readable && !a.error ? plotKeys(a.value) : undefined;
        if (keys !== undefined) {
          const msg = el('span', { class: 'muted', role: 'status' });
          const plot = el('button', { type: 'button', class: 'ghost small', text: 'Plot', title: 'Chart this value on the Overview tab' });
          plot.addEventListener('click', () => { msg.textContent = ' ' + addWatch({ name: d.name, attribute: a.name, keys }); });
          nameCell.append(el('div', null, plot, msg));
        }
        tb.append(el('tr', null, nameCell, valCell));
      }
      box.append(el('table', null, el('thead', null, el('tr', null, el('th', { text: 'Name' }), el('th', { text: 'Value' }))), tb));
    }
    if (d.operations.length) renderOperations(box, d.name, d.operations, writable);
    if (d.broadcaster) {
      const nb = el('div', { id: 'notifBox', 'data-mbean': d.name });
      box.append(nb);
      renderNotifications(nb, d.name, d.notifications || []);
    }
  }

  /** What Plot charts: null for a number, the numeric items (at most 4) of a composite value, undefined for neither. */
  function plotKeys(v) {
    if (typeof v === 'number' || typeof v === 'boolean' || (typeof v === 'string' && /^-?\d{16,}$/.test(v))) return null;
    if (v && typeof v === 'object' && !Array.isArray(v)) {
      const ks = Object.keys(v).filter((k) => typeof v[k] === 'number' || (typeof v[k] === 'string' && /^-?\d{16,}$/.test(v[k])));
      // a MemoryUsage: used and committed (init and max would flatten them)
      if (ks.includes('used') && ks.includes('committed')) return ['used', 'committed'];
      if (ks.length) return ks.slice(0, 4);
    }
    return undefined;
  }

  // ---- MBean notifications ------------------------------------------------

  /** Open subscriptions of the selected JVM: MBean name -> { ctrl, items (newest first), dropped, state, error }. */
  const subs = new Map();
  const MAX_NOTIFS = 200;

  function closeSubs() {
    for (const sub of subs.values()) sub.ctrl.abort();
    subs.clear();
  }

  /** A live stream read with fetch (not EventSource): a refusal (409, 429) shows its reason, and nothing reconnects by itself. */
  async function subscribe(name) {
    const sub = { ctrl: new AbortController(), items: [], dropped: 0, lost: 0, state: 'connecting', error: '' };
    subs.set(name, sub);
    refreshNotifications(name);
    try {
      const r = await fetch('api/' + vmPath('notifications?name=' + encodeURIComponent(name)), { signal: sub.ctrl.signal });
      if (r.status === 401) { location.reload(); return; }
      if (!r.ok) {
        let m = r.statusText;
        try { m = (await r.json()).error || m; } catch (_) { /* keep the status text */ }
        throw new Error(m);
      }
      const reader = r.body.pipeThrough(new TextDecoderStream()).getReader();
      let buf = '';
      for (;;) {
        const { value, done } = await reader.read();
        if (done) break;
        buf += value;
        for (let i = buf.indexOf('\n\n'); i >= 0; i = buf.indexOf('\n\n')) {
          sseEvent(sub, name, buf.slice(0, i));
          buf = buf.slice(i + 2);
        }
      }
      if (sub.state !== 'lost') sub.state = 'ended';
    } catch (e) {
      if (e.name === 'AbortError') return;
      sub.ctrl.abort(); // a page error mid-stream: close it, or the server keeps the stream (and the slot) open
      sub.state = 'failed';
      sub.error = e.message;
    }
    if (subs.get(name) === sub) refreshNotifications(name);
  }

  function sseEvent(sub, name, block) {
    let type = 'message', data = '';
    for (const line of block.split('\n')) {
      if (line.startsWith('event: ')) type = line.slice(7);
      else if (line.startsWith('data: ')) data += line.slice(6);
    }
    if (!data) return; // a keep-alive comment
    const d = JSON.parse(data);
    if (type === 'subscribed') sub.state = 'on';
    else if (type === 'lost') { sub.state = 'lost'; sub.error = d.error; }
    else {
      for (const n of d.notifications) sub.items.unshift(n);
      if (sub.items.length > MAX_NOTIFS) sub.items.length = MAX_NOTIFS;
      sub.dropped = d.dropped;
      sub.lost = d.lost || 0;
      if (addNotificationRows(name, d.notifications)) return;
    }
    refreshNotifications(name);
  }

  function unsubscribe(name) {
    const sub = subs.get(name);
    if (sub) sub.ctrl.abort();
    subs.delete(name);
    refreshNotifications(name);
  }

  function refreshNotifications(name) {
    const nb = $('notifBox');
    if (nb && nb.dataset.mbean === name) renderNotifications(nb, name, nb._declared || []);
  }

  const SUB_TEXT = { connecting: 'Subscribing…', on: 'Listening', ended: 'The stream ended.', lost: '', failed: '' };

  function notifStatus(sub) {
    let status = sub ? (sub.error ? (sub.state === 'lost' ? 'Connection lost: ' : 'Cannot subscribe: ') + sub.error : SUB_TEXT[sub.state])
      : 'Not subscribed: nothing is received until you subscribe.';
    if (sub && sub.dropped) status += ' · ' + num(sub.dropped) + ' dropped (they came faster than they were sent)';
    if (sub && sub.lost) status += ' · ' + num(sub.lost) + ' not received (the JVM dropped them, or their data uses application classes, which this server does not read)';
    return status;
  }

  function notificationRow(n) {
    const extra = {};
    for (const k of ['attributeName', 'oldValue', 'newValue', 'mbeanName', 'userData']) if (n[k] != null) extra[k] = n[k];
    const keys = Object.keys(extra);
    let data = '';
    const v = keys.length === 1 && keys[0] === 'userData' ? n.userData : keys.length ? extra : undefined;
    if (v !== undefined) {
      // small data on one line; larger or long text gets the value box (format, expand, copy)
      const one = typeof v === 'string' ? v : JSON.stringify(v);
      data = one.length <= 160 && !one.includes('\n') ? el('code', { class: 'val', text: one }) : renderValue(v, 'notification data');
    }
    return el('tr', null,
      el('td', { text: new Date(n.timeStamp > 0 ? n.timeStamp : n.received).toLocaleTimeString() }),
      el('td', { class: 'notif-type', text: n.type || '' }),
      el('td', { class: 'val', text: n.message || '' }),
      el('td', { class: 'notif-data' }, data));
  }

  /**
   * New notifications on the shown MBean: rows are added on top and the oldest go, so what the user expanded stays
   * open. False when the list is not on screen as a table yet (then it is drawn whole).
   */
  function addNotificationRows(name, list) {
    const nb = $('notifBox');
    if (!nb || nb.dataset.mbean !== name || !nb._tbody) return false;
    const sub = subs.get(name);
    for (const n of list) nb._tbody.insertBefore(notificationRow(n), nb._tbody.firstChild);
    while (nb._tbody.rows.length > MAX_NOTIFS) nb._tbody.lastChild.remove();
    nb._badge.textContent = String(sub.items.length);
    nb._status.textContent = notifStatus(sub);
    return true;
  }

  function renderNotifications(nb, name, declared) {
    nb._declared = declared;
    nb._tbody = null;
    clear(nb);
    const sub = subs.get(name);
    const head = el('div', { class: 'ops-head' }, el('h3', { text: 'Notifications' }));
    nb._badge = el('span', { class: 'badge', text: sub ? String(sub.items.length) : '' });
    if (sub) head.append(nb._badge);
    nb.append(head);
    const types = declared.flatMap((x) => x.types);
    if (types.length) nb.append(el('p', { class: 'muted', text: 'Declared: ' + types.join(', ') }));
    const row = el('div', { class: 'row' });
    const live = sub && (sub.state === 'on' || sub.state === 'connecting');
    const btn = el('button', { type: 'button', text: live ? 'Unsubscribe' : 'Subscribe' });
    btn.addEventListener('click', () => { if (live) unsubscribe(name); else subscribe(name); });
    row.append(btn);
    if (sub) {
      const c = el('button', { type: 'button', class: 'ghost', text: 'Clear' });
      c.addEventListener('click', () => { sub.items = []; refreshNotifications(name); });
      row.append(c);
    }
    nb._status = el('span', { class: sub && sub.error ? 'error' : 'muted', role: 'status', text: notifStatus(sub) });
    row.append(nb._status);
    nb.append(row);
    if (!sub || (!live && !sub.items.length)) return; // a live one gets its (empty) table now, rows are added to it
    const tb = el('tbody');
    for (const n of sub.items) tb.append(notificationRow(n));
    nb._tbody = tb;
    nb.append(el('table', { class: 'notif-table' }, el('thead', null, el('tr', null, el('th', { text: 'Time' }), el('th', { text: 'Type' }),
      el('th', { text: 'Message' }), el('th', { text: 'Data' }))), tb));
  }

  // ---- watched attributes (Plot) ----------------------------------------------

  const MAX_WATCHES = 8;
  let watches = [], watchData = [], watchBusy = false;
  const watchKey = () => 'jcw-watch:' + state.vm;

  function loadWatches() {
    watches = [];
    if (state.vm) {
      try {
        const w = JSON.parse(localStorage.getItem(watchKey()) || '[]');
        if (Array.isArray(w)) {
          watches = w.filter((x) => x && typeof x.name === 'string' && typeof x.attribute === 'string'
            && (x.keys == null || (Array.isArray(x.keys) && x.keys.length >= 1 && x.keys.length <= 4 && x.keys.every((k) => typeof k === 'string'))))
            .slice(0, MAX_WATCHES);
        }
      } catch (_) { /* unreadable: start empty */ }
    }
    watchData = watches.map(() => ({ ts: [], series: [], error: '' }));
    renderWatches();
  }

  function saveWatches() {
    try { localStorage.setItem(watchKey(), JSON.stringify(watches)); } catch (_) { /* storage full or off: charts last until reload */ }
  }

  function addWatch(w) {
    if (watches.some((x) => x.name === w.name && x.attribute === w.attribute)) return 'already on the Overview tab';
    if (watches.length >= MAX_WATCHES) return 'at most ' + MAX_WATCHES + ' charts: remove one on the Overview tab first';
    watches.push({ name: w.name, attribute: w.attribute, keys: w.keys, rate: false });
    watchData.push({ ts: [], series: [], error: '' });
    saveWatches();
    renderWatches();
    pollWatches();
    return 'added to the Overview tab';
  }

  function removeWatch(i) {
    watches.splice(i, 1);
    watchData.splice(i, 1);
    saveWatches();
    renderWatches();
  }

  function renderWatches() {
    const grid = $('watchGrid');
    clear(grid);
    $('watchSection').hidden = !watches.length;
    watches.forEach((w, i) => {
      const canvas = el('canvas', { width: '480', height: '180', role: 'img', 'aria-label': w.attribute + ' chart' });
      // a toggle: a fixed name, its state in aria-pressed (a label that also flips would say the opposite)
      const rate = el('button', { type: 'button', class: 'ghost small', 'aria-pressed': String(!!w.rate), text: 'per second',
        title: 'Show the change per second instead of the value (for counters)' });
      rate.addEventListener('click', () => {
        w.rate = !w.rate; saveWatches(); renderWatches();
        const again = $('watchGrid').querySelectorAll('figure')[i]?.querySelector('button[aria-pressed]');
        if (again) again.focus(); // the charts were redrawn: keep the keyboard where it was
      });
      const rm = el('button', { type: 'button', class: 'ghost small', text: 'Remove', 'aria-label': 'Remove the ' + w.attribute + ' chart' });
      rm.addEventListener('click', () => removeWatch(i));
      const short = w.name.length > 70 ? w.name.slice(0, 69) + '…' : w.name;
      const fig = el('figure', { class: 'watch' },
        el('figcaption', null, el('span', { text: w.attribute }), ' ', el('span', { class: 'muted', id: 'wv' + i }),
          el('span', { class: 'watch-actions' }, rate, rm), el('div', { class: 'muted small-text', title: w.name, text: short })),
        canvas);
      grid.append(fig);
      attachTooltip(canvas);
    });
    drawWatches();
  }

  function drawWatches() {
    if (state.tab !== 'overview') return;
    watches.forEach((w, i) => {
      const fig = $('watchGrid').children[i];
      const d = watchData[i];
      if (!fig || !d) return;
      const names = w.keys || [w.attribute];
      const series = names.map((n, k) => {
        const raw = d.series[k] || [];
        const data = !w.rate ? raw : raw.map((v, j) => (j === 0 || v == null || raw[j - 1] == null ? null
          : Math.max(0, (v - raw[j - 1]) / Math.max(0.001, (d.ts[j] - d.ts[j - 1]) / 1000))));
        return { name: w.rate ? n + '/s' : n, data };
      });
      const cur = series.map((x) => x.data[x.data.length - 1]).find((v) => v != null);
      $('wv' + i).textContent = d.error ? d.error : cur == null ? '' : fmtNum(cur);
      if (series[0].data.length) drawChart(fig.querySelector('canvas'), series, { fmt: fmtNum }, d.ts);
    });
  }

  function fmtNum(v) {
    if (v == null) return 'n/a';
    const a = Math.abs(v);
    if (a >= 1e12) return (v / 1e12).toFixed(1) + 'T';
    if (a >= 1e9) return (v / 1e9).toFixed(1) + 'G';
    if (a >= 1e6) return (v / 1e6).toFixed(1) + 'M';
    if (a >= 1e4) return (v / 1e3).toFixed(1) + 'k';
    return a >= 100 || v === Math.round(v) ? String(Math.round(v)) : v.toPrecision(3);
  }

  async function pollWatches() {
    if (!state.vm || !watches.length || watchBusy || document.hidden) return;
    const vm = state.vm, ws = watches.slice(), data = watchData.slice();
    const items = [];
    for (const w of ws) for (const k of (w.keys || [null])) items.push(k == null ? { name: w.name, attribute: w.attribute } : { name: w.name, attribute: w.attribute, key: k });
    watchBusy = true;
    try {
      const r = await api(vmPath('values?q=' + encodeURIComponent(JSON.stringify(items))));
      if (vm !== state.vm) return;
      let j = 0;
      ws.forEach((w, i) => {
        const d = data[i];
        const n = (w.keys || [null]).length;
        d.ts.push(r.ts);
        d.error = '';
        for (let k = 0; k < n; k++, j++) {
          const v = r.values[j];
          if (!d.series[k]) d.series[k] = d.ts.slice(0, -1).map(() => null);
          d.series[k].push(v && v.value != null ? Number(v.value) : null);
          if (v && v.error) d.error = v.error;
        }
        if (d.ts.length > MAX_POINTS) { d.ts.shift(); for (const s of d.series) s.shift(); }
      });
      drawWatches();
    } catch (e) {
      for (const d of data) d.error = e.message;
      drawWatches();
    } finally {
      watchBusy = false;
    }
  }

  // ---- All JVMs -------------------------------------------------------------

  /** Recent values per JVM id for the trend lines: { ts, heap, cpu, gc }. */
  const dashHist = new Map();
  const DASH_POINTS = 60;

  async function loadDashboard() {
    const d = await api('dashboard');
    const tb = $('dashTable').tBodies[0];
    clear(tb);
    for (const id of dashHist.keys()) if (!d.vms.some((v) => v.id === id)) dashHist.delete(id); // gone JVMs
    let up = 0;
    for (const v of d.vms) {
      let h = dashHist.get(v.id);
      if (!h) { h = { ts: [], heap: [], cpu: [], gc: [] }; dashHist.set(v.id, h); }
      if (v.state === 'up' && h.ts[h.ts.length - 1] !== v.ts) {
        h.ts.push(v.ts); h.heap.push(v.heapUsed); h.cpu.push(v.cpu); h.gc.push(v.gcTimeMs);
        if (h.ts.length > DASH_POINTS) for (const k of ['ts', 'heap', 'cpu', 'gc']) h[k].shift();
      }
      if (v.state === 'up') up++;
      const open = el('button', { type: 'button', class: 'link', text: v.name, title: 'Open ' + v.name + ' (' + v.detail + ')' });
      open.addEventListener('click', () => { markTab('overview'); $('vm').value = v.id; selectVm(v.id); });
      const label = { up: 'up', down: 'down', idle: 'not opened', skipped: 'not read' }[v.state] || v.state;
      const stateCell = el('td', null, el('span', { class: 'badge dash-' + v.state, text: label, title: v.error || '' }));
      if (v.error) stateCell.append(el('div', { class: 'muted small-text', text: v.error }));
      if (v.state !== 'up') {
        tb.append(el('tr', null, el('td', null, open, el('div', { class: 'muted small-text', text: v.detail })), stateCell,
          el('td', { colspan: '8', class: 'muted', text: v.state === 'idle' ? 'Open it to connect (attaches to the JVM).' : '' })));
        continue;
      }
      const hmax = v.heapMax > 0 ? v.heapMax : v.heapCommitted;
      const meter = el('div', { class: 'meter' }, el('span'));
      meter.firstChild.style.width = (hmax > 0 ? Math.min(100, (v.heapUsed / hmax) * 100) : 0).toFixed(1) + '%';
      const gcDelta = h.gc.length > 1 && h.gc[h.gc.length - 2] != null && v.gcTimeMs != null ? v.gcTimeMs - h.gc[h.gc.length - 2] : null;
      tb.append(el('tr', null,
        el('td', null, open, el('div', { class: 'muted small-text', text: v.detail })),
        stateCell,
        el('td', null, el('div', { text: bytes(v.heapUsed) + ' / ' + bytes(hmax) }), meter),
        el('td', { class: 'spark-col' }, sparkline(h.heap, hmax, 'heap used trend')),
        el('td', { class: 'num', text: v.cpu == null ? 'n/a' : (v.cpu * 100).toFixed(1) + '%' }),
        el('td', { class: 'spark-col' }, sparkline(h.cpu, 1, 'CPU trend')),
        el('td', { class: 'num', text: num(v.threads) }),
        el('td', { class: 'num' + (v.deadlocked > 0 ? ' error' : ''), text: v.deadlocked == null ? 'n/a' : num(v.deadlocked) }),
        el('td', { class: 'num', text: v.gcTimeMs == null ? 'n/a' : fmtMs(v.gcTimeMs) + (gcDelta ? ' (+' + fmtMs(gcDelta) + ')' : '') }),
        el('td', { class: 'num', text: v.uptimeMs == null ? 'n/a' : dur(v.uptimeMs) })));
    }
    $('dashInfo').textContent = up + ' of ' + d.vms.length + ' JVMs answering · ' + new Date().toLocaleTimeString();
  }

  /** A small trend line (no axes): the values scaled to max (or to their own maximum). */
  function sparkline(values, max, label) {
    const c = el('canvas', { class: 'spark', width: '120', height: '28', role: 'img', 'aria-label': label });
    requestAnimationFrame(() => {
      const dpr = window.devicePixelRatio || 1, w = c.clientWidth || 120, hh = c.clientHeight || 28;
      c.width = Math.round(w * dpr); c.height = Math.round(hh * dpr);
      const g = c.getContext('2d');
      g.scale(dpr, dpr);
      const vals = values.filter((v) => v != null);
      if (vals.length < 2) return;
      const top = max > 0 ? max : Math.max(...vals) || 1;
      g.strokeStyle = css('--c1'); g.lineWidth = 1.5; g.beginPath();
      let started = false;
      values.forEach((v, i) => {
        if (v == null) { started = false; return; }
        const x = (w - 2) * (i / (DASH_POINTS - 1)) + 1 + (w - 2) * ((DASH_POINTS - values.length) / (DASH_POINTS - 1));
        const y = hh - 2 - (hh - 4) * Math.min(1, v / top);
        if (!started) { g.moveTo(x, y); started = true; } else g.lineTo(x, y);
      });
      g.stroke();
    });
    return c;
  }

  // ---- snapshot ---------------------------------------------------------------

  async function downloadSnapshot() {
    const vm = state.vm, btn = $('snapshotBtn'), msg = $('snapshotMsg');
    if (!vm) return;
    btn.disabled = true;
    msg.textContent = 'Taking a snapshot…';
    try {
      const r = await fetch('api/' + vmPath('snapshot'));
      if (r.status === 401) { location.reload(); return; }
      if (!r.ok) {
        let m = r.statusText;
        try { m = (await r.json()).error || m; } catch (_) { /* keep the status text */ }
        throw new Error(m);
      }
      const blob = await r.blob();
      const m = /filename="([^"]+)"/.exec(r.headers.get('Content-Disposition') || '');
      const file = m ? m[1] : 'jvm-snapshot.json';
      const a = el('a', { href: URL.createObjectURL(blob), download: file, class: 'offscreen' });
      document.body.append(a);
      a.click();
      a.remove();
      setTimeout(() => URL.revokeObjectURL(a.href), 30000);
      msg.textContent = 'Saved ' + file + ' (' + bytes(blob.size) + ').';
    } catch (e) {
      msg.textContent = 'Snapshot failed: ' + e.message;
    } finally {
      btn.disabled = false;
    }
  }

  const shortType = (t) => String(t).replace(/^java\.(lang|util)\./, '');

  // ---- Diagnostic commands ------------------------------------------------

  let dcmdList = [];

  async function loadDcmd() {
    const vm = state.vm;
    const d = await api(vmPath('dcmd'));
    if (vm !== state.vm) return; // another JVM was picked meanwhile
    const sel = $('dcmdCmd'), keep = sel.value;
    // safe ones for everyone; the others only when this user may run them here (the server checks again)
    dcmdList = d.commands.filter((c) => c.safe || c.allowed);
    clear(sel);
    const safe = el('optgroup', { label: 'Read-only' }), other = el('optgroup', { label: 'Changes or reveals more (audited)' });
    for (const c of dcmdList) (c.safe ? safe : other).append(el('option', { value: c.name, text: c.name }));
    if (safe.children.length) sel.append(safe);
    if (other.children.length) sel.append(other);
    if (dcmdList.some((c) => c.name === keep)) sel.value = keep;
    $('dcmdForm').hidden = !d.available;
    if (!d.available) $('dcmdDesc').textContent = 'This JVM offers no diagnostic commands (it needs a HotSpot JVM).';
    else dcmdSelected();
  }

  function dcmdSelected() {
    const c = dcmdList.find((x) => x.name === $('dcmdCmd').value);
    if (!c) return;
    $('dcmdDesc').textContent = c.description + (c.safe ? '' : ' This command is not read-only: it can change or pause the JVM, write files on its host or show secrets.');
    const ch = $('dcmdChoice');
    clear(ch);
    for (const v of c.choices) ch.append(el('option', { value: v, text: v === '' ? '(none)' : v }));
    $('dcmdChoiceBox').hidden = c.choices.length < 2;
    $('dcmdArgsBox').hidden = c.safe || !c.takesArguments;
    $('dcmdArgs').value = '';
  }

  async function runDcmd() {
    const c = dcmdList.find((x) => x.name === $('dcmdCmd').value);
    if (!c) return;
    const args = c.safe ? (c.choices.length ? $('dcmdChoice').value : '') : $('dcmdArgs').value;
    $('dcmdRun').disabled = true;
    $('dcmdMsg').textContent = 'Running ' + c.name + '…';
    const t0 = performance.now(), vm = state.vm;
    let ok = true, text;
    try {
      const r = await api(vmPath('dcmd'), { method: 'POST', body: { command: c.name, arguments: args } });
      text = r.output;
    } catch (e) { ok = false; text = e.message; }
    $('dcmdRun').disabled = false;
    $('dcmdMsg').textContent = '';
    if (vm !== state.vm) return; // the output of the JVM shown before: never under another one's name
    const ms = Math.round(performance.now() - t0);
    clear($('dcmdHead'));
    $('dcmdHead').append(el('span', { class: ok ? 'res-ok' : 'res-err', text: ok ? '✓ ' + c.name : '✗ ' + c.name + ' failed' }), ' ',
      el('span', { class: 'muted', text: ms + ' ms · ' + new Date().toLocaleTimeString() }));
    $('dcmdOut').textContent = text;
    $('dcmdResult').hidden = false;
  }

  // ---- Flight Recorder ----------------------------------------------------

  async function loadJfr() {
    const d = await api(vmPath('jfr'));
    const sel = $('jfrConfig'), keep = sel.value;
    clear(sel);
    for (const c of d.configurations) sel.append(el('option', { value: c, text: c }));
    if (d.configurations.includes(keep)) sel.value = keep;
    const allowed = d.allowed || {};
    $('jfrForm').hidden = !d.available || allowed.start === false;
    $('jfrNote').textContent = d.available ? JFR_NOTE : 'This JVM has no Flight Recorder (it needs a HotSpot JDK 11+ or 8u262+).';
    const tb = $('jfrTable').tBodies[0];
    clear(tb);
    for (const r of d.recordings) tb.append(jfrRow(r, allowed));
    if (!d.recordings.length) tb.append(el('tr', null, el('td', { colspan: '8', class: 'muted', text: 'No recordings.' })));
  }

  const JFR_NOTE = $('jfrNote').textContent;

  function jfrRow(r, allowed) {
    const actions = el('td', { class: 'row' });
    let armed = null;
    const act = async (action, btn) => {
      btn.disabled = true;
      try { await api(vmPath('jfr'), { method: 'POST', body: { action, id: r.id } }); await loadJfr(); }
      catch (e) { banner(e.message); btn.disabled = false; armed = null; btn.classList.remove('danger'); if (action === 'close') btn.textContent = 'Close'; }
    };
    if (r.state === 'RUNNING' && allowed.stop !== false) {
      const stop = el('button', { type: 'button', text: 'Stop' });
      stop.addEventListener('click', () => act('stop', stop));
      actions.append(stop);
    }
    if ((r.state === 'RUNNING' || r.state === 'STOPPED') && allowed.download !== false) {
      actions.append(el('a', { class: 'button', href: 'api/' + vmPath('jfr/' + r.id + '/download'), download: state.vm + '-' + r.id + '.jfr', text: 'Download' }));
    }
    const close = el('button', { type: 'button', class: 'ghost', text: 'Close', hidden: allowed.close === false });
    close.addEventListener('click', () => {
      if (!armed) { // closing deletes the recording's data: ask for a second click
        close.classList.add('danger'); close.textContent = 'Confirm close?';
        armed = setTimeout(() => { armed = null; close.classList.remove('danger'); close.textContent = 'Close'; }, 5000);
        return;
      }
      clearTimeout(armed);
      act('close', close);
    });
    actions.append(close);
    return el('tr', null,
      el('td', { class: 'num', text: String(r.id) }), el('td', { text: r.name }), el('td', { text: r.state }),
      el('td', { text: r.startTime ? new Date(r.startTime).toLocaleString() : '' }),
      el('td', { class: 'num', text: r.durationSeconds ? dur(r.durationSeconds * 1000) : 'until stopped' }),
      el('td', { class: 'num', text: bytes(r.size) }), el('td', { class: 'num', text: r.maxSize ? bytes(r.maxSize) : 'none' }),
      actions);
  }

  function renderOperations(box, mbean, ops, writable) {
    const list = el('div', { class: 'ops' });
    const head = el('div', { class: 'ops-head' }, el('h3', { text: 'Operations' }), el('span', { class: 'badge', text: String(ops.length) }));
    if (ops.length > 6) {
      const f = el('input', { placeholder: 'Filter operations', 'aria-label': 'Filter operations', type: 'search' });
      f.addEventListener('input', () => {
        const q = f.value.toLowerCase();
        for (const c of list.children) c.hidden = !!q && !c.dataset.op.toLowerCase().includes(q);
      });
      head.append(f);
    }
    box.append(head);
    if (!writable) box.append(el('p', { class: 'op-note', text: 'Read-only: start the server with --allow-write (and sign in as an admin) to invoke operations.' }));
    for (const o of ops.slice().sort((x, y) => x.name.localeCompare(y.name))) list.append(opRow(mbean, o, writable));
    box.append(list);
  }

  function paramField(p) {
    const t = p.type;
    let input;
    if (t === 'boolean' || t === 'java.lang.Boolean') {
      input = el('select', { 'aria-label': p.name }, el('option', { value: 'true', text: 'true' }), el('option', { value: 'false', text: 'false' }));
    } else {
      const numeric = /^(int|long|short|byte|double|float|java\.lang\.(Integer|Long|Short|Byte|Double|Float)|java\.math\.Big(Integer|Decimal))$/.test(t);
      input = el('input', { 'aria-label': p.name, autocomplete: 'off', spellcheck: 'false', inputmode: numeric ? 'decimal' : false,
        placeholder: numeric ? 'number' : 'value', title: p.description || '' });
    }
    return { input, field: el('label', { class: 'op-param' }, el('span', null, p.name), input, el('span', { class: 'pt', text: shortType(t) })) };
  }

  function opRow(mbean, o, writable) {
    const params = o.params.map(paramField);
    const reason = !writable ? 'writes are disabled' : o.allowed === false ? 'not in --allow-operation' : !o.invocable ? 'parameter types not supported' : '';
    const btn = el('button', { type: 'submit', class: 'primary', text: o.params.length ? 'Invoke' : 'Invoke now', disabled: !!reason });
    const note = el('span', { class: 'op-note', text: reason ? 'Cannot invoke: ' + reason : '' });
    const resHead = el('div', { class: 'op-result-head' });
    const resBody = el('div', { class: 'val' });
    const result = el('div', { class: 'op-result', hidden: true }, resHead, resBody);
    const form = el('form', { class: 'op-form', autocomplete: 'off' }, ...params.map((p) => p.field), el('div', { class: 'op-actions' }, btn, note));
    const card = el('div', { class: 'op', 'data-op': o.name },
      el('div', { class: 'op-top' },
        el('span', { class: 'op-name', text: o.name + '(' + o.params.map((p) => p.name).join(', ') + ')' }),
        el('span', { class: 'op-ret', text: '→ ' + shortType(o.returnType) }),
        el('span', { class: 'badge imp imp-' + o.impact, text: o.impact, title: 'MBean impact: ' + o.impact })),
      o.description ? el('p', { class: 'op-desc', text: o.description }) : null,
      form, result);

    let armed = null;
    const disarm = () => { clearTimeout(armed); armed = null; btn.classList.remove('danger'); btn.textContent = o.params.length ? 'Invoke' : 'Invoke now'; note.textContent = ''; };
    async function run() {
      btn.disabled = true; card.classList.add('busy');
      const t0 = performance.now();
      let ok = true, text, value;
      try {
        const r = await api(vmPath('invoke'), { method: 'POST',
          body: { name: mbean, operation: o.name, signature: o.params.map((p) => p.type), params: params.map((p) => p.input.value) } });
        value = r.result;
        text = fmtValue(r.result);
        if (o.returnType === 'void' && r.result == null) text = '(void) completed';
      } catch (e) { ok = false; text = e.message; }
      const ms = Math.round(performance.now() - t0);
      clear(resHead);
      const copy = copyButton(() => text);
      const close = el('button', { type: 'button', class: 'ghost', text: 'Clear' });
      close.addEventListener('click', () => { result.hidden = true; });
      resHead.append(el('span', { class: ok ? 'res-ok' : 'res-err', text: ok ? '✓ returned' : '✗ failed' }),
        el('span', { class: 'muted', text: ms + ' ms · ' + new Date().toLocaleTimeString() }), el('span', { class: 'spacer' }), copy, close);
      clear(resBody);
      // a structured or long result gets the value box (format, expand, copy); errors and short values stay plain
      resBody.append(ok && value != null && typeof value !== 'boolean' && typeof value !== 'number'
        ? renderValue(value, o.name + ' result') : el('pre', { class: 'val', text }));
      result.hidden = false;
      btn.disabled = false; card.classList.remove('busy');
    }
    form.addEventListener('submit', (ev) => {
      ev.preventDefault();
      if (btn.disabled) return;
      if (o.impact !== 'info' && !armed) {
        // state-changing operation: ask for a second click so a stray Enter cannot fire it
        btn.classList.add('danger'); btn.textContent = 'Confirm ' + o.name + '?';
        note.textContent = 'Click again within 5 s to run (' + o.impact + ').';
        armed = setTimeout(disarm, 5000);
        return;
      }
      if (armed) disarm();
      run();
    });
    return card;
  }

  /** Copies text; outside a secure context (plain http on the network) through a selected, hidden textarea. */
  async function copyText(text) {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text);
      return;
    }
    const ta = el('textarea', { class: 'offscreen', 'aria-hidden': 'true', readonly: true });
    ta.value = text;
    document.body.append(ta);
    ta.select();
    const ok = document.execCommand('copy');
    ta.remove();
    if (!ok) throw new Error('copy failed');
  }

  function copyButton(getText, label) {
    const b = el('button', { type: 'button', class: 'ghost', text: label || 'Copy', title: 'Copy to the clipboard' });
    b.addEventListener('click', async () => {
      const was = b.textContent;
      try { await copyText(getText()); b.textContent = 'Copied'; } catch (_) { b.textContent = 'Copy failed'; }
      setTimeout(() => { b.textContent = was; }, 1500);
    });
    return b;
  }

  const LONG_TEXT = 120;
  const lineCount = (s) => (s.match(/\n/g) || []).length + 1;

  /**
   * A long or structured text value: what it looks like (JSON, XML, a class path, ...), its size, a formatted view
   * when there is one (switchable to the raw text), collapsed to a few lines until expanded, and Copy (of what is shown).
   */
  function valueBox(text, opts) {
    const o = opts || {};
    const raw = String(text);
    const cut = raw.endsWith(JcwFormats.CUT_MARKER);
    let kind = { kind: 'text', label: 'text' }, fmt = null;
    try {
      kind = JcwFormats.detect(raw);
      fmt = kind.kind === 'text' ? null : JcwFormats.format(raw, kind.kind);
    } catch (_) { kind = { kind: 'text', label: 'text' }; fmt = null; } // one odd value never breaks the view
    let showFormatted = !!fmt;
    const body = el('div', { class: 'vbox-body' });
    const head = el('div', { class: 'vbox-head' });
    const box = el('div', { class: 'vbox' }, head, body);
    const sizeText = raw.length >= 1024 ? (raw.length / 1024).toFixed(1) + ' K chars' : raw.length + ' chars';
    head.append(el('span', { class: 'badge', text: kind.label }), el('span', { class: 'muted', text: sizeText }));
    if (fmt && fmt.note) head.append(el('span', { class: 'muted', text: '· ' + fmt.note }));
    if (cut) head.append(el('span', { class: 'muted warn', text: '· cut by the server', title: 'The server sends at most 256 K characters of one value' }));
    const actions = el('span', { class: 'vbox-actions' });
    head.append(actions);
    let toggle = null;
    if (fmt) {
      toggle = el('button', { type: 'button', class: 'ghost', 'aria-pressed': 'true', text: 'Formatted', title: 'Switch between the formatted and the raw text' });
      toggle.addEventListener('click', () => { showFormatted = !showFormatted; draw(); });
      actions.append(toggle);
    }
    const expand = el('button', { type: 'button', class: 'ghost', 'aria-expanded': 'false', text: 'Expand' });
    expand.addEventListener('click', () => {
      const open = box.classList.toggle('open');
      expand.textContent = open ? 'Collapse' : 'Expand';
      expand.setAttribute('aria-expanded', String(open));
    });
    actions.append(expand, copyButton(() => (showFormatted && fmt && fmt.text != null ? fmt.text : raw)));
    function draw() {
      clear(body);
      if (toggle) toggle.setAttribute('aria-pressed', String(showFormatted)); // fixed name, state in aria-pressed
      let shown;
      if (showFormatted && fmt && fmt.rows) {
        const tb = el('tbody');
        fmt.rows.forEach((row, i) => tb.append(el('tr', null, ...row.map((c) => el(i === 0 ? 'th' : 'td', { text: c })))));
        body.append(el('div', { class: 'vbox-table' }, el('table', null, tb)));
        shown = fmt.rows.length;
      } else {
        const t = showFormatted && fmt ? fmt.text : raw;
        body.append(el('pre', { class: 'vbox-pre', text: t, tabindex: '0', 'aria-label': (o.label || 'value') + ' (' + kind.label + ')' }));
        shown = lineCount(t);
      }
      const long = shown > 8 || (shown === 1 && raw.length > 600);
      expand.hidden = !long;
      box.classList.toggle('collapsible', long);
    }
    draw();
    return box;
  }

  function detectSafe(v) {
    try { return JcwFormats.detect(v).kind; } catch (_) { return 'text'; }
  }

  function renderValue(v, label) {
    if (v !== null && typeof v === 'object') {
      const n = Array.isArray(v) ? v.length : Object.keys(v).length;
      const json = JSON.stringify(v, null, 2);
      const sum = el('summary', { class: 'muted', text: (Array.isArray(v) ? 'array' : 'object') + ' · ' + n + ' entries' });
      const det = el('details', { class: 'obj' }, sum, el('div', { class: 'vbox-head' }, el('span', { class: 'vbox-actions' }, copyButton(() => json, 'Copy JSON'))),
        valueBox(json, { label }));
      if (n <= 6) det.open = true;
      return det;
    }
    if (typeof v === 'string' && (v.length > LONG_TEXT || v.includes('\n') || detectSafe(v) !== 'text')) {
      return valueBox(v, { label });
    }
    const span = el('span', { text: v === null ? 'null' : String(v), class: typeof v === 'number' ? 'num-val' : '' });
    const when = JcwFormats.epochHint(v);
    if (when) { span.title = when + ' (if this is a time in milliseconds)'; span.classList.add('hint'); }
    return span;
  }

  function fmtValue(v) {
    if (v == null) return 'null';
    if (typeof v === 'object') return JSON.stringify(v, null, 2);
    return String(v);
  }

  // ---- VM list / connect -----------------------------------------------

  async function loadVms(keep) {
    const vms = await api('vms');
    const sel = $('vm');
    clear(sel);
    sel.append(el('option', { value: '', text: vms.length ? 'Select a JVM…' : 'No JVMs found' }));
    for (const v of vms) sel.append(el('option', { value: v.id, text: v.name + ' (' + v.detail + ')' }));
    if (keep && vms.some((v) => v.id === keep)) sel.value = keep;
    return vms;
  }

  function selectVm(id, fromRoute) {
    state.vm = id || null;
    state.thread = null;
    cpuPrev = null;
    closeSubs();
    resetCompare();
    mbeanData = null;
    state.mbean = null;
    $('dcmdResult').hidden = true;
    clear($('mbeanDetail'));
    $('mbeanDetail').append(el('p', { class: 'muted', text: 'Select an MBean.' }));
    banner('');
    loadWatches();
    if (!fromRoute) writeRoute();
    if (!id) { stopStream(); $('status').textContent = ''; if (state.tab === 'dashboard' && !fromRoute) loadTab(); return; }
    startStream();
    if (!fromRoute) loadTab();
  }

  function renderWho() {
    const i = state.info, box = $('who');
    clear(box);
    const names = { token: 'Token session', none: 'No sign-in' };
    const name = names[i.auth] && (i.auth === 'none' || i.user === 'token') ? names[i.auth] : i.user;
    const role = i.allowWrite ? 'read / write' : 'read-only';
    box.className = 'who';
    box.title = 'Signed in as ' + i.user + ' (' + i.auth + '). ' + (i.allowWrite ? 'You can change attributes and invoke operations.' : 'Read-only: writes are disabled for this session.');
    box.append(el('span', { class: 'who-name', text: name }), el('span', { class: 'badge who-role ' + (i.allowWrite ? 'rw' : 'ro'), text: role }));
  }

  async function init() {
    state.info = await api('info');
    setInterval(pollWatches, Math.max(1000, state.info.intervalMs || 2000));
    $('ver').textContent = 'v' + state.info.version;
    renderWho();
    $('signout').hidden = !state.info.canSignOut;
    $('connectBtn').hidden = !state.info.allowConnect;
    $('gcBtn').hidden = !state.info.allowGc;
    $('tabbtn-jfr').hidden = !state.info.allowWrite;
    const vms = await loadVms();
    // the URL names the view; with none (or a JVM that is gone), this JVM's Overview
    const r = Routes.parse(location.hash);
    if (!(r.vm && vms.some((v) => v.id === r.vm)) && r.tab !== 'dashboard' && vms.some((v) => v.id === 'self')) {
      history.replaceState(null, '', Routes.format({ vm: 'self', tab: r.vm ? 'overview' : r.tab }) || '#self');
    }
    await applyRoute();
  }

  $('vm').addEventListener('change', (e) => selectVm(e.target.value));
  $('refresh').addEventListener('click', () => loadVms(state.vm).catch((e) => banner(e.message)));
  const tabBtns = [...document.querySelectorAll('#tabs button')];
  for (const b of tabBtns) {
    b.id = 'tabbtn-' + b.dataset.tab;
    b.setAttribute('aria-controls', 'tab-' + b.dataset.tab);
    const sec = $('tab-' + b.dataset.tab);
    sec.setAttribute('role', 'tabpanel');
    sec.setAttribute('aria-labelledby', b.id);
  }
  showTabAria();
  function showTabAria() {
    for (const b of tabBtns) { const on = b.dataset.tab === state.tab; b.setAttribute('aria-selected', String(on)); b.tabIndex = on ? 0 : -1; }
  }
  $('tabs').addEventListener('keydown', (e) => {
    const shown = tabBtns.filter((b) => !b.hidden);
    const i = shown.indexOf(document.activeElement);
    if (i < 0) return;
    let n = -1;
    if (e.key === 'ArrowRight') n = (i + 1) % shown.length;
    else if (e.key === 'ArrowLeft') n = (i + shown.length - 1) % shown.length;
    else if (e.key === 'Home') n = 0;
    else if (e.key === 'End') n = shown.length - 1;
    if (n < 0) return;
    e.preventDefault();
    shown[n].focus();
    showTab(shown[n].dataset.tab);
  });
  $('jfrForm').addEventListener('submit', async (e) => {
    e.preventDefault();
    const f = new FormData($('jfrForm'));
    $('jfrMsg').textContent = 'Starting…';
    try {
      const r = await api(vmPath('jfr'), { method: 'POST', body: { action: 'start', name: f.get('name'), configuration: f.get('configuration'),
        durationSeconds: Number(f.get('durationSeconds')), maxSizeMb: Number(f.get('maxSizeMb')) } });
      $('jfrMsg').textContent = 'Recording ' + r.id + ' started';
      await loadJfr();
    } catch (err) { $('jfrMsg').textContent = err.message; }
  });
  $('dcmdCmd').addEventListener('change', dcmdSelected);
  $('dcmdForm').addEventListener('submit', (e) => { e.preventDefault(); if (!$('dcmdRun').disabled) runDcmd(); });
  $('dcmdCopy').addEventListener('click', async () => {
    const b = $('dcmdCopy');
    try { await copyText($('dcmdOut').textContent); b.textContent = 'Copied'; } catch (_) { b.textContent = 'Copy failed'; }
    setTimeout(() => { b.textContent = 'Copy'; }, 1500);
  });
  $('tabs').addEventListener('click', (e) => { if (e.target.dataset && e.target.dataset.tab) showTab(e.target.dataset.tab); });
  $('threadRefresh').addEventListener('click', loadTab);
  $('threadFilter').addEventListener('input', renderThreads);
  $('compareForm').addEventListener('submit', compareDumps);
  $('compareClose').addEventListener('click', () => { $('compareOut').hidden = true; $('compareBtn').focus(); });
  $('threadTable').tHead.addEventListener('click', (e) => {
    const k = e.target.dataset && e.target.dataset.sort;
    if (!k) return;
    state.sort = { key: k, dir: state.sort.key === k ? -state.sort.dir : 1 };
    renderThreads();
  });
  $('mbeanFilter').addEventListener('input', () => mbeanData && renderTree());
  $('mbeanExpand').addEventListener('click', () => setAllGroups(true));
  $('mbeanCollapse').addEventListener('click', () => setAllGroups(false));
  $('gcBtn').addEventListener('click', async () => {
    try { await api(vmPath('gc'), { method: 'POST', body: {} }); $('gcInfo').textContent = 'GC requested'; setTimeout(loadMemory, 500); }
    catch (e) { banner(e.message); }
  });
  $('connectBtn').addEventListener('click', () => { $('connectErr').textContent = ''; $('connectDlg').showModal(); });
  $('connectCancel').addEventListener('click', () => $('connectDlg').close());
  $('connectForm').addEventListener('submit', async (e) => {
    e.preventDefault();
    const f = new FormData($('connectForm'));
    $('connectErr').textContent = 'Connecting…';
    try {
      const r = await api('vms/connect', { method: 'POST', body: { url: f.get('url'), name: f.get('name'), user: f.get('user'), password: f.get('password') } });
      $('connectDlg').close();
      $('connectForm').reset();
      await loadVms(r.id);
      $('vm').value = r.id;
      selectVm(r.id);
    } catch (err) { $('connectErr').textContent = err.message; }
  });
  for (const c of document.querySelectorAll('figure canvas')) {
    c.setAttribute('role', 'img');
    c.setAttribute('aria-label', c.closest('figure').querySelector('figcaption').firstChild.textContent.trim() + ' chart; current values are in the caption');
  }
  attachTooltips();
  $('snapshotBtn').addEventListener('click', downloadSnapshot);
  $('dashRefresh').addEventListener('click', () => loadDashboard().catch((e) => banner(e.message)));
  window.addEventListener('resize', () => state.tab === 'overview' && redraw());
  document.addEventListener('themechange', () => { if (state.tab === 'overview') redraw(); });
  setInterval(() => { if (state.tab === 'threads' && state.vm && !document.hidden) loadThreads().catch(() => {}); }, 5000);
  setInterval(() => { if (state.tab === 'dashboard' && !document.hidden) loadDashboard().catch(() => {}); }, 5000);

  init().catch((e) => banner(e.message));
})();
