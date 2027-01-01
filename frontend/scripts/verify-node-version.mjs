/// <reference types="node" />

import { readFile } from "node:fs/promises";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

/** @typedef {import("zod/v4").infer<typeof PackageJsonSchema>} PackageJson */
/** @typedef {import("zod/v4").infer<typeof PackageLockSchema>} PackageLock */

const frontendRoot = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const repositoryRoot = resolve(frontendRoot, "..");

/** @type {unknown} */
const packageJson = JSON.parse(await readFile(resolve(frontendRoot, "package.json"), "utf8"));
/** @type {unknown} */
const packageLockJson = JSON.parse(
  await readFile(resolve(frontendRoot, "package-lock.json"), "utf8"),
);
if (packageJson === null) {
  throw new TypeError("frontend/package.json must not be null");
}
// Resolve Zod only after the JSON reads so a malformed manifest fails at JSON.parse.
const { z: zod } = await import("zod/v4");
const PackageJsonSchema = zod.object({ engines: zod.object({ node: zod.string() }) });
const PackageLockSchema = zod.object({
  packages: zod.object({
    "": PackageJsonSchema,
    "node_modules/@types/node": zod.unknown().optional(),
  }),
});
/** @type {PackageJson | undefined} */
const frontendPackage = PackageJsonSchema.safeParse(packageJson).data;
const canonicalNodeVersion = frontendPackage?.engines.node;
if (typeof canonicalNodeVersion !== "string" || canonicalNodeVersion.length === 0) {
  throw new Error("frontend/package.json must define engines.node");
}

const nodeVersionFile = (await readFile(resolve(frontendRoot, ".nvmrc"), "utf8")).trim();
const dockerfile = await readFile(resolve(repositoryRoot, "Dockerfile"), "utf8");
const gettingStartedGuide = await readFile(
  resolve(repositoryRoot, "docs/getting-started.md"),
  "utf8",
);

const expectedNodeVersionFile = `v${canonicalNodeVersion}`;
if (packageLockJson === null) {
  throw new TypeError("frontend/package-lock.json must not be null");
}
/** @type {PackageLock | undefined} */
const frontendLockfile = PackageLockSchema.safeParse(packageLockJson).data;
const projectedLockfileVersion = frontendLockfile?.packages[""].engines.node;
const expectedDockerImage = `FROM \${BASE_REGISTRY}/library/node:${canonicalNodeVersion}-bookworm-slim`;
const expectedDocumentationVersion = `Node.js ${canonicalNodeVersion}`;

if (nodeVersionFile !== expectedNodeVersionFile) {
  throw new Error(`frontend/.nvmrc must contain ${expectedNodeVersionFile}`);
}
if (projectedLockfileVersion !== canonicalNodeVersion) {
  throw new Error("frontend/package-lock.json must project package.json engines.node");
}
if (!dockerfile.includes(expectedDockerImage)) {
  throw new Error(`Dockerfile must use ${expectedDockerImage}`);
}
if (!gettingStartedGuide.includes(expectedDocumentationVersion)) {
  throw new Error(`docs/getting-started.md must name ${expectedDocumentationVersion}`);
}
// Types from a newer Node major type-check APIs this runtime lacks.
// The lockfile's resolved version is the truth a range, alias, or dependencies entry resolves to.
const nodeTypesEntry = zod
  .object({ version: zod.unknown().optional() })
  .safeParse(frontendLockfile?.packages["node_modules/@types/node"]).data;
const parsedNodeTypesVersion = zod.string().nullish().safeParse(nodeTypesEntry?.version);
if (!parsedNodeTypesVersion.success) {
  throw new TypeError("frontend/package-lock.json must record @types/node version as a string");
}
const nodeTypesMajor = parsedNodeTypesVersion.data?.split(".")[0];
const runtimeMajor = canonicalNodeVersion.split(".")[0];
if (nodeTypesMajor !== undefined && nodeTypesMajor !== runtimeMajor) {
  throw new Error(
    `frontend @types/node resolves to major ${nodeTypesMajor}; it must stay on the Node ${runtimeMajor} major`,
  );
}

console.log(`Node ${canonicalNodeVersion} projections are synchronized.`);
