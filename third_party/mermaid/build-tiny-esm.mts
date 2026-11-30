import { build } from '../source/node_modules/esbuild/lib/main.js';
import { defaultOptions, getBuildConfig } from '../source/.esbuild/util.js';
import { packageOptions } from '../source/.build/common.js';
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';

const output = path.dirname(fileURLToPath(import.meta.url));
const source = path.resolve(output, '../source');
const hash = (value: Buffer | string) => crypto.createHash('sha256').update(value).digest('hex');
function sources() {
  const files: string[] = [];
  function walk(directory: string) {
    for (const entry of fs.readdirSync(directory, { withFileTypes: true })) {
      // Dependencies are pinned by the lockfile; docs also has a linked local cache.
      if (entry.name === 'node_modules') continue;
      const full = path.join(directory, entry.name);
      if (entry.isDirectory()) walk(full);
      else if (entry.isFile()) files.push(full);
      else throw new Error(`Unexpected source entry: ${full}`);
    }
  }
  for (const directory of ['.esbuild', '.build']) walk(path.join(source, directory));
  for (const entry of fs.readdirSync(path.join(source, 'packages'), { withFileTypes: true })) {
    if (!entry.isDirectory()) continue;
    const base = path.join(source, 'packages', entry.name);
    if (fs.existsSync(path.join(base, 'src'))) walk(path.join(base, 'src'));
    if (fs.existsSync(path.join(base, 'package.json'))) files.push(path.join(base, 'package.json'));
  }
  files.push(path.join(source, 'package.json'), path.join(source, 'pnpm-lock.yaml'));
  return files.sort().map(file => ({ path: path.relative(source, file), sha256: hash(fs.readFileSync(file)) }));
}
const before = sources();
fs.writeFileSync(path.join(output, 'source-before.json'), JSON.stringify(before, null, 2) + '\n', { flag: 'wx' });
const options = getBuildConfig({ ...defaultOptions, options: packageOptions.mermaid, format: 'esm', minify: true, includeLargeFeatures: false, metafile: true, sourcemap: false });
options.outdir = path.join(output, 'runtime');
const result = await build(options);
fs.writeFileSync(path.join(output, 'metafile.json'), JSON.stringify(result.metafile, null, 2) + '\n', { flag: 'wx' });
const after = sources();
const record = { sourceFiles: before.length, sourceBeforeSha256: hash(JSON.stringify(before)), sourceAfterSha256: hash(JSON.stringify(after)), outputDirectory: options.outdir, errors: result.errors, warnings: result.warnings };
fs.writeFileSync(path.join(output, 'build-result.json'), JSON.stringify(record, null, 2) + '\n', { flag: 'wx' });
if (JSON.stringify(before) !== JSON.stringify(after)) throw new Error('Mermaid source changed during candidate build');
console.log(JSON.stringify(record));
