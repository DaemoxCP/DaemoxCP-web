package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.SafeNames;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * php.ini and the shared PHP-FPM pool, as the PHP page saves them as text (decision 4a of PRIVILEGE-SEPARATION.md,
 * stage 4, 27/11/2026).
 *
 * <p>PHP-FPM's master runs as root and reads both. An extension or a zend_extension is a library root loads; an
 * extension_dir says where root loads them from; a preload is PHP code run when PHP-FPM starts; an include, a
 * [global] section or a prefix change what the master reads; a log path is a file root opens and writes; a pool's user
 * and group are who its PHP runs as. Measured on the VM: the master has session.so, bcmath.so and the others mapped. So
 * for whoever holds the web part these lines would be code as root. The text editor stays; these lines are refused,
 * and only these: everything else in the files is PHP's own settings.
 *
 * <p>The guard is strict, not a second PHP parser (28/11/2026). Measured on the VM, three texts this class accepted
 * until then and PHP read otherwise: {@code a = 1\rextension = <a site's library>} (PHP's scanner ends a line at a lone
 * \r, Zend/zend_ini_scanner.l: NEWLINE is \r, \n or \r\n), {@code [PHP] extension = <library>} (after a section's ]
 * the scanner reads a directive on the same line), and in the pool {@code [global] ; comment} followed by
 * {@code pid = <any path>}. Each made root load the library or write the file. So now:
 * <ul>
 *   <li>a line holds printable ASCII and tabs only; \r only as part of \r\n (the line's end);</li>
 *   <li>a line that starts with [ is a section and nothing else: {@code [name]}, at most a comment after;</li>
 *   <li>the value of a directive this class looks at must be plain: one word, or one quoted text without $ and
 *       backslashes, at most a comment after. PHP joins quoted texts and expands {@code ${...}} (the parser's
 *       var_string_list), so {@code extension = "gd" "/../x"} is one value to PHP;</li>
 *   <li>a pool's {@code php_value[...]}, {@code php_admin_value[...]} and {@code env[...]} name a plain setting.</li>
 * </ul>
 * A comment line starts with ; only: PHP 8 has no # comments (# is part of a name, so such a line names nothing the
 * master acts on).
 *
 * <p>In the pool every directive is inside a pool's section, such as [www] (security review 01/12/2026, F49). php-fpm.conf
 * includes the pool files from its [global] section, and PHP-FPM reads a directive before a pool file's first section as
 * the master's own. Measured on the VM on 05/12/2026 with {@code php-fpm -tt}: a pool file starting with
 * {@code error_log = <path>} and {@code pid = <path>} before [www] became the master's error_log and pid, and the master
 * created the log file there as root even though it was only testing the configuration. A directive this class did not
 * look at went straight through. Now any directive outside a pool's section is refused, whatever it is.
 */
public final class PhpConfigGuard {

    private PhpConfigGuard() {}

    /** A line refused: its number (from 1), its directive, and the reason as a language key. */
    public record Problem(int line, String key, String reason) {}

    /** PHP's extension folders: /usr/local/lib/php/<the API's date>/, where pkg installs the .so files. */
    static Path extensionsRoot = Path.of("/usr/local/lib/php");

    private static final Pattern API_FOLDER = Pattern.compile("[0-9]{8}(-[a-z]+)?");
    private static final Pattern EXTENSION_NAME = Pattern.compile("[A-Za-z0-9_]{1,64}");
    /** An extension in php.ini: the name of an installed one, lowercase as PHP's .so files are, with .so or not. */
    private static final Pattern EXTENSION_VALUE = Pattern.compile("([a-z0-9_]{1,64})(?:\\.so)?");
    /** A pool's per-worker setting: php_value[...], php_flag[...], their admin forms, env[...]. */
    private static final Pattern OFFSET = Pattern.compile("(php_(?:admin_)?(?:value|flag)|env)\\[(.*)\\]");
    private static final Pattern OFFSET_NAME = Pattern.compile("[A-Za-z0-9_.]{1,128}");
    private static final Pattern ADDRESS = Pattern.compile("(?:\\[[0-9A-Fa-f:.]{2,45}\\]:|[A-Za-z0-9.-]{1,253}:)?[0-9]{1,5}");
    /** The pools' sockets: /var/run/php-fpm.sock and /var/run/php-fpm-<name>.sock, nothing else in /var/run. */
    private static final Pattern SOCKET = Pattern.compile("/var/run/php-fpm[A-Za-z0-9_.-]{0,64}\\.sock");
    /** A socket's mode: octal, nothing for others (nginx reaches it as www, through the owner or the group). */
    private static final Pattern MODE = Pattern.compile("0?[0-7][0-7]0");
    /** A section: a name, at most a comment after (php.ini's are like [PHP], [CLI Server], [mail function]). */
    private static final Pattern SECTION = Pattern.compile("\\[[ \\t]*([A-Za-z0-9_][A-Za-z0-9_ .-]{0,63}?)[ \\t]*\\][ \\t]*(?:;.*)?");
    /**
     * A plain value, after the =: one word (PHP's value characters, without $, operators and quotes: an address as
     * [::1]:9000 is one), or one text in double quotes without $ or backslash, or one in single quotes (raw to PHP); at
     * most a comment after. Group 1, 2 or 3 is the value.
     */
    private static final Pattern PLAIN = Pattern.compile(
            "[ \\t]*(?:\"([^\"$\\\\]*)\"|'([^']*)'|([^ \\t;\"'$&|^~()!=\\\\{}]*))[ \\t]*(?:;.*)?");

    /** Directives that load or run something, refused also as a pool's php_value or php_admin_value. */
    private static final Set<String> LOADING = Set.of("extension", "zend_extension", "extension_dir", "opcache.preload",
            "opcache.preload_user", "ffi.preload", "browscap", "opcache.blacklist_filename");
    /** php.ini's directives this class looks at: their values must be plain. */
    private static final Set<String> INI_WATCHED = Set.of("extension", "zend_extension", "extension_dir", "opcache.preload",
            "opcache.preload_user", "ffi.preload", "browscap", "opcache.blacklist_filename", "error_log", "opcache.error_log",
            "mail.log");
    /** The pool's directives this class looks at: their values must be plain. */
    private static final Set<String> POOL_WATCHED = Set.of("include", "prefix", "user", "group", "listen", "listen.owner",
            "listen.group", "listen.mode", "listen.acl_users", "listen.acl_groups", "pm.status_listen", "access.log", "slowlog");

    /**
     * The extensions installed: the names of the .so files in PHP's extension folders. Read from the folder, never by
     * running php as root: with a php.ini already changed, php would load what it names.
     */
    public static Set<String> installedExtensions() {
        Set<String> out = new TreeSet<>();
        if (!Files.isDirectory(extensionsRoot)) return out;
        try (DirectoryStream<Path> apis = Files.newDirectoryStream(extensionsRoot)) {
            for (Path api : apis) {
                if (!API_FOLDER.matcher(api.getFileName().toString()).matches() || !Files.isDirectory(api, LinkOption.NOFOLLOW_LINKS)) continue;
                try (DirectoryStream<Path> files = Files.newDirectoryStream(api, "*.so")) {
                    for (Path f : files) {
                        String n = f.getFileName().toString();
                        n = n.substring(0, n.length() - 3);
                        if (EXTENSION_NAME.matcher(n).matches() && Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) out.add(n);
                    }
                }
            }
        } catch (IOException e) {
            // No folder readable: no extension is known, and every extension line is refused.
        }
        return out;
    }

    /**
     * The extensions installed for that PHP (PHP-JAILS.md stage 4): the server's from its folder (installedExtensions()),
     * a jail's from the jail's own folder, read without following a link (PhpTarget, JailFiles). Each version installs
     * its own extensions, so a php.ini is checked against its own PHP's.
     */
    public static Set<String> installedExtensions(PhpTarget t) {
        if (t.host()) return installedExtensions();
        Set<String> out = new TreeSet<>();
        try {
            String base = "/usr/local/lib/php";
            for (String api : t.folders(base, n -> API_FOLDER.matcher(n).matches())) {
                for (JailFiles.Entry f : t.files(base + "/" + api, n -> n.endsWith(".so"))) {
                    String n = f.name().substring(0, f.name().length() - 3);
                    if (EXTENSION_NAME.matcher(n).matches()) out.add(n);
                }
            }
        } catch (IOException e) {
            // No folder readable: no extension is known, and every extension line is refused.
        }
        return out;
    }

    /** One line as the guard reads it: its number, its text, and the problem of its characters or its section. */
    private record Line(int number, String text, Problem problem) {}

    /**
     * The lines of a text, with the problems every line has before its directive is looked at: characters, sections.
     * {@code pool} says a [global] section is refused.
     */
    private static List<Line> lines(String text, boolean pool) {
        List<Line> out = new ArrayList<>();
        String[] lines = text == null ? new String[0] : text.replace("\r\n", "\n").split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            int n = i + 1;
            String l = lines[i];
            Problem p = null;
            for (int c = 0; c < l.length() && p == null; c++) {
                char ch = l.charAt(c);
                if (ch != '\t' && (ch < 0x20 || ch > 0x7E)) p = new Problem(n, "", "server.php.guard.character");
            }
            String t = l.strip();
            if (p == null && t.startsWith("[")) {
                Matcher s = SECTION.matcher(t);
                if (!s.matches()) p = new Problem(n, "[", "server.php.guard.section");
                else if (pool && s.group(1).strip().equalsIgnoreCase("global")) p = new Problem(n, "[global]", "server.php.guard.global");
            }
            out.add(new Line(n, l, p));
        }
        return out;
    }

    /** The lines of php.ini that the master would load, run or open; empty if there are none. */
    public static List<Problem> ini(String text, Set<String> installed) {
        List<Problem> out = new ArrayList<>();
        for (Line l : lines(text, false)) {
            if (l.problem() != null) { out.add(l.problem()); continue; }
            String[] kv = directive(l.text());
            if (kv == null) continue;
            String key = kv[0], value = kv[1];
            int n = l.number();
            if (!INI_WATCHED.contains(key)) continue;
            if (value == null) { out.add(new Problem(n, key, "server.php.guard.value")); continue; }
            switch (key) {
                case "extension", "zend_extension" -> {
                    Matcher m = EXTENSION_VALUE.matcher(value);
                    if (value.contains("/") || value.contains("\\")) out.add(new Problem(n, key, "server.php.guard.extensionPath"));
                    else if (!m.matches() || !installed.contains(m.group(1))) out.add(new Problem(n, key, "server.php.guard.extensionUnknown"));
                }
                case "extension_dir" -> out.add(new Problem(n, key, "server.php.guard.extensionDir"));
                case "opcache.preload", "opcache.preload_user", "ffi.preload" -> {
                    if (!value.isEmpty()) out.add(new Problem(n, key, "server.php.guard.preload"));
                }
                case "browscap", "opcache.blacklist_filename" -> {
                    if (!value.isEmpty()) out.add(new Problem(n, key, "server.php.guard.rootReads"));
                }
                case "error_log", "opcache.error_log", "mail.log" -> {
                    if (!value.isEmpty() && !("error_log".equals(key) && "syslog".equals(value)) && !logPath(value))
                        out.add(new Problem(n, key, "server.php.guard.logPath"));
                }
                default -> { }
            }
        }
        return out;
    }

    /**
     * The lines of the shared pool (www.conf) that change what the master reads, opens or who PHP runs as. A directive
     * counts only inside a pool's section (a [name] line, never [global]): before the first one, or after a section
     * refused, PHP-FPM would read it as the master's own (F49).
     */
    public static List<Problem> pool(String text) {
        List<Problem> out = new ArrayList<>();
        boolean inPool = false;
        for (Line l : lines(text, true)) {
            boolean section = l.text().strip().startsWith("[");
            if (l.problem() != null) {
                out.add(l.problem());
                if (section) inPool = false;
                continue;
            }
            if (section) {
                inPool = true;
                continue;
            }
            String[] kv = directive(l.text());
            if (kv == null) continue;
            String key = kv[0], value = kv[1];
            int n = l.number();
            if (!inPool) {
                out.add(new Problem(n, key, "server.php.guard.outsidePool"));
                continue;
            }
            Matcher offset = OFFSET.matcher(key);
            if (!offset.matches() && (key.contains("[") || key.contains("]"))) {
                out.add(new Problem(n, key, "server.php.guard.offset"));
                continue;
            }
            if (offset.matches()) {
                String name = offset.group(2).strip();
                if (!OFFSET_NAME.matcher(name).matches()) out.add(new Problem(n, key, "server.php.guard.offset"));
                else if (!"env".equals(offset.group(1)) && LOADING.contains(name.toLowerCase(Locale.ROOT)))
                    out.add(new Problem(n, key, "server.php.guard.adminValue"));
                continue;
            }
            if (!POOL_WATCHED.contains(key)) continue;
            if (value == null) { out.add(new Problem(n, key, "server.php.guard.value")); continue; }
            switch (key) {
                case "include" -> out.add(new Problem(n, key, "server.php.guard.include"));
                case "prefix" -> out.add(new Problem(n, key, "server.php.guard.prefix"));
                case "user", "group" -> {
                    if (!"www".equals(value)) out.add(new Problem(n, key, "server.php.guard.poolUser"));
                }
                case "listen", "pm.status_listen" -> {
                    // The master removes whatever is at a socket's path and makes the socket there, as root
                    // (sapi/fpm/fpm/fpm_sockets.c): only the pools' own names in /var/run.
                    if (!SOCKET.matcher(value).matches() && !ADDRESS.matcher(value).matches())
                        out.add(new Problem(n, key, "server.php.guard.listen"));
                }
                case "listen.owner", "listen.group", "listen.acl_users", "listen.acl_groups" -> {
                    if (!value.isEmpty() && !"www".equals(value)) out.add(new Problem(n, key, "server.php.guard.listenOwner"));
                }
                case "listen.mode" -> {
                    if (!MODE.matcher(value).matches()) out.add(new Problem(n, key, "server.php.guard.listenMode"));
                }
                case "access.log", "slowlog" -> {
                    if (!logPath(value)) out.add(new Problem(n, key, "server.php.guard.logPath"));
                }
                default -> { }
            }
        }
        return out;
    }

    /** The refusal in the language of the request: every line with its reason. */
    public static String describe(List<Problem> problems) {
        List<String> each = new ArrayList<>();
        for (Problem p : problems) each.add(I18n.tr(p.reason(), Map.of("n", p.line(), "key", p.key())));
        return I18n.tr("server.php.guard.refused", Map.of("lines", String.join("; ", each)));
    }

    /** A log file in /var/log, an absolute path of the panel's form. */
    static boolean logPath(String v) {
        return SafeNames.absolutePath(v) && v.startsWith("/var/log/");
    }

    /**
     * The directive of an INI line and its value: the key in lowercase, the value without its quotes and without a
     * comment after it, or null when the value is not plain (see the class). Null for a line that is no directive:
     * blank, a comment (;), a section, a line without =.
     */
    static String[] directive(String line) {
        String t = line.strip();
        if (t.isEmpty() || t.startsWith(";") || t.startsWith("[")) return null;
        int eq = t.indexOf('=');
        if (eq <= 0) return null;
        String key = t.substring(0, eq).strip().toLowerCase(Locale.ROOT);
        Matcher m = PLAIN.matcher(t.substring(eq + 1));
        if (!m.matches()) return new String[]{key, null};
        String value = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
        return new String[]{key, value.strip()};
    }
}
