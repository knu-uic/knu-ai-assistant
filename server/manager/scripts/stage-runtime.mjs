import fs from "node:fs/promises";
import path from "node:path";
import process from "node:process";
import { spawn } from "node:child_process";
import { fileURLToPath } from "node:url";
import { copyApiSource } from "./runtime-layout.mjs";
import { prepareCaddy, CADDY_VERSION } from "./prepare-caddy.mjs";
import { prepareHwpReader } from "./prepare-hwp-reader.mjs";
import { prepareOfficeEngine } from "./prepare-office-engine.mjs";
import { prepareDocumentModel } from "./prepare-document-model.mjs";

const managerRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const repoRoot = path.resolve(managerRoot, "../..");
const stageRoot = path.join(managerRoot, "runtime");
const appRoot = path.join(stageRoot, "knu");
const pythonBuildRoot = path.join(stageRoot, ".python-build");
const browserRoot = path.join(appRoot, ".playwright");
const nodeRoot = path.join(stageRoot, "node");
const uv = process.env.KNU_MANAGER_UV || (process.platform === "win32" ? "uv.exe" : "uv");

for (const variable of ["KNU_POSTGRES_RUNTIME", "KNU_REDIS_RUNTIME", "KNU_JAVA_RUNTIME", "KNU_NODE_RUNTIME"]) {
  if (!process.env[variable]) throw new Error(`${variable} is required for a standalone release.`);
}
if (!(process.env.KNU_BUILD_JAVA_HOME || process.env.JAVA_HOME)) {
  throw new Error("KNU_BUILD_JAVA_HOME or JAVA_HOME must point to a JDK 21 installation.");
}
await validateRuntimeInput("postgres", "KNU_POSTGRES_RUNTIME", postgresChecks());
await validateRuntimeInput("redis", "KNU_REDIS_RUNTIME", [binary("bin/redis-server")]);
await validateRuntimeInput("java", "KNU_JAVA_RUNTIME", [binary("bin/java")]);
await validateRuntimeInput("node", "KNU_NODE_RUNTIME", [binary("bin/node"), "LICENSE"]);
const nodeVersion = (await capture(path.join(process.env.KNU_NODE_RUNTIME, binary("bin/node")), ["--version"], repoRoot)).trim();
if (Number(nodeVersion.replace(/^v/, "").split(".")[0]) < 22) throw new Error("Node.js 22+ is required for context management.");

await fs.rm(stageRoot, { recursive: true, force: true });
await fs.mkdir(appRoot, { recursive: true });
await fs.writeFile(path.join(stageRoot, ".gitkeep"), "Standalone runtime is staged here before release bundling.\n");

await copyApiSource(repoRoot, appRoot);
await prepareCaddy({ destination: path.join(stageRoot, "caddy"), cacheRoot: path.join(managerRoot, ".dev/caddy-cache") });
if (process.platform === "darwin") {
  // The server and Playwright only need the Node executable and its notices.
  await fs.mkdir(path.join(nodeRoot, "bin"), { recursive: true });
  for (const file of ["bin/node", "LICENSE"]) {
    await fs.copyFile(path.join(process.env.KNU_NODE_RUNTIME, file), path.join(nodeRoot, file));
  }
} else {
  await stageNativeRuntime("node", "KNU_NODE_RUNTIME", [binary("bin/node"), "LICENSE"]);
}

const packagedPython = await stagePortablePython();
const documentRuntime=path.join(appRoot,'server/api/parsers/mineru_runtime.py');
const documentModel=await prepareDocumentModel({python:packagedPython,runtime:documentRuntime,modelRoot:path.join(path.dirname(documentRuntime),'models/mineru')});
await stageNativeRuntime("postgres", "KNU_POSTGRES_RUNTIME", postgresChecks());
await stageNativeRuntime("redis", "KNU_REDIS_RUNTIME", [binary("bin/redis-server")]);
await stageNativeRuntime("java", "KNU_JAVA_RUNTIME", [binary("bin/java")]);
await archiveJavaLegalNotices();
await prepareHwpReader({ apiRoot: path.join(appRoot, "server/api"), python: packagedPython, cleanBuild: true });
await prepareOfficeEngine({ apiRoot: path.join(appRoot, "server/api"), javaHome: process.env.KNU_BUILD_JAVA_HOME || process.env.JAVA_HOME, python: packagedPython });

await fs.writeFile(
  path.join(stageRoot, "runtime-manifest.json"),
  `${JSON.stringify({
    schemaVersion: 1,
    platform: process.platform,
    arch: process.arch,
    python: "3.12",
    required: ["python", "postgresql-16", "pgvector", "pg_trgm", "redis", "node-agent-runtime", "rhwp-reader", "java", "office-engine", "caddy", "mineru-pro"],
    externalRequirements: ["LibreOffice with Java UNO library"],
    node: nodeVersion,
    caddy: CADDY_VERSION,
    documentModel:{...documentModel,path:path.relative(stageRoot,documentModel.path).split(path.sep).join('/')},
  }, null, 2)}\n`,
);

console.log(`[knu-manager] staged standalone runtime at ${stageRoot}`);

async function stagePortablePython() {
  const uvEnv = {
    ...process.env,
    UV_PYTHON_INSTALL_DIR: pythonBuildRoot,
    PLAYWRIGHT_BROWSERS_PATH: browserRoot,
  };
  if (process.platform === "darwin") uvEnv.PLAYWRIGHT_NODEJS_PATH = path.join(nodeRoot, "bin/node");
  await run(uv, ["python", "install", "3.12", "--install-dir", pythonBuildRoot, "--force"], repoRoot, uvEnv);
  const python = (await capture(uv, ["python", "find", "3.12", "--managed-python"], repoRoot, uvEnv)).trim();
  if (!path.isAbsolute(python)) throw new Error(`uv returned a non-absolute Python path: ${python}`);
  const appleSilicon = process.platform === "darwin" && /^(arm64|aarch64)$/.test(
    (await capture(python, ["-c", "import platform; print(platform.machine())"], repoRoot, uvEnv)).trim()
  );
  await run(uv, [
    "pip", "install", "--index-strategy", "unsafe-best-match", "--python", python, "--system", "--break-system-packages",
    "--requirements", path.join(repoRoot, "server/api/requirements.txt"),
  ], repoRoot, uvEnv);
  if (appleSilicon) {
    // MinerU uses image inference only. OpenCV is used by the continuation unit
    // tests, outside the current PDF and image extraction entry points.
    await run(uv, [
      "pip", "uninstall", "--python", python, "--system", "--break-system-packages",
      "datasets", "pyarrow", "pandas", "scipy", "mlx-audio", "miniaudio", "sounddevice",
      "opencv-python", "opencv-python-headless",
    ], repoRoot, uvEnv);
  }
  await run(python, ["-m", "playwright", "install", "chromium"], repoRoot, uvEnv);
  if (process.platform === "darwin") {
    await run(python, [
      "-c", "from pathlib import Path; import playwright; (Path(playwright.__file__).parent / 'driver' / 'node').unlink(missing_ok=True)",
    ], repoRoot, uvEnv);
    await run(python, ["-m", "playwright", "--version"], repoRoot, uvEnv);
  }

  const distribution = process.platform === "win32"
    ? path.dirname(python)
    : path.dirname(path.dirname(python));
  const portable = path.join(appRoot, ".knu-runtime");
  await fs.cp(distribution, portable, { recursive: true, dereference: true });
  const packagedPython = process.platform === "win32"
    ? path.join(portable, "python.exe")
    : path.join(portable, "bin/python");
  if (process.platform !== "win32") await fs.chmod(packagedPython, 0o755);
  await run(packagedPython, [
    "-c",
    "import arq, fastapi, mineru_vl_utils, pgvector, playwright, psycopg, pymupdf, pymupdf4llm, uvicorn; print('KNU Python runtime ready')",
  ], appRoot, { ...process.env, PLAYWRIGHT_BROWSERS_PATH: browserRoot });
  await run(packagedPython, ["-B", "-c", "from retrieval.local_reranker import check_runtime; print(check_runtime())"], path.join(appRoot,"server/api"));
  // Pinned document model weights are staged beside their runtime before signing.
  await fs.rm(pythonBuildRoot, { recursive: true, force: true });
  return packagedPython;
}

async function stageNativeRuntime(name, envName, checks) {
  const absolute = path.resolve(process.env[envName]);
  await validateRuntimeInput(name, envName, checks);
  await fs.cp(absolute, path.join(stageRoot, name), { recursive: true, dereference: true });
}

async function archiveJavaLegalNotices() {
  const javaRoot = path.join(stageRoot, "java");
  const legalRoot = path.join(javaRoot, "legal");
  try {
    await fs.access(legalRoot);
  } catch {
    return;
  }

  // jlink repeats common notices through module-level links. Tauri's resource
  // walker can fail on that tree on macOS, so retain every notice in one
  // portable archive instead of exposing the link-heavy directory to it.
  const archive = path.join(javaRoot, "legal-notices.tar.gz");
  await run("tar", ["-czf", archive, "-C", javaRoot, "legal"], managerRoot);
  await fs.rm(legalRoot, { recursive: true, force: true });
}

async function validateRuntimeInput(name, envName, checks) {
  const source = process.env[envName];
  if (!source) throw new Error(`${envName} is required for the ${name} runtime.`);
  const absolute = path.resolve(source);
  for (const check of checks) {
    const candidates = Array.isArray(check) ? check : [check];
    let found = false;
    for (const candidate of candidates) {
      try {
        await fs.access(path.join(absolute, candidate));
        found = true;
        break;
      } catch {}
    }
    if (!found) throw new Error(`${envName} is incomplete; missing one of: ${candidates.join(", ")}`);
  }
}

function postgresChecks() {
  const vectorLibrary = process.platform === "win32"
    ? ["lib/vector.dll", "lib/postgresql/vector.dll"]
    : process.platform === "darwin"
      ? ["lib/postgresql/vector.dylib", "lib/vector.dylib"]
      : ["lib/postgresql/vector.so", "lib/vector.so"];
  const trigramLibrary = process.platform === "win32"
    ? ["lib/pg_trgm.dll", "lib/postgresql/pg_trgm.dll"]
    : process.platform === "darwin"
      ? ["lib/postgresql/pg_trgm.dylib", "lib/pg_trgm.dylib"]
      : ["lib/postgresql/pg_trgm.so", "lib/pg_trgm.so"];
  return [
    binary("bin/postgres"),
    binary("bin/initdb"),
    binary("bin/createdb"),
    binary("bin/psql"),
    binary("bin/pg_dump"),
    ["share/postgresql/extension/vector.control", "share/extension/vector.control"],
    ["share/postgresql/extension/pg_trgm.control", "share/extension/pg_trgm.control"],
    vectorLibrary,
    trigramLibrary,
  ];
}

function binary(value) {
  return process.platform === "win32" ? `${value}.exe` : value;
}

function run(command, args, cwd, env = process.env) {
  return new Promise((resolve, reject) => {
    const child = spawn(command, args, { cwd, env, stdio: "inherit" });
    child.on("error", reject);
    child.on("exit", code => code === 0 ? resolve() : reject(new Error(`${command} exited with ${code}`)));
  });
}

function capture(command, args, cwd, env = process.env) {
  return new Promise((resolve, reject) => {
    const child = spawn(command, args, { cwd, env, stdio: ["ignore", "pipe", "inherit"] });
    let output = "";
    child.stdout.setEncoding("utf8");
    child.stdout.on("data", chunk => { output += chunk; });
    child.on("error", reject);
    child.on("exit", code => code === 0 ? resolve(output) : reject(new Error(`${command} exited with ${code}`)));
  });
}
