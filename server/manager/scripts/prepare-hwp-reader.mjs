import path from 'node:path';
import { run } from './dev-runtime.mjs';

export async function prepareHwpReader({ apiRoot, python, cleanBuild = false }) {
  await run(python, [path.join(apiRoot, 'third_party/rhwp/prepare.py'), ...(cleanBuild ? ['--clean-build'] : [])]);
  console.log('[setup] rhwp HWP/HWPX reader ready (one native parser, no conversion).');
}
