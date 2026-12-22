package org.daemoxcp.web.webserver;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * Security utilities for input validation, sanitization and CSRF protection.
 */
public class SecurityUtils {

    private static final SecureRandom secureRandom = new SecureRandom();

    // ============== CHARACTER WHITELIST PATTERNS ==============

    // Password: letters, numbers, and safe special chars (4-128 chars)
    // Allowed characters: a-z A-Z 0-9 ! @ # $ % ^ & * ( ) _ + - = [ ] { } | ; : , . ?
    private static final Pattern PASSWORD_PATTERN = Pattern.compile("^[a-zA-Z0-9!@#$%^&*()_+\\-=\\[\\]{}|;:,.?]{4,128}$");

    // Domain: valid domain name format
    // Allowed characters: a-z 0-9 - .
    private static final Pattern DOMAIN_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9.-]{1,253}[a-zA-Z0-9]$");

    // Database/MySQL username: alphanumeric and underscore (3-64 chars)
    // Allowed characters: a-z A-Z 0-9 _
    private static final Pattern DB_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9_]{3,64}$");

    // Description of a panel database: the pages show it, so no < > & " '.
    // Allowed characters: a-z A-Z 0-9 space . , ! ? ( ) _ : / - (0-255 characters), never a space at either end (r4:
    // refused, never trimmed).
    private static final Pattern DESCRIPTION_PATTERN = Pattern.compile(
            "(?:[a-zA-Z0-9.,!?()_:/-](?:[a-zA-Z0-9 .,!?()_:/-]{0,253}[a-zA-Z0-9.,!?()_:/-])?)?");

    // ============== CSRF TOKEN GENERATION ==============

    /**
     * Generates a cryptographically secure CSRF token.
     * @return 32-byte Base64-encoded token
     */
    public static String generateCsrfToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * Validates CSRF token using constant-time comparison to prevent timing attacks.
     */
    public static boolean validateCsrfToken(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        if (expected.length() != actual.length()) {
            return false;
        }
        // Constant-time comparison
        int result = 0;
        for (int i = 0; i < expected.length(); i++) {
            result |= expected.charAt(i) ^ actual.charAt(i);
        }
        return result == 0;
    }

    // ============== INPUT VALIDATION ==============

    /** An administrator's name as rule r4's profile username allows it (InputProfiles.USERNAME): exactly as sent. */
    public static boolean isValidUsername(String username) {
        return org.daemoxcp.web.security.InputProfiles.USERNAME.fits(username);
    }

    /**
     * Validates password against whitelist pattern.
     * Allowed: a-z A-Z 0-9 ! @ # $ % ^ & * ( ) _ + - = [ ] { } | ; : , . ? (4-128 characters)
     */
    public static boolean isValidPassword(String password) {
        if (password == null) return false;
        return PASSWORD_PATTERN.matcher(password).matches();
    }

    /**
     * Validates domain name format.
     * Allowed: a-z A-Z 0-9 - .
     */
    public static boolean isValidDomain(String domain) {
        if (domain == null) return false;
        return DOMAIN_PATTERN.matcher(domain).matches();
    }

    /**
     * Validates database/MySQL username.
     * Allowed: a-z A-Z 0-9 _ (3-64 characters)
     */
    public static boolean isValidDbName(String name) {
        if (name == null) return false;
        return DB_NAME_PATTERN.matcher(name).matches();
    }

    /**
     * The description of a database or of a Kafka connector (even empty).
     * Allowed: a-z A-Z 0-9 space . , ! ? ( ) _ : / - (0-255 characters), no space at either end.
     */
    public static boolean isValidDescription(String description) {
        return description != null && DESCRIPTION_PATTERN.matcher(description).matches();
    }

    /**
     * Gets the allowed characters description for password field.
     */
    public static String getPasswordAllowedChars() {
        return org.daemoxcp.web.i18n.I18n.tr("server.allowed.password");
    }
}
