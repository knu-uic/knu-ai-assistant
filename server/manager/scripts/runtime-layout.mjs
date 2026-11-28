import fs from "node:fs/promises";
import path from "node:path";

export async function copyPortableNode(sourceRoot, destination) {
  // Official Node archives use relative npm/corepack links. fs.cp's default
  // rewrites those to the temporary extraction path, which is later removed.
  await fs.cp(sourceRoot, destination, { recursive: true, verbatimSymlinks: true });
}

export async function copyApiSource(repoRoot, appRoot) {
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
        && parts[0] !== "data";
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
