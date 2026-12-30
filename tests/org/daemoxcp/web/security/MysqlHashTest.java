package org.daemoxcp.web.security;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * MySQL's own hash of a password (caching_sha2_password), computed again to know whether the panel's copy is still the one MySQL
 * uses (29/12/2026). The digest against what "openssl passwd -5 -salt saltstring" says; the whole against MySQL itself is MysqlOwnershipTest's.
 */
public class MysqlHashTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static String digest(String password, String salt) {
        return MysqlHash.digest(password.getBytes(StandardCharsets.UTF_8), salt.getBytes(StandardCharsets.US_ASCII), 5000);
    }

    public static void main(String[] args) throws Exception {
        String digest = digest("Hello world!", "saltstring");
        check("the digest as OpenSSL has it (" + digest + ")", digest.equals("5B8vYYiY.CVt1RlTTf8KbXBH3hsxY/GNooZaBBGWEc5"));
        String salt = "abcdefghij0123456789";
        String kept = "$A$005$" + salt + digest("Right-1", salt);
        check("the right password", MysqlHash.matches("Right-1", "caching_sha2_password", kept));
        for (String wrong : List.of("Right-2", "right-1", "Right-1 ", "")) check("another one is refused: \"" + wrong + "\"", !MysqlHash.matches(wrong, "caching_sha2_password", kept));
        check("the same text said to be of another plugin", !MysqlHash.matches("Right-1", "mysql_native_password", kept));
        for (String bad : List.of("", "$A$005$", kept.substring(1), kept + "x", kept.replace("$A$005$", "$A$zzz$"), "$A$000$" + kept.substring(7)))
            check("not a hash of that form: refused, no error (" + bad.length() + " characters)", !MysqlHash.matches("Right-1", "caching_sha2_password", bad));
        check("no hash at all, no password: refused", !MysqlHash.matches("Right-1", "caching_sha2_password", null) && !MysqlHash.matches(null, "caching_sha2_password", kept));
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
