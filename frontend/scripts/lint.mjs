import { readdir, readFile } from 'node:fs/promises';
import { spawnSync } from 'node:child_process';

for (const path of await readdir('.', { recursive: true })) {
  if (/^(dist|node_modules)\//.test(path) || !/\.(m?js|json|html|css)$/.test(path)) continue;
  const body = await readFile(path, 'utf8');
  if (/[ \t]+$/m.test(body) || !body.endsWith('\n')) throw new Error('Whitespace: ' + path);
  if (path.endsWith('.json')) JSON.parse(body);
  if (/\.m?js$/.test(path) && spawnSync(process.execPath, ['--check', path], { stdio: 'inherit' }).status !== 0) {
    process.exitCode = 1;
  }
}
