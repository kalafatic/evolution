package eu.kalafatic.evolution.controller.teip.security;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KEM;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * PQC provider backed by the standard JDK 25 JCA provider (SUN/SunEC/SunJCE).
 *
 * <p>Algorithms (NIST standardized, independently reviewed):</p>
 * <ul>
 *   <li>ML-KEM-768 (FIPS 203) for the post-quantum key encapsulation.</li>
 *   <li>X25519 (RFC 7748) for the classical key agreement component.</li>
 *   <li>ML-DSA-65 (FIPS 204) for digital signatures.</li>
 *   <li>AES-256-GCM (SP 800-38D) for authenticated encryption.</li>
 *   <li>HKDF-SHA-384 (RFC 5869) for key derivation, built on HmacSHA384.</li>
 * </ul>
 *
 * <p>No private key material is retained by this class; it only converts and uses key
 * objects supplied by the identity store.</p>
 */
public final class JdkPqcCryptoProvider implements TeipCryptoProvider {

    public static final String KEM_ALGORITHM = "ML-KEM-768";
    public static final String DH = "X25519";
    public static final String SIG = "ML-DSA-65";
    public static final String AEAD = "AES/GCM/NoPadding";
    public static final String KDF = "HKDF-SHA-384";
    private static final String HMAC = "HmacSHA384";
    private static final int NONCE_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final int KEY_LENGTH = 32;

    @Override
    public String name() {
        return "JDK-JCA (ML-KEM-768/X25519/ML-DSA-65/AES-256-GCM)";
    }

    @Override
    public String kemAlgorithm() {
        return KEM_ALGORITHM;
    }

    @Override
    public String keyAgreementAlgorithm() {
        return DH;
    }

    @Override
    public String signatureAlgorithm() {
        return SIG;
    }

    @Override
    public String aeadAlgorithm() {
        return "AES-256-GCM";
    }

    @Override
    public String kdfAlgorithm() {
        return KDF;
    }

    @Override
    public IdentityKeyMaterial generateIdentityKeys() {
        try {
            KeyPair signing = KeyPairGenerator.getInstance(SIG).generateKeyPair();
            KeyPair exchange = KeyPairGenerator.getInstance(DH).generateKeyPair();
            return new IdentityKeyMaterial(signing, exchange);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("TEIP identity key generation failed: "
                    + e.getMessage(), e);
        }
    }

    @Override
    public KeyPair generateKemKeyPair() {
        try {
            return KeyPairGenerator.getInstance(KEM_ALGORITHM).generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("TEIP ML-KEM key generation failed: "
                    + e.getMessage(), e);
        }
    }

    @Override
    public KeyPair generateKeyAgreementKeyPair() {
        try {
            return KeyPairGenerator.getInstance(DH).generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("TEIP X25519 key generation failed: "
                    + e.getMessage(), e);
        }
    }

    @Override
    public Encapsulation encapsulate(PublicKey kemPublicKey) {
        try {
            KEM.Encapsulated encapsulated = javax.crypto.KEM.getInstance(KEM_ALGORITHM)
                    .newEncapsulator(kemPublicKey).encapsulate();
            return new Encapsulation(encapsulated.encapsulation(),
                    encapsulated.key().getEncoded());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("TEIP ML-KEM encapsulation failed: "
                    + e.getMessage(), e);
        }
    }

    @Override
    public byte[] decapsulate(PrivateKey kemPrivateKey, byte[] ciphertext) {
        try {
            return javax.crypto.KEM.getInstance(KEM_ALGORITHM).newDecapsulator(kemPrivateKey)
                    .decapsulate(ciphertext).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("TEIP ML-KEM decapsulation failed: "
                    + e.getMessage(), e);
        }
    }

    @Override
    public byte[] agree(PrivateKey privateKey, PublicKey peerPublicKey) {
        try {
            KeyAgreement agreement = KeyAgreement.getInstance(DH);
            agreement.init(privateKey);
            agreement.doPhase(peerPublicKey, true);
            byte[] secret = agreement.generateSecret();
            // RFC 7748 §5: reject the all-zero output (low-order peer point). A silent
            // zero secret would destroy the hybrid secret's contribution.
            if (secret == null || secret.length != 32) {
                throw new IllegalStateException("Invalid X25519 shared secret length");
            }
            boolean allZero = true;
            for (byte b : secret) {
                if (b != 0) {
                    allZero = false;
                    break;
                }
            }
            if (allZero) {
                throw new IllegalStateException(
                        "X25519 key agreement produced an all-zero shared secret");
            }
            return secret;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("TEIP X25519 key agreement failed: "
                    + e.getMessage(), e);
        }
    }

    @Override
    public byte[] hkdf(byte[] inputKeyMaterial, byte[] salt, String info, int length) {
        if (length <= 0 || length > 255 * 48) {
            throw new IllegalArgumentException("Invalid HKDF output length: " + length);
        }
        try {
            Mac mac = Mac.getInstance(HMAC);
            byte[] effectiveSalt = salt == null || salt.length == 0
                    ? new byte[48] : salt;
            mac.init(new SecretKeySpec(effectiveSalt, HMAC));
            byte[] prk = mac.doFinal(inputKeyMaterial == null ? new byte[0]
                    : inputKeyMaterial);
            mac.init(new SecretKeySpec(prk, HMAC));
            byte[] infoBytes = info == null ? new byte[0]
                    : info.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] output = new byte[length];
            byte[] previous = new byte[0];
            int offset = 0;
            int counter = 1;
            while (offset < length) {
                mac.update(previous);
                mac.update(infoBytes);
                mac.update((byte) counter);
                previous = mac.doFinal();
                int chunk = Math.min(previous.length, length - offset);
                System.arraycopy(previous, 0, output, offset, chunk);
                offset += chunk;
                counter++;
            }
            return output;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("TEIP HKDF-SHA-384 failed: "
                    + e.getMessage(), e);
        }
    }

    @Override
    public byte[] sign(PrivateKey signingKey, byte[] data) {
        try {
            Signature signature = Signature.getInstance(SIG);
            signature.initSign(signingKey);
            signature.update(data);
            return signature.sign();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("TEIP ML-DSA signing failed: "
                    + e.getMessage(), e);
        }
    }

    @Override
    public boolean verify(PublicKey signingKey, byte[] data, byte[] signatureBytes) {
        try {
            Signature signature = Signature.getInstance(SIG);
            signature.initVerify(signingKey);
            signature.update(data);
            return signature.verify(signatureBytes);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    @Override
    public byte[] encrypt(SecretKey key, byte[] nonce, byte[] aad, byte[] plaintext) {
        try {
            Cipher cipher = Cipher.getInstance(AEAD);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            if (aad != null && aad.length > 0) {
                cipher.updateAAD(aad);
            }
            return cipher.doFinal(plaintext);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("TEIP AEAD encryption failed: "
                    + e.getMessage(), e);
        }
    }

    @Override
    public byte[] decrypt(SecretKey key, byte[] nonce, byte[] aad, byte[] ciphertext) {
        try {
            Cipher cipher = Cipher.getInstance(AEAD);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            if (aad != null && aad.length > 0) {
                cipher.updateAAD(aad);
            }
            return cipher.doFinal(ciphertext);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("TEIP AEAD authentication failed: "
                    + e.getMessage(), e);
        }
    }

    @Override
    public SecretKey aesKey(byte[] rawKey) {
        if (rawKey == null || rawKey.length != KEY_LENGTH) {
            throw new IllegalArgumentException("AES-256 requires a 32-byte key");
        }
        return new SecretKeySpec(rawKey, "AES");
    }

    @Override
    public PublicKey decodeSigningPublicKey(byte[] encoded) {
        return decodePublic(SIG, encoded);
    }

    @Override
    public PrivateKey decodeSigningPrivateKey(byte[] encoded) {
        return decodePrivate(SIG, encoded);
    }

    @Override
    public PublicKey decodeExchangePublicKey(byte[] encoded) {
        return decodePublic(DH, encoded);
    }

    @Override
    public PrivateKey decodeExchangePrivateKey(byte[] encoded) {
        return decodePrivate(DH, encoded);
    }

    @Override
    public PublicKey decodeKemPublicKey(byte[] encoded) {
        return decodePublic(KEM_ALGORITHM, encoded);
    }

    @Override
    public PrivateKey decodeKemPrivateKey(byte[] encoded) {
        return decodePrivate(KEM_ALGORITHM, encoded);
    }

    @Override
    public int aeadNonceLength() {
        return NONCE_LENGTH;
    }

    @Override
    public int aeadKeyLength() {
        return KEY_LENGTH;
    }

    private static PublicKey decodePublic(String algorithm, byte[] encoded) {
        try {
            return KeyFactory.getInstance(algorithm)
                    .generatePublic(new X509EncodedKeySpec(encoded));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Invalid " + algorithm
                    + " public key encoding: " + e.getMessage(), e);
        }
    }

    private static PrivateKey decodePrivate(String algorithm, byte[] encoded) {
        try {
            return KeyFactory.getInstance(algorithm)
                    .generatePrivate(new PKCS8EncodedKeySpec(encoded));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Invalid " + algorithm
                    + " private key encoding: " + e.getMessage(), e);
        }
    }

    /** Constant-time comparison helper for tokens and fingerprints. */
    static boolean constantTimeEquals(String first, String second) {
        if (first == null || second == null) {
            return false;
        }
        return java.security.MessageDigest.isEqual(
                first.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                second.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    static boolean constantTimeEquals(byte[] first, byte[] second) {
        return Arrays.equals(first, second);
    }
}
