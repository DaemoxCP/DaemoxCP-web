package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.regex.Pattern;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.DiskCopy;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The copies of a crontab kept before each change: saved, listed, read, and the way back to one of them.
 *
 * <p>Split out of {@link CronManagement} (CLASS-SPLIT.md, stage 4).
 */
public final class CronVersions {

    private CronVersions() {}

    static final int VERSIONS_KEPT = 20;
    static final Pattern VERSION_FILE = Pattern.compile("\\d{8}T\\d{9}Z\\.txt");
    private static final DateTimeFormatter VERSION_NAME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssSSS'Z'");

    static String version(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest((text == null ? "" : text).getBytes(StandardCharsets.ISO_8859_1)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ===================== Previous versions =====================

    private static Path folder(String name) { return CronManagement.versionsFolder.resolve(name); }

    /** Saves the previous text and says where. No copy for a crontab that did not exist. */
    static Path saveVersion(String name, String text) throws IOException {
        if (text == null || text.isEmpty()) return null;
        Path dir = folder(name);
        Files.createDirectories(dir);
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException ignored) { /* file system without POSIX permissions */ }
        long ms = CronManagement.clock.getAsLong();
        Path f;
        do {
            f = dir.resolve(VERSION_NAME.format(Instant.ofEpochMilli(ms++).atOffset(ZoneOffset.UTC)) + ".txt");
        } while (Files.exists(f));
        DiskCopy.write(f, text.getBytes(StandardCharsets.ISO_8859_1));
        try {
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) { }
        List<Path> all = file(name);
        for (int k = VERSIONS_KEPT; k < all.size(); k++) Files.deleteIfExists(all.get(k));
        return f;
    }

    /** The copies, most recent first. */
    private static List<Path> file(String name) throws IOException {
        List<Path> f = new ArrayList<>();
        Path dir = folder(name);
        if (!Files.isDirectory(dir)) return f;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) if (VERSION_FILE.matcher(p.getFileName().toString()).matches()) f.add(p);
        }
        f.sort((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString()));
        return f;
    }

    public static CronManagement.Reply versions(String name) {
        synchronized (CronManagement.class) {
            try {
                if (CronManagement.user(name) == null) return CronManagement.error(404, I18n.tr("server.cronJobs.noUser"));
                JSONArray v = new JSONArray();
                for (Path p : file(name)) {
                    String n = p.getFileName().toString();
                    Instant when = LocalDateTime.parse(n.substring(0, 18), DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssSSS")).toInstant(ZoneOffset.UTC);
                    String t = Files.readString(p, StandardCharsets.ISO_8859_1);
                    long jobs = Cron.read(t, false).stream().filter(r -> r.kind == Cron.Line.Kind.JOB).count();
                    v.put(new JSONObject().put("file", n).put("when", CronManagement.ISO.format(when.atZone(CronManagement.zone.get())))
                            .put("byte", t.length()).put("jobs", jobs));
                }
                return CronManagement.ok(new JSONObject().put("user", name).put("versions", v));
            } catch (Exception e) {
                CronManagement.LOGGER.log(Level.WARNING, "Listing the versions of " + name + " failed", e);
                return CronManagement.error(500, I18n.tr("server.cronJobs.versionsFailed", Map.of("error", CronManagement.kind(e))));
            }
        }
    }

    private static String readVersion(String name, String file) throws IOException {
        if (file == null || !VERSION_FILE.matcher(file).matches()) throw new Cron.ParseError(I18n.tr("server.cronJobs.badVersion"));
        Path p = folder(name).resolve(file);
        if (!Files.isRegularFile(p)) throw new Cron.ParseError(I18n.tr("server.cronJobs.versionGone"));
        return Files.readString(p, StandardCharsets.ISO_8859_1);
    }

    public static CronManagement.Reply version(String name, String file) {
        synchronized (CronManagement.class) {
            try {
                if (CronManagement.user(name) == null) return CronManagement.error(404, I18n.tr("server.cronJobs.noUser"));
                return CronManagement.ok(new JSONObject().put("user", name).put("file", file).put("text", readVersion(name, file)));
            } catch (Cron.ParseError e) {
                return CronManagement.error(404, e.getMessage());
            } catch (Exception e) {
                CronManagement.LOGGER.log(Level.WARNING, "Reading a version of " + name + " failed", e);
                return CronManagement.error(500, I18n.tr("server.cronJobs.versionFailed", Map.of("error", CronManagement.kind(e))));
            }
        }
    }

    /** Puts back an earlier version. The current one is copied too: you can go back. */
    public static CronManagement.Reply restore(String panelUser, String name, String versionRead, String file) {
        synchronized (CronManagement.class) {
            CronManagement.Reply readOnly = CronManagement.readOnly(name);
            if (readOnly != null) return readOnly;
            return CronEdits.edit(panelUser, name, versionRead, I18n.tr("server.cronJobs.log.restored", Map.of("file", file)), t -> {
                try {
                    return CronEdits.normalize(readVersion(name, file));
                } catch (IOException e) {
                    CronManagement.LOGGER.log(Level.WARNING, "Reading a version of " + name + " to restore it failed", e);
                    throw new Cron.ParseError(I18n.tr("server.cronJobs.versionFailed", Map.of("error", CronManagement.kind(e))));
                }
            });
        }
    }
}
