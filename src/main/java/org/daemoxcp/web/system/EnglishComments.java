package org.daemoxcp.web.system;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The comments the panel wrote in Italian in the server's files, and their move to English (25/11/2026, r26).
 *
 * <p>Until today the comments of the files the panel writes on the server (pf.conf when Fail2ban writes it, the fail2ban
 * filter, jail and newsyslog lines, the package branch file, the my.cnf lines it fixes for MySQL 8.4, nginx.conf, the
 * virtual hosts (drawn from the template since VHOST-OVERHAUL.md stage 2), Kafka's server.properties, the rc.d script) were in Italian: whoever administers the server and does
 * not read Italian could not tell why a line is there. The code now writes them in English; this step moves the ones
 * already on disk. The old lines are in the resource legacy/italian-comments.tsv, each next to its English one, and not
 * in the code: the same choice DaemoxCP Mail made for its EnglishComments.
 *
 * <p>At every start (RootPartStart.bootRepairs), as root: ONLY comment lines change, and only those that match a line of the
 * table exactly (the spaces in front are kept); this is verified before writing. Atomic write with the same
 * permissions, owner and group; no reload, because a comment does not change what a service does. A file that is a
 * link, that is not UTF-8 or that has nothing to change is left as it is; the second start finds nothing. The copies
 * of the installation scripts in install_scripts are not touched: the panel writes them again before every run.
 */
public final class EnglishComments {

    private static final Logger LOGGER = Logger.getLogger(EnglishComments.class.getName());

    static final String TABLE = "/legacy/italian-comments.tsv";

    /** A line of the table: the Italian comment as a pattern, and the English one with $1, $2... in place of {1}, {2}... */
    record Row(Pattern old, String english) {}

    /** {1}, {2}...: the parts of a line that change. Declared before ROWS, which needs it to load the table. */
    private static final Pattern SLOT = Pattern.compile("\\{(\\d)\\}");

    private static final List<Row> ROWS = load();

    private EnglishComments() {}

    /**
     * The files the panel wrote comments into. The virtual hosts are not among them since VHOST-OVERHAUL.md stage 2: the
     * start draws them from the template, whose comments are English (SiteConfig.ensureAtBoot).
     */
    static List<Path> files() {
        return List.of(Path.of(Fail2ban.PF_CONF), Path.of(Fail2ban.FILTER), Path.of(Fail2ban.JAIL_LOCAL),
                Path.of(Fail2ban.NEWSYSLOG), PkgBranch.FILE, Path.of("/usr/local/etc/mysql/my.cnf"),
                Path.of("/usr/local/etc/nginx/nginx.conf"), Path.of("/usr/local/etc/kafka/server.properties"),
                Path.of(RcService.SCRIPT_PATH));
    }

    /** At the start of the service and of the menu: the panel's files with their Italian comment lines in English. */
    public static void run() {
        int changed = 0;
        for (Path p : files()) {
            try {
                if (translate(p)) changed++;
            } catch (Exception e) {
                LOGGER.log(org.daemoxcp.web.util.LinkTarget.level(e), "[EnglishComments] " + p + " left as it was: " + e.getMessage());
            }
        }
        if (changed > 0) LOGGER.info("[EnglishComments] " + changed + " file(s) with their comments in English");
    }

    /**
     * One file: true if some comment line moved to English. Only regular files, not links; the text must be UTF-8 and
     * every line that is not a comment must come out identical, otherwise nothing is written.
     */
    static boolean translate(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return false;
        String current;
        try {
            current = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(Files.readAllBytes(file))).toString();
        } catch (CharacterCodingException e) {
            return false;
        }
        String next = english(current);
        if (next.equals(current)) return false;
        if (!onlyCommentsChanged(current, next))
            throw new IOException("a line that is not a comment would change: nothing written");
        Path tmp = file.resolveSibling(file.getFileName() + ".daemoxcp-english");
        Files.writeString(tmp, next, StandardCharsets.UTF_8);
        PosixFileAttributeView view = Files.getFileAttributeView(file, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view != null) {
            PosixFileAttributes a = view.readAttributes();
            PosixFileAttributeView tv = Files.getFileAttributeView(tmp, PosixFileAttributeView.class);
            tv.setPermissions(a.permissions());
            try {
                tv.setOwner(a.owner());
                GroupPrincipal g = a.group();
                tv.setGroup(g);
            } catch (IOException e) {
                // not root (a test): the copy keeps who wrote it, which is the owner of the original anyway
            }
        }
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        LOGGER.info("[EnglishComments] " + file + ": comments in English");
        return true;
    }

    /** The text with the Italian comment lines of the table in English; every other line as it is. Pure. */
    public static String english(String content) {
        if (content == null) return null;
        String[] lines = content.split("\n", -1);
        StringBuilder out = new StringBuilder(content.length());
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) out.append('\n');
            out.append(englishLine(lines[i]));
        }
        return out.toString();
    }

    static String englishLine(String line) {
        int k = 0;
        while (k < line.length() && (line.charAt(k) == ' ' || line.charAt(k) == '\t')) k++;
        if (k == line.length() || line.charAt(k) != '#') return line;
        String body = line.substring(k), trimmed = body.stripTrailing();
        for (Row r : ROWS) {
            Matcher m = r.old().matcher(trimmed);
            if (m.matches()) return line.substring(0, k) + m.replaceFirst(r.english()) + body.substring(trimmed.length());
        }
        return line;
    }

    /** True if the two texts differ only in comment lines: the same number of lines, the others identical. */
    static boolean onlyCommentsChanged(String before, String after) {
        String[] a = before.split("\n", -1), b = after.split("\n", -1);
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++)
            if (!a[i].equals(b[i]) && !(a[i].strip().startsWith("#") && b[i].strip().startsWith("#"))) return false;
        return true;
    }

    /** The table, from the resource: "Italian TAB English", with {1}, {2}... for the parts that change. */
    static List<Row> load() {
        List<Row> rows = new ArrayList<>();
        try (InputStream in = EnglishComments.class.getResourceAsStream(TABLE)) {
            if (in == null) {
                LOGGER.warning("[EnglishComments] " + TABLE + " is missing from the jar: the comments stay as they are");
                return rows;
            }
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (line.isBlank() || line.startsWith("//")) continue;
                int tab = line.indexOf('\t');
                if (tab < 0) continue;
                rows.add(new Row(pattern(line.substring(0, tab)), replacement(line.substring(tab + 1))));
            }
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "[EnglishComments] " + TABLE + " unreadable: the comments stay as they are", e);
        }
        return List.copyOf(rows);
    }

    /** The Italian line as a pattern: the text literally, each {n} any text (as little as possible). */
    static Pattern pattern(String old) {
        StringBuilder p = new StringBuilder();
        Matcher m = SLOT.matcher(old);
        int last = 0;
        while (m.find()) {
            p.append(Pattern.quote(old.substring(last, m.start()))).append("(?<s").append(m.group(1)).append(">.+?)");
            last = m.end();
        }
        p.append(Pattern.quote(old.substring(last)));
        return Pattern.compile(p.toString());
    }

    /** The English line as a replacement: the text literally, each {n} the part captured by the same {n}. */
    static String replacement(String english) {
        StringBuilder r = new StringBuilder();
        Matcher m = SLOT.matcher(english);
        int last = 0;
        while (m.find()) {
            r.append(Matcher.quoteReplacement(english.substring(last, m.start()))).append("${s").append(m.group(1)).append('}');
            last = m.end();
        }
        r.append(Matcher.quoteReplacement(english.substring(last)));
        return r.toString();
    }
}
