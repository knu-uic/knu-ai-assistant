import fs from 'node:fs/promises';
import path from 'node:path';
import { devRoot, repoRoot, run } from './dev-runtime.mjs';

const { pythonPath } = JSON.parse(await fs.readFile(path.join(devRoot, 'runtime.json'), 'utf8'));
await run(pythonPath, ['-B', '-m', 'tools.check_document_model_native', '--root', path.join(devRoot, 'document-model-smoke')],
  { cwd: path.join(repoRoot, 'server/api'), env: { ...process.env, KNU_MANAGED_MINERU_ROOT: path.join(devRoot, 'data/models/mineru') } });
