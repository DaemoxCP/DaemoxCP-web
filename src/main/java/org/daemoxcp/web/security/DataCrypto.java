package org.daemoxcp.web.security;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Encryption of the data the panel must be able to read back (the administrator's email, the passwords
 * of the MySQL users needed by Debezium and by the SQL import) and blind index to search for them.
 *
 *  - AES-256-GCM, a random 12-byte nonce for every encryption, never fixed; the ciphertext is
 *    saved as "v1:" + base64(nonce || ciphertext || tag);
 *  - the blind index is HMAC-SHA256 with a key different from the encryption key: it makes it
 *    possible to search for an email without being able to read it;
 *  - the keys live only in the secrets file (PanelSecrets), never in the database.
 */
public final class DataCrypto {

    private DataCrypto() {}

    private static final String PREFIX = "v1:";
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * The sign-in's values (the administrators' e-mails, the address of an e-mail change) have a key of their own since
     * 27/11/2026, and their own prefix: with the privilege separation the web part has this key and not the data key,
     * which also encrypts the root part's values (the MySQL users' passwords, the Kafka presets, the Cloudflare tokens).
     */
    private static final String SIGN_IN_PREFIX = "s1:";

    public static String encrypt(String plain) {
        return seal(plain, PanelSecrets.key(PanelSecrets.DATA_KEY), PREFIX);
    }

    /** The plaintext; a tampered value or one encrypted with another key throws an exception. */
    public static String decrypt(String stored) {
        if (stored == null) return null;
        if (!isEncrypted(stored)) throw new IllegalArgumentException("Not an encrypted value");
        return open(stored, PanelSecrets.key(PanelSecrets.DATA_KEY), PREFIX);
    }

    /** A value of the sign-in, with the sign-in's key: "s1:" + base64(nonce || ciphertext || tag). */
    public static String encryptSignIn(String plain) {
        return seal(plain, PanelSecrets.key(PanelSecrets.SIGN_IN_KEY), SIGN_IN_PREFIX);
    }

    /**
     * A value of the sign-in in clear text: with the sign-in's key; one of before ("v1:", the data key) only where the
     * data key is (the root part, which re-encrypts them at start: AuthStore.migrate).
     */
    public static String decryptSignIn(String stored) {
        if (stored == null) return null;
        if (stored.startsWith(SIGN_IN_PREFIX)) return open(stored, PanelSecrets.key(PanelSecrets.SIGN_IN_KEY), SIGN_IN_PREFIX);
        if (isEncrypted(stored)) return decrypt(stored);
        throw new IllegalArgumentException("Not an encrypted value");
    }

    /** True for a value encrypted with the sign-in's key. */
    public static boolean isSignIn(String stored) {
        return stored != null && stored.startsWith(SIGN_IN_PREFIX);
    }

    private static String seal(String plain, byte[] key, String prefix) {
        if (plain == null) return null;
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            RANDOM.nextBytes(nonce);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return prefix + Base64.getEncoder().encodeToString(ByteBuffer.allocate(nonce.length + ct.length).put(nonce).put(ct).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Encryption failed", e);
        }
    }

    private static String open(String stored, byte[] key, String prefix) {
        try {
            byte[] all = Base64.getDecoder().decode(stored.substring(prefix.length()));
            if (all.length < NONCE_BYTES + TAG_BITS / 8) throw new IllegalArgumentException("Encrypted value too short");
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, all, 0, NONCE_BYTES));
            return new String(c.doFinal(all, NONCE_BYTES, all.length - NONCE_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Decryption failed (wrong key or tampered value)", e);
        }
    }

    public static boolean isEncrypted(String stored) {
        return stored != null && stored.startsWith(PREFIX);
    }

    /** The plaintext of an encrypted value; an old value, still in clear text, comes back as it is. */
    public static String reveal(String stored) {
        return isEncrypted(stored) ? decrypt(stored) : stored;
    }

    /** The blind index of an email: lowercase and without spaces at the ends, then HMAC-SHA256 in hexadecimal. */
    public static String emailIndex(String email) {
        return hmacHex(PanelSecrets.key(PanelSecrets.INDEX_KEY), "email:" + email.trim().toLowerCase(Locale.ROOT));
    }

    /** The digest of a one-time code: the database holds only this, never the code. */
    public static String codeHash(String purpose, long adminId, String code) {
        return hmacHex(PanelSecrets.key(PanelSecrets.CODE_KEY), purpose + ":" + adminId + ":" + code);
    }

    /** Constant-time comparison of two hexadecimal digests. */
    public static boolean sameHash(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.US_ASCII), b.getBytes(StandardCharsets.US_ASCII));
    }

    private static String hmacHex(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC failed", e);
        }
    }
}
