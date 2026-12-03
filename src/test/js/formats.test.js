'use strict';
// Unit tests for src/main/resources/web/formats.js: `node --test src/test/js`
const test = require('node:test');
const assert = require('node:assert/strict');
const F = require('../../main/resources/web/formats.js');

const kind = (s) => F.detect(s).kind;

test('JSON is recognised and re-indented without touching numbers or strings', () => {
  const s = '{"a":1,"big":12345678901234567890,"s":"x, y: {z}","n":[],"o":{},"l":[1,{"b":true}]}';
  assert.equal(kind(s), 'json');
  const out = F.format(s, 'json').text;
  assert.ok(out.includes('"big": 12345678901234567890'), 'no rounding beyond 2^53');
  assert.ok(out.includes('"s": "x, y: {z}"'), 'separators inside strings are left alone');
  assert.ok(out.includes('"n": []') && out.includes('"o": {}'));
  const same = (x) => JSON.parse(x.replace('12345678901234567890', '1'));
  assert.deepEqual(same(out), same(s), 'the same document, only laid out');
  assert.equal(out.split('\n')[1], '  "a": 1,');
});

test('JSON with escaped quotes and backslashes keeps them', () => {
  const s = '{"q":"say \\"hi\\" \\\\ ok","u":"\\u00e9"}';
  const out = F.format(s, 'json').text;
  assert.equal(JSON.parse(out).q, 'say "hi" \\ ok');
  assert.equal(JSON.parse(out).u, 'é');
});

test('broken JSON is not JSON', () => {
  assert.notEqual(kind('{"a":1,}'), 'json');
  assert.notEqual(kind('[1, 2'), 'json');
});

test('XML is recognised and indented; attributes with > and self-closing tags are handled', () => {
  const s = '<?xml version="1.0"?><root a="1 > 0"><!-- c --><item id="1">one</item><item/><nested><x>y</x></nested><![CDATA[<raw>]]></root>';
  assert.equal(kind(s), 'xml');
  const out = F.format(s, 'xml').text.split('\n');
  assert.deepEqual(out, [
    '<?xml version="1.0"?>',
    '<root a="1 > 0">',
    '  <!-- c -->',
    '  <item id="1">one</item>',
    '  <item/>',
    '  <nested>',
    '    <x>y</x>',
    '  </nested>',
    '  <![CDATA[<raw>]]>',
    '</root>',
  ]);
});

test('unbalanced or fake XML is shown as text', () => {
  assert.notEqual(kind('<a><b></a></b>'), 'xml');
  assert.notEqual(kind('<a>'), 'xml');
  assert.notEqual(kind('<not xml at all'), 'xml');
  assert.equal(F.prettyXml('<a><b></a>'), null);
});

test('XML entities are never expanded (no parser, text stays as written)', () => {
  const s = '<!DOCTYPE r [<!ENTITY a "aaaaaaaaaa"><!ENTITY b "&a;&a;&a;">]><r>&b;</r>';
  const f = F.format(s, kind(s));
  if (f) assert.ok(f.text.includes('&b;'), 'the reference is printed, not expanded');
});

test('a JWT is decoded but marked as not verified', () => {
  const b64u = (o) => Buffer.from(JSON.stringify(o)).toString('base64url');
  const jwt = b64u({ alg: 'HS256', typ: 'JWT' }) + '.' + b64u({ sub: 'bob', exp: 1796306445 }) + '.c2lnbmF0dXJl';
  assert.equal(kind(jwt), 'jwt');
  const f = F.format(jwt, 'jwt');
  assert.ok(f.text.includes('"sub": "bob"'));
  assert.match(f.note, /not verified/);
  assert.notEqual(kind('a.b.c'), 'jwt');
});

test('Base64 of readable text is decoded; binary or plain words are not', () => {
  const s = Buffer.from('hello from base64, this is text').toString('base64');
  assert.equal(kind(s), 'base64');
  assert.equal(F.format(s, 'base64').text, 'hello from base64, this is text');
  assert.notEqual(kind(Buffer.from([0, 1, 2, 3, 250, 251, 252, 253, 254, 255, 0, 1, 2, 3, 4, 5]).toString('base64')), 'base64');
  assert.notEqual(kind('abcdefghijklmnop'), 'base64', 'a plain word');
});

test("Java's Map.toString and key=value lines become one entry per line", () => {
  const m = '{java.version=21.0.2, user.dir=/opt/app, list=a, b, c, path=/x:/y}';
  assert.equal(kind(m), 'properties');
  assert.deepEqual(F.format(m, 'properties').text.split('\n'), ['java.version = 21.0.2', 'user.dir = /opt/app', 'list = a, b, c', 'path = /x:/y']);
  assert.equal(kind('a=1\nb=2\n# comment\nc = 3'), 'properties');
  assert.equal(kind('host=db;port=5432;user=app'), 'properties');
});

test('query strings are decoded per parameter', () => {
  const q = 'name=J%C3%BCrgen+M&x=1&empty=';
  assert.equal(kind(q), 'query');
  assert.deepEqual(F.format(q, 'query').text.split('\n'), ['name = Jürgen M', 'x = 1', 'empty = ']);
});

test('class paths and List.toString become one item per line', () => {
  const cp = '/opt/app/lib/a.jar:/opt/app/lib/b.jar:/opt/app/classes:/usr/share/java/c.jar';
  assert.equal(kind(cp), 'list');
  assert.equal(F.format(cp, 'list').text.split('\n').length, 4);
  assert.equal(kind('C:\\app\\a.jar;C:\\app\\b.jar;C:\\app\\c.jar'), 'list');
  assert.equal(kind('[alpha, beta, gamma, delta]'), 'list');
  assert.notEqual(kind('12:30:45'), 'list', 'a time is not a path list');
});

test('CSV and TSV become tables, capped', () => {
  assert.equal(kind('a,b,c\n1,2,3\n4,"5,5",6'), 'csv');
  assert.deepEqual(F.format('a,b,c\n1,2,3\n4,"5,5",6', 'csv').rows[2], ['4', '5,5', '6']);
  assert.equal(kind('a\tb\n1\t2'), 'tsv');
  const big = ['h1,h2'].concat(Array.from({ length: 900 }, (_, i) => i + ',x')).join('\n');
  const f = F.format(big, 'csv');
  assert.equal(f.rows.length, 500);
  assert.match(f.note, /showing 500 of 901/);
});

test('stack traces and YAML are recognised but left as they are', () => {
  const st = 'java.lang.IllegalStateException: boom\n\tat a.B.c(B.java:1)\n\tat a.B.d(B.java:2)';
  assert.equal(kind(st), 'stacktrace');
  assert.equal(F.format(st, 'stacktrace'), null);
  assert.equal(kind('---\nserver:\n  port: 8080\n  host: x'), 'yaml');
});

test('plain text stays text, and huge values are not examined', () => {
  assert.equal(kind('just a sentence, nothing more'), 'text');
  assert.equal(kind('42'), 'text');
  assert.equal(kind('{' + '"a":1,'.repeat(200000) + '"z":1}'), 'text', 'over MAX_FORMAT');
  assert.equal(F.format('x'.repeat(F.MAX_FORMAT + 1), 'json'), null);
});

test('a value the server cut is still recognised from its beginning', () => {
  const cut = '<root><a>1</a>' + F.CUT_MARKER;
  assert.notEqual(kind(cut), 'json');
  assert.equal(kind('{"a":1}' + F.CUT_MARKER), 'json');
});

test('epoch milliseconds get a date hint, other numbers do not', () => {
  assert.equal(F.epochHint(1796306445220), new Date(1796306445220).toISOString());
  assert.equal(F.epochHint(42), null);
  assert.equal(F.epochHint(1.5e12 + 0.5), null);
});

// ---- hostile values: the monitored JVM chooses them --------------------------------------------------------------

const timed = (label, fn, maxMs) => {
  const t0 = performance.now();
  fn();
  const ms = performance.now() - t0;
  assert.ok(ms < maxMs, label + ' took ' + Math.round(ms) + ' ms');
};

test('detection stays fast on adversarial values', () => {
  const big = 256 * 1024;
  const inputs = {
    newlines: '\n'.repeat(big),
    spacesAndNewlines: ' \n\t'.repeat(big / 3),
    exceptionDots: 'Exception.'.repeat(big / 10),
    atLines: '\tat '.repeat(big / 4),
    openBraces: '{'.repeat(big),
    openTags: '<a'.repeat(big / 2),
    quotes: '"'.repeat(big),
    equals: 'a=b, '.repeat(big / 5),
    colons: 'a: '.repeat(big / 3) + '\n',
  };
  for (const [name, s] of Object.entries(inputs)) {
    timed(name, () => { const k = F.detect(s).kind; F.format(s, k); }, 1500);
  }
});

test('deeply nested JSON and XML do not blow up when laid out', () => {
  const json = '['.repeat(20000) + ']'.repeat(20000);
  const xml = '<a>'.repeat(10000) + '</a>'.repeat(10000);
  for (const s of [json, xml]) {
    let f;
    timed('deep', () => { f = F.format(s, F.detect(s).kind); }, 1500);
    assert.ok(f === null || f.text.length <= 4 * s.length + 65536, 'output ' + (f && f.text.length));
  }
  assert.equal(F.detect(json).kind, 'json');
});

test('indentation stops growing past 32 levels, so moderately deep values are still laid out', () => {
  const s = '['.repeat(100) + ']'.repeat(100);
  const f = F.format(s, 'json');
  assert.ok(f, 'formatted');
  const widest = Math.max(...f.text.split('\n').map((l) => l.length - l.trimStart().length));
  assert.equal(widest, 64);
});

test('unbalanced text handed to the JSON layout does not throw', () => {
  assert.doesNotThrow(() => F.prettyJson(']]]]' + '['));
});
