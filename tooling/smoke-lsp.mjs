#!/usr/bin/env node
// Run explicitly on each host: node /path/to/tooling/smoke-lsp.mjs
// Exercises initialize, real TS/checked-JS diagnostics, completion, shutdown/exit.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { mkdtemp, writeFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { lspConfiguration, manifest } from './toolchain.mjs';

const timeoutMs = Number(process.env.WORKBENCH_SMOKE_TIMEOUT_MS || 60000);
const scratch = await mkdtemp(join(tmpdir(), 'workbench-lsp-'));
let child;
let stderr = '';
const pending = new Map();
const notifications = [];
const observers = new Set();
let nextId = 1;
let exit;
let timer;
let shuttingDown = false;

function send(message) {
  const body = Buffer.from(JSON.stringify({ jsonrpc: '2.0', ...message }));
  child.stdin.write(Buffer.concat([Buffer.from(`Content-Length: ${body.length}\r\n\r\n`), body]));
}
function request(method, params) {
  const id = nextId++;
  return new Promise((resolve, reject) => {
    pending.set(id, { resolve, reject });
    send({ id, method, params });
  });
}
function notify(method, params) { send({ method, params }); }
function observe(predicate) {
  const seen = notifications.find(predicate);
  if (seen) return Promise.resolve(seen);
  return new Promise(resolve => {
    const observer = message => {
      if (predicate(message)) { observers.delete(observer); resolve(message); }
    };
    observers.add(observer);
  });
}
function receive(message) {
  if (message.method && message.id !== undefined) {
    // No configuration is installed or changed. Be a minimal well-behaved client.
    const result = message.method === 'workspace/configuration' ? (message.params?.items || []).map(() => ({})) : null;
    send({ id: message.id, result });
  } else if (message.id !== undefined) {
    const promise = pending.get(message.id);
    if (!promise) return;
    pending.delete(message.id);
    if (message.error) promise.reject(new Error(JSON.stringify(message.error)));
    else promise.resolve(message.result);
  } else {
    notifications.push(message);
    for (const observer of [...observers]) observer(message);
  }
}

try {
  const config = lspConfiguration();
  await writeFile(join(scratch, 'tsconfig.json'), JSON.stringify({ compilerOptions: { target: 'ES2022', module: 'NodeNext', moduleResolution: 'NodeNext', strict: true, allowJs: true, checkJs: true, noEmit: true, types: [] }, include: ['*.ts', '*.js'] }));
  await writeFile(join(scratch, 'package.json'), '{"private":true,"type":"module"}\n');
  const samples = [
    { name: 'sample-ts.ts', languageId: 'typescript', text: 'export const bad: number = "wrong";\nexport const word = "hello";\nword.toUpperCase();\n', line: 2 },
    { name: 'sample-js.js', languageId: 'javascript', text: '/** @type {number} */\nexport const bad = "wrong";\nexport const word = "hello";\nword.toUpperCase();\n', line: 3 }
  ];
  for (const sample of samples) await writeFile(join(scratch, sample.name), sample.text);
  child = spawn(config.command, config.args, { cwd: scratch, stdio: ['pipe', 'pipe', 'pipe'] });
  exit = new Promise((resolve, reject) => {
    child.once('error', reject);
    child.once('close', (code, signal) => resolve({ code, signal }));
  });
  child.stderr.on('data', chunk => { stderr = (stderr + chunk.toString()).slice(-16384); });
  let buffer = Buffer.alloc(0);
  child.stdout.on('data', chunk => {
    buffer = Buffer.concat([buffer, chunk]);
    try {
      while (true) {
        const end = buffer.indexOf('\r\n\r\n');
        if (end < 0) return;
        const length = /^Content-Length:\s*(\d+)\s*$/im.exec(buffer.subarray(0, end).toString());
        if (!length) throw new Error('Server emitted unframed stdout');
        const size = Number(length[1]);
        if (buffer.length < end + 4 + size) return;
        const message = JSON.parse(buffer.subarray(end + 4, end + 4 + size).toString());
        buffer = buffer.subarray(end + 4 + size);
        receive(message);
      }
    } catch (error) {
      for (const item of pending.values()) item.reject(error);
      child.kill('SIGTERM');
    }
  });
  const exercise = async () => {
    const initialized = await request('initialize', {
      processId: process.pid,
      clientInfo: { name: 'workbench-shared-toolchain-smoke', version: '1' },
      rootUri: pathToFileURL(scratch).href,
      workspaceFolders: [{ uri: pathToFileURL(scratch).href, name: 'smoke' }],
      capabilities: { textDocument: { completion: { completionItem: { snippetSupport: false } }, publishDiagnostics: { relatedInformation: true } } },
      initializationOptions: config.initializationOptions
    });
    assert.ok(initialized.capabilities?.completionProvider, 'initialize must advertise completion');
    notify('initialized', {});
    const reports = [];
    for (const sample of samples) {
      const uri = pathToFileURL(join(scratch, sample.name)).href;
      const diagnostic = observe(message => message.method === 'textDocument/publishDiagnostics' && message.params.uri === uri && message.params.diagnostics.some(item => Number(item.code) === 2322));
      notify('textDocument/didOpen', { textDocument: { uri, languageId: sample.languageId, version: 1, text: sample.text } });
      const result = await diagnostic;
      const completions = await request('textDocument/completion', { textDocument: { uri }, position: { line: sample.line, character: 5 }, context: { triggerKind: 1 } });
      const items = Array.isArray(completions) ? completions : completions?.items;
      assert.ok(items?.some(item => item.label === 'toUpperCase' || item.label.startsWith('toUpperCase(')), `${sample.languageId}: missing toUpperCase completion`);
      reports.push({ language: sample.languageId, diagnostic: result.params.diagnostics.find(item => Number(item.code) === 2322), completion: 'toUpperCase' });
      notify('textDocument/didClose', { textDocument: { uri } });
    }
    shuttingDown = true;
    await request('shutdown', null);
    notify('exit', null);
    child.stdin.end();
    const stopped = await exit;
    assert.equal(stopped.code, 0, `LSP exit: ${JSON.stringify(stopped)}`);
    console.log(JSON.stringify({ ok: true, host: `${process.platform}-${process.arch}`, node: process.versions.node, typescript: manifest.typescript, languageServer: manifest.typescriptLanguageServer, initialized: true, reports }, null, 2));
  };
  await Promise.race([
    exercise(),
    new Promise((_, reject) => { timer = setTimeout(() => reject(new Error(`LSP smoke timed out after ${timeoutMs}ms`)), timeoutMs); }),
    exit.then(result => {
      if (!shuttingDown) throw new Error(`LSP exited unexpectedly: ${JSON.stringify(result)}`);
      return new Promise(() => {});
    })
  ]);
} catch (error) {
  console.error(`workbench-lsp-smoke: ${error.message}${stderr ? `\nServer stderr:\n${stderr}` : ''}`);
  process.exitCode = 1;
} finally {
  clearTimeout(timer);
  if (child && child.exitCode === null) {
    child.kill('SIGTERM');
    const force = setTimeout(() => child.kill('SIGKILL'), 2000);
    await exit.catch(() => {});
    clearTimeout(force);
  }
  await rm(scratch, { recursive: true, force: true });
}
