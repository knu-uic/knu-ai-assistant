import fs from 'node:fs/promises';
import path from 'node:path';
import { devRoot, repoRoot, ensureUv, exists, fingerprint, run } from './dev-runtime.mjs';

const { pythonPath } = JSON.parse(await fs.readFile(path.join(devRoot, 'runtime.json'), 'utf8'));
const uv = await ensureUv();
const environment = path.join(devRoot, 'test-envs', `hwp-${fingerprint(pythonPath).slice(0, 16)}`);
const testPython = path.join(environment, process.platform === 'win32' ? 'Scripts/python.exe' : 'bin/python');
if (!await exists(testPython)) await run(uv, ['venv', '--python', pythonPath, '--system-site-packages', environment]);
await run(uv, ['pip', 'install', '--python', testPython, 'pytest==9.1.1', '-r', path.join(repoRoot, 'server/api/requirements-test-office.txt')]);
await run('cargo', ['test', '--locked'], { cwd: path.join(repoRoot, 'server/api/third_party/rhwp') });
await run(testPython, ['-m', 'pytest', 'tests/test_rhwp_reader.py', 'tests/test_hwp_structured.py',
  'tests/test_hwp_extraction.py', 'tests/test_attachment_provenance.py', '-q'], { cwd: path.join(repoRoot, 'server/api') });
