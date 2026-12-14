import fs from "node:fs/promises";
import path from "node:path";

const bundledMineruWeights = path.join("parsers", "models", "mineru");

export async function copyPortableNode(sourceRoot, destination) {
  // Official Node archives use relative npm/corepack links. fs.cp's default
  // rewrites those to the temporary extraction path, which is later removed.
  await fs.cp(sourceRoot, destination, { recursive: true, verbatimSymlinks: true });
}

const compiledCoreSources = new Set([
  "embedding/mlx_bge.py", "retrieval/mlx_reranker.py",
  "retrieval/_vendor/bge_mlx.py", "retrieval/diversity.py",
  "tools/evaluate_keyword_policy.py",
]);

const requiredCoreFiles = new Set([
  "ai_core.bin", "libpython3.12.dylib", "libmlx.dylib", "mlx.metallib",
  "mlx/core.so", "tokenizers/tokenizers.so", "_cffi_backend.so",
  "cryptography/hazmat/bindings/_rust.so", "licenses/component-inventory.json",
]);

export async function stagePrivateAICore(source, destination) {
  const entries = await fs.readdir(source, { recursive: true, withFileTypes: true });
  const files = new Set();
  for (const entry of entries) {
    if (entry.isDirectory()) continue;
    const relative = path.relative(source, path.join(entry.parentPath, entry.name)).split(path.sep).join("/");
    const notice = relative.startsWith("licenses/") &&
      (/\.(txt|json|rst|md)$/i.test(entry.name) || /^(LICENSE|NOTICE|COPYING)(\.(APACHE|BSD))?$/.test(entry.name));
    if (!entry.isFile() || (!requiredCoreFiles.has(relative) && !notice)) {
      throw new Error("Private AI Core contains an unexpected file.");
    }
    files.add(relative);
  }
  for (const file of requiredCoreFiles) {
    if (!files.has(file)) throw new Error("Private AI Core is missing " + file);
  }
  const inventory = JSON.parse(await fs.readFile(path.join(source, "licenses/component-inventory.json"), "utf8"));
  if (!Array.isArray(inventory.component_notice_gaps) || inventory.component_notice_gaps.length) {
    throw new Error("Private AI Core dependency notices are incomplete.");
  }
  await fs.cp(source, destination, { recursive: true, errorOnExist: true, force: false });
}

export async function copyApiSource(repoRoot, appRoot, { compiledCore = false } = {}) {
  const sourceRoot = path.join(repoRoot, "server/api");
  // Never copy all of server/: it contains this manager's staging directory.
  await fs.access(path.join(sourceRoot, "api/main.py"));
  await fs.cp(sourceRoot, path.join(appRoot, "server/api"), {
    recursive: true,
    filter(source) {
      const parts = path.relative(sourceRoot, source).split(path.sep);
      return !parts.some(part => ["__pycache__", ".pycache", ".pytest_cache", ".secrets", ".env"].includes(part))
        && !(parts[0] === "third_party" && parts[1] === "rhwp" &&
          (parts[2] === "target" || (parts[2] === "build" && parts[3] === "upstream")))
        && !(parts[0] === "third_party" && parts[1] === "hwp2hwpx")
        && parts.slice(0, 3).join(path.sep) !== bundledMineruWeights
        && parts[0] !== "data"
        && !(compiledCore && (parts[0] === "tests" || compiledCoreSources.has(parts.join("/"))));
    },
  });
  // Tiny layout fixtures may omit the optional manager; release builds must
  // include the setup worker next to the already packaged Node runtime.
  if (await fs.stat(path.join(repoRoot,"server/manager/package.json")).catch(()=>null)) {
    await fs.mkdir(path.join(appRoot,"server/api/shared/model_providers"),{recursive:true});
    for(const name of ["runtime.mjs","installation.mjs"])
      await fs.copyFile(path.join(repoRoot,"server/manager/shared/model-providers",name),path.join(appRoot,"server/api/shared/model_providers",name));
  }
}
