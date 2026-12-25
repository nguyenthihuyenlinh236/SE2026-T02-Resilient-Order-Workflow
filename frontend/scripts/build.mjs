import { cp, mkdir, rm } from 'node:fs/promises';

await rm('dist/checkout', { recursive: true, force: true });
await rm('dist/src/checkout', { recursive: true, force: true });
await mkdir('dist', { recursive: true });
for (const path of ['index.html', 'styles.css', 'src']) {
  await cp(path, 'dist/' + path, { recursive: true, filter: source => !source.endsWith('mock-view.js') });
}
