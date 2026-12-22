package org.daemoxcp.web.content;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * The panel's own script and style files, inside the jar under /assets/ (CLASS-SPLIT.md, stage 2), served to the
 * browser by StaticFiles. A page names them with {{ASSET:name}}; the address carries a fingerprint of the content
 * (?v=...): a new version is a new address, so the browser keeps a file as long as it likes and never uses an old one
 * after an upgrade (r10).
 *
 * As files of their own, and not written inside the pages, they let the pages run under a Content-Security-Policy
 * without 'unsafe-inline' (r15): the browser then runs no script and applies no style that is not in a file of the
 * panel, so a name not escaped by mistake cannot become code.
 */
public final class Assets {

    private Assets() {}

    /** A name: a file, or a file in pages/, lowercase, js or css. Anything else is no asset. */
    public static final Pattern NAME = Pattern.compile("(pages/)?[a-z0-9][a-z0-9-]{0,62}\\.(js|css)");

    private static final Map<String, String> VERSIONS = new ConcurrentHashMap<>();

    /** Whether the jar has this asset. */
    public static boolean exists(String name) {
        if (!NAME.matcher(name).matches()) return false;
        try (InputStream in = Assets.class.getResourceAsStream("/assets/" + name)) {
            return in != null;
        } catch (IOException e) {
            return false;
        }
    }

    /** The asset's bytes; a missing one stops whoever asked (a page naming a file that is not there is a bug). */
    public static byte[] bytes(String name) {
        if (!NAME.matcher(name).matches()) throw new IllegalArgumentException("not an asset name: " + name);
        try (InputStream in = Assets.class.getResourceAsStream("/assets/" + name)) {
            if (in == null) throw new IllegalStateException("asset not in the jar: " + name);
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The asset as text (UTF-8). */
    public static String text(String name) {
        return new String(bytes(name), StandardCharsets.UTF_8);
    }

    /** The address of an asset, with the fingerprint of its content. */
    public static String url(String name) {
        return "/assets/" + name + "?v=" + version(name);
    }

    /** The first 16 hex digits of the SHA-256 of the content: the same file, the same address. */
    public static String version(String name) {
        return VERSIONS.computeIfAbsent(name, n -> {
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes(n))).substring(0, 16);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        });
    }
}
