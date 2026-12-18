// Offline check of pairwise distances in llm_check sample histograms.
// No bundled data, credentials, packages or network access required.
import { readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import assert from 'node:assert/strict';

const dir = process.argv[2] ?? fileURLToPath(
  new URL('../../../RouteLens-references/llm_check/refs/samples/', import.meta.url)
);
const sum = values => values.reduce((a, b) => a + b, 0);
function distance(a, b) {
  const n = sum(Object.values(a)), m = sum(Object.values(b));
  assert(n > 0 && m > 0);
  let d = 0;
  for (const key of new Set([...Object.keys(a), ...Object.keys(b)])) {
    const p = (a[key] ?? 0) / n, q = (b[key] ?? 0) / m;
    const mid = (p + q) / 2;
    if (p) d += p * Math.log2(p / mid) / 2;
    if (q) d += q * Math.log2(q / mid) / 2;
  }
  return d;
}
assert.equal(distance({a:1},{b:1}), 1);
assert.equal(distance({a:1,b:2},{a:2,b:4}), 0);
const samples = readdirSync(dir).filter(f => f.endsWith('.json')).sort().map(f => {
  const {distributions, base_url} = JSON.parse(readFileSync(join(dir, f), 'utf8'));
  return {name: f.slice(0,-5), distributions, host: new URL(base_url).hostname};
});
assert(samples.length >= 2);
const rows = [];
for (const [i, a] of samples.entries()) {
  for (const b of samples.slice(i+1)) {
    const keys = Object.keys(a.distributions).filter(k => b.distributions[k]);
    assert(keys.length > 0);
    const mean = sum(keys.map(k => distance(a.distributions[k], b.distributions[k]))) / keys.length;
    rows.push({a:a.name,b:b.name,n:keys.length,jsd:mean.toFixed(4),
      label:mean <= 0.25 ? 'MATCH' : mean <= 0.35 ? 'UNCERTAIN' : 'MISMATCH'});
  }
}
console.log('Hosts:', [...new Set(samples.map(s => s.host))]);
console.table(rows.sort((a,b) => a.jsd - b.jsd));
