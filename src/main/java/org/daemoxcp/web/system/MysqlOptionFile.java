package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.logging.Logger;

/**
 * The password of one run of a MySQL client (mysql, mysqldump) in an option file of its own: never in MYSQL_PWD, never
 * on the command line (29/11/2026, security review, L2).
 *
 * <p>MySQL 8.4's manual (environment-variables) calls MYSQL_PWD "extremely insecure" and "deprecated as of MySQL 8.4;
 * expect it to be removed in a future version of MySQL": the day it goes, the panel's SQL import, its copies of a
 * database and its TLS status would stop authenticating. On FreeBSD another user cannot read a process's environment
 * (measured on the VM: procstat -e on another user's process is refused), so today the risk is that removal, not a
 * reader. An option file is the way MySQL itself gives (password-security-user: "store your password in an option
 * file").
 *
 * <p>Where: a new folder with a name nobody can guess, 0700, with client.cnf 0600 in it, both removed by
 * {@link #close()}; given with --defaults-extra-file, which must be the client's first option (option-file-options).
 * A password with a double quote, a backslash or a line break is refused: inside the quotes MySQL documents no escape
 * for the first and reads the others as escapes. The panel's passwords never have them (SecurityUtils, PanelSecrets).
 */
public final class MysqlOptionFile implements AutoCloseable {

    private static final Logger LOGGER = Logger.getLogger(MysqlOptionFile.class.getName());

    /** The names Files.createTempDirectory gives the folders. */
    static final java.util.regex.Pattern LEFTOVERS = java.util.regex.Pattern.compile("mysql-option-[0-9]{1,20}");

    /** Where the folders are made: the JVM's temporary folder (a test gives its own). */
    static Path base = Path.of(System.getProperty("java.io.tmpdir"));

    private final Path dir;
    private final Path file;

    private MysqlOptionFile(Path dir, Path file) {
        this.dir = dir;
        this.file = file;
    }

    /** The option file with this password (null: empty). */
    public static MysqlOptionFile of(String password) throws IOException {
        String text = text(password);
        // The folders of a process stopped before close() (a kill, a power cut) kept a password: removed, those of this
        // process's own user only (base may be /tmp), never following a link.
        AtomicReplace.removeLeftoverFolders(base, LEFTOVERS, java.time.Instant.now());
        Path dir = Files.createTempDirectory(base, "mysql-option-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path file = dir.resolve("client.cnf");
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(file, text, StandardCharsets.UTF_8, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(file);
            Files.deleteIfExists(dir);
            throw e;
        }
        return new MysqlOptionFile(dir, file);
    }

    /** The file's text: the [client] group with the password between double quotes ('#' would start a comment). Pure. */
    static String text(String password) {
        String p = password == null ? "" : password;
        for (char c : p.toCharArray())
            if (c == '"' || c == '\\' || c < 0x20 || c == 0x7f)
                throw new IllegalArgumentException("a MySQL password with a double quote, a backslash or a control character");
        return "[client]\npassword=\"" + p + "\"\n";
    }

    /** --defaults-extra-file=..., to give as the client's first option. */
    public String option() {
        return "--defaults-extra-file=" + file;
    }

    /** The same between single quotes, for a sh -c command line (the path has none: a name of letters and digits). */
    public String shellOption() {
        return "'" + option() + "'";
    }

    /** The file, for a test. */
    Path file() {
        return file;
    }

    /** The file and its folder removed. */
    @Override
    public void close() {
        try {
            Files.deleteIfExists(file);
            Files.deleteIfExists(dir);
        } catch (IOException e) {
            LOGGER.warning("[MysqlOptionFile] not removed: " + dir + ": " + e.getMessage());
        }
    }
}
