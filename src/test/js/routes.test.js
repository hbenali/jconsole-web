'use strict';
// Unit tests for src/main/resources/web/routes.js: `node --test src/test/js`
const test = require('node:test');
const assert = require('node:assert/strict');
const R = require('../../main/resources/web/routes.js');

test('a JVM alone is its Overview, and links made before routes still work', () => {
  assert.deepEqual(R.parse('#self'), { vm: 'self', tab: null, item: null });
  assert.equal(R.format({ vm: 'self', tab: 'overview' }), '#self');
  assert.equal(R.format({ vm: 't0' }), '#t0');
});

test('a tab and its item round-trip', () => {
  for (const r of [
    { vm: 'pid42', tab: 'memory', item: null },
    { vm: 'self', tab: 'threads', item: 17 },
    { vm: 'c3', tab: 'mbeans', item: 'java.lang:type=GarbageCollector,name=G1 Young Generation' },
    { vm: 'self', tab: 'mbeans', item: 'app:type=Cache,path="/a/b",name=x#y%z' },
    { vm: 'self', tab: 'dashboard', item: null },
  ]) {
    const h = R.format(r);
    assert.deepEqual(R.parse(h), r, h);
  }
});

test('routes stay readable', () => {
  assert.equal(R.format({ vm: 'self', tab: 'mbeans', item: 'java.lang:type=Memory' }), '#self/mbeans/java.lang:type=Memory');
  assert.equal(R.format({ vm: 'self', tab: 'mbeans', item: 'a:b=c d' }), '#self/mbeans/a:b=c%20d');
});

test('the All JVMs tab needs no JVM', () => {
  assert.equal(R.format({ vm: null, tab: 'dashboard' }), '#/dashboard');
  assert.deepEqual(R.parse('#/dashboard'), { vm: null, tab: 'dashboard', item: null });
  assert.equal(R.format({ vm: null, tab: 'memory' }), '');
});

test('what is not a route is ignored, never thrown on', () => {
  assert.deepEqual(R.parse(''), { vm: null, tab: null, item: null });
  assert.deepEqual(R.parse('#'), { vm: null, tab: null, item: null });
  assert.deepEqual(R.parse('#token=abc'), { vm: null, tab: null, item: null }, 'a sign-in link is not a JVM');
  assert.deepEqual(R.parse('#%E0%A4%A'), { vm: null, tab: null, item: null }, 'malformed percent-encoding');
  assert.deepEqual(R.parse('#self/nope/x'), { vm: 'self', tab: null, item: null });
  assert.deepEqual(R.parse('#self/threads/abc'), { vm: 'self', tab: 'threads', item: null });
  assert.deepEqual(R.parse('#self/threads/1e3'), { vm: 'self', tab: 'threads', item: null });
  assert.deepEqual(R.parse('#self/memory/x'), { vm: 'self', tab: 'memory', item: null }, 'only MBeans and threads have items');
  assert.deepEqual(R.parse('#self/mbeans/%'), { vm: 'self', tab: 'mbeans', item: null });
  assert.deepEqual(R.parse('#' + 'a'.repeat(R.MAX_LENGTH + 1)), { vm: null, tab: null, item: null });
  assert.deepEqual(R.parse(null), { vm: null, tab: null, item: null });
});

test('an unknown tab is formatted as the Overview, and items only where they belong', () => {
  assert.equal(R.format({ vm: 'self', tab: '../x' }), '#self');
  assert.equal(R.format({ vm: 'self', tab: 'memory', item: 'x' }), '#self/memory');
  assert.equal(R.format({ vm: 'a/b', tab: 'memory' }), '#a%2Fb/memory');
  assert.deepEqual(R.parse('#a%2Fb/memory'), { vm: 'a/b', tab: 'memory', item: null });
});
