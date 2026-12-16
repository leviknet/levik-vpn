import { createHash } from "node:crypto";
import { mkdir, readdir, readFile, writeFile } from "node:fs/promises";
import { dirname, join, relative, sep } from "node:path";
import { fileURLToPath } from "node:url";

const workspace = fileURLToPath(new URL("../../", import.meta.url));
const sourceRoot = join(workspace, "packages", "desktop-core", "src");
const check = process.argv.includes("--check");

async function readSource(path) {
  return Buffer.from((await readFile(path, "utf8")).replaceAll("\r\n", "\n"));
}

async function listSources(directory) {
  const entries = await readdir(directory, { withFileTypes: true });
  const files = await Promise.all(entries.map((entry) => {
    const path = join(directory, entry.name);
    return entry.isDirectory() ? listSources(path) : [path];
  }));
  return files.flat();
}

const sources = await Promise.all((await listSources(sourceRoot)).sort().map(async (path) => [
  relative(sourceRoot, path).split(sep).join("/"),
  await readSource(path),
]));
sources.push(["verify.mjs", await readSource(new URL("verify.mjs", import.meta.url))]);
const manifest = Buffer.from(sources.map(([path, data]) => `${createHash("sha256").update(data).digest("hex")}  ${path}`).join("\n") + "\n");

async function place(path, body) {
  if (check) {
    const existing = await readSource(path).catch(() => null);
    if (!existing?.equals(body)) throw new Error(`Desktop core snapshot differs at ${relative(workspace, path)}`);
  } else {
    await mkdir(dirname(path), { recursive: true });
    await writeFile(path, body);
  }
}

// Snapshots keep each public client checkout independently buildable.
const platforms = ["windows", "macos", "linux"];
const target = process.argv.find((arg) => arg.startsWith("--platform="))?.slice("--platform=".length);
if (target !== undefined && !platforms.includes(target)) throw new Error("Invalid desktop platform");
for (const platform of target ? [target] : platforms) {
  const folder = join(workspace, `levik_vpn_${platform}`, "src", "desktop-core");
  for (const [name, contents] of sources) await place(join(folder, name), contents);
  await place(join(folder, "SHA256SUMS"), manifest);
}
