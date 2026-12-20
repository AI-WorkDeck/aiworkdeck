// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.archive;

import com.checkba.service.LangText;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.version.VersionException;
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
 * Local Ed25519 signing key management for tamper-evident matter archives.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Generated signing keys are isolated <b>per project</b> under
 *       {@code {globalRoot}/keys/projects/project-{projectId}/matter-archive-ed25519.pkcs8.pem}
 *       with owner-only {@code 0600} POSIX permissions, so a project admin on matter A can never
 *       create or replace the signing identity of matter B.</li>
 *   <li>An administrator-provisioned installation key ({@code AWD_ARCHIVE_SIGNING_KEY_PATH}) is
 *       strictly read-only at runtime: project endpoints cannot replace or mutate it.</li>
 *   <li>Private keys NEVER leave the machine, are NEVER bundled into exported archives, and are
 *       NEVER printed in logs or API responses.</li>
 *   <li>Signing payload is domain-separated: UTF-8 bytes of {@code "awd-matter-manifest-v1\0"}
 *       followed by UTF-8 bytes of the lowercase 64-hex manifest SHA-256 digest.</li>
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
    private static final String PROJECT_KEYS_SUBDIR = "projects";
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
            String scope,
            String keyId,
            String publicKeySha256,
            String publicKeyPem
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("configured", configured);
            m.put("algorithm", algorithm);
            m.put("source", source);
            m.put("scope", scope);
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

    private record LoadedKey(PrivateKey privateKey, PublicKey publicKey, String source, String scope) {}

    /** Returns public key metadata &amp; fingerprint for a matter; never returns private key material. */
    public SigningKeyStatus getStatus(long projectId) {
        Optional<LoadedKey> loaded = loadActiveKey(projectId);
        if (loaded.isEmpty()) {
            return new SigningKeyStatus(false, ALGORITHM, "none", "project", null, null, null);
        }
        PublicKey pub = loaded.get().publicKey();
        String pubSha = publicKeySha256(pub);
        return new SigningKeyStatus(
                true,
                ALGORITHM,
                loaded.get().source(),
                loaded.get().scope(),
                keyIdFromSha256(pubSha),
                pubSha,
                encodePublicKeyPem(pub)
        );
    }

    /**
     * Generates a fresh per-project Ed25519 key pair under
     * {@code {globalRoot}/keys/projects/project-{projectId}/} with owner-only permissions.
     *
     * <p>If an installation-wide key is externally configured via {@code AWD_ARCHIVE_SIGNING_KEY_PATH},
     * refuses mutation so project callers cannot override or spoof the installation key.
     */
    public synchronized SigningKeyStatus generateProjectKey(long projectId, boolean overwrite) {
        if (hasConfiguredInstallationKey()) {
            if (overwrite) {
                throw VersionException.userFacing(LangText.of(
                        "当前已由系统配置统一签名密钥，项目内无法覆盖",
                        "An installation-wide signing key is externally configured and cannot be overwritten from a project"));
            }
            return getStatus(projectId);
        }

        Path keyDir = projectKeyDir(projectId);
        Path privFile = keyDir.resolve(LOCAL_PRIVATE_KEY_FILE);
        Path pubFile = keyDir.resolve(LOCAL_PUBLIC_KEY_FILE);

        if (!overwrite && Files.isRegularFile(privFile)) {
            return getStatus(projectId);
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
            log.info("Generated project-scoped Ed25519 matter archive signing key (projectId={}, keyId={})",
                    projectId, keyIdFromSha256(pubSha));
            return new SigningKeyStatus(
                    true,
                    ALGORITHM,
                    "local",
                    "project",
                    keyIdFromSha256(pubSha),
                    pubSha,
                    pubPem
            );
        } catch (Exception e) {
            throw new IllegalStateException("Failed to generate project Ed25519 signing key", e);
        }
    }

    /** Signs a 64-hex manifest digest using the active Ed25519 private key for {@code projectId}. */
    public Optional<SignatureBlock> signManifestDigest(long projectId, String manifestDigestHex) {
        if (manifestDigestHex == null || !manifestDigestHex.matches("^[0-9a-f]{64}$")) {
            throw new IllegalArgumentException("Manifest digest must be lowercase 64-hex SHA-256");
        }
        Optional<LoadedKey> loadedOpt = loadActiveKey(projectId);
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
     */
    public SignatureCheckResult verifySignature(
            String manifestDigestHex,
            Map<String, Object> signatureMap,
            String expectedPublicKeyPem) {
        boolean pinned = expectedPublicKeyPem != null && !expectedPublicKeyPem.isBlank();
        if (signatureMap == null) {
            if (pinned) {
                return SignatureCheckResult.fail(true, "SIGNATURE_MISSING",
                        "Archive is unsigned, but verification required a signature matching the provided public key");
            }
            return SignatureCheckResult.unsigned();
        }

        String algo = stringField(signatureMap, "algorithm");
        if (!ALGORITHM.equals(algo)) {
            return SignatureCheckResult.fail(pinned, "UNSUPPORTED_SIGNATURE_ALGORITHM",
                    "Unsupported signature algorithm: " + algo);
        }

        String domain = stringField(signatureMap, "domainSeparator");
        if (domain != null && !DOMAIN_SEPARATOR_DISPLAY.equals(domain)) {
            return SignatureCheckResult.fail(pinned, "INVALID_DOMAIN_SEPARATOR",
                    "Unexpected signature domain separator");
        }

        String sigB64 = stringField(signatureMap, "value");
        String embeddedPubPem = stringField(signatureMap, "publicKeyPem");
        String declaredKeyId = stringField(signatureMap, "keyId");
        String declaredPubSha = stringField(signatureMap, "publicKeySha256");

        if (sigB64 == null || sigB64.isBlank()) {
            return SignatureCheckResult.fail(pinned, "SIGNATURE_MALFORMED", "Missing signature value");
        }

        PublicKey keyToUse;
        try {
            PublicKey embeddedKey = (embeddedPubPem != null && !embeddedPubPem.isBlank())
                    ? parsePublicKeyPem(embeddedPubPem)
                    : null;

            if (pinned) {
                PublicKey expectedKey = parsePublicKeyPem(expectedPublicKeyPem);
                if (embeddedKey != null && !Arrays.equals(embeddedKey.getEncoded(), expectedKey.getEncoded())) {
                    return SignatureCheckResult.fail(true, "SIGNATURE_KEY_MISMATCH",
                            "Archive was signed by a different Ed25519 key than the expected public key");
                }
                keyToUse = expectedKey;
            } else {
                if (embeddedKey == null) {
                    return SignatureCheckResult.fail(false, "SIGNATURE_KEY_MISSING",
                            "Signature does not include a public key and no expected public key was provided");
                }
                keyToUse = embeddedKey;
            }
        } catch (Exception e) {
            return SignatureCheckResult.fail(pinned, "PUBLIC_KEY_INVALID", "Invalid Ed25519 public key PEM");
        }

        String actualPubSha = publicKeySha256(keyToUse);
        String actualKeyId = keyIdFromSha256(actualPubSha);
        if (declaredPubSha != null && !declaredPubSha.equalsIgnoreCase(actualPubSha)) {
            return SignatureCheckResult.fail(pinned, "SIGNATURE_KEY_FINGERPRINT_MISMATCH",
                    "Declared publicKeySha256 does not match the Ed25519 public key");
        }
        if (declaredKeyId != null && !declaredKeyId.equalsIgnoreCase(actualKeyId)) {
            return SignatureCheckResult.fail(pinned, "SIGNATURE_KEY_ID_MISMATCH",
                    "Declared keyId does not match the Ed25519 public key fingerprint");
        }

        try {
            byte[] sigBytes = Base64.getDecoder().decode(sigB64.trim());
            Signature verifier = Signature.getInstance(ALGORITHM);
            verifier.initVerify(keyToUse);
            verifier.update(signingPayload(manifestDigestHex));
            if (!verifier.verify(sigBytes)) {
                return SignatureCheckResult.fail(pinned, "SIGNATURE_INVALID",
                        "Ed25519 signature verification failed");
            }
            return SignatureCheckResult.verified(pinned, actualKeyId, actualPubSha);
        } catch (Exception e) {
            return SignatureCheckResult.fail(pinned, "SIGNATURE_INVALID", "Ed25519 signature is malformed or invalid");
        }
    }

    public record SignatureCheckResult(
            boolean signed,
            Boolean valid,
            boolean pinnedKeyChecked,
            String keyId,
            String publicKeySha256,
            String errorCode,
            String errorMessage
    ) {
        static SignatureCheckResult unsigned() {
            return new SignatureCheckResult(false, null, false, null, null, null, null);
        }
        static SignatureCheckResult verified(boolean pinned, String keyId, String pubSha) {
            return new SignatureCheckResult(true, Boolean.TRUE, pinned, keyId, pubSha, null, null);
        }
        static SignatureCheckResult fail(boolean pinned, String code, String msg) {
            return new SignatureCheckResult(true, Boolean.FALSE, pinned, null, null, code, msg);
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

    private boolean hasConfiguredInstallationKey() {
        return !configuredKeyPath.isEmpty() && Files.isRegularFile(Paths.get(configuredKeyPath));
    }

    private Path projectKeyDir(long projectId) {
        return storageResolver.globalRoot()
                .resolve(LOCAL_KEYS_DIR)
                .resolve(PROJECT_KEYS_SUBDIR)
                .resolve("project-" + projectId);
    }

    private Optional<LoadedKey> loadActiveKey(long projectId) {
        if (hasConfiguredInstallationKey()) {
            Path p = Paths.get(configuredKeyPath);
            return Optional.of(readKeyPairFromDisk(p, siblingPublicPath(p), "configured", "installation"));
        }
        Path projDir = projectKeyDir(projectId);
        Path projPriv = projDir.resolve(LOCAL_PRIVATE_KEY_FILE);
        Path projPub = projDir.resolve(LOCAL_PUBLIC_KEY_FILE);
        if (Files.isRegularFile(projPriv)) {
            return Optional.of(readKeyPairFromDisk(projPriv, projPub, "local", "project"));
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

    private LoadedKey readKeyPairFromDisk(Path privPath, Path pubPath, String source, String scope) {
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
            return new LoadedKey(priv, pub, source, scope);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load Ed25519 archive signing key", e);
        }
    }

    private static PublicKey deriveEd25519PublicKeyFromPrivate(PrivateKey privateKey) throws Exception {
        if (privateKey instanceof java.security.interfaces.EdECPrivateKey edPriv) {
            byte[] seed = edPriv.getBytes()
                    .orElseThrow(() -> new IllegalStateException("Ed25519 private key bytes unavailable"));
            byte[] rawPub = Ed25519PublicFromSeed.derivePublicKey(seed);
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

            byte[] scalarBe = new byte[32];
            for (int i = 0; i < 32; i++) scalarBe[i] = h[31 - i];
            java.math.BigInteger a = new java.math.BigInteger(1, scalarBe);

            java.math.BigInteger[] pt = scalarMult(new java.math.BigInteger[]{BX, BY}, a);
            byte[] yBytes = pt[1].toByteArray();
            byte[] encoded = new byte[32];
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
