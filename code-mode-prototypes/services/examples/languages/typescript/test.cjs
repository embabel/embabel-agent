'use strict'
const assert = require('node:assert/strict')
const { spawnSync } = require('node:child_process')
const { check } = require('./check.cjs')
const declarations = [
  'type Input = {};',
  'type Report = { rows: { customer: string, score: number, route: string }[] };',
  'type Spending = { id: string, cents: number };',
  'declare const accounts: { history(): Spending[] };',
  'declare const care: { blocked(): string[] };',
  'declare const reports: { sql(statement: string, region: string, minimum: number): Spending[] };',
].join('\n')
const valid = 'return {rows: []};'
let count = 0
function accepts(label, source) {
  const out = check({ declarations, source })
  assert.equal(out.ok, true)
  assert.match(out.js, /^"use strict";\nfunction main\(input\) \{/)
  assert.doesNotMatch(out.js, /: (Report|Input|Spending)|\bdeclare\b|\bexports\b|\bimport\b/)
  count++
  console.log('PASS', label)
}
function rejects(label, source, message, position) {
  const result = check({ declarations, source })
  assert.equal(result.ok, false, label)
  assert.match(result.error, message, label)
  assert.equal(result.js, undefined, label)
  assert.ok(result.error.length <= 480, label)
  if (position) assert.deepEqual([result.line, result.column], position, label)
  count++
  console.log('PASS', label)
}
accepts('empty rows', 'const rows: Report["rows"] = []; return {rows};')
accepts('typed service and ES2020 collections', `
  const blocked = new Set(care.blocked());
  const data: Spending[] = accounts.history();
  const rows = data.filter(h => !blocked.has(h.id)).map(h => ({ customer: h.id, score: Math.floor(h.cents), route: 'A' }));
  return { rows };
`)
accepts('typed query and nested body', `
  const project = (r: Spending) => ({customer:r.id, score:r.cents, route:'A'});
  if (!input) { return {rows: []}; }
  return {rows: reports.sql("WITH x AS (SELECT 42)", "west", 600).map(project)};
`)
accepts('string with delimiter', 'const x = "}"; ' + valid)
rejects('missing return', '', /TS2355/)
rejects('wrong return', 'return {rows: 12};', /TS2322/)
rejects('unknown service', 'inventory.fetch(); ' + valid, /TS2304/)
rejects('method typo', 'accounts.his(); ' + valid, /TS2339/)
rejects('typed parameters', 'reports.sql("SELECT", "west", "oops"); ' + valid, /TS2345/)
rejects('strict null', 'return {rows: null};', /TS2322/)
rejects('wrong field', 'accounts.history()[0].bad; ' + valid, /TS2339/)
rejects('untyped parameter', 'const f = x => x; ' + valid, /TS7006/)
rejects('DOM globals absent', 'document.body; ' + valid, /TS2584|TS2304/)
rejects('Node globals absent', 'process.cwd(); ' + valid, /TS2580|TS2591|TS2304/)
rejects('newer builtins absent', 'Object.groupBy([], x => x); ' + valid, /TS2550|TS2339/)
rejects('dynamic import', 'import("node:fs"); ' + valid, /imports/)
rejects('type import', 'type T = import("api"); ' + valid, /imports/)
rejects('static import', 'import { x } from "x"; ' + valid, /imports/)
rejects('suppress diagnostics', '// @ts-ignore\nreturn null;', /directives/)
rejects('escape into another function', 'return {rows: []}; } function extra(){', /only a function body/)
rejects('escape into block', 'return {rows: []}; } {', /only a function body/)
rejects('escape into trailing comment', 'return {rows: []}; } /*', /only a function body|TS1010/)
rejects('unclosed expression', 'return {rows: ([]};', /TS1005|only a function body/)
rejects('unclosed block', 'if (true) { return {rows: []};', /TS1005|only a function body/)
rejects('await', 'return await Promise.resolve({rows:[]});', /TS1308/)
rejects('duplicate main', '\n  function main(input: Input): Report { return { rows: [] }; }', /Remove the main wrapper/, [2, 3])
rejects('duplicate arrow main', 'const main = () => ({ rows: [] })', /Remove the main wrapper/, [1, 1])
rejects('return at end of source', 'const x=42;', /TS2355: Return a Report/, [1, 12])
rejects('syntax error in body', '\n  return {rows: ([]};', /TS1005/, [2, 20])
rejects('method error after CRLF', 'const rows = [];\r\n  accounts.bad();\nreturn {rows: []};', /TS2339/, [2, 12])
rejects('type error after CRLF', 'const rows = 2;\r\n  return {rows};', /TS2322/, [2, 11])
rejects('UTF-16 columns', 'const value = "😀"; return bad();', /TS2304/, [1, 28])
rejects('missing required argument', 'reports.sql("SELECT", "west"); ' + valid, /TS2554/)
rejects('disable checks', '// @ts-nocheck\n' + valid, /directives/, [1, 1])
rejects('expect error', '// @ts-expect-error\nreturn 42;', /directives/, [1, 1])
rejects('workspace path reference', '/// <reference path="local.ts" />\n' + valid, /directives/)
rejects('workspace types reference', '/// <reference types="workspace" />\n' + valid, /directives/)
rejects('DOM lib directive', '/// <reference lib="dom" />\n' + valid, /directives/)
rejects('export modifier', 'export const x = 42; ' + valid, /imports/)
rejects('oversize Unicode source', '// ' + 'é'.repeat(8192), /16 KiB/)
accepts('string containing a directive', 'const text = "// @ts-ignore"; ' + valid)
accepts('compiler never evaluates service code', 'const f = () => { throw Error("must not execute") }; f(); ' + valid)

for (const name of ['parseInt', 'globalThis', 'main']) {
  const result = check({ declarations: declarations + '\ndeclare const ' + name + ': {};', source: valid })
  assert.match(result.error, /Invalid application declarations/)
  assert.equal(result.line, undefined)
  count++
  console.log('PASS declaration conflict with', name)
}

function cli(input) {
  const p = spawnSync(process.execPath, [require.resolve('./check.cjs')], {
    input, encoding: 'utf8', timeout: 10000,
  })
  assert.equal(p.status, 0, p.stderr)
  assert.equal(p.stderr, '')
  assert.equal(p.stdout.trim().split('\n').length, 1)
  count++
  return JSON.parse(p.stdout)
}
const err = cli(JSON.stringify({ declarations, source: '\nreturn nope();' }))
assert.match(err.error, /TS2304/)
assert.equal(err.ok, false)
assert.deepEqual([err.line, err.column], [2, 8])
assert.match(cli(JSON.stringify({ declarations, source: valid })).js, /function main\(input\)/)
assert.equal(cli('{').unavailable, true)
assert.equal(cli(' '.repeat(512 * 1024 + 1)).ok, false)
assert.match(cli(JSON.stringify({ declarations: 'x'.repeat(65537), source: valid })).error, /64 KiB/)
console.log('PASS stdio diagnostics, output and input bounds')
console.log('total passed', count)
