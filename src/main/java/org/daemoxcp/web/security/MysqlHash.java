package org.daemoxcp.web.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Whether a password is the one MySQL has for an account, from what MySQL keeps of it (mysql.user's authentication_string):
 * the panel's own copy may be old, if someone changed the password by hand, and an old one is not shown (MysqlUserPassword).
 * {@code caching_sha2_password} is "$A$", the thousands of rounds in three hexadecimal digits, "$", 20 characters of salt and
 * 43 of digest: the SHA-256 crypt of Ulrich Drepper with a longer salt. Pure.
 */
public final class MysqlHash {
    static final String PLUGIN = "caching_sha2_password";
    private static final int SALT = 20, DIGEST = 43;
    private static final String LETTERS = "./0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

    private MysqlHash() {}

    /** True if this is the password; false if it is another one, or what MySQL keeps has a form this class does not know. */
    public static boolean matches(String password, String plugin, String kept) {
        if (password == null || kept == null || !PLUGIN.equals(plugin) || !kept.matches("(?s)\\$A\\$[0-9A-Fa-f]{3}\\$.{" + (SALT + DIGEST) + "}")) return false;
        int rounds = Integer.parseInt(kept.substring(3, 6), 16) * 1000;
        byte[] salt = kept.substring(7, 7 + SALT).getBytes(StandardCharsets.UTF_8);
        return rounds > 0 && MessageDigest.isEqual(digest(password.getBytes(StandardCharsets.UTF_8), salt, rounds).getBytes(StandardCharsets.US_ASCII),
                kept.substring(7 + SALT).getBytes(StandardCharsets.UTF_8));
    }

    /** The 43 characters of the SHA-256 crypt of a password. */
    static String digest(byte[] password, byte[] salt, int rounds) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(password); sha.update(salt); sha.update(password);
            byte[] alternate = sha.digest();
            sha.update(password); sha.update(salt); sha.update(repeated(alternate, password.length));
            for (int n = password.length; n > 0; n >>= 1) sha.update((n & 1) != 0 ? alternate : password);
            byte[] result = sha.digest();
            for (int i = 0; i < password.length; i++) sha.update(password);
            byte[] p = repeated(sha.digest(), password.length);
            for (int i = 0; i < 16 + (result[0] & 0xff); i++) sha.update(salt);
            byte[] s = repeated(sha.digest(), salt.length);
            for (int i = 0; i < rounds; i++) {
                sha.update((i & 1) != 0 ? p : result);
                if (i % 3 != 0) sha.update(s);
                if (i % 7 != 0) sha.update(p);
                sha.update((i & 1) != 0 ? result : p);
                result = sha.digest();
            }
            StringBuilder out = new StringBuilder(DIGEST);
            for (int i = 0, a = 0, b = 10, c = 20; i < 10; i++) {
                letters(out, result[a], result[b], result[c], 4);
                int next = a;
                a = c + 1; c = b + 1; b = next + 1;
            }
            letters(out, (byte) 0, result[31], result[30], 3);
            return out.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] repeated(byte[] block, int length) {
        byte[] out = new byte[length];
        for (int i = 0; i < length; i += block.length) System.arraycopy(block, 0, out, i, Math.min(block.length, length - i));
        return out;
    }

    private static void letters(StringBuilder out, byte high, byte middle, byte low, int n) {
        int v = (high & 0xff) << 16 | (middle & 0xff) << 8 | low & 0xff;
        for (; n > 0; n--, v >>= 6) out.append(LETTERS.charAt(v & 0x3f));
    }
}
