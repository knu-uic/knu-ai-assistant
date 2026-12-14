import { run } from './dev-runtime.mjs';

export async function prepareOfficeEngine({ apiRoot, javaHome, python, officeExecutable }) {
  const env = { ...process.env, OFFICE_JAVA_HOME: javaHome || process.env.OFFICE_JAVA_HOME };
  if (officeExecutable) {
    env.OFFICE_EXECUTABLE = officeExecutable;
    delete env.KNU_MANAGED_OFFICE_ROOT;
  }
  await run(python, ['-m', 'office_engine.prepare'], { cwd: apiRoot, env });
  console.log('[setup] Shared LibreOffice UNO document engine ready.');
}
