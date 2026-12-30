package org.daemoxcp.web.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

/**
 * Small text files read by root without following a link in their place, without opening what is not a regular file
 * and without reading past a ceiling (security review of 01/12/2026, F68). The vhost checker, the SSL diagnostics, the
 * site's edit page and the parent's certificates read a site's certificate, key and CA bundle with Files.exists and
 * Files.readString, which follow a link and open a FIFO: a FIFO put in a site's ssl/ kept the read waiting for ever,
 * holding the root part's lock for handlers, and a link was read wherever it pointed.
 */
public final class SmallFiles {

    private SmallFiles() {}

    /** The ceiling for a certificate, a key or a CA bundle: a chain of ten certificates is about 20 KB. */
    public static final int CERTIFICATE = 1024 * 1024;

    /** True when something is at the path itself: a link counts, and is never followed. */
    public static boolean present(Path p) {
        return p != null && Files.exists(p, LinkOption.NOFOLLOW_LINKS);
    }

    /** True when a regular file is at the path itself (a link to one is not). */
    public static boolean regular(Path p) {
        return p != null && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS);
    }

    /** The size of what is at the path itself, or -1. */
    public static long size(Path p) {
        try {
            return Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).size();
        } catch (IOException | RuntimeException e) {
            return -1;
        }
    }

    /** A certificate's, a key's or a CA bundle's text (read, CERTIFICATE), or "" when it cannot be read as one. */
    public static String certificate(Path p) {
        String t = read(p, CERTIFICATE);
        return t == null ? "" : t;
    }

    /**
     * The file's text (UTF-8), or null: nothing there, a link, not a regular file, larger than {@code max}, or not
     * readable. Opened without following a link, and only after its own attributes said it is a regular file.
     */
    public static String read(Path p, int max) {
        if (p == null) return null;
        try {
            BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!a.isRegularFile() || a.size() > max) return null;
            byte[] b = OthersFile.read(p, max + 1);
            // It grew since its attributes were read: past the ceiling it is not read.
            return b.length > max ? null : new String(b, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
