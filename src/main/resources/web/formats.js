'use strict';
/*
 * jconsole-web value formats: recognise what a long MBean value is (JSON, XML, a JWT, a class path, ...) and lay it
 * out readably. Pure functions on strings, no DOM: the page renders the result with textContent only, and the same
 * file runs under `node --test` (src/test/js). Nothing here evaluates or fetches anything: XML is laid out by a small
 * tokenizer (no DOMParser, so no entities are expanded), JSON is re-indented token by token (JSON.parse would round
 * numbers beyond 2^53).
 */
(function (root) {
  /** Longer values are shown as they are: formatting megabytes would freeze the page. */
  const MAX_FORMAT = 1024 * 1024;
  const MAX_TABLE_ROWS = 500;
  const MAX_TABLE_COLS = 50;
  /** Deeper nesting is not indented further: indentation would grow with the square of the depth. */
  const MAX_INDENT = 32;
  /** Only the start of a value is searched for stack-trace lines. */
  const SCAN = 64 * 1024;
  /** A layout this much larger than the value is not worth it (the raw text is shown instead). */
  const outputLimit = (s) => 4 * s.length + 65536;
  /** The marker Values.java appends when the server cut a long string. */
  const CUT_MARKER = '... (truncated)';

  const LABELS = {
    json: 'JSON', xml: 'XML', jwt: 'JWT', base64: 'Base64', properties: 'key=value', query: 'query string',
    list: 'list', csv: 'CSV', tsv: 'TSV', stacktrace: 'stack trace', yaml: 'YAML', text: 'text',
  };

  // ---- JSON ----------------------------------------------------------------

  function isJson(s) {
    const t = s.trim();
    if (!(t.startsWith('{') && t.endsWith('}')) && !(t.startsWith('[') && t.endsWith(']'))) return false;
    try { JSON.parse(t); return true; } catch (_) { return false; }
  }

  /** Re-indents valid JSON token by token, keeping every number and string exactly as written. */
  function prettyJson(s) {
    const t = s.trim();
    let out = '', depth = 0, inStr = false, esc = false;
    const limit = outputLimit(t);
    const nl = () => '\n' + '  '.repeat(Math.max(0, Math.min(depth, MAX_INDENT)));
    for (let i = 0; i < t.length; i++) {
      const c = t[i];
      if (inStr) {
        out += c;
        if (esc) esc = false;
        else if (c === '\\') esc = true;
        else if (c === '"') inStr = false;
        continue;
      }
      if (c === ' ' || c === '\n' || c === '\r' || c === '\t') continue;
      if (c === '"') { inStr = true; out += c; continue; }
      if (c === '{' || c === '[') {
        const close = c === '{' ? '}' : ']';
        let j = i + 1;
        while (j < t.length && /\s/.test(t[j])) j++;
        if (t[j] === close) { out += c + close; i = j; continue; } // {} and [] stay on one line
        depth++;
        out += c + nl();
        if (out.length > limit) return null;
        continue;
      }
      if (c === '}' || c === ']') { depth--; out += nl() + c; if (out.length > limit) return null; continue; }
      if (c === ',') { out += ',' + nl(); if (out.length > limit) return null; continue; }
      if (c === ':') { out += ': '; continue; }
      out += c;
    }
    return out;
  }

  // ---- XML -------------------------------------------------------------------

  /**
   * Splits XML into tokens: tags, text, comments, CDATA, processing instructions, doctype. Null when it does not look
   * like well-nested XML (a lone '<', unbalanced tags), so the value is shown as it is.
   */
  function xmlTokens(s) {
    const tokens = [];
    const stack = [];
    let i = 0;
    while (i < s.length) {
      if (s[i] !== '<') {
        const j = s.indexOf('<', i);
        const text = s.slice(i, j < 0 ? s.length : j);
        if (text.trim()) tokens.push({ type: 'text', v: text.trim() });
        i = j < 0 ? s.length : j;
        continue;
      }
      let end, type;
      if (s.startsWith('<!--', i)) { end = s.indexOf('-->', i + 4); type = 'comment'; if (end >= 0) end += 3; }
      else if (s.startsWith('<![CDATA[', i)) { end = s.indexOf(']]>', i + 9); type = 'cdata'; if (end >= 0) end += 3; }
      else if (s.startsWith('<?', i)) { end = s.indexOf('?>', i + 2); type = 'pi'; if (end >= 0) end += 2; }
      else if (s.startsWith('<!', i)) { end = s.indexOf('>', i + 2); type = 'doctype'; if (end >= 0) end += 1; }
      else {
        // a tag; '>' inside a quoted attribute value does not end it
        let q = null, j = i + 1;
        for (; j < s.length; j++) {
          const c = s[j];
          if (q) { if (c === q) q = null; } else if (c === '"' || c === "'") q = c; else if (c === '>') break;
        }
        if (j >= s.length) return null;
        end = j + 1;
        const raw = s.slice(i, end);
        const m = /^<\/?\s*([A-Za-z_][\w.:-]*)/.exec(raw);
        if (!m) return null;
        if (raw.startsWith('</')) {
          if (stack.pop() !== m[1]) return null;
          type = 'close';
        } else if (raw.endsWith('/>')) {
          type = 'empty';
        } else {
          stack.push(m[1]);
          type = 'open';
        }
      }
      if (end < 0) return null;
      tokens.push({ type, v: s.slice(i, end) });
      i = end;
    }
    if (stack.length || !tokens.some((t) => t.type === 'open' || t.type === 'empty')) return null;
    return tokens;
  }

  function isXml(s) {
    const t = s.trim();
    return t.startsWith('<') && t.endsWith('>') && xmlTokens(t) !== null;
  }

  /** One element, comment or text per line, indented by nesting; short text stays on its element's line. */
  function prettyXml(s) {
    const tokens = xmlTokens(s.trim());
    if (!tokens) return null;
    const lines = [];
    let depth = 0, size = 0;
    const limit = outputLimit(s);
    for (let k = 0; k < tokens.length; k++) {
      if (size > limit) return null;
      size += (lines.length ? lines[lines.length - 1].length + 1 : 0);
      const t = tokens[k], ind = '  '.repeat(Math.min(depth, MAX_INDENT));
      if (t.type === 'open') {
        const a = tokens[k + 1], b = tokens[k + 2];
        if (a && a.type === 'text' && b && b.type === 'close' && a.v.length <= 80 && !a.v.includes('\n')) {
          lines.push(ind + t.v + a.v + b.v); // <name>short text</name>
          k += 2;
          continue;
        }
        if (a && a.type === 'close') { lines.push(ind + t.v + a.v); k += 1; continue; }
        lines.push(ind + t.v);
        depth++;
      } else if (t.type === 'close') {
        depth = Math.max(0, depth - 1);
        lines.push('  '.repeat(Math.min(depth, MAX_INDENT)) + t.v);
      } else {
        lines.push(ind + t.v);
      }
    }
    return lines.join('\n');
  }

  // ---- encoded values ----------------------------------------------------------

  function b64decode(s, url) {
    let t = url ? s.replace(/-/g, '+').replace(/_/g, '/') : s;
    while (t.length % 4) t += '=';
    let bin;
    try { bin = atob(t); } catch (_) { return null; }
    const bytes = Uint8Array.from(bin, (ch) => ch.charCodeAt(0));
    try { return new TextDecoder('utf-8', { fatal: true }).decode(bytes); } catch (_) { return null; }
  }

  /** Mostly readable text: no control characters but tab, newline and return. */
  function printable(s) {
    return s.length > 0 && !/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]/.test(s);
  }

  function jwtParts(s) {
    const t = s.trim();
    if (!/^[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]*$/.test(t)) return null;
    const [h, p] = t.split('.');
    const header = b64decode(h, true), payload = b64decode(p, true);
    if (!header || !payload || !isJson(header) || !isJson(payload)) return null;
    if (!/"alg"\s*:/.test(header)) return null;
    return { header, payload };
  }

  function isBase64(s) {
    const t = s.trim();
    if (t.length < 16 || t.length % 4 !== 0 || !/^[A-Za-z0-9+/]+={0,2}$/.test(t)) return false;
    if (/^[a-z]+$/i.test(t) || /^\d+$/.test(t)) return false; // plain words or digits are not worth decoding
    const d = b64decode(t, false);
    return d !== null && printable(d);
  }

  // ---- lists of things -------------------------------------------------------------

  /** Java's Map.toString(): {a=1, b=2}; split before each ", key=" so commas inside values mostly survive. */
  function mapEntries(s) {
    const t = s.trim();
    if (!t.startsWith('{') || !t.endsWith('}') || !t.includes('=')) return null;
    const body = t.slice(1, -1);
    const parts = body.split(/, (?=[^,=\s{}[\]]+=)/);
    return parts.length >= 2 && parts.every((p) => /^[^=\s]+=/.test(p)) ? parts : null;
  }

  /** key=value pairs on separate lines or separated by ';' (at least two). */
  function pairLines(s) {
    const t = s.trim();
    const parts = t.includes('\n') ? t.split(/\r?\n/).filter((l) => l.trim() && !/^\s*[#!]/.test(l)) : t.split(/;\s*/).filter(Boolean);
    return parts.length >= 2 && parts.every((p) => /^\s*[^=\s:]+\s*[=:]/.test(p)) ? parts.map((p) => p.trim()) : null;
  }

  function queryPairs(s) {
    const t = s.trim().replace(/^\?/, '');
    if (!/^[^\s=&]+=[^\s&]*(&[^\s=&]+=[^\s&]*)+$/.test(t)) return null;
    return t.split('&').map((p) => {
      const i = p.indexOf('=');
      const dec = (x) => { try { return decodeURIComponent(x.replace(/\+/g, ' ')); } catch (_) { return x; } };
      return dec(p.slice(0, i)) + ' = ' + dec(p.slice(i + 1));
    });
  }

  /** A class path or search path (':' or ';' between paths), or Java's List.toString() [a, b, c]. */
  function listItems(s) {
    const t = s.trim();
    if (t.startsWith('[') && t.endsWith(']') && t.includes(', ')) {
      const items = t.slice(1, -1).split(', ');
      return items.length >= 3 ? items : null;
    }
    if (/\s/.test(t) && !/^[A-Za-z]:\\/.test(t)) return null;
    for (const sep of [';', ':']) {
      const items = t.split(sep).filter(Boolean);
      if (items.length >= 3 && items.filter((x) => /[/\\]|\.jar$/.test(x)).length >= items.length / 2) return items;
    }
    return null;
  }

  /** Comma or tab separated rows with the same number of columns (quoted fields allowed). */
  function table(s) {
    const lines = s.replace(/\r\n/g, '\n').trim().split('\n');
    if (lines.length < 2) return null;
    for (const [kind, sep] of [['tsv', '\t'], ['csv', ',']]) {
      const rows = lines.map((l) => splitRow(l, sep));
      const n = rows[0].length;
      if (n >= 2 && rows.every((r) => r.length === n)) return { kind, rows };
    }
    return null;
  }

  function splitRow(line, sep) {
    const out = [];
    let cur = '', q = false;
    for (let i = 0; i < line.length; i++) {
      const c = line[i];
      if (q) {
        if (c === '"' && line[i + 1] === '"') { cur += '"'; i++; } else if (c === '"') q = false; else cur += c;
      } else if (c === '"' && cur === '') q = true;
      else if (c === sep) { out.push(cur); cur = ''; } else cur += c;
    }
    out.push(cur);
    return out;
  }

  /**
   * Two "at frame(...)" lines, or an exception line followed by one. Line by line over the start of the value: a regex
   * with \s over the whole text backtracks across newlines (seconds on a value of blank lines).
   */
  function isStackTrace(s) {
    const lines = (s.length > SCAN ? s.slice(0, SCAN) : s).split('\n');
    const at = (l) => /^[ \t]+at [\w$.<>/@:-]+\([^()]*\)\r?$/.test(l);
    let frames = 0;
    for (let i = 0; i < lines.length; i++) {
      if (at(lines[i])) {
        if (++frames >= 2) return true;
      } else if (i + 1 < lines.length && at(lines[i + 1])
          && /^[ \t]*(Exception in thread |(Caused by: )?[\w$.]{1,300}(Exception|Error|Throwable)\b)/.test(lines[i].slice(0, 400))) {
        return true;
      }
    }
    return false;
  }

  function isYaml(s) {
    const t = s.trim();
    if (!t.includes('\n')) return false;
    const lines = t.split('\n').filter((l) => l.trim() && !l.trim().startsWith('#'));
    const keyed = lines.filter((l) => /^\s*(- )?[\w.-]+:(\s|$)/.test(l)).length;
    return (t.startsWith('---') || keyed >= 2) && keyed >= lines.length / 2;
  }

  // ---- public ---------------------------------------------------------------------------

  /** What a string value looks like: {kind, label}. Cheap checks first; only values up to MAX_FORMAT are examined. */
  function detect(s) {
    const kind = detectKind(s);
    return { kind, label: LABELS[kind] };
  }

  function detectKind(s) {
    if (typeof s !== 'string' || s.length > MAX_FORMAT) return 'text';
    const t = s.endsWith(CUT_MARKER) ? s.slice(0, -CUT_MARKER.length) : s;
    const c = t.trimStart()[0];
    if ((c === '{' || c === '[') && isJson(t)) return 'json';
    if (c === '<' && isXml(t)) return 'xml';
    if (jwtParts(t)) return 'jwt';
    if (isStackTrace(t)) return 'stacktrace';
    if (c === '{' && mapEntries(t)) return 'properties';
    if (queryPairs(t)) return 'query';
    if (listItems(t)) return 'list';
    if (pairLines(t)) return 'properties';
    const tb = table(t);
    if (tb) return tb.kind;
    if (isYaml(t)) return 'yaml';
    if (isBase64(t)) return 'base64';
    return 'text';
  }

  /**
   * The readable form of a value of that kind: {text} or {rows} (a table), plus an optional note; null when there is
   * nothing to reformat (plain text, YAML and stack traces are already laid out).
   */
  function format(s, kind) {
    if (typeof s !== 'string' || s.length > MAX_FORMAT) return null;
    switch (kind) {
      case 'json': { const j = prettyJson(s); return j === null ? null : { text: j }; }
      case 'xml': { const x = prettyXml(s); return x === null ? null : { text: x }; }
      case 'jwt': {
        const p = jwtParts(s);
        return p && { text: 'header:\n' + (prettyJson(p.header) || p.header) + '\n\npayload:\n' + (prettyJson(p.payload) || p.payload),
          note: 'decoded, signature not verified' };
      }
      case 'base64': { const d = b64decode(s.trim(), false); return d === null ? null : { text: d, note: 'decoded from Base64' }; }
      case 'properties': {
        const e = mapEntries(s) || pairLines(s);
        return e && { text: e.map((x) => x.replace(/^([^=:]+?)\s*([=:])\s*/, '$1 $2 ')).join('\n') };
      }
      case 'query': { const q = queryPairs(s); return q && { text: q.join('\n'), note: 'decoded' }; }
      case 'list': { const l = listItems(s); return l && { text: l.join('\n'), note: l.length + ' items' }; }
      case 'csv':
      case 'tsv': {
        const tb = table(s);
        if (!tb) return null;
        const rows = tb.rows.slice(0, MAX_TABLE_ROWS).map((r) => r.slice(0, MAX_TABLE_COLS));
        const cut = tb.rows.length > MAX_TABLE_ROWS || tb.rows[0].length > MAX_TABLE_COLS;
        return { rows, note: cut ? 'showing ' + rows.length + ' of ' + tb.rows.length + ' rows' : tb.rows.length + ' rows' };
      }
      default: return null;
    }
  }

  /** Epoch milliseconds between 2000 and 2100 read as a date (for a tooltip); null for other numbers. */
  function epochHint(n) {
    if (typeof n !== 'number' || !Number.isInteger(n) || n < 946684800000 || n > 4102444800000) return null;
    return new Date(n).toISOString();
  }

  const api = { detect, format, epochHint, prettyJson, prettyXml, CUT_MARKER, MAX_FORMAT };
  root.JcwFormats = api;
  if (typeof module === 'object' && module.exports) module.exports = api;
})(typeof globalThis !== 'undefined' ? globalThis : this);
