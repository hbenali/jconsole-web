'use strict';
/*
 * jconsole-web URL routes: which JVM, tab and item (an MBean, a thread) the page shows, kept in the URL fragment so
 * that a view can be bookmarked, shared, reloaded and navigated with Back and Forward. The fragment never reaches the
 * server, so routes need no server support and work under --base-path. Pure functions on strings, no DOM: the same
 * file runs under `node --test` (src/test/js).
 *
 *   #<vm>                     a JVM, on the Overview (links made before routes existed)
 *   #<vm>/<tab>               a JVM and a tab
 *   #<vm>/mbeans/<name>       an MBean (its ObjectName)
 *   #<vm>/threads/<id>        a thread (its id)
 *   #/dashboard               the All JVMs tab with no JVM picked
 *
 * Every part is percent-encoded except the characters an ObjectName is made of that a fragment allows as they are
 * (: = , and the like), so a route stays readable: #self/mbeans/java.lang:type=Memory.
 */
(function (root) {
  const TABS = ['overview', 'memory', 'threads', 'mbeans', 'summary', 'dcmd', 'jfr', 'dashboard'];
  /** Longer fragments are ignored: no ObjectName or id that long comes from this page. */
  const MAX_LENGTH = 4096;

  const enc = (s) => encodeURIComponent(s).replace(/%(3A|3D|2C|40|24|21|2A|3B)/gi, (m) => decodeURIComponent(m));

  function dec(s) {
    try { return decodeURIComponent(s); } catch (_) { return null; }
  }

  /** The route of a fragment (with or without its leading #): {vm, tab, item}, each null when absent or invalid. */
  function parse(hash) {
    const out = { vm: null, tab: null, item: null };
    let h = String(hash == null ? '' : hash);
    if (h.startsWith('#')) h = h.slice(1);
    if (!h || h.length > MAX_LENGTH || h.startsWith('token=')) return out;
    const slash = h.indexOf('/');
    const vm = dec(slash < 0 ? h : h.slice(0, slash));
    if (vm) out.vm = vm;
    if (slash < 0) return out;
    const rest = h.slice(slash + 1);
    const slash2 = rest.indexOf('/');
    const tab = dec(slash2 < 0 ? rest : rest.slice(0, slash2));
    if (!TABS.includes(tab)) return out;
    out.tab = tab;
    if (slash2 < 0) return out;
    // the item keeps its own slashes (an ObjectName may contain them, encoded or not)
    const item = dec(rest.slice(slash2 + 1));
    if (!item) return out;
    if (tab === 'mbeans') out.item = item;
    else if (tab === 'threads' && /^\d{1,18}$/.test(item)) out.item = Number(item);
    return out;
  }

  /** The fragment (with its #) for a route; the Overview of a JVM is just #<vm>. */
  function format(r) {
    const vm = r && r.vm ? enc(String(r.vm)) : '';
    const tab = r && TABS.includes(r.tab) ? r.tab : 'overview';
    if (!vm && tab !== 'dashboard') return '';
    if (tab === 'overview') return '#' + vm;
    let h = '#' + vm + '/' + tab;
    if (r.item != null && r.item !== '' && (tab === 'mbeans' || tab === 'threads')) h += '/' + enc(String(r.item));
    return h;
  }

  const api = { parse, format, TABS, MAX_LENGTH };
  root.JcwRoutes = api;
  if (typeof module === 'object' && module.exports) module.exports = api;
})(typeof globalThis !== 'undefined' ? globalThis : this);
