// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.archive;

import com.checkba.storage.ProjectStorageResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Local-only Ed25519 signing key management for tamper-evident matter archives.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Private keys NEVER leave the local machine, are NEVER bundled into exported archives,
 *       and are NEVER printed in logs or API responses.</li>
 *   <li>Signing payload is domain-separated: UTF-8 bytes of {@code "awd-matter-manifest-v1\0"}
 *       followed by UTF-8 bytes of the lowercase 64-hex manifest SHA-256 digest.</li>
 *   <li>Private key files generated locally are written atomically with owner-only {@code 0600}
 *       POSIX permissions.</li>
 * </ul>
 */
@Service
public class ArchiveSigningKeyService {

    private static final Logger log = LoggerFactory.getLogger(ArchiveSigningKeyService.class);

    public static final String ALGORITHM = "Ed25519";
    public static final String DOMAIN_SEPARATOR_DISPLAY = "awd-matter-manifest-v1\\0";
    public static final byte[] DOMAIN_SEPARATOR_BYTES =
            "awd-matter-manifest-v1\0".getBytes(StandardCharsets.UTF_8);

    private static final String LOCAL_KEYS_DIR = "keys";
    private static final String LOCAL_PRIVATE_KEY_FILE = "matter-archive-ed25519.pkcs8.pem";
    private static final String LOCAL_PUBLIC_KEY_FILE = "matter-archive-ed25519.pub.pem";

    private final ProjectStorageResolver storageResolver;
    private volatile String configuredKeyPath;

    public ArchiveSigningKeyService(
            ProjectStorageResolver storageResolver,
            @Value("${awd.archive.signing-key-path:${AWD_ARCHIVE_SIGNING_KEY_PATH:}}") String configuredKeyPath) {
        this.storageResolver = storageResolver;
        this.configuredKeyPath = configuredKeyPath == null ? "" : configuredKeyPath.trim();
    }

    /** Test hook to override key path cleanly without mutating process env. */
    void setConfiguredKeyPathForTest(String path) {
        this.configuredKeyPath = path == null ? "" : path.trim();
    }

    public record SigningKeyStatus(
            boolean configured,
            String algorithm,
            String source,
            String keyId,
            String publicKeySha256,
            String publicKeyPem
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("configured", configured);
            m.put("algorithm", algorithm);
            m.put("source", source);
            m.put("keyId", keyId);
            m.put("publicKeySha256", publicKeySha256);
            m.put("publicKeyPem", publicKeyPem);
            return m;
        }
    }

    public record SignatureBlock(
            String algorithm,
            String domainSeparator,
            String keyId,
            String publicKeySha256,
            String publicKeyPem,
            String value
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("algorithm", algorithm);
            m.put("domainSeparator", domainSeparator);
            m.put("keyId", keyId);
            m.put("publicKeySha256", publicKeySha256);
            m.put("publicKeyPem", publicKeyPem);
            m.put("value", value);
            return m;
        }
    }

    private record LoadedKey(PrivateKey privateKey, PublicKey publicKey, String source) {}

    /** Returns public key metadata & fingerprint only; never returns private key material. */
    public SigningKeyStatus getStatus() {
        Optional<LoadedKey> loaded = loadActiveKey();
        if (loaded.isEmpty()) {
            return new SigningKeyStatus(false, ALGORITHM, "none", null, null, null);
        }
        PublicKey pub = loaded.get().publicKey();
        String pubSha = publicKeySha256(pub);
        return new SigningKeyStatus(
                true,
                ALGORITHM,
                loaded.get().source(),
                keyIdFromSha256(pubSha),
                pubSha,
                encodePublicKeyPem(pub)
        );
    }

    /**
     * Generates a fresh local Ed25519 key pair under {@code {globalRoot}/keys/} with owner-only
     * permissions. If a local key already exists and {@code overwrite} is false, returns the
     * existing key status without replacing it.
     */
    public synchronized SigningKeyStatus generateLocalKey(boolean overwrite) {
        Path keyDir = storageResolver.globalRoot().resolve(LOCAL_KEYS_DIR);
        Path privFile = keyDir.resolve(LOCAL_PRIVATE_KEY_FILE);
        Path pubFile = keyDir.resolve(LOCAL_PUBLIC_KEY_FILE);

        if (!overwrite && Files.isRegularFile(privFile)) {
            return getStatus();
        }
        try {
            Files.createDirectories(keyDir);
            KeyPairGenerator kpg = KeyPairGenerator.getInstance(ALGORITHM);
            KeyPair pair = kpg.generateKeyPair();

            String privPem = encodePem("PRIVATE KEY", pair.getPrivate().getEncoded());
            String pubPem = encodePublicKeyPem(pair.getPublic());

            writeAtomicRestricted(privFile, privPem.getBytes(StandardCharsets.UTF_8), true);
            writeAtomicRestricted(pubFile, pubPem.getBytes(StandardCharsets.UTF_8), false);

            String pubSha = publicKeySha256(pair.getPublic());
            log.info("Generated local Ed25519 matter archive signing key (keyId={})", keyIdFromSha256(pubSha));
            return new SigningKeyStatus(
                    true,
                    ALGORITHM,
                    configuredKeyPath.isEmpty() ? "local" : "configured",
                    keyIdFromSha256(pubSha),
                    pubSha,
                    pubPem
            );
        } catch (Exception e) {
            throw new IllegalStateException("Failed to generate local Ed25519 signing key", e);
        }
    }

    /** Signs a 64-hex manifest digest using the active local Ed25519 private key. */
    public Optional<SignatureBlock> signManifestDigest(String manifestDigestHex) {
        if (manifestDigestHex == null || !manifestDigestHex.matches("^[0-9a-f]{64}$")) {
            throw new IllegalArgumentException("Manifest digest must be lowercase 64-hex SHA-256");
        }
        Optional<LoadedKey> loadedOpt = loadActiveKey();
        if (loadedOpt.isEmpty()) {
            return Optional.empty();
        }
        LoadedKey loaded = loadedOpt.get();
        try {
            byte[] payload = signingPayload(manifestDigestHex);
            Signature sig = Signature.getInstance(ALGORITHM);
            sig.initSign(loaded.privateKey());
            sig.update(payload);
            byte[] rawSig = sig.sign();

            String pubSha = publicKeySha256(loaded.publicKey());
            return Optional.of(new SignatureBlock(
                    ALGORITHM,
                    DOMAIN_SEPARATOR_DISPLAY,
                    keyIdFromSha256(pubSha),
                    pubSha,
                    encodePublicKeyPem(loaded.publicKey()),
                    Base64.getEncoder().encodeToString(rawSig)
            ));
        } catch (Exception e) {
            throw new IllegalStateException("Ed25519 signing failed", e);
        }
    }

    /**
     * Verifies an Ed25519 signature block against a manifest digest and optional expected public key PEM.
     *
     * @return null if valid, or a non-null error reason code/message pair via {@link SignatureCheckResult}.
     */
    public SignatureCheckResult verifySignature(
            String manifestDigestHex,
            Map<String, Object> signatureMap,
            String expectedPublicKeyPem) {
        if (signatureMap == null) {
            if (expectedPublicKeyPem != null && !expectedPublicKeyPem.isBlank()) {
                return SignatureCheckResult.fail("SIGNATURE_MISSING",
                        "Archive is unsigned, but verification required a signature matching the provided public key");
            }
            return SignatureCheckResult.unsigned();
        }

        String algo = stringField(signatureMap, "algorithm");
        if (!ALGORITHM.equals(algo)) {
            return SignatureCheckResult.fail("UNSUPPORTED_SIGNATURE_ALGORITHM",
                    "Unsupported signature algorithm: " + algo);
        }

        String domain = stringField(signatureMap, "domainSeparator");
        if (domain != null && !DOMAIN_SEPARATOR_DISPLAY.equals(domain)) {
            return SignatureCheckResult.fail("INVALID_DOMAIN_SEPARATOR",
                    "Unexpected signature domain separator");
        }

        String sigB64 = stringField(signatureMap, "value");
        String embeddedPubPem = stringField(signatureMap, "publicKeyPem");
        String declaredKeyId = stringField(signatureMap, "keyId");
        String declaredPubSha = stringField(signatureMap, "publicKeySha256");

        if (sigB64 == null || sigB64.isBlank()) {
            return SignatureCheckResult.fail("SIGNATURE_MALFORMED", "Missing signature value");
        }

        PublicKey keyToUse;
        try {
            PublicKey embeddedKey = (embeddedPubPem != null && !embeddedPubPem.isBlank())
                    ? parsePublicKeyPem(embeddedPubPem)
                    : null;

            if (expectedPublicKeyPem != null && !expectedPublicKeyPem.isBlank()) {
                PublicKey expectedKey = parsePublicKeyPem(expectedPublicKeyPem);
                if (embeddedKey != null && !Arrays.equals(embeddedKey.getEncoded(), expectedKey.getEncoded())) {
                    return SignatureCheckResult.fail("SIGNATURE_KEY_MISMATCH",
                            "Archive was signed by a different Ed25519 key than the expected public key");
                }
                keyToUse = expectedKey;
            } else {
                if (embeddedKey == null) {
                    return SignatureCheckResult.fail("SIGNATURE_KEY_MISSING",
                            "Signature does not include a public key and no expected public key was provided");
                }
                keyToUse = embeddedKey;
            }
        } catch (Exception e) {
            return SignatureCheckResult.fail("PUBLIC_KEY_INVALID", "Invalid Ed25519 public key PEM");
        }

        String actualPubSha = publicKeySha256(keyToUse);
        String actualKeyId = keyIdFromSha256(actualPubSha);
        if (declaredPubSha != null && !declaredPubSha.equalsIgnoreCase(actualPubSha)) {
            return SignatureCheckResult.fail("SIGNATURE_KEY_FINGERPRINT_MISMATCH",
                    "Declared publicKeySha256 does not match the Ed25519 public key");
        }
        if (declaredKeyId != null && !declaredKeyId.equalsIgnoreCase(actualKeyId)) {
            return SignatureCheckResult.fail("SIGNATURE_KEY_ID_MISMATCH",
                    "Declared keyId does not match the Ed25519 public key fingerprint");
        }

        try {
            byte[] sigBytes = Base64.getDecoder().decode(sigB64.trim());
            Signature verifier = Signature.getInstance(ALGORITHM);
            verifier.initVerify(keyToUse);
            verifier.update(signingPayload(manifestDigestHex));
            if (!verifier.verify(sigBytes)) {
                return SignatureCheckResult.fail("SIGNATURE_INVALID",
                        "Ed25519 signature verification failed");
            }
            return SignatureCheckResult.verified(actualKeyId, actualPubSha);
        } catch (Exception e) {
            return SignatureCheckResult.fail("SIGNATURE_INVALID", "Ed25519 signature is malformed or invalid");
        }
    }

    public record SignatureCheckResult(
            boolean signed,
            Boolean valid,
            String keyId,
            String publicKeySha256,
            String errorCode,
            String errorMessage
    ) {
        static SignatureCheckResult unsigned() {
            return new SignatureCheckResult(false, null, null, null, null, null);
        }
        static SignatureCheckResult verified(String keyId, String pubSha) {
            return new SignatureCheckResult(true, Boolean.TRUE, keyId, pubSha, null, null);
        }
        static SignatureCheckResult fail(String code, String msg) {
            return new SignatureCheckResult(true, Boolean.FALSE, null, null, code, msg);
        }
    }

    public static byte[] signingPayload(String manifestDigestHex) {
        byte[] digestUtf8 = manifestDigestHex.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[DOMAIN_SEPARATOR_BYTES.length + digestUtf8.length];
        System.arraycopy(DOMAIN_SEPARATOR_BYTES, 0, out, 0, DOMAIN_SEPARATOR_BYTES.length);
        System.arraycopy(digestUtf8, 0, out, DOMAIN_SEPARATOR_BYTES.length, digestUtf8.length);
        return out;
    }

    public static String publicKeySha256(PublicKey publicKey) {
        return CanonicalJson.sha256Hex(publicKey.getEncoded());
    }

    public static String keyIdFromSha256(String sha256) {
        return sha256.substring(0, 16);
    }

    public static String encodePublicKeyPem(PublicKey publicKey) {
        return encodePem("PUBLIC KEY", publicKey.getEncoded());
    }

    public static PublicKey parsePublicKeyPem(String pem) throws Exception {
        byte[] der = decodePem(pem, "PUBLIC KEY");
        return KeyFactory.getInstance(ALGORITHM).generatePublic(new X509EncodedKeySpec(der));
    }

    private Optional<LoadedKey> loadActiveKey() {
        if (!configuredKeyPath.isEmpty()) {
            Path p = Paths.get(configuredKeyPath);
            if (Files.isRegularFile(p)) {
                return Optional.of(readKeyPairFromDisk(p, siblingPublicPath(p), "configured"));
            }
        }
        Path keyDir = storageResolver.globalRoot().resolve(LOCAL_KEYS_DIR);
        Path localPriv = keyDir.resolve(LOCAL_PRIVATE_KEY_FILE);
        Path localPub = keyDir.resolve(LOCAL_PUBLIC_KEY_FILE);
        if (Files.isRegularFile(localPriv)) {
            return Optional.of(readKeyPairFromDisk(localPriv, localPub, "local"));
        }
        return Optional.empty();
    }

    private static Path siblingPublicPath(Path privPath) {
        String name = privPath.getFileName().toString();
        String pubName = name.endsWith(".pkcs8.pem")
                ? name.substring(0, name.length() - ".pkcs8.pem".length()) + ".pub.pem"
                : name + ".pub";
        return privPath.resolveSibling(pubName);
    }

    private LoadedKey readKeyPairFromDisk(Path privPath, Path pubPath, String source) {
        try {
            String privPem = Files.readString(privPath, StandardCharsets.UTF_8);
            byte[] pkcs8 = decodePem(privPem, "PRIVATE KEY");
            PrivateKey priv = KeyFactory.getInstance(ALGORITHM).generatePrivate(new PKCS8EncodedKeySpec(pkcs8));

            PublicKey pub = null;
            if (pubPath != null && Files.isRegularFile(pubPath)) {
                pub = parsePublicKeyPem(Files.readString(pubPath, StandardCharsets.UTF_8));
            }
            if (pub == null) {
                pub = deriveEd25519PublicKeyFromPrivate(priv);
            }
            return new LoadedKey(priv, pub, source);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load Ed25519 archive signing key", e);
        }
    }

    /**
     * Derives the SPKI public key from a JDK 21 Ed25519 private key when no companion {@code .pub.pem}
     * exists on disk (e.g., when a firm supplies only {@code AWD_ARCHIVE_SIGNING_KEY_PATH}).
     */
    private static PublicKey deriveEd25519PublicKeyFromPrivate(PrivateKey privateKey) throws Exception {
        // JDK 15+ sun.security.ec.ed / standard JCA EdECPrivateKey does not directly expose public key,
        // but Ed25519 RFC 8032 key derivation from the 32-byte seed is standard; for PKCS8 v2 keys or
        // when JDK exposes it via reflection-free fallback, require companion .pub.pem if seed-only derivation
        // is not available. Let's derive cleanly via Ed25519 standard RFC 8032 SHA-512 + scalar mult or
        // require companion .pub.pem? Wait: we can derive Ed25519 public point from the 32-byte seed in
        // ~40 lines of BigInteger arithmetic (RFC 8032 §5.1.5) with zero external dependencies!
        if (privateKey instanceof java.security.interfaces.EdECPrivateKey edPriv) {
            byte[] seed = edPriv.getBytes()
                    .orElseThrow(() -> new IllegalStateException("Ed25519 private key bytes unavailable"));
            byte[] rawPub = Ed25519PublicFromSeed.derivePublicKey(seed);
            // X.509 SPKI header for Ed25519 (OID 1.3.101.112): 30 2a 30 05 06 03 2b 65 70 03 21 00 + 32B
            byte[] spkiPrefix = new byte[]{
                    0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
            };
            byte[] spki = new byte[spkiPrefix.length + rawPub.length];
            System.arraycopy(spkiPrefix, 0, spki, 0, spkiPrefix.length);
            System.arraycopy(rawPub, 0, spki, spkiPrefix.length, rawPub.length);
            return KeyFactory.getInstance(ALGORITHM).generatePublic(new X509EncodedKeySpec(spki));
        }
        throw new IllegalStateException("Companion public key file (.pub.pem) required for non-EdEC key");
    }

    private static void writeAtomicRestricted(Path target, byte[] bytes, boolean ownerOnly) throws IOException {
        Path tmp = Files.createTempFile(target.getParent(), ".awd-key-", ".tmp");
        try {
            if (ownerOnly) {
                trySetPosixPermissions(tmp, EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE));
            }
            Files.write(tmp, bytes);
            if (ownerOnly) {
                trySetPosixPermissions(tmp, EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE));
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            if (Files.exists(tmp)) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            } else {
                throw atomicUnsupported;
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
        if (ownerOnly) {
            trySetPosixPermissions(target, EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE));
        }
    }

    private static void trySetPosixPermissions(Path path, Set<PosixFilePermission> perms) {
        try {
            Files.setPosixFilePermissions(path, perms);
        } catch (UnsupportedOperationException | IOException ignored) {
            // Non-POSIX filesystems (Windows) fall back to user profile ACLs.
        }
    }

    private static String encodePem(String label, byte[] der) {
        String b64 = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der);
        return "-----BEGIN " + label + "-----\n" + b64 + "\n-----END " + label + "-----\n";
    }

    private static byte[] decodePem(String pem, String expectedLabel) {
        if (pem == null) throw new IllegalArgumentException("PEM is null");
        String begin = "-----BEGIN " + expectedLabel + "-----";
        String end = "-----END " + expectedLabel + "-----";
        int s = pem.indexOf(begin);
        int e = pem.indexOf(end);
        if (s < 0 || e < 0 || e <= s) {
            throw new IllegalArgumentException("Invalid PEM block for " + expectedLabel);
        }
        String body = pem.substring(s + begin.length(), e).replaceAll("\\s+", "");
        return Base64.getDecoder().decode(body);
    }

    private static String stringField(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof String s ? s : null;
    }

    /**
     * Minimal RFC 8032 §5.1.5 Ed25519 public key derivation from a 32-byte seed, used only when
     * an external PKCS#8 private key file has no companion {@code .pub.pem}.
     */
    static final class Ed25519PublicFromSeed {
        private static final java.math.BigInteger P =
                java.math.BigInteger.ONE.shiftLeft(255).subtract(java.math.BigInteger.valueOf(19));
        private static final java.math.BigInteger D = new java.math.BigInteger(
                "37095705934669439343138083508754565189542113879843219016388785533085940283555");
        private static final java.math.BigInteger BX = new java.math.BigInteger(
                "15112221349535400772501151409588531511454012693041857206046113283949847762202");
        private static final java.math.BigInteger BY = new java.math.BigInteger(
                "46316835694926478169428394003475163141307993866256225615783033603165251855960");

        private Ed25519PublicFromSeed() {}

        static byte[] derivePublicKey(byte[] seed) throws Exception {
            if (seed == null || seed.length != 32) {
                throw new IllegalArgumentException("Ed25519 seed must be 32 bytes");
            }
            byte[] h = java.security.MessageDigest.getInstance("SHA-512").digest(seed);
            h[0] &= (byte) 248;
            h[31] &= (byte) 127;
            h[31] |= (byte) 64;

            // Little-endian scalar
            byte[] scalarBe = new byte[32];
            for (int i = 0; i < 32; i++) scalarBe[i] = h[31 - i];
            java.math.BigInteger a = new java.math.BigInteger(1, scalarBe);

            java.math.BigInteger[] pt = scalarMult(new java.math.BigInteger[]{BX, BY}, a);
            byte[] yBytes = pt[1].toByteArray();
            byte[] encoded = new byte[32];
            // Convert big-endian yBytes to little-endian 32-byte array
            for (int i = 0; i < yBytes.length; i++) {
                int idx = yBytes.length - 1 - i;
                if (i < 32) encoded[i] = yBytes[idx];
            }
            if (pt[0].testBit(0)) {
                encoded[31] |= (byte) 0x80;
            }
            return encoded;
        }

        private static java.math.BigInteger[] edwardsAdd(java.math.BigInteger[] p1, java.math.BigInteger[] p2) {
            java.math.BigInteger x1 = p1[0], y1 = p1[1], x2 = p2[0], y2 = p2[1];
            java.math.BigInteger x1y2 = x1.multiply(y2).mod(P);
            java.math.BigInteger y1x2 = y1.multiply(x2).mod(P);
            java.math.BigInteger y1y2 = y1.multiply(y2).mod(P);
            java.math.BigInteger x1x2 = x1.multiply(x2).mod(P);
            java.math.BigInteger dxxyy = D.multiply(x1x2).mod(P).multiply(y1y2).mod(P);
            java.math.BigInteger x3 = x1y2.add(y1x2).mod(P)
                    .multiply(java.math.BigInteger.ONE.add(dxxyy).modInverse(P)).mod(P);
            java.math.BigInteger y3 = y1y2.add(x1x2).mod(P)
                    .multiply(java.math.BigInteger.ONE.subtract(dxxyy).mod(P).modInverse(P)).mod(P);
            return new java.math.BigInteger[]{x3, y3};
        }

        private static java.math.BigInteger[] scalarMult(java.math.BigInteger[] base, java.math.BigInteger k) {
            java.math.BigInteger[] r = new java.math.BigInteger[]{
                    java.math.BigInteger.ZERO, java.math.BigInteger.ONE};
            java.math.BigInteger[] addend = base;
            for (int bit = 0; bit < k.bitLength(); bit++) {
                if (k.testBit(bit)) {
                    r = edwardsAdd(r, addend);
                }
                addend = edwardsAdd(addend, addend);
            }
            return r;
        }
    }
}
