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
  assertCanonicalJsonNumbers,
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

test('canonicalJsonStringify matches Java safe-integer and lone-surrogate contract', () => {
  assert.equal(canonicalJsonStringify(9007199254740991), '9007199254740991');
  assert.equal(canonicalJsonStringify(-9007199254740991), '-9007199254740991');
  assert.throws(() => canonicalJsonStringify(9007199254740992));
  assert.throws(() => canonicalJsonStringify(0.0000001));
  assert.throws(() => assertCanonicalJsonNumbers('{"id":9007199254740993}'));
  assert.throws(() => assertCanonicalJsonNumbers('{"x":1.0}'));
  assert.throws(() => assertCanonicalJsonNumbers('{"x":1e-7}'));
  assert.doesNotThrow(() => assertCanonicalJsonNumbers('{"note":"1.5 and 9007199254740993 inside string","id":9007199254740991}'));

  // Lone UTF-16 surrogate normalizes to U+FFFD (UTF-8 hex 22efbfbd22), matching Java CanonicalJson
  const canonicalLone = canonicalJsonStringify('\uD800');
  assert.equal(canonicalLone, '"\uFFFD"');
  assert.equal(Buffer.from(canonicalLone, 'utf8').toString('hex'), '22efbfbd22');

  // Valid emoji surrogate pair stays intact
  const emoji = '\uD83D\uDCDC';
  assert.equal(canonicalJsonStringify(emoji), `"${emoji}"`);
});

test('enforces aggregate ZIP decompressed byte budget, manifest cap, declared-vs-actual mismatch, and directory count', () => {
  const signed = makeSignedArchive({ sign: true });

  // 1. Pinned vs embedded trust scope distinction
  const pinnedReport = verifyArchiveBuffer(signed.zipBuf, { expectedPublicKeyPem: signed.publicKeyPem });
  assert.equal(pinnedReport.pinnedKeyChecked, true);
  const embeddedReport = verifyArchiveBuffer(signed.zipBuf);
  assert.equal(embeddedReport.pinnedKeyChecked, false);

  // 2. Aggregate decompressed byte budget across multiple entries
  const multiZip = buildZip([
    { name: 'files/a.txt', data: Buffer.alloc(600, 'a') },
    { name: 'files/b.txt', data: Buffer.alloc(600, 'b') },
    { name: 'manifest.json', data: Buffer.from('{}', 'utf8') },
  ]);
  const rBudget = verifyArchiveBuffer(multiZip, {
    limits: { maxTotalUncompressedBytes: 1000, maxManifestBytes: 500, maxEntries: 10 },
  });
  assert.equal(rBudget.status, 'tampered');
  assert.ok(rBudget.issues.some((i) => i.code === 'ARCHIVE_SIZE_LIMIT_EXCEEDED'));

  // 3. Manifest size cap enforced BEFORE JSON parsing
  const bigManifestZip = buildZip([
    { name: 'manifest.json', data: Buffer.alloc(500, ' ') },
  ]);
  const rBigManifest = verifyArchiveBuffer(bigManifestZip, {
    limits: { maxTotalUncompressedBytes: 10_000, maxManifestBytes: 100, maxEntries: 10 },
  });
  assert.equal(rBigManifest.status, 'tampered');
  assert.ok(rBigManifest.issues.some((i) => i.code === 'MANIFEST_TOO_LARGE'));

  // 4. Directory entries counted against maxEntries
  const dirZip = buildZip([
    { name: 'files/d1/', data: Buffer.alloc(0) },
    { name: 'files/d2/', data: Buffer.alloc(0) },
    { name: 'files/d3/', data: Buffer.alloc(0) },
    { name: 'files/d4/', data: Buffer.alloc(0) },
  ], { deflate: false });
  const rDirs = verifyArchiveBuffer(dirZip, { limits: { maxEntries: 3 } });
  assert.equal(rDirs.status, 'tampered');
  assert.ok(rDirs.issues.some((i) => i.code === 'ARCHIVE_TOO_MANY_ENTRIES'));

  // 5. Declared-vs-actual decompressed size mismatch (header lies about uncompressed size)
  const payload = Buffer.from('A'.repeat(200), 'utf8');
  const spoofZip = buildZip([{ name: 'files/a.txt', data: payload }], { deflate: true });
  // Patch central directory uncompressed size field (offset cdOffset + 24) to lie as 10 bytes
  const eocdOffset = spoofZip.length - 22;
  const cdOffset = spoofZip.readUInt32LE(eocdOffset + 16);
  spoofZip.writeUInt32LE(10, cdOffset + 24);
  const rSpoof = verifyArchiveBuffer(spoofZip);
  assert.equal(rSpoof.status, 'tampered');
  assert.ok(rSpoof.issues.some((i) => i.code === 'ZIP_ENTRY_SIZE_MISMATCH'));

  // 6. Unsafe integer literal in raw manifest.json rejected before JSON.parse rounds it
  const badNumManifestText = '{"schemaVersion":"awd-matter-manifest-v1","matter":{"id":9007199254740993}}';
  const badNumZip = buildZip([{ name: 'manifest.json', data: Buffer.from(badNumManifestText, 'utf8') }]);
  const rBadNum = verifyArchiveBuffer(badNumZip);
  assert.equal(rBadNum.status, 'tampered');
  assert.ok(rBadNum.issues.some((i) => i.code === 'MANIFEST_CANONICALIZATION_FAILED'));

  // 7. Duplicate directory entries rejected immediately
  const dupDirZip = buildZip([
    { name: 'files/sub/', data: Buffer.alloc(0) },
    { name: 'files/./sub/', data: Buffer.alloc(0) },
  ], { deflate: false });
  const rDupDir = verifyArchiveBuffer(dupDirZip);
  assert.equal(rDupDir.status, 'tampered');
  assert.ok(rDupDir.issues.some((i) => i.code === 'DUPLICATE_ARCHIVE_ENTRY'));

  // 8. Directory entries carrying non-zero payload bytes rejected (both STORE and DEFLATE)
  const payloadDirStore = buildZip([
    { name: 'files/sub/', data: Buffer.from('dir-payload', 'utf8') },
  ], { deflate: false });
  const rDirStore = verifyArchiveBuffer(payloadDirStore);
  assert.equal(rDirStore.status, 'tampered');
  assert.ok(rDirStore.issues.some((i) => i.code === 'DIRECTORY_HAS_PAYLOAD'));

  const payloadDirDeflate = buildZip([
    { name: 'files/sub/', data: Buffer.from('A'.repeat(200), 'utf8') },
  ], { deflate: true });
  // Even if central directory lies about uncompSize=0, inflating must detect payload and reject
  const dirEocdOffset = payloadDirDeflate.length - 22;
  const dirCdOffset = payloadDirDeflate.readUInt32LE(dirEocdOffset + 16);
  payloadDirDeflate.writeUInt32LE(0, dirCdOffset + 24);
  const rDirDeflate = verifyArchiveBuffer(payloadDirDeflate);
  assert.equal(rDirDeflate.status, 'tampered');
  assert.ok(rDirDeflate.issues.some((i) => i.code === 'DIRECTORY_HAS_PAYLOAD'));
});
