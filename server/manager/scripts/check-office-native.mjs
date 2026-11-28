import fs from 'node:fs/promises';
import path from 'node:path';
import { devRoot, repoRoot, ensureUv, exists, run } from './dev-runtime.mjs';

const { pythonPath, runtimeRoot } = JSON.parse(await fs.readFile(path.join(devRoot, 'runtime.json'), 'utf8'));
// Never install testing tools into a reused signed app/runtime Python.
const uv = await ensureUv();
const environment = path.join(devRoot, 'office-test-env');
const testPython = path.join(environment, process.platform === 'win32' ? 'Scripts/python.exe' : 'bin/python');
if (!await exists(testPython)) await run(uv, ['venv', '--python', pythonPath, '--system-site-packages', environment]);
await run(uv, ['pip', 'install', '--python', testPython, 'pytest==9.1.1', '-r', path.join(repoRoot, 'server/api/requirements-test-office.txt')]);
await run(testPython, ['-B', '-m', 'pytest', '-q', 'tests/test_office.py', 'tests/test_office_charts.py', 'tests/test_office_graph.py', 'tests/test_office_biff.py', 'tests/test_office_render.py', 'tests/test_excel_query.py', 'tests/test_attachment_pagination.py'], {
  cwd: path.join(repoRoot, 'server/api'),
  env: { ...process.env, KNU_OFFICE_NATIVE_TEST: '1', KNU_OFFICE_JAVA_HOME: path.join(runtimeRoot, 'java') },
});
