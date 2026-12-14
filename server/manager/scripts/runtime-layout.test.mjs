import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { copyApiSource, copyPortableNode, stagePrivateAICore } from "./runtime-layout.mjs";

test("portable Node symlinks survive removal of the extraction directory", async () => {
  const temporary = await fs.mkdtemp(path.join(os.tmpdir(), "knu-node-links-"));
  try {
    const source = path.join(temporary, "extracted-node");
    const destination = path.join(temporary, "portable-node");
    await fs.mkdir(path.join(source, "bin"), { recursive: true });
    await fs.mkdir(path.join(source, "lib/node_modules/npm/bin"), { recursive: true });
    await fs.writeFile(path.join(source, "bin/node"), "test binary");
    await fs.writeFile(path.join(source, "lib/node_modules/npm/bin/npm-cli.js"), "// npm");
    await fs.symlink("../lib/node_modules/npm/bin/npm-cli.js", path.join(source, "bin/npm"));
    await copyPortableNode(source, destination);
    await fs.rm(source, { recursive: true });
    assert.equal(path.normalize(await fs.readlink(path.join(destination, "bin/npm"))),
      path.normalize("../lib/node_modules/npm/bin/npm-cli.js"));
    assert.equal(await fs.readFile(path.join(destination, "bin/npm"), "utf8"), "// npm");
    assert.equal(await fs.readFile(path.join(destination, "bin/node"), "utf8"), "test binary");
  } finally {
    await fs.rm(temporary, { recursive: true, force: true });
  }
});

test("stage only server/api, preserving code but excluding credentials, data and the manager", async () => {
  const temporary = await fs.mkdtemp(path.join(os.tmpdir(), "knu-layout-test-"));
  try {
    const repoRoot = path.join(temporary, "repo");
    // Intentionally stage inside the manager, as the real build does.
    const appRoot = path.join(repoRoot, "server/manager/runtime/knu");
    const files = {
      "server/api/api/main.py": "# API entry",
      "server/api/parsers/mineru_model_manifest.json": "download manifest",
      "server/api/parsers/models/mineru/cached-revision/model.safetensors": "cached weights",
      "server/api/database.py": "# legitimate source, not the data directory",
      "server/api/retrieval/diversity.py": "# development ranking policy",
      "server/api/retrieval/mlx_reranker.py": "# development reranker",
      "server/api/shared/agent_runtime/worker.mjs": "// bridge",
      "server/api/third_party/rhwp/build/knu-hwp-reader": "native reader",
      "server/api/third_party/rhwp/build/upstream/src/lib.rs": "build source",
      "server/api/third_party/rhwp/target/cache": "build cache",
      "server/api/third_party/hwp2hwpx/build/old.jar": "obsolete converter",
      "server/api/.env.example": "# public configuration template",
      "server/api/.env": "TEST_SECRET=not-a-real-secret",
      "server/api/data/private.json": "{}",
      "server/api/.secrets/private.json": "{}",
      "server/api/api/__pycache__/main.pyc": "cache",
      "server/api/.pycache/python/example.pyc": "portable bytecode cache",
      "server/api/.pytest_cache/state": "cache",
      "server/manager/package.json": "{}",
      "server/manager/shared/model-providers/runtime.mjs": "// standalone model setup",
      "server/manager/shared/model-providers/installation.mjs": "// automatic installation",
      "client/web/package.json": "{}",
    };
    for (const [relative, text] of Object.entries(files)) {
      const destination = path.join(repoRoot, relative);
      await fs.mkdir(path.dirname(destination), { recursive: true });
      await fs.writeFile(destination, text);
    }
    await fs.mkdir(appRoot, { recursive: true });
    await copyApiSource(repoRoot, appRoot);
    assert.equal(await fs.readFile(path.join(appRoot,"server/api/shared/model_providers/runtime.mjs"),"utf8"),"// standalone model setup");
    assert.equal(await fs.readFile(path.join(appRoot,"server/api/shared/model_providers/installation.mjs"),"utf8"),"// automatic installation");
    for (const relative of ["api/main.py", "database.py", "parsers/mineru_model_manifest.json", "shared/agent_runtime/worker.mjs", ".env.example", "third_party/rhwp/build/knu-hwp-reader"]) {
      assert.equal(await fs.readFile(path.join(appRoot, "server/api", relative), "utf8"), files[`server/api/${relative}`]);
    }
    await assert.rejects(fs.access(path.join(appRoot, "server/api/parsers/models/mineru")), { code: "ENOENT" });
    for (const relative of ["server/manager", "client", "server/api/.env", "server/api/data", "server/api/.secrets", "server/api/api/__pycache__", "server/api/.pycache", "server/api/.pytest_cache", "server/api/third_party/rhwp/build/upstream", "server/api/third_party/rhwp/target", "server/api/third_party/hwp2hwpx"]) {
      await assert.rejects(fs.access(path.join(appRoot, relative)), { code: "ENOENT" });
    }
    assert.equal(await fs.readFile(path.join(repoRoot, "server/api/.env"), "utf8"), files["server/api/.env"]);
    const capsule = path.join(temporary, "capsule-stage");
    await copyApiSource(repoRoot, capsule, { compiledCore: true });
    for (const relative of ["retrieval/diversity.py", "retrieval/mlx_reranker.py"]) {
      await fs.access(path.join(appRoot, "server/api", relative));
      await assert.rejects(fs.access(path.join(capsule, "server/api", relative)), { code: "ENOENT" });
    }
  } finally {
    await fs.rm(temporary, { recursive: true, force: true });
  }
});

test("AI Core staging rejects source files and symlinks in the artifact", async () => {
  const temporary = await fs.mkdtemp(path.join(os.tmpdir(), "knu-core-layout-"));
  try {
    const output = path.join(temporary, "bundle");
    const input = path.join(temporary, "artifact");
    await fs.mkdir(path.join(input, "licenses"), { recursive: true });
    const file = path.join(input, "licenses/LICENSE.py");
    await fs.writeFile(file, "# source");
    await assert.rejects(stagePrivateAICore(input, output), /unexpected file/);
    await fs.unlink(file);
    await fs.symlink("missing", path.join(input, "ai_core.bin"));
    await assert.rejects(stagePrivateAICore(input, output), /unexpected file/);
    await assert.rejects(fs.access(output), { code: "ENOENT" });
  } finally {
    await fs.rm(temporary, { recursive: true, force: true });
  }
});

test("an invalid repository does not create a partial API bundle", async () => {
  const temporary = await fs.mkdtemp(path.join(os.tmpdir(), "knu-layout-missing-"));
  try {
    const appRoot = path.join(temporary, "stage");
    await assert.rejects(copyApiSource(temporary, appRoot), { code: "ENOENT" });
    await assert.rejects(fs.access(appRoot), { code: "ENOENT" });
  } finally {
    await fs.rm(temporary, { recursive: true, force: true });
  }
});
