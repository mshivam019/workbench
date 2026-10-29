#!/usr/bin/env node
// Shared PC / Debian guest tooling. No global config or project files are changed.
import { spawn, spawnSync } from 'node:child_process';
import { existsSync, readFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

export const directory = dirname(fileURLToPath(import.meta.url));
export const manifest = JSON.parse(readFileSync(join(directory, 'toolchain.json'), 'utf8'));
export const tsserver = join(directory, 'node_modules/typescript/lib/tsserver.js');
export const server = join(directory, 'node_modules/typescript-language-server/lib/cli.mjs');
export const canaryPath = join(process.env.WORKBENCH_TOOLCHAIN_HOME || join(homedir(), '.local/share/workbench/toolchain'), 'bun', manifest.bunCanary.commit, `${process.platform}-${process.arch}`, 'bun');

export function requireNode() {
  if (Number(process.versions.node.split('.')[0]) < manifest.nodeMinimumMajor) {
    throw new Error(`Node.js >=${manifest.nodeMinimumMajor} is required; found ${process.versions.node}. Debian's Node 20 is supported. Bun is not the LSP host.`);
  }
}

export function command(binary, args, options = {}) {
  const result = spawnSync(binary, args, { encoding: 'utf8', ...options });
  if (result.error) throw new Error(`Cannot execute ${binary}: ${result.error.message}`);
  if (result.signal) throw new Error(`${binary} stopped by ${result.signal}`);
  return result;
}

export function requireDependencies() {
  requireNode();
  for (const [name, expected] of [['typescript', manifest.typescript], ['typescript-language-server', manifest.typescriptLanguageServer]]) {
    const metadata = join(directory, 'node_modules', name, 'package.json');
    if (!existsSync(metadata)) throw new Error(`Missing ${name}. Run: node ${join(directory, 'toolchain.mjs')} setup`);
    const actual = JSON.parse(readFileSync(metadata, 'utf8')).version;
    if (actual !== expected) throw new Error(`${name}: expected ${expected}, found ${actual}. Run shared tooling setup.`);
  }
}

export function lspConfiguration() {
  requireDependencies();
  return {
    command: process.execPath,
    args: [join(directory, 'toolchain.mjs'), 'lsp', '--stdio'],
    filetypes: ['javascript', 'javascriptreact', 'typescript', 'typescriptreact'],
    initializationOptions: {
      disableAutomaticTypingAcquisition: true,
      tsserver: { path: tsserver }
    }
  };
}

// Canary crash reporting is opt-out upstream. Keep source checks private without
// changing the user's global Bun configuration or the agent runtime.
export const bunEnvironment = () => ({ ...process.env, BUN_ENABLE_CRASH_REPORTING: '0' });

export function nativeBun(required = []) {
  const binary = process.env.WORKBENCH_BUN || (existsSync(canaryPath) ? canaryPath : 'bun');
  const revision = command(binary, ['--revision'], { env: bunEnvironment() });
  if (revision.status !== 0) throw new Error(`Cannot read Bun revision from ${binary}: ${revision.stderr}`);
  const version = revision.stdout.trim();
  if (binary === canaryPath && version !== manifest.bunCanary.revision) {
    const error = new Error(`Pinned checks runtime revision mismatch: expected ${manifest.bunCanary.revision}, found ${version}.`);
    error.exitCode = 78;
    throw error;
  }
  const parts = /^(\d+)\.(\d+)\.(\d+)/.exec(version);
  if (!parts || Number(parts[1]) < 1 || (Number(parts[1]) === 1 && Number(parts[2]) < 4) || (Number(parts[1]) === 1 && Number(parts[2]) === 4 && Number(parts[3]) < 4)) {
    throw new Error(`Bun >=${manifest.bunMinimum} is required; found ${version}.`);
  }
  const help = command(binary, ['--help'], { env: bunEnvironment() });
  if (help.status !== 0) throw new Error(`Cannot inspect Bun capabilities: ${help.stderr}`);
  const text = `${help.stdout}\n${help.stderr}`.replace(/\x1b\[[0-9;]*m/g, '');
  const capabilities = Object.fromEntries(['lint', 'fmt', 'check'].map(name => [name, new RegExp(`^\\s{2,}${name}\\s`, 'm').test(text)]));
  const missing = required.filter(name => !capabilities[name]);
  if (missing.length) {
    const explanation = missing.includes('lint') ? ` ${manifest.lintAvailability.reason} Source: ${manifest.lintAvailability.source}. An explicitly approved isolated canary is required; there is no substitute linter or success fallback.` : '';
    const error = new Error(`Native Bun capability unavailable: ${missing.join(', ')} (${version}, ${binary}).${explanation}`);
    error.exitCode = 78;
    throw error;
  }
  return { binary, revision: version, capabilities };
}

function setup() {
  requireNode();
  const pnpm = process.env.WORKBENCH_PNPM || 'pnpm';
  const version = command(pnpm, ['--version'], { cwd: directory });
  if (version.status !== 0 || version.stdout.trim() !== manifest.pnpm) {
    throw new Error(`pnpm ${manifest.pnpm} is required. Install that exact pnpm separately or select it with WORKBENCH_PNPM; setup will not replace a global package manager.`);
  }
  // Use the user's existing shared store and import method. An explicit store override
  // is invocation-local; never write ~/.config/pnpm, .npmrc, or editor configuration.
  const args = ['install', '--frozen-lockfile'];
  if (process.env.WORKBENCH_PNPM_STORE) args.push('--store-dir', resolve(process.env.WORKBENCH_PNPM_STORE));
  const result = command(pnpm, args, { cwd: directory, stdio: 'inherit' });
  if (result.status !== 0) return result.status;
  requireDependencies();
  console.log(`Shared TypeScript ${manifest.typescript} / language server ${manifest.typescriptLanguageServer} ready. Run lsp-config to obtain mergeable editor settings.`);
  return 0;
}

function launchLsp(args) {
  requireDependencies();
  // The initialize options returned by lsp-config pin TypeScript for every project.
  // No stdout logging here: stdout belongs exclusively to framed LSP messages.
  const child = spawn(process.execPath, [server, ...(!args.includes('--stdio') ? ['--stdio'] : []), ...args], { stdio: 'inherit' });
  child.on('error', error => { console.error(error.message); process.exitCode = 1; });
  child.on('exit', (code, signal) => { process.exitCode = signal ? 1 : (code ?? 1); });
  for (const signal of ['SIGINT', 'SIGTERM']) process.on(signal, () => child.kill(signal));
}

async function main() {
  requireNode();
  const [operation = 'help', ...args] = process.argv.slice(2);
  if (operation === 'setup') return setup();
  if (operation === 'lsp-config') { console.log(JSON.stringify(lspConfiguration(), null, 2)); return 0; }
  if (operation === 'lsp') { launchLsp(args); return; }
  if (operation === 'install-bun-canary') {
    if (args.length !== 1 || args[0] !== '--accept-prerelease') throw new Error('This downloads an isolated prerelease binary. Explicit approval required: install-bun-canary --accept-prerelease');
    return command('python3', [join(directory, 'install_bun.py'), '--accept-prerelease'], { stdio: 'inherit' }).status;
  }
  if (operation === 'status') {
    requireDependencies();
    console.log(JSON.stringify({ node: process.versions.node, typescript: manifest.typescript, languageServer: manifest.typescriptLanguageServer, bun: nativeBun() }, null, 2));
    return 0;
  }
  if (operation === 'bun-path') { console.log(nativeBun().binary); return 0; }
  const native = { lint: 'lint', format: 'fmt', 'format-check': 'fmt', check: 'check' };
  if (operation === 'verify') {
    if (args.length) throw new Error('verify takes no arguments; run it in the project directory. Use individual lint/format-check/check commands for native flags.');
    const { binary } = nativeBun(['lint', 'fmt', 'check']);
    for (const [name, flags] of [['lint', []], ['fmt', ['--check']], ['check', []]]) {
      const result = command(binary, [name, '--no-script', ...flags], { stdio: 'inherit', env: bunEnvironment() });
      if (result.status !== 0) return result.status;
    }
    return 0;
  }
  if (native[operation]) {
    const { binary } = nativeBun([native[operation]]);
    // Bypass project scripts deliberately while preserving cwd, bunfig/tsconfig,
    // ignores and all caller-supplied native flags. Never install another linter.
    return command(binary, [native[operation], '--no-script', ...(operation === 'format-check' ? ['--check'] : []), ...args], { stdio: 'inherit', env: bunEnvironment() }).status;
  }
  if (operation !== 'help') throw new Error(`Unknown operation: ${operation}`);
  console.log('Usage: node /path/to/tooling/toolchain.mjs setup|status|lsp-config|lsp [--stdio]|lint [native flags/paths]|format [native flags/paths]|format-check [native flags/paths]|check [native flags/paths]|verify|bun-path|install-bun-canary --accept-prerelease\nRun checks in the target project, not necessarily in tooling. setup installs only the pinned shared dependencies. Node >=20, pnpm 12.15.0; native lint requires a Bun canary. No global configuration is modified.');
  return 0;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().then(code => { if (code !== undefined) process.exitCode = code; }).catch(error => { console.error(`workbench-toolchain: ${error.message}`); process.exitCode = error.exitCode || 1; });
}
