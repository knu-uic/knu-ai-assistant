import { run } from './dev-runtime.mjs';

export async function prepareOfficeEngine({ apiRoot, javaHome, python }) {
  await run(python, ['-m', 'office_engine.prepare'], { cwd: apiRoot,
    env: { ...process.env, OFFICE_JAVA_HOME: javaHome || process.env.OFFICE_JAVA_HOME } });
  console.log('[setup] Shared LibreOffice UNO document engine ready.');
}
