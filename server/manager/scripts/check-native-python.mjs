import fs from 'node:fs/promises';
import path from 'node:path';
import { devRoot, repoRoot, run } from './dev-runtime.mjs';

const { pythonPath } = JSON.parse(await fs.readFile(path.join(devRoot, 'runtime.json'), 'utf8'));

await run(pythonPath, ['-B', '-c', 'from parsers import mineru_runtime; assert mineru_runtime.supported(); print("MinerU native runtime dependencies ready")'],
  { cwd: path.join(repoRoot, 'server/api') });
