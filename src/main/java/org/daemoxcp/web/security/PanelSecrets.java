package org.daemoxcp.web.security;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Properties;
import java.util.Set;

/**
 * The panel's secrets in a configuration file readable only by root, never in the database:
 * the keys (data encryption, blind index, one-time codes), the MySQL root password and the
 * SMTP server password.
 *
 * The file is in config/panel-secrets.properties, next to the database/ folder (both
 * relative to the folder the panel starts from). The folder is 700 and the file 600; the keys
 * are generated on first use with SecureRandom. Whoever copies the database without this file
 * cannot read the encrypted emails or the passwords of the MySQL users.
 */
public final class PanelSecrets {

    private PanelSecrets() {}

    public static final String MYSQL_ROOT_PASSWORD = "mysql_root_password";
    public static final String SMTP_PASSWORD = "smtp_password";
    /** The password of Debezium's keystore and truststore (26/11/2026): it was a constant written in the public source. */
    public static final String DEBEZIUM_TLS_PASSWORD = "debezium_tls_password";
    /** The panel's TLS private key (PEM) (it used to be in the SQLite database, config.panel_ssl_cert_key). */
    public static final String PANEL_TLS_KEY = "panel_tls_key";
    static final String DATA_KEY = "data_key";
    static final String INDEX_KEY = "index_key";
    static final String CODE_KEY = "code_key";
    /** The key of the sign-in's encrypted values (27/11/2026): the administrators' e-mails, not the root part's data. */
    static final String SIGN_IN_KEY = "sign_in_key";

    /** The file's folder; the tests move it to a temporary folder. */
    static Path dir = Paths.get("config");
    private static final String FILE = "panel-secrets.properties";

    /**
     * The web part's own file (27/11/2026, stage 1b of PRIVILEGE-SEPARATION.md): only what the HTTPS port needs, never
     * the MySQL root password, the data key, Kafka's or Debezium's passwords. The root part writes it after every change
     * of its own file (0640 root:<the web part's group>); the web part reads it and nothing else. Until stage 5 it also
     * had the sign-in's keys and the SMTP password; since stage 6 the root part signs in and sends the codes, so the next
     * write leaves them out.
     */
    public static final String WEB_FILE = "web-secrets.properties";
    /** The names that go into the web part's file: the TLS key only (stage 6). */
    public static final java.util.List<String> FOR_WEB = java.util.List.of(PANEL_TLS_KEY);
    /**
     * The work part's own file (29/11/2026, stage 1 of ROOT-REDUCTION.md): what its handlers need and nothing else, in a
     * folder of its own ({@code work-config/}, 0750 root:daemoxcp_work), written by the root part as it writes the web
     * part's. Stage 1: the data key, which encrypts the Cloudflare tokens and the site users' MySQL passwords. Stage 2:
     * the MySQL root password, for the database pages (root keeps it too, for what is still its own). Stage 4: Kafka
     * Connect's API password; the Kafka command line's login is a file of its own (WorkPart.kafkaClientFile). The work part's own folder ({@code work/}) is never written by root: root never writes in a folder
     * another user writes (ROOT-REDUCTION.md 3.5).
     */
    public static final String WORK_FILE = "work-secrets.properties";
    /** The names that go into the work part's file. */
    public static final java.util.List<String> FOR_WORK = java.util.List.of(DATA_KEY, MYSQL_ROOT_PASSWORD, "kafka_rest_password");
    /** The work part's file's folder; the tests move it. */
    static Path workDir = Paths.get("work-config");
    /** This process is the web part: it reads WEB_FILE only, writes nothing, generates nothing. */
    private static volatile boolean webPart = false;
    /** This process is the work part: it reads WORK_FILE only, writes nothing, generates nothing. */
    private static volatile boolean workPart = false;
    /** The root part, once it has written the work part's file: its group, for WORK_FILE after every write. */
    private static volatile String workGroup = null;
    /** The root part of a separated panel: the web part's group, for WEB_FILE after every write; null otherwise. */
    private static volatile String webGroup = null;
    private static final String LOCK = "panel-secrets.lock";
    private static final SecureRandom RANDOM = new SecureRandom();

    /*
     * The file is used by two processes: the panel and the console command (--access-code). Each
     * keeps a copy in memory; if the other one has written the file, the copy is read again (date
     * and size changed). Writes re-read from disk under a file system lock, so neither of the two
     * deletes what the other has just added, and a missing key is generated by only one of them:
     * before, each generated its own and the code given by the console was never right for the
     * panel.
     */
    private static Properties cache;
    private static String cacheStamp = "";

    static synchronized void reset() { cache = null; cacheStamp = ""; }

    private static Path file() { return webPart ? dir.resolve(WEB_FILE) : workPart ? workDir.resolve(WORK_FILE) : dir.resolve(FILE); }

    /** The work part: from now on the work part's file only, read-only. */
    public static synchronized void useWorkPartFile() {
        workPart = true;
        reset();
    }

    /**
     * The root part: the work part's file written now from this one, and again after every write. Null if it is
     * written; otherwise why not (the work part then does not start).
     */
    public static synchronized String writeWorkPartFile(String group) {
        workGroup = group;
        try {
            ensureKeys();
            writeWorkFile();
            return null;
        } catch (IOException | RuntimeException e) {
            return "the work part's secrets file could not be written: " + e.getMessage();
        }
    }

    /** The web part: from now on the web part's file only, read-only. */
    public static synchronized void useWebPartFile() {
        webPart = true;
        reset();
    }

    public static boolean webPart() { return webPart; }

    /**
     * The root part: the web part's file written now from this one, and again after every write. Null if it is
     * written; otherwise why not (the web part then does not start).
     */
    public static synchronized String writeWebPartFile(String group) {
        webGroup = group;
        try {
            ensureKeys();
            writeWebFile();
            return null;
        } catch (IOException | RuntimeException e) {
            return "the web part's secrets file could not be written: " + e.getMessage();
        }
    }

    /**
     * WEB_FILE from the root part's file: the names in FOR_WEB, atomic, 0640 root:<group>. Written by the root part of a
     * separated panel, and by any other process of root's (the console's menu and commands) when the file is there,
     * with the group it has: the running web part never keeps a value the root part's file no longer has.
     */
    private static void writeWebFile() throws IOException {
        if (webPart || workPart) return;
        writePartFile(dir, WEB_FILE, FOR_WEB, webGroup, "web part");
    }

    /** WORK_FILE from the root part's file: as WEB_FILE, in work-config/ with the work part's group. */
    private static void writeWorkFile() throws IOException {
        if (webPart || workPart) return;
        if (!Files.isDirectory(workDir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        writePartFile(workDir, WORK_FILE, FOR_WORK, workGroup, "work part");
    }

    /**
     * A part's file: the names given, atomic, 0640 root:<group>, in a folder only root writes. Without a group the file's
     * own is kept (the console's commands rewrite it as it is); without either, nothing is written.
     */
    private static void writePartFile(Path folder, String fileName, java.util.List<String> names, String group, String part)
            throws IOException {
        Path existing = folder.resolve(fileName);
        if (group == null && Files.isRegularFile(existing, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            try {
                group = Files.readAttributes(existing, java.nio.file.attribute.PosixFileAttributes.class,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS).group().getName();
            } catch (UnsupportedOperationException e) {
                return;
            }
        }
        if (group == null) return;
        final String partGroup = group;
        Properties all = load();
        Properties p = new Properties();
        for (String k : names) {
            String v = all.getProperty(k, "");
            if (!v.isEmpty()) p.setProperty(k, v);
        }
        Path tmp = folder.resolve(fileName + ".tmp");
        Files.deleteIfExists(tmp);
        Files.createFile(tmp);
        setPermissions(tmp, "rw-------");
        try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            p.store(w, org.daemoxcp.web.system.Product.NAME + " secrets of the " + part + " - written by the root part, never by hand");
        }
        try {
            Files.getFileAttributeView(tmp, java.nio.file.attribute.PosixFileAttributeView.class)
                    .setGroup(tmp.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName(partGroup));
        } catch (UnsupportedOperationException ignored) {
            // File system without POSIX attributes: the tests on the Mac
        }
        setPermissions(tmp, "rw-r-----");
        try {
            Files.move(tmp, existing, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, existing, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String stamp() {
        try {
            Path f = file();
            return Files.exists(f) ? Files.getLastModifiedTime(f).toMillis() + ":" + Files.size(f) : "";
        } catch (IOException e) {
            return "?";
        }
    }

    private static Properties readFile() {
        Properties p = new Properties();
        Path f = file();
        if (Files.exists(f)) {
            try (Reader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
                p.load(r);
            } catch (IOException e) {
                throw new IllegalStateException("Panel secrets file unreadable: " + f.toAbsolutePath(), e);
            }
        }
        return p;
    }

    private static synchronized Properties load() {
        String now = stamp();
        if (cache != null && now.equals(cacheStamp)) return cache;
        cache = readFile();
        cacheStamp = now;
        return cache;
    }

    /** Reads, changes and rewrites the file while holding the lock: one process at a time. */
    private static synchronized Properties update(java.util.function.UnaryOperator<Properties> change) {
        if (webPart || workPart) throw new IllegalStateException("The web and work parts do not write the panel's secrets");
        try {
            Files.createDirectories(dir);
            // 0700, or 0750 root:daemoxcp_web when the separation opened it for the web part's file (PanelSeparation).
            try { org.daemoxcp.web.system.PanelSeparation.keepPrivate(dir, "rwxr-x---"); } catch (UnsupportedOperationException ignored) { }
            try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(dir.resolve(LOCK),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
                 java.nio.channels.FileLock ignored = ch.lock()) {
                setPermissions(dir.resolve(LOCK), "rw-------");
                rootsGroup(dir.resolve(LOCK));
                Properties p = readFile();
                Properties changed = change.apply(p);
                if (changed != null) store(changed);
                else { cache = p; cacheStamp = stamp(); }
                return cache;
            }
        } catch (IOException e) {
            throw new IllegalStateException("Panel secrets file not writable: " + file().toAbsolutePath(), e);
        }
    }

    private static void store(Properties p) throws IOException {
        Path tmp = dir.resolve(FILE + ".tmp");
        Files.deleteIfExists(tmp);
        Files.createFile(tmp);
        setPermissions(tmp, "rw-------");
        rootsGroup(tmp);
        try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            p.store(w, org.daemoxcp.web.system.Product.NAME + " secrets - root only, never in the database or the repository");
        }
        try {
            Files.move(tmp, file(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file(), StandardCopyOption.REPLACE_EXISTING);
        }
        setPermissions(file(), "rw-------");
        cache = p;
        cacheStamp = stamp();
        writeWebFile();
        writeWorkFile();
    }

    /** Root's group for a file of the root part's, created in config/ (PanelSeparation.rootsGroup). */
    private static void rootsGroup(Path p) throws IOException {
        try {
            org.daemoxcp.web.system.PanelSeparation.rootsGroup(p);
        } catch (UnsupportedOperationException ignored) {
            // File system without POSIX attributes: what is there stays.
        }
    }

    private static void setPermissions(Path p, String perms) throws IOException {
        try {
            Set<PosixFilePermission> s = PosixFilePermissions.fromString(perms);
            Files.setPosixFilePermissions(p, s);
        } catch (UnsupportedOperationException ignored) {
            // File system without POSIX permissions: what is there stays.
        }
    }

    /** A value, or "" if there is none. */
    public static synchronized String get(String name) {
        return load().getProperty(name, "");
    }

    /**
     * Writes a value (empty = removes the entry). A value that is already there, or the removal of one that is not, leaves
     * the files as they are: until 18/12/2026 they were written again all the same, their date line changed, and a
     * "clear the password" with none set rewrote the root part's file and the two copies made from it.
     */
    public static synchronized void set(String name, String value) {
        String wanted = value == null || value.isEmpty() ? null : value;
        update(p -> {
            if (java.util.Objects.equals(p.getProperty(name), wanted)) return null;
            if (wanted == null) p.remove(name);
            else p.setProperty(name, wanted);
            return p;
        });
    }

    public static String mysqlRootPassword() { return get(MYSQL_ROOT_PASSWORD); }

    public static void setMysqlRootPassword(String password) { set(MYSQL_ROOT_PASSWORD, password); }

    /**
     * The letters a password is generated from.
     *
     * <p>The single quote, the double quote, the backslash and the backtick are left out on
     * purpose: the password ends up inside {@code IDENTIFIED BY '...'} in the installation script,
     * and one of those characters would break it or be taken for a MySQL escape. The dollar sign
     * stays: the here-document expansion happens only once, so a dollar sign
     * <em>in</em> the password is not expanded again.
     */
    private static final char[] ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789!@#$%^&*()_+-=".toCharArray();

    /** A new password, taken from a cryptographic generator. */
    public static String newPassword(int length) {
        StringBuilder b = new StringBuilder(length);
        for (int i = 0; i < length; i++) b.append(ALPHABET[RANDOM.nextInt(ALPHABET.length)]);
        return b.toString();
    }

    /**
     * The MySQL root password, generating it if there is none yet.
     *
     * <p>The <strong>first</strong> password is not configured: it is generated. Before, the panel
     * required it already written — the MySQL installation stopped with "MySQL password must
     * not be empty. Configure it first", and the panel data form (menu option 2) could not even be
     * saved without having made one up. Asking the administrator to make up a secret
     * gives a password chosen by a person where a random secret was needed, and an
     * installation that does not start until they write it.
     *
     * <p>The one that generates it is the panel, only once, with a cryptographic generator; from
     * that moment <em>that</em> is the password, and it is read from here. Changing it is still
     * possible from the menu ("Change MySQL root password"), which really changes it in MySQL and
     * then writes it back here.
     *
     * <p>It can be called from several processes at once: the generation happens under the file
     * lock and whoever arrives second finds the first one's password, instead of overwriting it
     * with its own, which was never set in MySQL.
     */
    public static synchronized String ensureMysqlRootPassword() {
        String v = get(MYSQL_ROOT_PASSWORD);
        if (!v.isEmpty()) return v;
        return update(p -> {
            if (!p.getProperty(MYSQL_ROOT_PASSWORD, "").isEmpty()) return null;   // another one has just written it
            p.setProperty(MYSQL_ROOT_PASSWORD, newPassword(28));
            return p;
        }).getProperty(MYSQL_ROOT_PASSWORD, "");
    }

    public static String smtpPassword() { return get(SMTP_PASSWORD); }

    /** Debezium's keystore password: created at the first use, random, kept here only. */
    public static synchronized String debeziumTlsPassword() {
        String p = get(DEBEZIUM_TLS_PASSWORD);
        if (p.isEmpty()) {
            p = newPassword(32);
            set(DEBEZIUM_TLS_PASSWORD, p);
        }
        return p;
    }

    /** The passwords of Kafka's authentication (KafkaAuth, 26/11/2026): created at the first use, kept here only. */
    public static final String KAFKA_PANEL_PASSWORD = "kafka_panel_password";
    public static final String KAFKA_CONNECT_PASSWORD = "kafka_connect_password";
    public static final String KAFKA_CONTROLLER_PASSWORD = "kafka_controller_password";
    public static final String KAFKA_REST_PASSWORD = "kafka_rest_password";

    /**
     * A secret that the panel makes itself and nobody types: 32 letters and digits, created at the first use under the
     * file lock (a second process finds the first one's). Letters and digits only: it goes inside JAAS strings and
     * properties files, where a quote, a backslash, "${" or a leading "#" would change its meaning.
     */
    public static synchronized String generated(String name) {
        String v = get(name);
        if (!v.isEmpty()) return v;
        return update(p -> {
            if (!p.getProperty(name, "").isEmpty()) return null;
            String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
            StringBuilder b = new StringBuilder(32);
            for (int i = 0; i < 32; i++) b.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
            p.setProperty(name, b.toString());
            return p;
        }).getProperty(name, "");
    }

    public static void setSmtpPassword(String password) { set(SMTP_PASSWORD, password); }

    public static String panelTlsKey() { return get(PANEL_TLS_KEY); }

    public static void setPanelTlsKey(String pem) { set(PANEL_TLS_KEY, pem); }

    /** A 32-byte key, generated and written the first time it is needed (by one process only). */
    static synchronized byte[] key(String name) {
        String v = get(name);
        if (v.isEmpty() && (webPart || workPart))
            throw new IllegalStateException("Panel secret " + name + " is not in the " + (webPart ? "web" : "work") + " part's file");
        if (v.isEmpty()) {
            v = update(p -> {
                if (!p.getProperty(name, "").isEmpty()) return null;     // the other process has just written it
                byte[] k = new byte[32];
                RANDOM.nextBytes(k);
                p.setProperty(name, Base64.getEncoder().encodeToString(k));
                return p;
            }).getProperty(name, "");
        }
        byte[] k = Base64.getDecoder().decode(v);
        if (k.length != 32) throw new IllegalStateException("Panel secret " + name + " is not a 32-byte key");
        return k;
    }

    /** At startup: all the keys exist before another process can use them. */
    public static void ensureKeys() {
        key(DATA_KEY);
        key(INDEX_KEY);
        key(CODE_KEY);
        key(SIGN_IN_KEY);
    }
}
