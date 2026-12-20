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

export const MAX_ENTRIES = 10_000;
export const MAX_TOTAL_UNCOMPRESSED_BYTES = 2 * 1024 * 1024 * 1024; // 2 GiB
export const MAX_MANIFEST_BYTES = 32 * 1024 * 1024; // 32 MiB

const MAX_SAFE_INT_BIGINT = BigInt(Number.MAX_SAFE_INTEGER);
const MIN_SAFE_INT_BIGINT = BigInt(Number.MIN_SAFE_INTEGER);

/**
 * Validates raw JSON text before JSON.parse so numeric literals outside the shared
 * awd-canonical-json-v1 integer domain (floats, exponents, or integers outside
 * [-(2^53-1), +(2^53-1)]) cannot be silently rounded by IEEE-754 parsing.
 */
export function assertCanonicalJsonNumbers(rawText) {
  let i = 0;
  const len = rawText.length;
  while (i < len) {
    const ch = rawText.charCodeAt(i);
    if (ch === 0x22) {
      // Skip JSON string literal
      i++;
      while (i < len) {
        const c = rawText.charCodeAt(i);
        if (c === 0x5c) {
          i += 2;
        } else if (c === 0x22) {
          i++;
          break;
        } else {
          i++;
        }
      }
      continue;
    }
    if ((ch >= 0x30 && ch <= 0x39) || ch === 0x2d) {
      const start = i;
      i++;
      while (i < len) {
        const c = rawText.charCodeAt(i);
        if ((c >= 0x30 && c <= 0x39) || c === 0x2e || c === 0x65 || c === 0x45 || c === 0x2b || c === 0x2d) {
          i++;
        } else {
          break;
        }
      }
      const token = rawText.slice(start, i);
      if (token.includes('.') || token.includes('e') || token.includes('E')) {
        throw new Error(`Non-integer floating-point number not allowed in canonical JSON: ${token}`);
      }
      let big;
      try {
        big = BigInt(token);
      } catch {
        throw new Error(`Invalid numeric literal in JSON: ${token}`);
      }
      if (big < MIN_SAFE_INT_BIGINT || big > MAX_SAFE_INT_BIGINT) {
        throw new Error(`Integer outside safe cross-language JSON range: ${token}`);
      }
      continue;
    }
    i++;
  }
}

/**
 * Deterministic canonical JSON serializer matching Java CanonicalJson (awd-canonical-json-v1).
 * Object keys sorted by UTF-16 code unit order (standard JS String comparison / Java String.compareTo).
 * Numbers must be exact safe integers; lone UTF-16 surrogates are normalized to U+FFFD.
 */
export function canonicalJsonStringify(value) {
  if (value === null) return 'null';
  const t = typeof value;
  if (t === 'boolean') return value ? 'true' : 'false';
  if (t === 'string') return escapeJsonString(value);
  if (t === 'number') {
    if (!Number.isSafeInteger(value)) {
      throw new Error(`Number outside safe integer canonical JSON domain: ${value}`);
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
    if (code >= 0xd800 && code <= 0xdbff) {
      if (i + 1 < str.length) {
        const next = str.charCodeAt(i + 1);
        if (next >= 0xdc00 && next <= 0xdfff) {
          out += str[i] + str[i + 1];
          i++;
          continue;
        }
      }
      out += '\uFFFD';
      continue;
    }
    if (code >= 0xdc00 && code <= 0xdfff) {
      out += '\uFFFD';
      continue;
    }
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
 * streaming data descriptors, and ZIP64 sizes/offsets). Enforces aggregate decompressed byte
 * budgets, per-entry declared-vs-actual size parity, manifest size caps, and entry count limits
 * (including directory entries) before inflating or retaining payloads.
 */
function inspectZipStream(buffer, limits, onEntry) {
  const maxEntries = limits.maxEntries ?? MAX_ENTRIES;
  const maxTotalBytes = limits.maxTotalUncompressedBytes ?? MAX_TOTAL_UNCOMPRESSED_BYTES;
  const maxManifestBytes = limits.maxManifestBytes ?? MAX_MANIFEST_BYTES;

  if (!Buffer.isBuffer(buffer) || buffer.length < 22) {
    throw { code: 'INVALID_ZIP', path: null, message: 'Buffer too small to be a ZIP archive', legacy: true };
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
    throw { code: 'INVALID_ZIP', path: null, message: 'End of Central Directory not found', legacy: true };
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

  if (totalEntries > maxEntries) {
    throw { code: 'ARCHIVE_TOO_MANY_ENTRIES', path: null, message: 'Archive exceeds maximum allowed entry count', legacy: false };
  }
  if (cdOffset < 0 || cdSize < 0 || cdOffset + cdSize > buffer.length) {
    throw { code: 'INVALID_ZIP', path: null, message: 'Central directory bounds invalid', legacy: true };
  }

  const seen = new Set();
  let cursor = cdOffset;
  let actualTotalUncompressed = 0;

  for (let i = 0; i < totalEntries; i++) {
    if (cursor + 46 > buffer.length || buffer.readUInt32LE(cursor) !== 0x02014b50) {
      throw { code: 'INVALID_ZIP', path: null, message: 'Corrupt central directory header', legacy: true };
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
      throw { code: 'INVALID_ZIP', path: null, message: 'Central directory entry truncated', legacy: true };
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
      let end = rawName.length;
      while (end > 0 && rawName.charCodeAt(end - 1) === 0x2f) end--;
      const trimmedDir = rawName.slice(0, end);
      const normDir = trimmedDir ? normalizeSafeRelativePath(trimmedDir) : null;
      if (!normDir) {
        throw { code: 'UNSAFE_ARCHIVE_PATH', path: rawName, message: `Archive contains unsafe path entry: ${rawName}`, legacy: false };
      }
      if (seen.has(normDir)) {
        throw { code: 'DUPLICATE_ARCHIVE_ENTRY', path: normDir, message: `Archive contains duplicate entry: ${normDir}`, legacy: false };
      }
      seen.add(normDir);

      if (localHeaderOffset + 30 > buffer.length || buffer.readUInt32LE(localHeaderOffset) !== 0x04034b50) {
        throw { code: 'INVALID_ZIP', path: normDir, message: 'Corrupt local file header', legacy: true };
      }
      const localNameLen = buffer.readUInt16LE(localHeaderOffset + 26);
      const localExtraLen = buffer.readUInt16LE(localHeaderOffset + 28);
      const dataStart = localHeaderOffset + 30 + localNameLen + localExtraLen;
      const dataEnd = dataStart + compSize;
      if (dataEnd > buffer.length) {
        throw { code: 'INVALID_ZIP', path: normDir, message: 'Compressed entry data out of bounds', legacy: true };
      }
      const remainingGlobal = maxTotalBytes - actualTotalUncompressed;
      if (uncompSize > remainingGlobal) {
        throw { code: 'ARCHIVE_SIZE_LIMIT_EXCEEDED', path: normDir, message: 'Archive exceeds safe uncompressed size limit', legacy: false };
      }
      if (uncompSize > 0) {
        throw { code: 'DIRECTORY_HAS_PAYLOAD', path: normDir, message: `Directory entry must not contain payload bytes: ${normDir}`, legacy: false };
      }
      const compressed = buffer.subarray(dataStart, dataEnd);
      if (method === 0) {
        if (compressed.length > 0) {
          throw { code: 'DIRECTORY_HAS_PAYLOAD', path: normDir, message: `Directory entry must not contain payload bytes: ${normDir}`, legacy: false };
        }
      } else if (method === 8) {
        if (compressed.length > 0) {
          let dirData;
          try {
            dirData = zlib.inflateRawSync(compressed, { maxOutputLength: 1 });
          } catch (err) {
            if (err && err.code === 'ERR_BUFFER_TOO_LARGE') {
              throw { code: 'DIRECTORY_HAS_PAYLOAD', path: normDir, message: `Directory entry must not contain payload bytes: ${normDir}`, legacy: false };
            }
            throw { code: 'INVALID_ZIP', path: normDir, message: `Failed to inflate directory entry ${normDir}`, legacy: true };
          }
          if (dirData.length > 0) {
            throw { code: 'DIRECTORY_HAS_PAYLOAD', path: normDir, message: `Directory entry must not contain payload bytes: ${normDir}`, legacy: false };
          }
        }
      } else {
        throw { code: 'INVALID_ZIP', path: normDir, message: `Unsupported compression method ${method}`, legacy: true };
      }
      continue;
    }

    const norm = normalizeSafeRelativePath(rawName);
    if (!norm) {
      throw { code: 'UNSAFE_ARCHIVE_PATH', path: rawName, message: `Archive contains unsafe path entry: ${rawName}`, legacy: false };
    }
    if (seen.has(norm)) {
      throw { code: 'DUPLICATE_ARCHIVE_ENTRY', path: norm, message: `Archive contains duplicate entry: ${norm}`, legacy: false };
    }
    seen.add(norm);

    if (localHeaderOffset + 30 > buffer.length || buffer.readUInt32LE(localHeaderOffset) !== 0x04034b50) {
      throw { code: 'INVALID_ZIP', path: norm, message: 'Corrupt local file header', legacy: true };
    }
    const localNameLen = buffer.readUInt16LE(localHeaderOffset + 26);
    const localExtraLen = buffer.readUInt16LE(localHeaderOffset + 28);
    const dataStart = localHeaderOffset + 30 + localNameLen + localExtraLen;
    const dataEnd = dataStart + compSize;
    if (dataEnd > buffer.length) {
      throw { code: 'INVALID_ZIP', path: norm, message: 'Compressed entry data out of bounds', legacy: true };
    }

    const remainingGlobal = maxTotalBytes - actualTotalUncompressed;
    const isManifest = norm === 'manifest.json';
    const entryBudget = isManifest ? Math.min(maxManifestBytes, remainingGlobal) : remainingGlobal;

    if (uncompSize > entryBudget) {
      if (isManifest && uncompSize > maxManifestBytes) {
        throw { code: 'MANIFEST_TOO_LARGE', path: norm, message: 'manifest.json exceeds safe size limit', legacy: false };
      }
      throw { code: 'ARCHIVE_SIZE_LIMIT_EXCEEDED', path: norm, message: 'Archive exceeds safe uncompressed size limit', legacy: false };
    }

    const compressed = buffer.subarray(dataStart, dataEnd);
    let data;
    if (method === 0) {
      if (compressed.length > entryBudget) {
        if (isManifest && compressed.length > maxManifestBytes) {
          throw { code: 'MANIFEST_TOO_LARGE', path: norm, message: 'manifest.json exceeds safe size limit', legacy: false };
        }
        throw { code: 'ARCHIVE_SIZE_LIMIT_EXCEEDED', path: norm, message: 'Archive exceeds safe uncompressed size limit', legacy: false };
      }
      data = Buffer.from(compressed);
    } else if (method === 8) {
      try {
        data = zlib.inflateRawSync(compressed, { maxOutputLength: entryBudget });
      } catch (err) {
        if (err && err.code === 'ERR_BUFFER_TOO_LARGE') {
          if (isManifest && entryBudget === maxManifestBytes) {
            throw { code: 'MANIFEST_TOO_LARGE', path: norm, message: 'manifest.json exceeds safe size limit', legacy: false };
          }
          throw { code: 'ARCHIVE_SIZE_LIMIT_EXCEEDED', path: norm, message: 'Archive exceeds safe uncompressed size limit', legacy: false };
        }
        throw { code: 'INVALID_ZIP', path: norm, message: `Failed to inflate entry ${norm}`, legacy: true };
      }
    } else {
      throw { code: 'INVALID_ZIP', path: norm, message: `Unsupported compression method ${method}`, legacy: true };
    }

    if (data.length !== uncompSize) {
      throw {
        code: 'ZIP_ENTRY_SIZE_MISMATCH',
        path: norm,
        message: `ZIP entry declared size (${uncompSize}) does not match actual decompressed size (${data.length}): ${norm}`,
        legacy: false,
      };
    }

    actualTotalUncompressed += data.length;
    if (actualTotalUncompressed > maxTotalBytes) {
      throw { code: 'ARCHIVE_SIZE_LIMIT_EXCEEDED', path: norm, message: 'Archive exceeds safe uncompressed size limit', legacy: false };
    }

    onEntry({ rawName, norm, data });
  }

  return totalEntries;
}

export function parseZipEntries(buffer, limits = {}) {
  const entries = [];
  inspectZipStream(buffer, limits, ({ rawName, data }) => {
    entries.push({ rawName, data });
  });
  return entries;
}

function verifySignatureBlock(digestHex, sig, expectedPublicKeyPem) {
  const pinnedKeyChecked = Boolean(expectedPublicKeyPem && expectedPublicKeyPem.trim());
  if (!sig) {
    if (pinnedKeyChecked) {
      return {
        signed: false,
        valid: false,
        pinnedKeyChecked: true,
        keyId: null,
        publicKeySha256: null,
        errorCode: 'SIGNATURE_MISSING',
        errorMessage: 'Archive is unsigned, but verification required a signature matching the provided public key',
      };
    }
    return {
      signed: false,
      valid: null,
      pinnedKeyChecked: false,
      keyId: null,
      publicKeySha256: null,
      errorCode: null,
      errorMessage: null,
    };
  }

  if (sig.algorithm !== 'Ed25519') {
    return {
      signed: true,
      valid: false,
      pinnedKeyChecked,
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
      pinnedKeyChecked,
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
      pinnedKeyChecked,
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

    if (pinnedKeyChecked) {
      const expectedKey = crypto.createPublicKey(expectedPublicKeyPem);
      if (embeddedKey) {
        const embDer = embeddedKey.export({ type: 'spki', format: 'der' });
        const expDer = expectedKey.export({ type: 'spki', format: 'der' });
        if (!embDer.equals(expDer)) {
          return {
            signed: true,
            valid: false,
            pinnedKeyChecked: true,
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
          pinnedKeyChecked: false,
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
      pinnedKeyChecked,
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
      pinnedKeyChecked,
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
      pinnedKeyChecked,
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
      pinnedKeyChecked,
      keyId: actualKeyId,
      publicKeySha256: actualPubSha,
      errorCode: 'SIGNATURE_INVALID',
      errorMessage: 'Ed25519 signature verification failed',
    };
  }
  return {
    signed: true,
    valid: true,
    pinnedKeyChecked,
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
 * @param {{ expectedPublicKeyPem?: string, limits?: { maxEntries?: number, maxTotalUncompressedBytes?: number, maxManifestBytes?: number } }} [options]
 */
export function verifyArchiveBuffer(zipBuffer, options = {}) {
  const expectedPublicKeyPem = options.expectedPublicKeyPem || null;
  const limits = options.limits || {};
  const issues = [];
  const fileDigests = new Map();
  let manifestBuf = null;
  let totalEntries = 0;

  try {
    totalEntries = inspectZipStream(zipBuffer, limits, ({ norm, data }) => {
      if (norm === 'manifest.json') {
        manifestBuf = data;
      } else if (norm === 'VERIFY.txt') {
        // allowed informational file; discard buffer immediately
      } else if (norm.startsWith('files/')) {
        fileDigests.set(norm, { sha256: sha256Hex(data), sizeBytes: data.length });
      } else {
        issues.push({
          code: 'UNEXPECTED_FILE',
          path: norm,
          message: `Archive contains unexpected top-level file outside files/: ${norm}`,
        });
      }
    });
  } catch (err) {
    if (err && typeof err === 'object' && err.code) {
      issues.push({ code: err.code, path: err.path || null, message: err.message || err.code });
      return makeFailedReport(err.legacy ? 'unverifiable-legacy' : 'tampered', issues);
    }
    issues.push({ code: 'INVALID_ZIP', path: null, message: String(err && err.message ? err.message : err) });
    return makeFailedReport('unverifiable-legacy', issues);
  }

  if (totalEntries === 0) {
    issues.push({ code: 'EMPTY_OR_INVALID_ZIP', path: null, message: 'Archive contains no files' });
    return makeFailedReport('unverifiable-legacy', issues);
  }

  if (!manifestBuf) {
    issues.push({
      code: 'MANIFEST_MISSING',
      path: 'manifest.json',
      message: 'Archive does not contain manifest.json (legacy or non-AI WorkDeck ZIP)',
    });
    return makeFailedReport('unverifiable-legacy', issues);
  }

  const manifestText = manifestBuf.toString('utf8');
  let manifest;
  try {
    manifest = JSON.parse(manifestText);
  } catch {
    issues.push({
      code: 'MANIFEST_INVALID_JSON',
      path: 'manifest.json',
      message: 'manifest.json is not valid JSON',
    });
    return makeFailedReport('tampered', issues);
  }

  try {
    assertCanonicalJsonNumbers(manifestText);
  } catch (err) {
    issues.push({
      code: 'MANIFEST_CANONICALIZATION_FAILED',
      path: 'manifest.json',
      message: String(err && err.message ? err.message : err),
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
  const historyTruncated = Boolean(manifest.versionHistory && manifest.versionHistory.truncated === true);
  const activityEventCount = manifest.activityTrail && Array.isArray(manifest.activityTrail.events)
    ? manifest.activityTrail.events.length
    : 0;
  const activityTruncated = Boolean(
    manifest.activityTrail
    && (manifest.activityTrail.eventsTruncated === true || manifest.activityTrail.aiConversationsTruncated === true),
  );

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
    pinnedKeyChecked: sigResult.pinnedKeyChecked,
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
    historyTruncated,
    activityTruncated,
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
    pinnedKeyChecked: false,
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
    historyTruncated: false,
    activityTruncated: false,
    issues,
  };
}

function printHumanReport(report, archivePath) {
  const verifiedBanner = report.pinnedKeyChecked
    ? 'PASS [verified] — All file hashes, manifest digest, and Ed25519 signature verified against pinned public key.'
    : 'PASS [verified] — All file hashes, manifest digest, and Ed25519 signature verified (embedded key only; pass --pubkey to pin signer).';
  const banner = {
    verified: verifiedBanner,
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
  if (report.historyTruncated || report.activityTruncated) {
    console.log(`Trail Notice:   Truncated by safety cap (historyTruncated=${report.historyTruncated}, activityTruncated=${report.activityTruncated})`);
  }
  if (report.manifestDigest) console.log(`Manifest SHA256:${' '}${report.manifestDigest}`);
  if (report.signed) {
    const trustScope = report.pinnedKeyChecked ? 'pinned --pubkey' : 'embedded key only';
    console.log(`Ed25519 Key ID: ${report.keyId || 'unknown'} (valid=${report.signatureValid}, scope=${trustScope})`);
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
