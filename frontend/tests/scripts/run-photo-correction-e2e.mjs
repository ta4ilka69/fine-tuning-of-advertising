import { spawnSync } from 'node:child_process';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { createServer } from 'node:net';
import { tmpdir } from 'node:os';
import { basename, dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

if (Number(process.versions.node.split('.')[0]) !== 24) {
  throw new Error(`Node.js 24 is required; found ${process.version}.`);
}

const frontend = resolve(dirname(fileURLToPath(import.meta.url)), '../..');
const composeFile = resolve(frontend, 'tests/e2e/photo-correction.compose.yml');
const project = `photo-correction-e2e-${crypto.randomUUID().replaceAll('-', '').slice(0, 12)}`;
const port = 18088;

async function assertPortFree(portNumber) {
  const server = createServer();
  await new Promise((resolveListen, reject) => {
    server.once('error', reject);
    server.listen(portNumber, '127.0.0.1', resolveListen);
  });
  await new Promise((resolveClose, reject) => server.close((error) => error ? reject(error) : resolveClose()));
}

function run(command, args, options = {}) {
  const result = spawnSync(command, args, { stdio: 'inherit', ...options });
  if (result.error) throw result.error;
  return result.status ?? 1;
}

const temporaryDirectory = await mkdtemp(resolve(tmpdir(), `${project}-`));
const emptyEnvFile = resolve(temporaryDirectory, 'compose.env');
await writeFile(emptyEnvFile, '', 'utf8');
const composePrefix = ['compose', '--env-file', emptyEnvFile, '--project-name', project, '--file', composeFile];
let stackStarted = false;
let exitCode = 1;

try {
  await assertPortFree(port);
  if (run('docker', [...composePrefix, 'config', '--quiet']) !== 0) throw new Error('Docker Compose configuration is invalid.');
  stackStarted = true;
  if (run('docker', [...composePrefix, 'up', '--build', '--detach', '--wait']) !== 0) {
    throw new Error('The isolated Spring and PostgreSQL stack did not become healthy.');
  }
  const playwrightCli = fileURLToPath(import.meta.resolve('@playwright/test/cli'));
  exitCode = run(process.execPath, [playwrightCli, 'test', '--config', 'playwright.photo-correction.config.ts'], {
    cwd: frontend,
    env: { ...process.env, E2E_BASE_URL: `http://127.0.0.1:${port}` },
  });
} catch (error) {
  console.error(error);
} finally {
  if (stackStarted && run('docker', [...composePrefix, 'down', '--volumes', '--remove-orphans']) !== 0) exitCode = 1;
  const resolvedTemporaryDirectory = resolve(temporaryDirectory);
  if (dirname(resolvedTemporaryDirectory) !== resolve(tmpdir())
    || !basename(resolvedTemporaryDirectory).startsWith(`${project}-`)) {
    throw new Error('Refusing to remove a temporary directory outside this isolated test run.');
  }
  await rm(temporaryDirectory, { recursive: true, force: true });
}

process.exitCode = exitCode;
