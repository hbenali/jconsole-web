'use strict';
/* Theme switch: System (follows prefers-color-scheme), Light, Dark. The choice is remembered.
   Loaded from <head> so the saved theme is applied before first paint (the CSP forbids inline scripts). */
(function () {
  const KEY = 'jconsole-web.theme';
  const MODES = [
    { id: 'auto', label: 'System theme', d: 'M3 5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2h-5v2h2v2H8v-2h2v-2H5a2 2 0 0 1-2-2zm2 0v10h14V5z' },
    { id: 'light', label: 'Light theme', d: 'M12 7a5 5 0 1 0 0 10 5 5 0 0 0 0-10zM11 1h2v3h-2zM11 20h2v3h-2zM1 11h3v2H1zM20 11h3v2h-3zM4.2 5.6l1.4-1.4 2.1 2.1-1.4 1.4zM16.3 17.7l1.4-1.4 2.1 2.1-1.4 1.4zM4.2 18.4l2.1-2.1 1.4 1.4-2.1 2.1zM16.3 6.3l2.1-2.1 1.4 1.4-2.1 2.1z' },
    { id: 'dark', label: 'Dark theme', d: 'M21 14.5A9 9 0 0 1 9.5 3 9 9 0 1 0 21 14.5z' },
  ];
  const root = document.documentElement;
  let mode = 'auto';
  try { const v = localStorage.getItem(KEY); if (MODES.some((m) => m.id === v)) mode = v; } catch (_) { /* storage blocked */ }
  if (mode !== 'auto') root.setAttribute('data-theme', mode);

  function icon(d) {
    const ns = 'http://www.w3.org/2000/svg';
    const svg = document.createElementNS(ns, 'svg');
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('width', '16');
    svg.setAttribute('height', '16');
    svg.setAttribute('aria-hidden', 'true');
    svg.setAttribute('focusable', 'false');
    const p = document.createElementNS(ns, 'path');
    p.setAttribute('d', d);
    p.setAttribute('fill', 'currentColor');
    p.setAttribute('fill-rule', 'evenodd');
    svg.append(p);
    return svg;
  }

  function set(next, buttons, announce) {
    mode = next;
    if (mode === 'auto') root.removeAttribute('data-theme'); else root.setAttribute('data-theme', mode);
    try { if (mode === 'auto') localStorage.removeItem(KEY); else localStorage.setItem(KEY, mode); } catch (_) { /* ignore */ }
    for (const b of buttons) {
      const on = b.dataset.mode === mode;
      b.setAttribute('aria-checked', String(on));
      b.tabIndex = on ? 0 : -1;
    }
    if (announce) document.dispatchEvent(new CustomEvent('themechange'));
  }

  document.addEventListener('DOMContentLoaded', () => {
    const host = document.getElementById('theme');
    if (!host) return;
    host.className = 'theme-switch';
    host.setAttribute('role', 'radiogroup');
    host.setAttribute('aria-label', 'Colour theme');
    const buttons = MODES.map((m) => {
      const b = document.createElement('button');
      b.type = 'button';
      b.setAttribute('role', 'radio');
      b.dataset.mode = m.id;
      b.title = m.label;
      b.setAttribute('aria-label', m.label);
      b.append(icon(m.d));
      b.addEventListener('click', () => set(m.id, buttons, true));
      return b;
    });
    host.append(...buttons);
    host.addEventListener('keydown', (e) => {
      const i = buttons.indexOf(document.activeElement);
      if (i < 0) return;
      const step = { ArrowRight: 1, ArrowDown: 1, ArrowLeft: -1, ArrowUp: -1 }[e.key];
      if (!step) return;
      e.preventDefault();
      const n = (i + step + buttons.length) % buttons.length;
      buttons[n].focus();
      set(MODES[n].id, buttons, true);
    });
    set(mode, buttons, true);
  });

  if (window.matchMedia) {
    const mq = window.matchMedia('(prefers-color-scheme: dark)');
    if (mq.addEventListener) mq.addEventListener('change', () => { if (mode === 'auto') document.dispatchEvent(new CustomEvent('themechange')); });
  }
})();
