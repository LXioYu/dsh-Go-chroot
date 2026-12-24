import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const base = join(resolve(process.env.DSH_PREFIX), 'node_modules/@deepseek-ai');
const load = (name, file = 'index') => import(pathToFileURL(join(base, name, 'lib', file + '.js')));
const { parseEntryYaml } = await load('cordis-plugin-include');
const { interpolate } = await load('cordis-plugin-loader');
const { dshHomePath } = await load('dsh-home-paths');
const source = await readFile(new URL('../../app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/SessionSearchGuest.kt', import.meta.url), 'utf8');
// writeFiles writes this raw constant unchanged; reject Kotlin interpolation in this extraction.
const templates = [...source.matchAll(/\bval PATCH_YAML = """([\s\S]*?)"""/gu)];
assert.equal(templates.length, 1);
assert.doesNotMatch(templates[0][1], /\$/u);
const patch = parseEntryYaml(templates[0][1]);

test('Android search overlay opens the guest DSH home sqlite on first search', { timeout: 5000 }, async (t) => {
  const previousHome = process.env.DSH_HOME;
  t.after(() => {
    if (previousHome === undefined) delete process.env.DSH_HOME;
    else process.env.DSH_HOME = previousHome;
  });
  assert.equal(patch.length, 1);
  assert.equal(patch[0].id, 'session-query-sqlite');

  process.env.DSH_HOME = '/root/.dsh';
  const guest = interpolate({ dshHomePath }, patch[0].config);
  assert.deepEqual(guest, { path: '/root/.dsh/session-search.sqlite', openAt: 'first-search' });
  t.diagnostic('guest path and first-search control passed');
});
