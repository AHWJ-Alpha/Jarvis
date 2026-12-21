#!/usr/bin/env node
/**
 * Jarvis APK ZIP-Entry Delta Patch Builder (Format: JRVDLT01)
 *
 * Usage:
 *   node scripts/build-delta-patch.mjs <old.apk> <new.apk> <out.jpatch> [fromVersion] [toVersion]
 *
 * Produces a compact ZIP archive containing:
 *   - manifest.json: { format: "JRVDLT01", fromVersion, toVersion, targetSha256, keepEntries, changedEntries }
 *   - payload/<entryName>: only entries that are new or changed in new.apk compared to old.apk
 */
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";

function readZipCentralDirectory(buf) {
  // Locate End of Central Directory (EOCD) signature 0x06054b50
  let eocdOffset = -1;
  const minOffset = Math.max(0, buf.length - 65557);
  for (let i = buf.length - 22; i >= minOffset; i -= 1) {
    if (buf.readUInt32LE(i) === 0x06054b50) {
      eocdOffset = i;
      break;
    }
  }
  if (eocdOffset < 0) throw new Error("Invalid ZIP/APK: EOCD not found");

  const entryCount = buf.readUInt16LE(eocdOffset + 10);
  const cdOffset = buf.readUInt32LE(eocdOffset + 16);
  const entries = new Map();
  let ptr = cdOffset;

  for (let i = 0; i < entryCount; i += 1) {
    if (buf.readUInt32LE(ptr) !== 0x02014b50) throw new Error(`Invalid central directory header at ${ptr}`);
    const method = buf.readUInt16LE(ptr + 10);
    const crc32 = buf.readUInt32LE(ptr + 16);
    const compSize = buf.readUInt32LE(ptr + 20);
    const uncompSize = buf.readUInt32LE(ptr + 24);
    const nameLen = buf.readUInt16LE(ptr + 28);
    const extraLen = buf.readUInt16LE(ptr + 30);
    const commentLen = buf.readUInt16LE(ptr + 32);
    const localHeaderOffset = buf.readUInt32LE(ptr + 42);
    const name = buf.subarray(ptr + 46, ptr + 46 + nameLen).toString("utf8");
    entries.set(name, { name, method, crc32, compSize, uncompSize, localHeaderOffset });
    ptr += 46 + nameLen + extraLen + commentLen;
  }
  return entries;
}

function readZipEntryData(buf, entry) {
  const lh = entry.localHeaderOffset;
  if (buf.readUInt32LE(lh) !== 0x04034b50) throw new Error(`Invalid local header for ${entry.name}`);
  const nameLen = buf.readUInt16LE(lh + 26);
  const extraLen = buf.readUInt16LE(lh + 28);
  const dataStart = lh + 30 + nameLen + extraLen;
  const raw = buf.subarray(dataStart, dataStart + entry.compSize);
  if (entry.method === 0) return raw;
  if (entry.method === 8) return zlib.inflateRawSync(raw);
  throw new Error(`Unsupported compression method ${entry.method} for ${entry.name}`);
}

function crc32Buf(buf) {
  let crc = 0xffffffff;
  for (let i = 0; i < buf.length; i += 1) {
    crc ^= buf[i];
    for (let j = 0; j < 8; j += 1) {
      crc = (crc >>> 1) ^ (0xedb88320 & -(crc & 1));
    }
  }
  return (crc ^ 0xffffffff) >>> 0;
}

function writeZipArchive(outPath, items) {
  const localParts = [];
  const centralParts = [];
  let offset = 0;

  for (const item of items) {
    const nameBuf = Buffer.from(item.name, "utf8");
    const rawBuf = Buffer.isBuffer(item.data) ? item.data : Buffer.from(item.data, "utf8");
    const crc = crc32Buf(rawBuf);
    const deflated = item.store ? rawBuf : zlib.deflateRawSync(rawBuf, { level: 6 });
    const useStore = item.store || deflated.length >= rawBuf.length;
    const compBuf = useStore ? rawBuf : deflated;
    const method = useStore ? 0 : 8;

    const lh = Buffer.alloc(30);
    lh.writeUInt32LE(0x04034b50, 0);
    lh.writeUInt16LE(20, 4);
    lh.writeUInt16LE(0, 6);
    lh.writeUInt16LE(method, 8);
    lh.writeUInt16LE(0, 10);
    lh.writeUInt16LE(0, 12);
    lh.writeUInt32LE(crc, 14);
    lh.writeUInt32LE(compBuf.length, 18);
    lh.writeUInt32LE(rawBuf.length, 22);
    lh.writeUInt16LE(nameBuf.length, 26);
    lh.writeUInt16LE(0, 28);
    localParts.push(lh, nameBuf, compBuf);

    const ch = Buffer.alloc(46);
    ch.writeUInt32LE(0x02014b50, 0);
    ch.writeUInt16LE(20, 4);
    ch.writeUInt16LE(20, 6);
    ch.writeUInt16LE(0, 8);
    ch.writeUInt16LE(method, 10);
    ch.writeUInt16LE(0, 12);
    ch.writeUInt16LE(0, 14);
    ch.writeUInt32LE(crc, 16);
    ch.writeUInt32LE(compBuf.length, 20);
    ch.writeUInt32LE(rawBuf.length, 24);
    ch.writeUInt16LE(nameBuf.length, 28);
    ch.writeUInt16LE(0, 30);
    ch.writeUInt16LE(0, 32);
    ch.writeUInt16LE(0, 34);
    ch.writeUInt16LE(0, 36);
    ch.writeUInt32LE(0, 38);
    ch.writeUInt32LE(offset, 42);
    centralParts.push(ch, nameBuf);

    offset += lh.length + nameBuf.length + compBuf.length;
  }

  const cdBuf = Buffer.concat(centralParts);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(0, 4);
  eocd.writeUInt16LE(0, 6);
  eocd.writeUInt16LE(items.length, 8);
  eocd.writeUInt16LE(items.length, 10);
  eocd.writeUInt32LE(cdBuf.length, 12);
  eocd.writeUInt32LE(offset, 16);
  eocd.writeUInt16LE(0, 20);

  fs.mkdirSync(path.dirname(outPath), { recursive: true });
  fs.writeFileSync(outPath, Buffer.concat([...localParts, cdBuf, eocd]));
}

export function buildDeltaPatch(oldApkPath, newApkPath, outPatchPath, { fromVersion = "", toVersion = "" } = {}) {
  const oldBuf = fs.readFileSync(oldApkPath);
  const newBuf = fs.readFileSync(newApkPath);
  const oldEntries = readZipCentralDirectory(oldBuf);
  const newEntries = readZipCentralDirectory(newBuf);

  const keepEntries = [];
  const changedEntries = [];
  const patchItems = [];

  for (const [name, ne] of newEntries.entries()) {
    const oe = oldEntries.get(name);
    if (oe && oe.crc32 === ne.crc32 && oe.uncompSize === ne.uncompSize && oe.method === ne.method) {
      keepEntries.push({ name, method: ne.method });
    } else {
      const data = readZipEntryData(newBuf, ne);
      changedEntries.push({ name, method: ne.method, crc32: ne.crc32, size: ne.uncompSize });
      patchItems.push({ name: `payload/${name}`, data, store: ne.method === 0 });
    }
  }

  const targetSha256 = crypto.createHash("sha256").update(newBuf).digest("hex");
  const manifest = {
    format: "JRVDLT01",
    fromVersion,
    toVersion,
    targetSha256,
    keepCount: keepEntries.length,
    changedCount: changedEntries.length,
    keepEntries,
    changedEntries
  };

  patchItems.unshift({
    name: "manifest.json",
    data: Buffer.from(JSON.stringify(manifest), "utf8"),
    store: false
  });
  writeZipArchive(outPatchPath, patchItems);

  const patchSize = fs.statSync(outPatchPath).size;
  return {
    format: "JRVDLT01",
    oldSize: oldBuf.length,
    newSize: newBuf.length,
    patchSize,
    keepCount: keepEntries.length,
    changedCount: changedEntries.length,
    targetSha256
  };
}

if (process.argv[1] && path.resolve(process.argv[1]) === path.resolve(new URL(import.meta.url).pathname.replace(/^\/([A-Za-z]:)/, "$1"))) {
  const [, , oldApk, newApk, outPatch, fromVer = "", toVer = ""] = process.argv;
  if (!oldApk || !newApk || !outPatch) {
    console.error("Usage: node scripts/build-delta-patch.mjs <old.apk> <new.apk> <out.jpatch> [fromVersion] [toVersion]");
    process.exit(1);
  }
  const summary = buildDeltaPatch(oldApk, newApk, outPatch, { fromVersion: fromVer, toVersion: toVer });
  console.log(JSON.stringify(summary, null, 2));
}
