package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * nginx's main file repaired, as the health page's autofix asks (SITES-OUT-OF-ROOT.md stage 6a): the panel's include of
 * the virtual hosts in the http block, the installer's own file where there is none.
 *
 * <p>Until 05/12/2026 the repair wrote nginx.conf in place up to three times, each with a copy of its own that was never
 * removed; when nginx refused the result it left it there, refused; a file missing was never made; an include of the
 * sites outside the http block was taken for one inside and then removed, which left nginx with no site at all; the
 * braces of comments counted. Now the text is made in memory (repaired, pure), written in one step with the file of
 * before kept beside it, tested, and put back when nginx refuses it; one repair at a time, and none while a site's file
 * is being written (both hold SiteConfig's lock, as both test nginx).
 *
 * <p>The file is read and written as bytes (ISO-8859-1 both ways): what the repair does not touch stays as it was, byte
 * for byte, whatever its encoding.
 */
public final class NginxRepair {

    private static final Logger LOGGER = Logger.getLogger(NginxRepair.class.getName());

    private NginxRepair() {}

    public static final String NGINX_CONF = "/usr/local/etc/nginx/nginx.conf";
    /** The panel's include of the virtual hosts, as the installer writes it. */
    public static final String VHOSTS_INCLUDE = VirtualHost.VHOSTS + "/*.conf";
    /** The copy of the file of before, written when a repair changes it. */
    public static final String COPY_SUFFIX = ".before-repair";
    /** nginx.conf is a few kilobytes: a bigger file is not read. */
    static final int MAX_SIZE = 1024 * 1024;

    // A variable only so that the tests can work in a temporary folder.
    static Path conf = Path.of(NGINX_CONF);

    /** What a repair did: the texts of what it fixed and of what it could not; whether the file is another now; whether a refused one was put back. */
    public record Result(List<String> fixed, List<String> failed, boolean changed, boolean putBack) {}

    /** The repaired text and what was done to make it, or what could not be. */
    record Repaired(String text, List<String> fixed, List<String> failed) {}

    /**
     * The text of nginx.conf as a repair leaves it, from the one there is (null: no file). Pure.
     * <ol>
     * <li>no file, or an empty one: the installer's own (NginxScript.NGINX_CONF);</li>
     * <li>an include of another .../vhosts/*.conf and none of the panel's folder: the path made the panel's;</li>
     * <li>the panel's include outside every block: removed;</li>
     * <li>no panel's include directly in the http block: added at its end.</li>
     * </ol>
     * A file with no http block is left as it is, and said.
     */
    static Repaired repaired(String before) {
        List<String> fixed = new ArrayList<>(), failed = new ArrayList<>();
        if (before == null || before.isBlank()) {
            fixed.add(I18n.tr("server.health.fix.regenerated"));
            return new Repaired(org.daemoxcp.web.scripts.NginxScript.NGINX_CONF, fixed, failed);
        }
        // Without an http block nginx serves no site whatever the rest says: nothing is touched, it is said.
        if (httpBlock(before) == null) {
            failed.add(I18n.tr("server.health.fix.noHttpBlock"));
            return new Repaired(before, fixed, failed);
        }
        String text = before;
        if (!text.contains(VirtualHost.VHOSTS + "/")) {
            Matcher wrong = Pattern.compile("include\\s+[^;]*/vhosts/\\*\\.conf\\s*;").matcher(text);
            if (wrong.find()) {
                text = wrong.replaceAll(Matcher.quoteReplacement("include " + VHOSTS_INCLUDE + ";"));
                fixed.add(I18n.tr("server.health.fix.includePath"));
            }
        }
        String cleaned = withoutOrphanIncludes(text);
        if (!cleaned.equals(text)) {
            text = cleaned;
            fixed.add(I18n.tr("server.health.fix.duplicates"));
        }
        if (!includedInHttp(text)) {
            // The http block is still there: the steps above change no brace.
            int[] http = httpBlock(text);
            text = text.substring(0, http[1]).stripTrailing() + "\n    include " + VHOSTS_INCLUDE + ";\n" + text.substring(http[1]);
            fixed.add(I18n.tr("server.health.fix.includeAdded"));
        }
        return new Repaired(text, fixed, failed);
    }

    /**
     * nginx.conf repaired: written in one step with the file of before kept beside it (COPY_SUFFIX), tested with nginx -t
     * (NginxControl.test), and put back when nginx refuses it. A file that is not a regular one (a link) is left alone.
     * nginx is neither tested again nor started here: the caller tests what is there now, then restart.
     */
    public static Result fixFile() {
        synchronized (SiteConfig.class) {
            List<String> fixed = new ArrayList<>(), failed = new ArrayList<>();
            boolean present = Files.exists(conf, LinkOption.NOFOLLOW_LINKS);
            if (present && !Files.isRegularFile(conf, LinkOption.NOFOLLOW_LINKS)) {
                failed.add(I18n.tr("server.health.fix.notRegular"));
                return new Result(fixed, failed, false, false);
            }
            byte[] beforeBytes = null;
            String permissions = "rw-r--r--";
            if (present) {
                try {
                    beforeBytes = read(conf);
                    permissions = PosixFilePermissions.toString(Files.getPosixFilePermissions(conf, LinkOption.NOFOLLOW_LINKS));
                } catch (IOException e) {
                    LOGGER.log(Level.WARNING, "nginx.conf not read for the repair", e);
                    failed.add(I18n.tr("server.health.fix.readFailed"));
                    return new Result(fixed, failed, false, false);
                }
            }
            String before = beforeBytes == null ? null : new String(beforeBytes, StandardCharsets.ISO_8859_1);
            Repaired r = repaired(before);
            failed.addAll(r.failed());
            if (r.text().equals(before)) return new Result(fixed, failed, false, false);
            Path copy = conf.resolveSibling(conf.getFileName() + COPY_SUFFIX);
            try {
                if (beforeBytes != null) AtomicReplace.bytes(copy, beforeBytes, permissions);
                AtomicReplace.bytes(conf, r.text().getBytes(StandardCharsets.ISO_8859_1), permissions);
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, "nginx.conf not written by the repair, left as it was", e);
                failed.add(I18n.tr("server.health.fix.writeFailed"));
                return new Result(fixed, failed, false, false);
            }
            String refused = NginxControl.test.get();
            if (refused == null) {
                fixed.addAll(r.fixed());
                if (beforeBytes != null) fixed.add(I18n.tr("server.health.fix.copyKept", Map.of("path", copy.toString())));
                LOGGER.info("nginx.conf repaired: " + r.fixed().size() + " fixes" + (beforeBytes != null ? ", the file of before in " + copy : ""));
                return new Result(fixed, failed, true, false);
            }
            LOGGER.warning("nginx refused the repaired nginx.conf, the file of before put back: " + refused);
            try {
                if (beforeBytes == null) Files.deleteIfExists(conf);
                else AtomicReplace.bytes(conf, beforeBytes, permissions);
            } catch (IOException e) {
                LOGGER.log(Level.SEVERE, "nginx.conf refused by nginx and the file of before not put back (it is in " + copy + ")", e);
                failed.add(I18n.tr("server.health.fix.notPutBack", Map.of("path", copy.toString())));
                return new Result(fixed, failed, true, false);
            }
            failed.add(I18n.tr("server.health.fix.putBack"));
            return new Result(fixed, failed, false, true);
        }
    }

    /** How nginx is restarted after a repair (restartService); the tests put their own, so that the server's nginx is never touched. */
    public static volatile java.util.function.BiConsumer<List<String>, List<String>> restart = NginxRepair::restartService;

    /**
     * nginx restarted, or started when it does not run: service restart, then service start, then nginx itself after
     * stopping the master its own pidfile names (never a pkill by pattern). Each with a time bound.
     */
    private static void restartService(List<String> fixed, List<String> failed) {
        org.daemoxcp.web.util.Shell.Result restart = org.daemoxcp.web.util.Shell.run(Duration.ofSeconds(60), "/usr/sbin/service", "nginx", "restart");
        if (restart.success()) { fixed.add(I18n.tr("server.health.fix.restarted")); return; }
        LOGGER.warning("nginx not restarted: " + restart);
        org.daemoxcp.web.util.Shell.Result start = org.daemoxcp.web.util.Shell.run(Duration.ofSeconds(60), "/usr/sbin/service", "nginx", "start");
        if (start.success()) { fixed.add(I18n.tr("server.health.fix.started")); return; }
        LOGGER.warning("nginx not started by its service: " + start);
        org.daemoxcp.web.util.Shell.run(Duration.ofSeconds(30), "/usr/local/sbin/nginx", "-s", "stop");
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        org.daemoxcp.web.util.Shell.Result direct = org.daemoxcp.web.util.Shell.run(Duration.ofSeconds(60), "/usr/local/sbin/nginx");
        if (direct.success()) { fixed.add(I18n.tr("server.health.fix.startedDirect")); return; }
        LOGGER.warning("nginx not started directly: " + direct);
        failed.add(I18n.tr("server.health.fix.cantStart"));
    }

    /** nginx.conf's text as it is (ISO-8859-1), or null when there is none, it is not a regular file, or it is not read. */
    public static String text() {
        try {
            return Files.isRegularFile(conf, LinkOption.NOFOLLOW_LINKS) ? new String(read(conf), StandardCharsets.ISO_8859_1) : null;
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "nginx.conf not read", e);
            return null;
        }
    }

    /** Whether nginx.conf is there, as a regular file. */
    public static boolean present() {
        return Files.isRegularFile(conf, LinkOption.NOFOLLOW_LINKS);
    }

    /** The file's bytes, never through a link, never more than MAX_SIZE. */
    private static byte[] read(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] b = in.readNBytes(MAX_SIZE + 1);
            if (b.length > MAX_SIZE) throw new IOException(file + " is bigger than " + MAX_SIZE + " bytes");
            return b;
        }
    }

    // ===================== reading nginx's syntax =====================

    /**
     * For each character, the depth of the braces before it, and whether it is code (not in a comment, not in a quoted
     * string). Pure.
     */
    private record Scan(int[] depth, boolean[] code) {}

    private static Scan scan(String s) {
        int[] depth = new int[s.length() + 1];
        boolean[] code = new boolean[s.length() + 1];
        int d = 0;
        boolean comment = false;
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            depth[i] = d;
            if (comment) {
                if (c == '\n') comment = false;
                continue;
            }
            if (quote != 0) {
                if (c == '\\' && i + 1 < s.length()) {
                    depth[i + 1] = d;
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '#') { comment = true; continue; }
            if (c == '"' || c == '\'') { quote = c; continue; }
            code[i] = true;
            if (c == '{') d++;
            else if (c == '}') d--;
        }
        depth[s.length()] = d;
        return new Scan(depth, code);
    }

    /** The http block's "{" and "}" (their indexes), or null when there is no http block closed. Pure. */
    static int[] httpBlock(String s) {
        Scan sc = scan(s);
        for (int i = 0; i + 4 <= s.length(); i++) {
            if (!sc.code[i] || sc.depth[i] != 0 || !s.startsWith("http", i)) continue;
            if (i > 0 && !boundary(s.charAt(i - 1))) continue;
            int j = i + 4;
            while (j < s.length() && Character.isWhitespace(s.charAt(j))) j++;
            if (j >= s.length() || s.charAt(j) != '{' || !sc.code[j]) continue;
            for (int k = j + 1; k < s.length(); k++)
                if (sc.code[k] && s.charAt(k) == '}' && sc.depth[k] == 1) return new int[]{j, k};
            return null;
        }
        return null;
    }

    /** Whether the panel's include of the virtual hosts is a directive of the http block itself (not in a server block, not a comment). Pure. */
    public static boolean includedInHttp(String s) {
        int[] http = httpBlock(s);
        if (http == null) return false;
        Scan sc = scan(s);
        Matcher m = Pattern.compile("include\\s+" + Pattern.quote(VHOSTS_INCLUDE) + "\\s*;").matcher(s);
        while (m.find()) {
            int at = m.start();
            if (at > http[0] && at < http[1] && sc.code[at] && sc.depth[at] == 1 && (at == 0 || boundary(s.charAt(at - 1)))) return true;
        }
        return false;
    }

    /** The text without the lines that are an include of the panel's folder outside every block. Pure; every other byte as it was. */
    static String withoutOrphanIncludes(String s) {
        Scan sc = scan(s);
        String[] lines = s.split("\n", -1);
        List<String> kept = new ArrayList<>();
        int at = 0;
        for (String line : lines) {
            int first = at;
            while (first < at + line.length() && Character.isWhitespace(s.charAt(first))) first++;
            boolean orphan = first < at + line.length() && sc.code[first] && sc.depth[first] == 0
                    && line.strip().startsWith("include") && line.contains(VirtualHost.VHOSTS + "/")
                    // A line with a brace too is not only an include: removing it would change the blocks (a brace in
                    // a comment or a quoted string is no brace).
                    && !braceIn(s, sc, at, at + line.length());
            if (!orphan) kept.add(line);
            at += line.length() + 1;
        }
        return String.join("\n", kept);
    }

    private static boolean braceIn(String s, Scan sc, int from, int to) {
        for (int i = from; i < to; i++) if (sc.code[i] && (s.charAt(i) == '{' || s.charAt(i) == '}')) return true;
        return false;
    }

    private static boolean boundary(char c) {
        return Character.isWhitespace(c) || c == ';' || c == '{' || c == '}';
    }
}
