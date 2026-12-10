package eu.kalafatic.evolution.controller.teip.security;

import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;

import javax.crypto.SecretKey;

/**
 * Replaceable cryptographic provider (TEIP-SEC 1.0 §14). Every primitive is a standard
 * algorithm supplied by a reviewed implementation; no cryptographic mathematics is
 * implemented in this project. A different provider (for example a Bouncy Castle based
 * one, a PKCS#11/HSM backed one or a hardware keystore) can replace
 * {@link JdkPqcCryptoProvider} without changing the protocol.
 */
public interface TeipCryptoProvider {

    /** Human readable provider name, reported in the security status. */
    String name();

    /** Algorithm identifiers reported in the handshake and the security status. */
    String kemAlgorithm();

    String keyAgreementAlgorithm();

    String signatureAlgorithm();

    String aeadAlgorithm();

    String kdfAlgorithm();

    /** Long-term identity key material: ML-DSA-65 signing and X25519 exchange keys. */
    record IdentityKeyMaterial(KeyPair signing, KeyPair exchange) {
    }

    /** One ML-KEM encapsulation: the ciphertext and the derived shared secret. */
    record Encapsulation(byte[] ciphertext, byte[] secret) {
    }

    IdentityKeyMaterial generateIdentityKeys();

    KeyPair generateKemKeyPair();

    KeyPair generateKeyAgreementKeyPair();

    Encapsulation encapsulate(PublicKey kemPublicKey);

    byte[] decapsulate(PrivateKey kemPrivateKey, byte[] ciphertext);

    byte[] agree(PrivateKey privateKey, PublicKey peerPublicKey);

    /**
     * HKDF (RFC 5869) with SHA-384. Implemented over the standard HMAC-SHA-384 provider;
     * this is a standardized key derivation construction, not a custom primitive.
     */
    byte[] hkdf(byte[] inputKeyMaterial, byte[] salt, String info, int length);

    byte[] sign(PrivateKey signingKey, byte[] data);

    boolean verify(PublicKey signingKey, byte[] data, byte[] signature);

    byte[] encrypt(SecretKey key, byte[] nonce, byte[] aad, byte[] plaintext);

    byte[] decrypt(SecretKey key, byte[] nonce, byte[] aad, byte[] ciphertext);

    SecretKey aesKey(byte[] rawKey);

    PublicKey decodeSigningPublicKey(byte[] encoded);

    PrivateKey decodeSigningPrivateKey(byte[] encoded);

    PublicKey decodeExchangePublicKey(byte[] encoded);

    PrivateKey decodeExchangePrivateKey(byte[] encoded);

    PublicKey decodeKemPublicKey(byte[] encoded);

    PrivateKey decodeKemPrivateKey(byte[] encoded);

    int aeadNonceLength();

    int aeadKeyLength();
}
