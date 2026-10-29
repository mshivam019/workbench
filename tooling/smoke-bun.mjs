#!/usr/bin/env node
// Explicit parent-run native good/bad fixture checks; no third-party linter.
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { command, directory, nativeBun, requireNode } from './toolchain.mjs';

requireNode();
let scratch;
try {
  // Missing native lint is an infrastructure failure, never an expected bad fixture.
  const runtime = nativeBun(['lint', 'fmt', 'check']);
  scratch = mkdtempSync(join(tmpdir(), 'workbench-bun-'));
  const fixtures = {
    good: 'export const value: number = 42;\n',
    'bad-lint': 'debugger;\nexport const value = 42;\n',
    'bad-check': 'export const value: number = "wrong";\n',
    'bad-format': 'export const value={answer:42}\n'
  };
  for (const [name, source] of Object.entries(fixtures)) {
    const folder = join(scratch, name);
    mkdirSync(folder);
    writeFileSync(join(folder, 'fixture.ts'), source);
    // Exercise --no-script: these scripts must never override native tooling.
    writeFileSync(join(folder, 'package.json'), JSON.stringify({ private: true, scripts: { lint: 'exit 99', fmt: 'exit 99', check: 'exit 99' } }));
    writeFileSync(join(folder, 'tsconfig.json'), JSON.stringify({ compilerOptions: { target: 'ES2022', module: 'ESNext', moduleResolution: 'bundler', strict: true, noEmit: true, types: [] }, files: ['fixture.ts'] }));
    writeFileSync(join(folder, 'bunfig.toml'), '[lint.rules]\n"no-debugger" = "error"\n\n[fmt]\nsemi = true\n');
  }
  const reports = [];
  function run(operation, fixture, expected, pattern, paths = ['fixture.ts']) {
    const result = command(process.execPath, [join(directory, 'toolchain.mjs'), operation, ...(operation === 'verify' ? [] : paths)], { cwd: join(scratch, fixture), timeout: 120000 });
    const output = `${result.stdout}\n${result.stderr}`;
    assert.equal(result.status, expected, `${operation}/${fixture}: expected exit ${expected}, got ${result.status}\n${output}`);
    if (pattern) assert.match(output, pattern, `${operation}/${fixture}: expected a real native diagnostic`);
    reports.push({ operation, fixture, exit: result.status, expectedFailure: expected !== 0 });
  }
  // Normalize generated metadata with this runtime's actual formatter instead
  // of pinning incidental JSON layout. Leave all source fixtures untouched.
  run('format', 'good', 0, undefined, ['package.json', 'tsconfig.json']);
  run('lint', 'good', 0);
  run('lint', 'bad-lint', 1, /no-debugger/);
  run('check', 'good', 0);
  run('check', 'bad-check', 1, /TS2322/);
  run('format-check', 'good', 0);
  run('format-check', 'bad-format', 1);
  run('format', 'bad-format', 0);
  run('format-check', 'bad-format', 0);
  const formatted = readFileSync(join(scratch, 'bad-format/fixture.ts'), 'utf8');
  run('format', 'bad-format', 0);
  assert.equal(readFileSync(join(scratch, 'bad-format/fixture.ts'), 'utf8'), formatted, 'Formatting must be idempotent');
  run('verify', 'good', 0);
  console.log(JSON.stringify({ ok: true, host: `${process.platform}-${process.arch}`, bun: runtime, reports }, null, 2));
} catch (error) {
  console.error(`workbench-bun-smoke: ${error.message}`);
  process.exitCode = error.exitCode || 1;
} finally {
  if (scratch) rmSync(scratch, { recursive: true, force: true });
}
