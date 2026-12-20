// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import zlib from 'node:zlib';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

import {
  SCHEMA_VERSION,
  CANONICALIZATION_ID,
  DOMAIN_SEPARATOR_DISPLAY,
  DOMAIN_SEPARATOR_BYTES,
  canonicalJsonStringify,
  computeManifestDigest,
  sha256Hex,
  verifyArchiveBuffer,
} from '../../../scripts/verify-matter-export.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const CLI_PATH = path.resolve(__dirname, '../../../scripts/verify-matter-export.mjs');

/**
 * Minimal ZIP builder supporting STORE (0), DEFLATE (8), and optional bit-3 data descriptors
 * (matching Java ZipOutputStream).
 */
function buildZip(entries, { deflate = true, useDataDescriptor = false } = {}) {
  const localParts = [];
  const centralParts = [];
  let offset = 0;

  for (const { name, data } of entries) {
    const nameBuf = Buffer.from(name, 'utf8');
    const rawBuf = Buffer.isBuffer(data) ? data : Buffer.from(data, 'utf8');
    const crc = crc32(rawBuf);
    const method = deflate ? 8 : 0;
    const compBuf = deflate ? zlib.deflateRawSync(rawBuf) : rawBuf;
    const flags = 0x0800 | (useDataDescriptor ? 0x0008 : 0); // UTF-8 + optional data descriptor

    const lfh = Buffer.alloc(30);
    lfh.writeUInt32LE(0x04034b50, 0);
    lfh.writeUInt16LE(20, 4);
    lfh.writeUInt16LE(flags, 6);
    lfh.writeUInt16LE(method, 8);
    lfh.writeUInt16LE(0, 10);
    lfh.writeUInt16LE(0, 12);
    lfh.writeUInt32LE(useDataDescriptor ? 0 : crc, 14);
    lfh.writeUInt32LE(useDataDescriptor ? 0 : compBuf.length, 18);
    lfh.writeUInt32LE(useDataDescriptor ? 0 : rawBuf.length, 22);
    lfh.writeUInt16LE(nameBuf.length, 26);
    lfh.writeUInt16LE(0, 28);

    const dd = useDataDescriptor ? Buffer.alloc(16) : Buffer.alloc(0);
    if (useDataDescriptor) {
      dd.writeUInt32LE(0x08074b50, 0);
      dd.writeUInt32LE(crc, 4);
      dd.writeUInt32LE(compBuf.length, 8);
      dd.writeUInt32LE(rawBuf.length, 12);
    }

    const cdh = Buffer.alloc(46);
    cdh.writeUInt32LE(0x02014b50, 0);
    cdh.writeUInt16LE(20, 4);
    cdh.writeUInt16LE(20, 6);
    cdh.writeUInt16LE(flags, 8);
    cdh.writeUInt16LE(method, 10);
    cdh.writeUInt16LE(0, 12);
    cdh.writeUInt16LE(0, 14);
    cdh.writeUInt32LE(crc, 16);
    cdh.writeUInt32LE(compBuf.length, 20);
    cdh.writeUInt32LE(rawBuf.length, 24);
    cdh.writeUInt16LE(nameBuf.length, 28);
    cdh.writeUInt16LE(0, 30);
    cdh.writeUInt16LE(0, 32);
    cdh.writeUInt16LE(0, 34);
    cdh.writeUInt16LE(0, 36);
    cdh.writeUInt32LE(0, 38);
    cdh.writeUInt32LE(offset, 42);

    localParts.push(lfh, nameBuf, compBuf, dd);
    centralParts.push(cdh, nameBuf);
    offset += lfh.length + nameBuf.length + compBuf.length + dd.length;
  }

  const centralDir = Buffer.concat(centralParts);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(0, 4);
  eocd.writeUInt16LE(0, 6);
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(centralDir.length, 12);
  eocd.writeUInt32LE(offset, 16);
  eocd.writeUInt16LE(0, 20);

  return Buffer.concat([...localParts, centralDir, eocd]);
}

const CRC_TABLE = (() => {
  const t = new Uint32Array(256);
  for (let i = 0; i < 256; i++) {
    let c = i;
    for (let k = 0; k < 8; k++) c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
    t[i] = c >>> 0;
  }
  return t;
})();

function crc32(buf) {
  let crc = 0xffffffff;
  for (let i = 0; i < buf.length; i++) {
    crc = CRC_TABLE[(crc ^ buf[i]) & 0xff] ^ (crc >>> 8);
  }
  return (crc ^ 0xffffffff) >>> 0;
}

function makeSignedArchive({ sign = true, deflate = true, useDataDescriptor = true } = {}) {
  const docBytes = Buffer.from('Share Purchase Agreement — Section 1: $10M\n', 'utf8');
  const docSha = sha256Hex(docBytes);

  const manifest = {
    schemaVersion: SCHEMA_VERSION,
    exportedAt: '2026-12-20T03:00:00Z',
    appVersion: '0.95.2',
    matter: { id: 101, uid: 'uid-101', name: 'Acme Acquisition', projectType: 'MA' },
    summary: {
      activeFileCount: 1,
      softDeletedFileCount: 1,
      historyDeletedFileCount: 0,
      totalActiveBytes: docBytes.length,
      versionCommitCount: 2,
      activityEventCount: 1,
      aiConversationCount: 1,
      excludedSecretFileCount: 1,
      excludedInternalFileCount: 0,
    },
    files: [
      {
        path: 'Contracts/SPA.txt',
        archiveEntry: 'files/Contracts/SPA.txt',
        status: 'active',
        fileId: 1,
        fileUid: 'file-uid-1',
        name: 'SPA.txt',
        fileType: 'txt',
        sha256: docSha,
        sizeBytes: docBytes.length,
        createdAt: '2026-12-19T10:00:00Z',
        updatedAt: '2026-12-19T11:00:00Z',
        deletedAt: null,
        versions: [],
      },
      {
        path: 'DeletedMemo.txt',
        archiveEntry: null,
        status: 'soft_deleted',
        fileId: 2,
        fileUid: 'file-uid-2',
        name: 'DeletedMemo.txt',
        fileType: 'txt',
        sha256: sha256Hex(Buffer.from('removed', 'utf8')),
        sizeBytes: 7,
        createdAt: '2026-12-18T10:00:00Z',
        updatedAt: '2026-12-18T10:00:00Z',
        deletedAt: '2026-12-19T09:00:00Z',
        versions: [],
      },
    ],
    versionHistory: { enabled: true, headCommitSha: 'a'.repeat(40), totalCommits: 2, commits: [{ sha: 'a'.repeat(40) }, { sha: 'b'.repeat(40) }] },
    activityTrail: { redacted: true, events: [{ id: 1, actionType: 'EDIT_FILE' }], aiConversations: [] },
  };

  const digestHex = computeManifestDigest(manifest);
  manifest.digest = { algorithm: 'SHA-256', canonicalization: CANONICALIZATION_ID, value: digestHex };

  let publicKeyPem = null;
  if (sign) {
    const { publicKey, privateKey } = crypto.generateKeyPairSync('ed25519');
    publicKeyPem = publicKey.export({ type: 'spki', format: 'pem' }).toString();
    const spkiDer = publicKey.export({ type: 'spki', format: 'der' });
    const pubSha = sha256Hex(spkiDer);
    const payload = Buffer.concat([DOMAIN_SEPARATOR_BYTES, Buffer.from(digestHex, 'utf8')]);
    const sigBytes = crypto.sign(null, payload, privateKey);
    manifest.signature = {
      algorithm: 'Ed25519',
      domainSeparator: DOMAIN_SEPARATOR_DISPLAY,
      keyId: pubSha.slice(0, 16),
      publicKeySha256: pubSha,
      publicKeyPem,
      value: sigBytes.toString('base64'),
    };
  } else {
    manifest.signature = null;
  }

  const zipBuf = buildZip([
    { name: 'files/Contracts/SPA.txt', data: docBytes },
    { name: 'manifest.json', data: Buffer.from(JSON.stringify(manifest, null, 2) + '\n', 'utf8') },
    { name: 'VERIFY.txt', data: Buffer.from('Verification instructions\n', 'utf8') },
  ], { deflate, useDataDescriptor });

  return { zipBuf, manifest, docBytes, publicKeyPem };
}

test('canonicalJsonStringify sorts keys deterministically and handles escapes', () => {
  const a = { z: 1, a: { c: true, b: null }, m: 'line1\n"quote"\u0007' };
  const b = { m: 'line1\n"quote"\u0007', a: { b: null, c: true }, z: 1 };
  assert.equal(canonicalJsonStringify(a), canonicalJsonStringify(b));
  assert.equal(canonicalJsonStringify(a), '{"a":{"b":null,"c":true},"m":"line1\\n\\"quote\\"\\u0007","z":1}');
});

test('verifies valid unsigned and Ed25519-signed archives (including streaming data descriptors)', () => {
  const unsigned = makeSignedArchive({ sign: false, deflate: true, useDataDescriptor: true });
  const r1 = verifyArchiveBuffer(unsigned.zipBuf);
  assert.equal(r1.status, 'unsigned-hashes-ok');
  assert.equal(r1.valid, true);
  assert.equal(r1.signed, false);
  assert.equal(r1.checkedFileCount, 1);
  assert.equal(r1.softDeletedFileCount, 1);
  assert.deepEqual(r1.issues, []);

  const signed = makeSignedArchive({ sign: true, deflate: false, useDataDescriptor: false });
  const r2 = verifyArchiveBuffer(signed.zipBuf, { expectedPublicKeyPem: signed.publicKeyPem });
  assert.equal(r2.status, 'verified');
  assert.equal(r2.valid, true);
  assert.equal(r2.signed, true);
  assert.equal(r2.signatureValid, true);
  assert.deepEqual(r2.issues, []);
});

test('detects 1-byte file tamper, manifest tamper, wrong pubkey, extra file, duplicate entry, and Zip Slip', () => {
  const signed = makeSignedArchive({ sign: true });

  // 1-byte flip in document
  const flippedBytes = Buffer.from(signed.docBytes);
  flippedBytes[0] ^= 0x01;
  const flippedZip = buildZip([
    { name: 'files/Contracts/SPA.txt', data: flippedBytes },
    { name: 'manifest.json', data: Buffer.from(JSON.stringify(signed.manifest), 'utf8') },
  ]);
  const rFlip = verifyArchiveBuffer(flippedZip);
  assert.equal(rFlip.status, 'tampered');
  assert.equal(rFlip.valid, false);
  assert.ok(rFlip.issues.some((i) => i.code === 'FILE_HASH_MISMATCH'));

  // Manifest metadata edited
  const editedManifest = structuredClone(signed.manifest);
  editedManifest.matter.name = 'Tampered Matter';
  const editedZip = buildZip([
    { name: 'files/Contracts/SPA.txt', data: signed.docBytes },
    { name: 'manifest.json', data: Buffer.from(JSON.stringify(editedManifest), 'utf8') },
  ]);
  const rEdit = verifyArchiveBuffer(editedZip);
  assert.equal(rEdit.status, 'tampered');
  assert.ok(rEdit.issues.some((i) => i.code === 'MANIFEST_DIGEST_MISMATCH'));

  // Wrong Ed25519 public key
  const other = crypto.generateKeyPairSync('ed25519');
  const otherPub = other.publicKey.export({ type: 'spki', format: 'pem' }).toString();
  const rWrongKey = verifyArchiveBuffer(signed.zipBuf, { expectedPublicKeyPem: otherPub });
  assert.equal(rWrongKey.status, 'tampered');
  assert.ok(rWrongKey.issues.some((i) => i.code === 'SIGNATURE_KEY_MISMATCH'));

  // Extra undeclared file
  const extraZip = buildZip([
    { name: 'files/Contracts/SPA.txt', data: signed.docBytes },
    { name: 'files/Sneaky.txt', data: Buffer.from('extra', 'utf8') },
    { name: 'manifest.json', data: Buffer.from(JSON.stringify(signed.manifest), 'utf8') },
  ]);
  const rExtra = verifyArchiveBuffer(extraZip);
  assert.equal(rExtra.status, 'tampered');
  assert.ok(rExtra.issues.some((i) => i.code === 'UNEXPECTED_FILE'));

  // Duplicate ZIP entry
  const dupZip = buildZip([
    { name: 'files/Contracts/SPA.txt', data: signed.docBytes },
    { name: 'files/Contracts/SPA.txt', data: Buffer.from('spoof', 'utf8') },
    { name: 'manifest.json', data: Buffer.from(JSON.stringify(signed.manifest), 'utf8') },
  ]);
  const rDup = verifyArchiveBuffer(dupZip);
  assert.equal(rDup.status, 'tampered');
  assert.ok(rDup.issues.some((i) => i.code === 'DUPLICATE_ARCHIVE_ENTRY'));

  // Zip Slip traversal
  const slipZip = buildZip([
    { name: '../evil.txt', data: Buffer.from('x', 'utf8') },
    { name: 'manifest.json', data: Buffer.from(JSON.stringify(signed.manifest), 'utf8') },
  ]);
  const rSlip = verifyArchiveBuffer(slipZip);
  assert.equal(rSlip.status, 'tampered');
  assert.ok(rSlip.issues.some((i) => i.code === 'UNSAFE_ARCHIVE_PATH'));

  // Legacy ZIP without manifest.json
  const legacyZip = buildZip([{ name: 'doc.txt', data: Buffer.from('plain', 'utf8') }]);
  const rLegacy = verifyArchiveBuffer(legacyZip);
  assert.equal(rLegacy.status, 'unverifiable-legacy');
  assert.equal(rLegacy.valid, false);
});

test('standalone CLI runs cleanly with --json and --pubkey flags and accurate exit codes', () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-archive-cli-'));
  try {
    const signed = makeSignedArchive({ sign: true });
    const zipPath = path.join(tmpDir, 'matter.zip');
    const pubPath = path.join(tmpDir, 'firm.pub.pem');
    fs.writeFileSync(zipPath, signed.zipBuf);
    fs.writeFileSync(pubPath, signed.publicKeyPem, 'utf8');

    const out = execFileSync(process.execPath, [CLI_PATH, zipPath, '--pubkey', pubPath, '--json'], {
      encoding: 'utf8',
    });
    const parsed = JSON.parse(out);
    assert.equal(parsed.status, 'verified');
    assert.equal(parsed.valid, true);
    assert.equal(parsed.checkedFileCount, 1);

    // Wrong key -> exit code 1
    const wrongPubPath = path.join(tmpDir, 'wrong.pub.pem');
    const other = crypto.generateKeyPairSync('ed25519');
    fs.writeFileSync(wrongPubPath, other.publicKey.export({ type: 'spki', format: 'pem' }).toString(), 'utf8');
    let failedExit = 0;
    try {
      execFileSync(process.execPath, [CLI_PATH, zipPath, '--pubkey', wrongPubPath, '--json'], {
        encoding: 'utf8',
        stdio: 'pipe',
      });
    } catch (err) {
      failedExit = err.status;
      const errJson = JSON.parse(err.stdout);
      assert.equal(errJson.status, 'tampered');
    }
    assert.equal(failedExit, 1);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
