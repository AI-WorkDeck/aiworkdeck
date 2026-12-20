#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

/**
 * Standalone, zero-dependency CLI verifier for AI WorkDeck Tamper-Evident Matter Archives.
 *
 * Uses only Node.js built-in modules (node:crypto, node:fs, node:zlib, node:path).
 *
 * Usage:
 *   node scripts/verify-matter-export.mjs <archive.zip> [--pubkey <public-key.pem>] [--json]
 *
 * Exit codes:
 *   0  Archive integrity verified (status: "verified" or "unsigned-hashes-ok")
 *   1  Tampering detected or unverifiable legacy archive (status: "tampered" or "unverifiable-legacy")
 *   2  Usage or file I/O error
 */

import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import { fileURLToPath } from 'node:url';

export const SCHEMA_VERSION = 'awd-matter-manifest-v1';
export const CANONICALIZATION_ID = 'awd-canonical-json-v1';
export const DOMAIN_SEPARATOR_DISPLAY = 'awd-matter-manifest-v1\\0';
export const DOMAIN_SEPARATOR_BYTES = Buffer.from('awd-matter-manifest-v1\0', 'utf8');

const MAX_ENTRIES = 10_000;
const MAX_TOTAL_UNCOMPRESSED_BYTES = 2 * 1024 * 1024 * 1024; // 2 GiB
const MAX_MANIFEST_BYTES = 32 * 1024 * 1024; // 32 MiB

/**
 * Deterministic canonical JSON serializer matching Java CanonicalJson (awd-canonical-json-v1).
 * Object keys sorted by UTF-16 code unit order (standard JS String comparison / Java String.compareTo).
 */
export function canonicalJsonStringify(value) {
  if (value === null) return 'null';
  const t = typeof value;
  if (t === 'boolean') return value ? 'true' : 'false';
  if (t === 'string') return escapeJsonString(value);
  if (t === 'number') {
    if (!Number.isFinite(value)) {
      throw new Error(`Non-finite number not allowed in canonical JSON: ${value}`);
    }
    if (Object.is(value, -0) || value === 0) return '0';
    return String(value);
  }
  if (Array.isArray(value)) {
    return '[' + value.map((item) => canonicalJsonStringify(item === undefined ? null : item)).join(',') + ']';
  }
  if (t === 'object') {
    const keys = Object.keys(value).sort();
    const parts = [];
    for (const k of keys) {
      const v = value[k];
      if (v === undefined) continue;
      parts.push(`${escapeJsonString(k)}:${canonicalJsonStringify(v)}`);
    }
    return '{' + parts.join(',') + '}';
  }
  throw new Error(`Unsupported JSON value type: ${t}`);
}

function escapeJsonString(str) {
  let out = '"';
  for (let i = 0; i < str.length; i++) {
    const code = str.charCodeAt(i);
    switch (code) {
      case 0x22: out += '\\"'; break;
      case 0x5c: out += '\\\\'; break;
      case 0x08: out += '\\b'; break;
      case 0x0c: out += '\\f'; break;
      case 0x0a: out += '\\n'; break;
      case 0x0d: out += '\\r'; break;
      case 0x09: out += '\\t'; break;
      default:
        if (code < 0x20) {
          out += '\\u' + code.toString(16).padStart(4, '0');
        } else {
          out += str[i];
        }
    }
  }
  return out + '"';
}

export function sha256Hex(buf) {
  return crypto.createHash('sha256').update(buf).digest('hex');
}

export function computeManifestDigest(manifest) {
  const body = {};
  for (const [k, v] of Object.entries(manifest)) {
    if (k === 'digest' || k === 'signature') continue;
    body[k] = v;
  }
  const canonical = canonicalJsonStringify(body);
  return sha256Hex(Buffer.from(canonical, 'utf8'));
}

export function normalizeSafeRelativePath(raw) {
  if (typeof raw !== 'string' || !raw.trim()) return null;
  if (raw.includes('\0')) return null;
  const slash = raw.replace(/\\/g, '/').trim();
  if (slash.startsWith('/') || /^[A-Za-z]:/.test(slash)) return null;
  const parts = slash.split('/');
  const clean = [];
  for (const part of parts) {
    if (!part || part === '.') continue;
    if (part === '..') return null;
    for (let i = 0; i < part.length; i++) {
      if (part.charCodeAt(i) < 0x20) return null;
    }
    clean.push(part);
  }
  return clean.length ? clean.join('/') : null;
}

/**
 * Minimal, strict ZIP reader using Central Directory records (supports STORE=0 and DEFLATE=8,
 * streaming data descriptors, and ZIP64 sizes/offsets). Rejects malformed/truncated ZIPs.
 */
export function parseZipEntries(buffer) {
  if (!Buffer.isBuffer(buffer) || buffer.length < 22) {
    throw new Error('INVALID_ZIP: Buffer too small to be a ZIP archive');
  }

  // Locate End of Central Directory record (signature 0x06054b50) within last 65557 bytes.
  const maxCommentScan = Math.min(buffer.length, 65535 + 22);
  let eocdOffset = -1;
  for (let pos = buffer.length - 22; pos >= buffer.length - maxCommentScan; pos--) {
    if (buffer.readUInt32LE(pos) === 0x06054b50) {
      const commentLen = buffer.readUInt16LE(pos + 20);
      if (pos + 22 + commentLen === buffer.length) {
        eocdOffset = pos;
        break;
      }
    }
  }
  if (eocdOffset < 0) {
    throw new Error('INVALID_ZIP: End of Central Directory not found');
  }

  let totalEntries = buffer.readUInt16LE(eocdOffset + 10);
  let cdSize = buffer.readUInt32LE(eocdOffset + 12);
  let cdOffset = buffer.readUInt32LE(eocdOffset + 16);

  // Check for ZIP64 EOCD locator (0x07064b50) immediately before EOCD.
  if (eocdOffset >= 20 && buffer.readUInt32LE(eocdOffset - 20) === 0x07064b50) {
    const zip64EocdOffset = Number(buffer.readBigUInt64LE(eocdOffset - 12));
    if (zip64EocdOffset >= 0 && zip64EocdOffset + 56 <= buffer.length
        && buffer.readUInt32LE(zip64EocdOffset) === 0x06064b50) {
      totalEntries = Number(buffer.readBigUInt64LE(zip64EocdOffset + 32));
      cdSize = Number(buffer.readBigUInt64LE(zip64EocdOffset + 40));
      cdOffset = Number(buffer.readBigUInt64LE(zip64EocdOffset + 48));
    }
  }

  if (totalEntries > MAX_ENTRIES) {
    throw new Error('ARCHIVE_TOO_MANY_ENTRIES');
  }
  if (cdOffset < 0 || cdSize < 0 || cdOffset + cdSize > buffer.length) {
    throw new Error('INVALID_ZIP: Central directory bounds invalid');
  }

  const entries = [];
  let cursor = cdOffset;
  let totalUncompressed = 0;

  for (let i = 0; i < totalEntries; i++) {
    if (cursor + 46 > buffer.length || buffer.readUInt32LE(cursor) !== 0x02014b50) {
      throw new Error('INVALID_ZIP: Corrupt central directory header');
    }
    const method = buffer.readUInt16LE(cursor + 10);
    let compSize = buffer.readUInt32LE(cursor + 20);
    let uncompSize = buffer.readUInt32LE(cursor + 24);
    const nameLen = buffer.readUInt16LE(cursor + 28);
    const extraLen = buffer.readUInt16LE(cursor + 30);
    const commentLen = buffer.readUInt16LE(cursor + 32);
    let localHeaderOffset = buffer.readUInt32LE(cursor + 42);

    const nameStart = cursor + 46;
    const nameEnd = nameStart + nameLen;
    const extraEnd = nameEnd + extraLen;
    if (extraEnd + commentLen > buffer.length) {
      throw new Error('INVALID_ZIP: Central directory entry truncated');
    }

    const rawName = buffer.subarray(nameStart, nameEnd).toString('utf8');

    // Parse ZIP64 extended information extra field (header ID 0x0001) if needed.
    if (uncompSize === 0xffffffff || compSize === 0xffffffff || localHeaderOffset === 0xffffffff) {
      let exPos = nameEnd;
      while (exPos + 4 <= extraEnd) {
        const exId = buffer.readUInt16LE(exPos);
        const exSize = buffer.readUInt16LE(exPos + 2);
        exPos += 4;
        if (exId === 0x0001) {
          let z64Pos = exPos;
          if (uncompSize === 0xffffffff && z64Pos + 8 <= exPos + exSize) {
            uncompSize = Number(buffer.readBigUInt64LE(z64Pos));
            z64Pos += 8;
          }
          if (compSize === 0xffffffff && z64Pos + 8 <= exPos + exSize) {
            compSize = Number(buffer.readBigUInt64LE(z64Pos));
            z64Pos += 8;
          }
          if (localHeaderOffset === 0xffffffff && z64Pos + 8 <= exPos + exSize) {
            localHeaderOffset = Number(buffer.readBigUInt64LE(z64Pos));
          }
          break;
        }
        exPos += exSize;
      }
    }

    cursor = extraEnd + commentLen;

    if (rawName.endsWith('/')) {
      continue; // directory entry
    }

    if (localHeaderOffset + 30 > buffer.length || buffer.readUInt32LE(localHeaderOffset) !== 0x04034b50) {
      throw new Error('INVALID_ZIP: Corrupt local file header');
    }
    const localNameLen = buffer.readUInt16LE(localHeaderOffset + 26);
    const localExtraLen = buffer.readUInt16LE(localHeaderOffset + 28);
    const dataStart = localHeaderOffset + 30 + localNameLen + localExtraLen;
    const dataEnd = dataStart + compSize;
    if (dataEnd > buffer.length) {
      throw new Error('INVALID_ZIP: Compressed entry data out of bounds');
    }

    totalUncompressed += uncompSize;
    if (totalUncompressed > MAX_TOTAL_UNCOMPRESSED_BYTES) {
      throw new Error('ARCHIVE_SIZE_LIMIT_EXCEEDED');
    }

    const compressed = buffer.subarray(dataStart, dataEnd);
    let data;
    if (method === 0) {
      data = Buffer.from(compressed);
    } else if (method === 8) {
      data = zlib.inflateRawSync(compressed, { maxOutputLength: MAX_TOTAL_UNCOMPRESSED_BYTES });
    } else {
      throw new Error(`INVALID_ZIP: Unsupported compression method ${method}`);
    }

    entries.push({ rawName, data });
  }

  return entries;
}

function verifySignatureBlock(digestHex, sig, expectedPublicKeyPem) {
  if (!sig) {
    if (expectedPublicKeyPem && expectedPublicKeyPem.trim()) {
      return {
        signed: false,
        valid: false,
        keyId: null,
        publicKeySha256: null,
        errorCode: 'SIGNATURE_MISSING',
        errorMessage: 'Archive is unsigned, but verification required a signature matching the provided public key',
      };
    }
    return { signed: false, valid: null, keyId: null, publicKeySha256: null, errorCode: null, errorMessage: null };
  }

  if (sig.algorithm !== 'Ed25519') {
    return {
      signed: true,
      valid: false,
      keyId: null,
      publicKeySha256: null,
      errorCode: 'UNSUPPORTED_SIGNATURE_ALGORITHM',
      errorMessage: `Unsupported signature algorithm: ${sig.algorithm}`,
    };
  }

  if (sig.domainSeparator && sig.domainSeparator !== DOMAIN_SEPARATOR_DISPLAY) {
    return {
      signed: true,
      valid: false,
      keyId: null,
      publicKeySha256: null,
      errorCode: 'INVALID_DOMAIN_SEPARATOR',
      errorMessage: 'Unexpected signature domain separator',
    };
  }

  if (typeof sig.value !== 'string' || !sig.value.trim()) {
    return {
      signed: true,
      valid: false,
      keyId: null,
      publicKeySha256: null,
      errorCode: 'SIGNATURE_MALFORMED',
      errorMessage: 'Missing signature value',
    };
  }

  let keyObj;
  try {
    const embeddedKey = typeof sig.publicKeyPem === 'string' && sig.publicKeyPem.trim()
      ? crypto.createPublicKey(sig.publicKeyPem)
      : null;

    if (expectedPublicKeyPem && expectedPublicKeyPem.trim()) {
      const expectedKey = crypto.createPublicKey(expectedPublicKeyPem);
      if (embeddedKey) {
        const embDer = embeddedKey.export({ type: 'spki', format: 'der' });
        const expDer = expectedKey.export({ type: 'spki', format: 'der' });
        if (!embDer.equals(expDer)) {
          return {
            signed: true,
            valid: false,
            keyId: null,
            publicKeySha256: null,
            errorCode: 'SIGNATURE_KEY_MISMATCH',
            errorMessage: 'Archive was signed by a different Ed25519 key than the expected public key',
          };
        }
      }
      keyObj = expectedKey;
    } else {
      if (!embeddedKey) {
        return {
          signed: true,
          valid: false,
          keyId: null,
          publicKeySha256: null,
          errorCode: 'SIGNATURE_KEY_MISSING',
          errorMessage: 'Signature does not include a public key and no --pubkey was supplied',
        };
      }
      keyObj = embeddedKey;
    }
  } catch {
    return {
      signed: true,
      valid: false,
      keyId: null,
      publicKeySha256: null,
      errorCode: 'PUBLIC_KEY_INVALID',
      errorMessage: 'Invalid Ed25519 public key PEM',
    };
  }

  const spkiDer = keyObj.export({ type: 'spki', format: 'der' });
  const actualPubSha = sha256Hex(spkiDer);
  const actualKeyId = actualPubSha.slice(0, 16);

  if (sig.publicKeySha256 && sig.publicKeySha256.toLowerCase() !== actualPubSha) {
    return {
      signed: true,
      valid: false,
      keyId: null,
      publicKeySha256: null,
      errorCode: 'SIGNATURE_KEY_FINGERPRINT_MISMATCH',
      errorMessage: 'Declared publicKeySha256 does not match the Ed25519 public key',
    };
  }
  if (sig.keyId && sig.keyId.toLowerCase() !== actualKeyId) {
    return {
      signed: true,
      valid: false,
      keyId: null,
      publicKeySha256: null,
      errorCode: 'SIGNATURE_KEY_ID_MISMATCH',
      errorMessage: 'Declared keyId does not match the Ed25519 public key fingerprint',
    };
  }

  const payload = Buffer.concat([DOMAIN_SEPARATOR_BYTES, Buffer.from(digestHex, 'utf8')]);
  const sigBuf = Buffer.from(sig.value.trim(), 'base64');
  const ok = crypto.verify(null, payload, keyObj, sigBuf);
  if (!ok) {
    return {
      signed: true,
      valid: false,
      keyId: actualKeyId,
      publicKeySha256: actualPubSha,
      errorCode: 'SIGNATURE_INVALID',
      errorMessage: 'Ed25519 signature verification failed',
    };
  }
  return {
    signed: true,
    valid: true,
    keyId: actualKeyId,
    publicKeySha256: actualPubSha,
    errorCode: null,
    errorMessage: null,
  };
}

/**
 * Verifies a matter archive ZIP buffer.
 *
 * @param {Buffer} zipBuffer
 * @param {{ expectedPublicKeyPem?: string }} [options]
 */
export function verifyArchiveBuffer(zipBuffer, options = {}) {
  const expectedPublicKeyPem = options.expectedPublicKeyPem || null;
  const issues = [];

  let entries;
  try {
    entries = parseZipEntries(zipBuffer);
  } catch (err) {
    const msg = String(err && err.message ? err.message : err);
    if (msg.includes('ARCHIVE_TOO_MANY_ENTRIES') || msg.includes('ARCHIVE_SIZE_LIMIT_EXCEEDED')) {
      issues.push({ code: msg.split(':')[0], path: null, message: msg });
      return makeFailedReport('tampered', issues);
    }
    issues.push({ code: 'INVALID_ZIP', path: null, message: msg });
    return makeFailedReport('unverifiable-legacy', issues);
  }

  if (entries.length === 0) {
    issues.push({ code: 'EMPTY_OR_INVALID_ZIP', path: null, message: 'Archive contains no files' });
    return makeFailedReport('unverifiable-legacy', issues);
  }

  const seen = new Set();
  const fileDigests = new Map();
  let manifestBuf = null;

  for (const { rawName, data } of entries) {
    const norm = normalizeSafeRelativePath(rawName);
    if (!norm) {
      issues.push({
        code: 'UNSAFE_ARCHIVE_PATH',
        path: rawName,
        message: `Archive contains unsafe path entry: ${rawName}`,
      });
      return makeFailedReport('tampered', issues);
    }
    if (seen.has(norm)) {
      issues.push({
        code: 'DUPLICATE_ARCHIVE_ENTRY',
        path: norm,
        message: `Archive contains duplicate entry: ${norm}`,
      });
      continue;
    }
    seen.add(norm);

    if (norm === 'manifest.json') {
      if (data.length > MAX_MANIFEST_BYTES) {
        issues.push({ code: 'MANIFEST_TOO_LARGE', path: norm, message: 'manifest.json exceeds 32 MiB limit' });
        return makeFailedReport('tampered', issues);
      }
      manifestBuf = data;
    } else if (norm === 'VERIFY.txt') {
      // allowed informational file
    } else if (norm.startsWith('files/')) {
      fileDigests.set(norm, { sha256: sha256Hex(data), sizeBytes: data.length });
    } else {
      issues.push({
        code: 'UNEXPECTED_FILE',
        path: norm,
        message: `Archive contains unexpected top-level file outside files/: ${norm}`,
      });
    }
  }

  if (!manifestBuf) {
    issues.push({
      code: 'MANIFEST_MISSING',
      path: 'manifest.json',
      message: 'Archive does not contain manifest.json (legacy or non-AI WorkDeck ZIP)',
    });
    return makeFailedReport('unverifiable-legacy', issues);
  }

  let manifest;
  try {
    manifest = JSON.parse(manifestBuf.toString('utf8'));
  } catch {
    issues.push({
      code: 'MANIFEST_INVALID_JSON',
      path: 'manifest.json',
      message: 'manifest.json is not valid JSON',
    });
    return makeFailedReport('tampered', issues);
  }

  if (!manifest || typeof manifest !== 'object' || manifest.schemaVersion !== SCHEMA_VERSION) {
    issues.push({
      code: 'UNSUPPORTED_SCHEMA',
      path: 'manifest.json',
      message: `Unsupported or missing schemaVersion: ${manifest && manifest.schemaVersion}`,
    });
    return makeFailedReport('unverifiable-legacy', issues);
  }

  // 1. Canonical manifest digest
  let computedDigest = null;
  let manifestDigestValid = false;
  const declaredDigestAlgo = manifest.digest && manifest.digest.algorithm;
  const declaredCanonicalization = manifest.digest && manifest.digest.canonicalization;
  const declaredDigestValue = manifest.digest && manifest.digest.value;

  try {
    computedDigest = computeManifestDigest(manifest);
    if (declaredDigestAlgo !== 'SHA-256' || typeof declaredDigestValue !== 'string') {
      issues.push({ code: 'MANIFEST_DIGEST_MISSING', path: 'manifest.json', message: 'Manifest missing SHA-256 digest' });
    } else if (declaredCanonicalization && declaredCanonicalization !== CANONICALIZATION_ID) {
      issues.push({
        code: 'UNSUPPORTED_CANONICALIZATION',
        path: 'manifest.json',
        message: `Unsupported canonicalization: ${declaredCanonicalization}`,
      });
    } else if (computedDigest.toLowerCase() !== declaredDigestValue.toLowerCase()) {
      issues.push({
        code: 'MANIFEST_DIGEST_MISMATCH',
        path: 'manifest.json',
        message: 'Manifest metadata was altered after export (canonical SHA-256 mismatch)',
      });
    } else {
      manifestDigestValid = true;
    }
  } catch (err) {
    issues.push({
      code: 'MANIFEST_CANONICALIZATION_FAILED',
      path: 'manifest.json',
      message: String(err && err.message ? err.message : err),
    });
  }

  // 2. Per-file SHA-256 & missing/extra checks
  const declaredActive = new Set();
  let checkedFileCount = 0;
  let softDeletedFileCount = 0;
  let historyDeletedFileCount = 0;

  if (!Array.isArray(manifest.files)) {
    issues.push({ code: 'MANIFEST_FILES_MISSING', path: 'manifest.json', message: 'Manifest missing files array' });
  } else {
    for (const fm of manifest.files) {
      if (!fm || typeof fm !== 'object') {
        issues.push({ code: 'MANIFEST_FILE_ENTRY_INVALID', path: 'manifest.json', message: 'Invalid file entry' });
        continue;
      }
      if (fm.status === 'soft_deleted') {
        softDeletedFileCount++;
        continue;
      }
      if (fm.status === 'deleted_in_history') {
        historyDeletedFileCount++;
        continue;
      }
      if (fm.status !== 'active') {
        issues.push({ code: 'UNKNOWN_FILE_STATUS', path: fm.path || null, message: `Unknown status: ${fm.status}` });
        continue;
      }

      const expectedEntry = fm.archiveEntry || `files/${fm.path}`;
      const safeExpected = normalizeSafeRelativePath(expectedEntry);
      if (!safeExpected || !safeExpected.startsWith('files/')) {
        issues.push({ code: 'UNSAFE_MANIFEST_PATH', path: expectedEntry, message: `Unsafe path: ${expectedEntry}` });
        continue;
      }
      declaredActive.add(safeExpected);

      const actual = fileDigests.get(safeExpected);
      if (!actual) {
        issues.push({ code: 'MISSING_FILE', path: safeExpected, message: `Missing file: ${safeExpected}` });
        continue;
      }

      checkedFileCount++;
      if (typeof fm.sha256 !== 'string' || fm.sha256.toLowerCase() !== actual.sha256) {
        issues.push({
          code: 'FILE_HASH_MISMATCH',
          path: safeExpected,
          message: `File content hash mismatch: ${safeExpected}`,
        });
      } else if (typeof fm.sizeBytes === 'number' && fm.sizeBytes !== actual.sizeBytes) {
        issues.push({
          code: 'FILE_SIZE_MISMATCH',
          path: safeExpected,
          message: `File byte size mismatch: ${safeExpected}`,
        });
      }
    }
  }

  for (const present of fileDigests.keys()) {
    if (!declaredActive.has(present)) {
      issues.push({
        code: 'UNEXPECTED_FILE',
        path: present,
        message: `Archive contains undeclared file: ${present}`,
      });
    }
  }

  // 3. Ed25519 signature verification
  const digestToVerify = typeof declaredDigestValue === 'string' && /^[0-9a-fA-F]{64}$/.test(declaredDigestValue)
    ? declaredDigestValue.toLowerCase()
    : (computedDigest || '');
  const sigResult = verifySignatureBlock(digestToVerify, manifest.signature || null, expectedPublicKeyPem);
  if (sigResult.errorCode) {
    issues.push({ code: sigResult.errorCode, path: 'manifest.json', message: sigResult.errorMessage });
  }

  const versionCommitCount = manifest.versionHistory && Array.isArray(manifest.versionHistory.commits)
    ? manifest.versionHistory.commits.length
    : 0;
  const activityEventCount = manifest.activityTrail && Array.isArray(manifest.activityTrail.events)
    ? manifest.activityTrail.events.length
    : 0;

  const allClean = issues.length === 0 && manifestDigestValid;
  let status;
  if (!allClean) {
    status = 'tampered';
  } else if (sigResult.signed && sigResult.valid === true) {
    status = 'verified';
  } else {
    status = 'unsigned-hashes-ok';
  }

  return {
    status,
    valid: status === 'verified' || status === 'unsigned-hashes-ok',
    signed: sigResult.signed,
    signatureValid: sigResult.valid,
    keyId: sigResult.keyId,
    publicKeySha256: sigResult.publicKeySha256,
    manifestDigestValid,
    manifestDigest: computedDigest,
    schemaVersion: manifest.schemaVersion,
    matterName: manifest.matter ? manifest.matter.name : null,
    matterId: manifest.matter ? manifest.matter.id : null,
    exportedAt: manifest.exportedAt || null,
    appVersion: manifest.appVersion || null,
    checkedFileCount,
    softDeletedFileCount,
    historyDeletedFileCount,
    versionCommitCount,
    activityEventCount,
    issues,
  };
}

export function verifyArchiveFile(archivePath, options = {}) {
  const buf = fs.readFileSync(archivePath);
  return verifyArchiveBuffer(buf, options);
}

function makeFailedReport(status, issues) {
  return {
    status,
    valid: false,
    signed: false,
    signatureValid: null,
    keyId: null,
    publicKeySha256: null,
    manifestDigestValid: false,
    manifestDigest: null,
    schemaVersion: null,
    matterName: null,
    matterId: null,
    exportedAt: null,
    appVersion: null,
    checkedFileCount: 0,
    softDeletedFileCount: 0,
    historyDeletedFileCount: 0,
    versionCommitCount: 0,
    activityEventCount: 0,
    issues,
  };
}

function printHumanReport(report, archivePath) {
  const banner = {
    verified: 'PASS [verified] — All file hashes, manifest digest, and Ed25519 signature verified.',
    'unsigned-hashes-ok': 'PASS [unsigned-hashes-ok] — All file hashes and manifest digest match (no Ed25519 signature).',
    tampered: 'FAIL [tampered] — Integrity check failed.',
    'unverifiable-legacy': 'FAIL [unverifiable-legacy] — Archive does not contain a supported AI WorkDeck manifest.',
  }[report.status] || `RESULT [${report.status}]`;

  console.log(banner);
  console.log(`Archive:        ${path.resolve(archivePath)}`);
  if (report.matterName) console.log(`Matter:         ${report.matterName} (ID: ${report.matterId ?? 'n/a'})`);
  if (report.exportedAt) console.log(`Exported At:    ${report.exportedAt}`);
  if (report.appVersion) console.log(`App Version:    ${report.appVersion}`);
  console.log(`Files Checked:  ${report.checkedFileCount} active, ${report.softDeletedFileCount} soft-deleted, ${report.historyDeletedFileCount} history-deleted`);
  console.log(`Audit Trail:    ${report.versionCommitCount} version commits, ${report.activityEventCount} activity events`);
  if (report.manifestDigest) console.log(`Manifest SHA256:${' '}${report.manifestDigest}`);
  if (report.signed) {
    console.log(`Ed25519 Key ID: ${report.keyId || 'unknown'} (valid=${report.signatureValid})`);
  }
  if (report.issues.length > 0) {
    console.log('\nIssues:');
    for (const issue of report.issues) {
      console.log(`  - [${issue.code}] ${issue.path ? `${issue.path}: ` : ''}${issue.message}`);
    }
  }
}

function main(argv) {
  let archivePath = null;
  let pubkeyPath = null;
  let jsonOut = false;

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--json') {
      jsonOut = true;
    } else if (arg === '--pubkey' || arg === '-k') {
      pubkeyPath = argv[++i];
      if (!pubkeyPath) {
        console.error('Error: --pubkey requires a file path');
        process.exit(2);
      }
    } else if (arg === '--help' || arg === '-h') {
      console.log('Usage: node scripts/verify-matter-export.mjs <archive.zip> [--pubkey <pub.pem>] [--json]');
      process.exit(0);
    } else if (!arg.startsWith('-') && !archivePath) {
      archivePath = arg;
    } else {
      console.error(`Unknown argument: ${arg}`);
      process.exit(2);
    }
  }

  if (!archivePath) {
    console.error('Usage: node scripts/verify-matter-export.mjs <archive.zip> [--pubkey <pub.pem>] [--json]');
    process.exit(2);
  }

  try {
    const expectedPublicKeyPem = pubkeyPath ? fs.readFileSync(pubkeyPath, 'utf8') : null;
    const report = verifyArchiveFile(archivePath, { expectedPublicKeyPem });
    if (jsonOut) {
      console.log(JSON.stringify(report, null, 2));
    } else {
      printHumanReport(report, archivePath);
    }
    process.exit(report.valid ? 0 : 1);
  } catch (err) {
    console.error(`Verification error: ${err && err.message ? err.message : err}`);
    process.exit(2);
  }
}

const isDirectRun = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isDirectRun) {
  main(process.argv.slice(2));
}
