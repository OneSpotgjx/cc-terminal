#!/usr/bin/env node
"use strict";

// Applies the claude-code-zh-cn constant-pool translations to a Claude Code
// native binary. The upstream tool only gates CLI patching on the host
// platform; the pool rewrite itself is architecture independent, so this runs
// on the x64 CI runner against the arm64 binary.
//
// Usage: node patch-claude-zh.js <zh-cn-source-dir> <claude-binary>

const fs = require("node:fs");
const path = require("node:path");

const [sourceDir, binaryPath] = process.argv.slice(2);
if (!sourceDir || !binaryPath) {
  console.error("usage: patch-claude-zh.js <zh-cn-source-dir> <claude-binary>");
  process.exit(1);
}

const io = require(path.join(sourceDir, "plugin/bun-binary-io.js"));
const { patchStringPool } = require(path.join(sourceDir, "plugin/scripts/patch-bytecode.js"));
const translations = JSON.parse(
  fs.readFileSync(path.join(sourceDir, "plugin/cli-translations.json"), "utf8"));

const LIEF = io.loadNodeLief();
if (!LIEF) {
  console.error("node-lief is required (npm install node-lief@1.3.2)");
  process.exit(1);
}
LIEF.logging.disable();

const { bunData, bunOffsets, moduleStructSize } = io.extractNativeBun(LIEF, binaryPath);
const entry = io.findClaudeModule(bunData, bunOffsets, moduleStructSize);
if (!entry) {
  console.error("claude module not found in the binary");
  process.exit(1);
}
if (!io.claudeBytecodeGuardReason(entry)) {
  console.error("binary is not a Bun bytecode container (no // @bun stub)");
  process.exit(1);
}

const original = fs.readFileSync(binaryPath);
const payloadOffset = original.indexOf(bunData);
if (payloadOffset < 0 || original.indexOf(bunData, payloadOffset + 1) !== -1) {
  console.error("cannot locate the Bun payload uniquely");
  process.exit(1);
}

const patched = Buffer.from(bunData);
const result = patchStringPool(patched, translations, {});
if (!result.patched) {
  console.error("no string-pool entries matched; refusing to write");
  process.exit(1);
}
patched.copy(original, payloadOffset);
fs.writeFileSync(binaryPath, original);

const version = io.readExecutableVersion(binaryPath);
console.log(`zh-cn patched=${result.patched} tooLong=${result.tooLong} version=${version}`);
