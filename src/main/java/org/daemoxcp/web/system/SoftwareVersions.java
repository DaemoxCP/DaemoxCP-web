package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;
import org.daemoxcp.web.i18n.I18n;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The versions of the software the web panel uses, read from the server: the Version column
 * of the "Services" table of the Home and the "Other software" table. It works the same way as
 * the mail panel (org.mail_panel.system.SoftwareVersions), with the programs of this server.
 *
 * Each program is queried as close as possible to what is running:
 *  - MySQL with SELECT VERSION() on a panel connection: the running server answers;
 *  - SQLite with sqlite_version() on the panel database: it is the library the panel really
 *    uses (the one inside the JDBC driver), which is not necessarily the system sqlite3 command;
 *  - Java from the panel's own process, the kernel with freebsd-version -r;
 *  - the others from their own binary (nginx -v, php-fpm -v, python3 --version) or from the
 *    package: Kafka, certbot and .NET are slow to start, and pkg is enough to know the version;
 *  - Debezium from the name of its jar: the panel downloads it, it does not come from pkg.
 *
 * The package is found with "pkg which" on the binary, not by name. "restart needed": for MySQL
 * and Java by comparing the process's answer with the package; for nginx, Kafka and Kafka
 * Connect by comparing the start time of the process with the installation time of the package
 * (pkg query %t). PHP-FPM is not checked this way: its reload relaunches the new binary in the
 * same process, which keeps its start time. When it is not known, nothing is said.
 */
public final class SoftwareVersions {

    private SoftwareVersions() {}

    /** The system to query: the server's real one, or a fake one in the tests. */
    public interface OsAccess {
        /** Output (stdout and stderr) of the command even if it fails; null if it does not start or end in time. */
        String run(String... argv);
        boolean exists(String path);
        String read(String path);
        /** The names of the files in a folder, or an empty list. */
        List<String> list(String folder);
        /** SELECT VERSION() on a panel connection, or null. */
        String mysqlVersion();
        /** sqlite_version() on the panel database, or null. */
        String sqliteVersion();
        Instant start(long pid);
        String javaVersion();
        String javaFolder();
        /** The real path of a symbolic link (python3 -> python3.11), or null. */
        String realPath(String path);
        Instant now();
        ZoneId zone();
    }

    static final String PKG = "/usr/local/sbin/pkg";
    static final String MYSQLD = "/usr/local/libexec/mysqld";
    static final String FREEBSD_VERSION = "/bin/freebsd-version";
    static final String OPENSSL_BASE = "/usr/bin/openssl";
    static final String OPENSSL_PKG = "/usr/local/bin/openssl";
    static final String SERVICE = "/usr/sbin/service";
    static final String DEBEZIUM = "/usr/local/share/kafka/plugins/debezium/debezium-connector-mysql";

    /** Where the PHP jails are (PhpJails.jailsRoot), one folder per version. */
    static final String PHP_JAILS = "/usr/local/daemoxcp_php";
    private static final Pattern VALID_VERSION = Pattern.compile("[0-9A-Za-z.+_,:~-]{1,40}");
    private static final Pattern VALID_PATH = Pattern.compile("/[0-9A-Za-z._/+-]{1,200}");
    private static final String V = "(\\d[0-9A-Za-z.+_~-]*)";
    private static final DateTimeFormatter INSTANT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");

    /**
     * A program read from its binary: how its version is asked for (null: from the package),
     * how it is recognized, and for daemons where their pid is (a pidfile, or "service X
     * status" for the rc.d scripts that print it: "kafka is running as pid 1234.").
     */
    record Entry(String key, String name, String binary, String[] command, Pattern version,
                String pidfile, String rcService) {}

    private static Pattern line(String re) { return Pattern.compile(re, Pattern.MULTILINE); }

    static final Entry NGINX = new Entry("nginx", "nginx", "/usr/local/sbin/nginx",
            new String[]{"/usr/local/sbin/nginx", "-v"}, line("nginx/" + V), "/var/run/nginx.pid", null);
    static final Entry PHP = new Entry("php", "PHP-FPM", "/usr/local/sbin/php-fpm",
            new String[]{"/usr/local/sbin/php-fpm", "-v"}, line("^PHP " + V), null, null);
    static final Entry KAFKA = new Entry("kafka", "Kafka", "/usr/local/etc/rc.d/kafka",
            null, null, null, "kafka");
    static final Entry KAFKA_CONNECT = new Entry("kafka_connect", "Kafka Connect",
            "/usr/local/etc/rc.d/kafka_connect", null, null, null, "kafka_connect");
    static final Entry CERTBOT = new Entry("certbot", "certbot", "/usr/local/bin/certbot",
            null, null, null, null);
    static final Entry DOTNET = new Entry("dotnet", ".NET", "/usr/local/bin/dotnet",
            null, null, null, null);
    static final Entry ZIP = new Entry("zip", "zip", "/usr/local/bin/zip", null, null, null, null);
    static final Entry PV = new Entry("pv", "pv", "/usr/local/bin/pv", null, null, null, null);

    // ===== The readings, kept for thirty seconds =====

    private static final Object LOCK = new Object();
    private static final AtomicLong ACTIONS = new AtomicLong();
    /** One reading per language: the texts (what it is for, notes) come already in the asker's language. */
    private record Cached(JSONObject value, long ms, long actions) {}
    private static final Map<String, Cached> READ_CACHE = new java.util.HashMap<>();

    /** An action on a service (start, restart, stop): the next reading is redone at once. */
    public static void invalidate() { ACTIONS.incrementAndGet(); }

    /**
     * A reading launches about fifteen short commands: it is kept for thirty seconds, so several
     * open tabs do not relaunch them every time. {@code fresh} (the "Read versions again" button)
     * rereads at once, but not more than once every three seconds; after an action on a service
     * it rereads anyway.
     */
    public static JSONObject cached(boolean fresh, Supplier<JSONObject> read) {
        String lang = I18n.current();
        synchronized (LOCK) {
            Cached c = READ_CACHE.get(lang);
            long actions = ACTIONS.get();
            long age = c == null ? Long.MAX_VALUE : System.currentTimeMillis() - c.ms();
            if (c == null || actions != c.actions() || age > 30_000 || (fresh && age > 3_000)) {
                c = new Cached(read.get(), System.currentTimeMillis(), actions);
                READ_CACHE.put(lang, c);
            }
            return c.value();
        }
    }

    /** All the versions: {@code services} for the Services table rows, {@code other} for the rest. */
    public static JSONObject read(OsAccess s) {
        String javaBin = javaBin(s);
        String python = s.exists("/usr/local/bin/python3") ? s.realPath("/usr/local/bin/python3") : null;
        if (python != null && (!VALID_PATH.matcher(python).matches() || python.contains(".."))) python = null;
        List<String> binaries = new ArrayList<>();
        for (String b : new String[]{NGINX.binary(), PHP.binary(), MYSQLD, KAFKA.binary(), KAFKA_CONNECT.binary(),
                CERTBOT.binary(), DOTNET.binary(), ZIP.binary(), PV.binary(), "/usr/local/bin/sqlite3",
                OPENSSL_PKG, javaBin, python}) {
            if (b != null && s.exists(b)) binaries.add(b);
        }
        // Who owns each binary, and name, version and installation time of each package:
        // two calls to pkg for all of them.
        Map<String, String> packageOf = new HashMap<>();
        Map<String, String[]> packages = new HashMap<>();
        if (s.exists(PKG)) {
            if (!binaries.isEmpty()) {
                List<String> argv = new ArrayList<>(List.of(PKG, "which"));
                argv.addAll(binaries);
                packageOf = owners(s.run(argv.toArray(String[]::new)));
            }
            packages = packages(s.run(PKG, "query", "%n %v %t"));
        }
        Reading l = new Reading(s, packageOf, packages);

        JSONObject services = new JSONObject()
                .put("nginx", l.fromBinary(NGINX))
                .put("php", l.php())
                .put("mysql", l.mysql());

        JSONArray other = new JSONArray();
        other.put(l.freebsd());
        other.put(l.openssl(OPENSSL_BASE, "openssl", "OpenSSL"));
        if (s.exists(OPENSSL_PKG))
            other.put(l.openssl(OPENSSL_PKG, "openssl_pkg", I18n.tr("server.versions.name.openssl_pkg")));
        other.put(l.java(javaBin));
        other.put(l.sqlite());
        if (s.exists(KAFKA.binary())) other.put(l.fromBinary(KAFKA));
        if (s.exists(KAFKA_CONNECT.binary())) other.put(l.fromBinary(KAFKA_CONNECT));
        JSONObject debezium = l.debezium();
        if (debezium != null) other.put(debezium);
        JSONObject rd = l.byName("librdkafka", "librdkafka", "^librdkafka$");
        if (rd != null) other.put(rd);
        JSONObject prd = l.byName("php_rdkafka", I18n.tr("server.versions.name.php_rdkafka"), "^php\\d+-pecl-rdkafka$");
        if (prd != null) other.put(prd);
        if (python != null) other.put(l.python(python));
        for (Entry v : List.of(CERTBOT, DOTNET, ZIP, PV)) if (s.exists(v.binary())) other.put(l.fromBinary(v));

        // How each program to restart is restarted from the page: the Home's service action (its service number, the
        // restart is action 2 for all three), or the Server page for the server's reboot. The others (the panel's Java,
        // Kafka...) only say it in their note.
        for (String key : services.keySet()) {
            JSONObject e = services.getJSONObject(key);
            if (e.optBoolean("restart") && RESTART_WITH.containsKey(key)) e.put("restartWith", RESTART_WITH.get(key));
        }
        for (int i = 0; i < other.length(); i++) {
            JSONObject e = other.getJSONObject(i);
            if (e.optBoolean("restart") && "freebsd".equals(e.optString("key"))) e.put("restartWhere", "/server");
        }
        return new JSONObject().put("success", true).put("services", services).put("other", other)
                .put("readAt", s.now().atZone(s.zone()).format(INSTANT));
    }

    /**
     * The service number the Home's action takes (ServiceAction, service_manager.sh), for each service row; the page
     * sends it with action 2, the restart for all three.
     */
    static final Map<String, Integer> RESTART_WITH = Map.of("nginx", 1, "php", 2, "mysql", 3);

    private static String javaBin(OsAccess s) {
        String home = s.javaFolder();
        if (home == null || !VALID_PATH.matcher(home).matches() || home.contains("..")) return null;
        return home + "/bin/java";
    }

    /** The readings of one request: the system and what pkg said about the packages. */
    private record Reading(OsAccess s, Map<String, String> packageOf, Map<String, String[]> packages) {

        String packageOf(String binary) { return binary == null ? "" : packageOf.getOrDefault(binary, ""); }

        JSONObject fromBinary(Entry v) {
            JSONObject r = entry(v.key(), v.name());
            if (!s.exists(v.binary())) return r;
            r.put("installed", true);
            String pkg = packageOf(v.binary());
            if (!pkg.isEmpty()) r.put("package", pkg);
            String ver = v.command() == null ? null : extract(v.version(), s.run(v.command()));
            if (ver != null) r.put("version", ver).put("source", String.join(" ", v.command()));
            else if (!pkg.isEmpty()) r.put("version", upstream(pkg)).put("source", "pkg which " + v.binary());
            if (!pkg.isEmpty() && (v.pidfile() != null || v.rcService() != null)) startAndInstall(r, v, name(pkg));
            return r;
        }

        /** The process started before its package was installed: it is running the previous version. */
        void startAndInstall(JSONObject r, Entry v, String packageName) {
            Long pid = v.pidfile() != null ? pid(s.read(v.pidfile()))
                     : pidFromStatus(s.run(SERVICE, v.rcService(), "status"));
            Instant start = pid == null ? null : s.start(pid);
            String[] p = packages.get(packageName);
            if (start == null || p == null) return;
            long installed = Long.parseLong(p[1]);
            if (start.getEpochSecond() < installed) {
                r.put("restart", true).put("restartNote", I18n.tr("server.versions.restart.started", Map.of("name", v.name(),
                        "started", data(start), "installed", data(Instant.ofEpochSecond(installed)))));
            }
        }

        /** The running version against the package's; {@code nota} is the key of the sentence to show. */
        void compare(JSONObject r, String running, String installedVersion, String note) {
            if (sameRelease(running, installedVersion)) return;
            r.put("restart", true).put("installedVersion", installedVersion)
             .put("restartNote", I18n.tr(note, Map.of("running", running, "installed", installedVersion)));
        }

        /** A package looked up by name (libraries and extensions have no binary to ask). */
        JSONObject byName(String key, String name, String pattern) {
            Pattern m = Pattern.compile(pattern);
            for (Map.Entry<String, String[]> e : new java.util.TreeMap<>(packages).entrySet()) {
                if (!m.matcher(e.getKey()).find()) continue;
                String ver = sanitize(e.getValue()[0]);
                if (ver == null) continue;
                return entry(key, name).put("installed", true).put("version", upstream(e.getKey() + "-" + ver))
                        .put("package", e.getKey() + "-" + ver).put("source", "pkg query %n %v");
            }
            return null;
        }

        JSONObject php() {
            JSONObject r = fromBinary(PHP);
            if (!r.getBoolean("installed")) return jails(r);
            int extensions = 0;
            String pkg = r.optString("package");
            String base = pkg.isEmpty() ? "" : name(pkg);
            if (base.matches("php\\d+"))
                for (String n : packages.keySet()) if (n.startsWith(base + "-")) extensions++;
            if (extensions > 0) r.put("detail", I18n.tr("server.versions.phpExtensions." + (extensions == 1 ? "one" : "other"), Map.of("n", extensions)));
            return r;
        }

        /**
         * No PHP on the server (PHP-JAILS.md stage 7): the versions of its jails, the newest first, each as the jail's
         * pkg has it.
         */
        JSONObject jails(JSONObject r) {
            java.util.TreeMap<String, String> found = new java.util.TreeMap<>(java.util.Comparator.reverseOrder());
            for (String f : s.list(PHP_JAILS)) {
                if (!f.matches("php[0-9]{2,3}")) continue;
                String out = s.run(PKG, "-j", "daemoxcp_" + f, "query", "%v", f);
                String v = out == null ? null : sanitize(out.strip());
                if (v != null && v.matches("[0-9]+\\.[0-9]+\\.[0-9]+.*")) found.put(f, v);
            }
            if (found.isEmpty()) return r;
            return r.put("installed", true).put("version", found.firstEntry().getValue()).put("source", "pkg -j")
                    .put("detail", I18n.tr("server.versions.phpJails", Map.of("list", String.join(", ", found.values()))));
        }

        JSONObject mysql() {
            JSONObject r = entry("mysql", "MySQL");
            String pkg = packageOf(MYSQLD);
            String alive = sanitize(s.mysqlVersion());
            if (alive == null && !s.exists(MYSQLD)) return r;
            r.put("installed", true);
            if (!pkg.isEmpty()) r.put("package", pkg);
            String disk = mysqldSays(s.run(MYSQLD, "--version"));
            if (alive != null) {
                r.put("version", alive).put("source", I18n.tr("server.versions.source.mysql")).put("running", true);
                // The running server against the mysqld on the disk, which says its own version; the package's only when
                // the binary does not answer (12/12/2026: mysql84-server 8.4.13.1 has a mysqld that says 8.4.13).
                if (disk != null) compare(r, alive, disk, "server.versions.restart.mysql");
                else if (!pkg.isEmpty()) compare(r, alive, upstream(pkg), "server.versions.restart.mysql");
                return r;
            }
            String ver = disk;
            if (ver != null) r.put("version", ver).put("source", MYSQLD + " --version");
            else if (!pkg.isEmpty()) r.put("version", upstream(pkg)).put("source", "pkg which " + MYSQLD);
            return r.put("warning", I18n.tr("server.versions.mysqlNotAnswering"));
        }

        JSONObject java(String javaBin) {
            JSONObject r = entry("java", "Java").put("installed", true);
            String ver = sanitize(s.javaVersion());
            if (ver == null) return r;
            r.put("version", ver).put("source", I18n.tr("server.versions.source.java")).put("running", true);
            String pkg = packageOf(javaBin);
            if (!pkg.isEmpty()) {
                r.put("package", pkg);
                compare(r, ver, upstream(pkg), "server.versions.restart.java");
            }
            return r;
        }

        JSONObject sqlite() {
            JSONObject r = entry("sqlite", "SQLite");
            String alive = sanitize(s.sqliteVersion());
            String systemVersion = s.exists("/usr/local/bin/sqlite3") ? extract(line("^" + V), s.run("/usr/local/bin/sqlite3", "--version")) : null;
            String pkg = packageOf("/usr/local/bin/sqlite3");
            if (alive == null && systemVersion == null && pkg.isEmpty()) return r;
            r.put("installed", true);
            if (!pkg.isEmpty()) r.put("package", pkg);
            if (alive != null) {
                r.put("version", alive).put("source", I18n.tr("server.versions.source.sqlite")).put("running", true);
                if (systemVersion != null && !systemVersion.equals(alive))
                    r.put("detail", I18n.tr("server.versions.sqliteDriver", Map.of("version", systemVersion)));
            } else if (systemVersion != null) {
                r.put("version", systemVersion).put("source", "/usr/local/bin/sqlite3 --version");
            } else {
                r.put("version", upstream(pkg)).put("source", "pkg which /usr/local/bin/sqlite3");
            }
            return r;
        }

        JSONObject python(String real) {
            JSONObject r = entry("python", "Python").put("installed", true);
            String ver = extract(line("^Python " + V), s.run("/usr/local/bin/python3", "--version"));
            String pkg = packageOf(real);
            if (!pkg.isEmpty()) r.put("package", pkg);
            if (ver != null) r.put("version", ver).put("source", "python3 --version");
            else if (!pkg.isEmpty()) r.put("version", upstream(pkg)).put("source", "pkg which " + real);
            return r;
        }

        /** Debezium: the version from the name of the connector jar (debezium-connector-mysql-3.5.0.Final.jar). */
        JSONObject debezium() {
            Pattern jar = Pattern.compile("^debezium-connector-mysql-(\\d[0-9A-Za-z.]*)\\.jar$");
            for (String f : s.list(DEBEZIUM)) {
                Matcher m = jar.matcher(f);
                if (!m.matches() || sanitize(m.group(1)) == null) continue;
                return entry("debezium", "Debezium").put("installed", true)
                        .put("version", m.group(1)).put("source", I18n.tr("server.versions.source.debezium", Map.of("dir", DEBEZIUM)))
                        .put("detail", I18n.tr("server.versions.debeziumDetail"));
            }
            return null;
        }

        JSONObject freebsd() {
            JSONObject r = entry("freebsd", "FreeBSD");
            if (!s.exists(FREEBSD_VERSION)) return r;
            String userland = sanitize(before(s.run(FREEBSD_VERSION, "-u")));
            if (userland == null) return r;
            String running = sanitize(before(s.run(FREEBSD_VERSION, "-r")));
            String installed = sanitize(before(s.run(FREEBSD_VERSION, "-k")));
            r.put("installed", true).put("version", userland).put("source", "freebsd-version -u");
            if (running != null && !running.equals(userland)) r.put("detail", I18n.tr("server.versions.kernelRunning", Map.of("version", running)));
            if (installed != null && running != null && !installed.equals(running)) {
                r.put("restart", true).put("installedVersion", installed).put("restartNote", I18n.tr("server.versions.restart.kernel",
                        Map.of("installed", installed, "running", running)));
            }
            return r;
        }

        JSONObject openssl(String binary, String key, String name) {
            JSONObject r = entry(key, name);
            if (!s.exists(binary)) return r;
            r.put("installed", true);
            String pkg = packageOf(binary);
            if (!pkg.isEmpty()) r.put("package", pkg);
            String out = s.run(binary, "version");
            Matcher m = Pattern.compile("^(?:OpenSSL|LibreSSL)\\s+" + V + "(?:\\s+(\\d{1,2} [A-Z][a-z]{2} \\d{4}))?", Pattern.MULTILINE)
                    .matcher(out == null ? "" : out);
            if (m.find() && sanitize(m.group(1)) != null) {
                r.put("version", m.group(1)).put("source", binary + " version");
                if (m.group(2) != null) {
                    try {
                        LocalDate d = LocalDate.parse(m.group(2), DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH));
                        r.put("detail", I18n.tr("server.versions.released", Map.of("date", I18n.date(d))));
                    } catch (Exception ignored) { /* the date is an extra */ }
                }
            } else if (!pkg.isEmpty()) {
                r.put("version", upstream(pkg)).put("source", "pkg which " + binary);
            }
            return r;
        }

        String data(Instant i) { return I18n.dateTime(i.atZone(s.zone()), false); }
    }

    /** One row: the role ("what it is for") in the language of whoever asks, from the key server.versions.role.(key). */
    private static JSONObject entry(String key, String name) {
        return new JSONObject().put("key", key).put("name", name)
                .put("role", I18n.tr("server.versions.role." + key)).put("installed", false);
    }

    static String extract(Pattern pattern, String output) {
        if (output == null) return null;
        Matcher m = pattern.matcher(output);
        return m.find() ? sanitize(m.group(1)) : null;
    }

    static String sanitize(String v) {
        if (v == null) return null;
        String t = v.strip();
        return VALID_VERSION.matcher(t).matches() ? t : null;
    }

    private static String before(String output) {
        if (output == null) return null;
        String t = output.strip();
        int a = t.indexOf('\n');
        return a < 0 ? t : t.substring(0, a).strip();
    }

    /** "pkg which": "/usr/local/sbin/nginx was installed by package nginx-1.28.0_3,3". */
    static Map<String, String> owners(String output) {
        Map<String, String> m = new HashMap<>();
        if (output == null) return m;
        Matcher r = Pattern.compile("^(/\\S+) was installed by package (\\S+)$", Pattern.MULTILINE).matcher(output);
        while (r.find()) {
            String nv = r.group(2);
            int dash = nv.lastIndexOf('-');
            if (dash > 0 && sanitize(nv.substring(dash + 1)) != null && nv.matches("[0-9A-Za-z.+_,:~-]{1,100}"))
                m.put(r.group(1), nv);
        }
        return m;
    }

    /** "pkg query '%n %v %t'": name -> {version, installation time in seconds since 1970}. */
    static Map<String, String[]> packages(String output) {
        Map<String, String[]> m = new HashMap<>();
        if (output == null) return m;
        Matcher r = Pattern.compile("^([0-9A-Za-z.+_-]{1,100}) ([0-9A-Za-z.+_,:~-]{1,40}) (\\d{1,12})$", Pattern.MULTILINE).matcher(output);
        while (r.find()) m.put(r.group(1), new String[]{r.group(2), r.group(3)});
        return m;
    }

    static String name(String nameVersion) {
        int t = nameVersion.lastIndexOf('-');
        return t > 0 ? nameVersion.substring(0, t) : nameVersion;
    }

    /**
     * The version a mysqld says of itself ("/usr/local/libexec/mysqld  Ver 8.4.13 for FreeBSD15.1 on aarch64 (Source
     * distribution)": 8.4.13), or null. What a running server is compared with: the version of its package may carry
     * a number of the port's own (mysql84-server 8.4.13.1, 12/12/2026) that no restart ever changes.
     */
    public static String mysqldSays(String output) {
        return extract(line("\\bVer\\s+" + V), output);
    }

    /**
     * Whether a running program is the release installed: the same numbers, or the installed ones with one number of
     * the port's own after a full release (8.4.13 and 8.4.13.1); never one release for another (8.4.1 and 8.4.13, 8.4
     * and 8.4.13). Not known (no numbers on one side): said the same, nothing is claimed.
     */
    public static boolean sameRelease(String running, String installed) {
        String a = numbers(running), b = numbers(installed);
        if (a.isEmpty() || b.isEmpty() || a.equals(b)) return true;
        return a.split("\\.").length >= 3 && b.startsWith(a + ".") && b.substring(a.length() + 1).matches("\\d+");
    }

    /** "nginx-1.28.0_3,3" -> "1.28.0", "py311-certbot-4.2.0,1" -> "4.2.0". */
    public static String upstream(String nameVersion) {
        int t = nameVersion.lastIndexOf('-');
        String v = t >= 0 ? nameVersion.substring(t + 1) : nameVersion;
        return v.replaceFirst(",\\d+$", "").replaceFirst("_\\d+$", "");
    }

    static String numbers(String v) {
        if (v == null) return "";
        Matcher m = Pattern.compile("^\\d+(?:\\.\\d+)*").matcher(v.strip());
        return m.find() ? m.group() : "";
    }

    static Long pid(String content) {
        if (content == null) return null;
        String t = content.strip();
        if (!t.matches("\\d{1,10}")) return null;
        long p = Long.parseLong(t);
        return p > 1 ? p : null;
    }

    /** The pid from "service X status" (rc.subr: "kafka is running as pid 1234."), null if not running. */
    static Long pidFromStatus(String output) {
        if (output == null) return null;
        Matcher m = Pattern.compile("is running as pid (\\d{1,10})").matcher(output);
        return m.find() ? pid(m.group(1)) : null;
    }

    // ===== The real system =====

    public static OsAccess real(Supplier<String> mysqlVersion, Supplier<String> sqliteVersion) {
        return new OsAccess() {
            public String run(String... argv) {
                // Shell: the panel's full PATH, the output read beside a 10-second wait. Null when it did not end in
                // time or could not be started; what it wrote otherwise, whatever its exit code.
                org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(10), argv);
                if (r.timedOut() || r.exitCode() == -2 || r.exitCode() == -3) return null;
                String out = r.output();
                return out.length() > 65536 ? out.substring(0, 65536) : out;
            }
            public boolean exists(String path) { return Files.exists(Path.of(path)); }
            public String read(String path) {
                try {
                    Path p = Path.of(path);
                    if (!Files.isRegularFile(p) || Files.size(p) > 262144) return null;
                    return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                } catch (Exception e) {
                    return null;
                }
            }
            public List<String> list(String folder) {
                List<String> l = new ArrayList<>();
                try (Stream<Path> s = Files.list(Path.of(folder))) {
                    s.limit(2000).forEach(p -> l.add(p.getFileName().toString()));
                } catch (Exception e) {
                    // folder missing or unreadable: nothing to say
                }
                return l;
            }
            public String mysqlVersion() {
                try { return mysqlVersion.get(); } catch (Exception e) { return null; }
            }
            public String sqliteVersion() {
                try { return sqliteVersion.get(); } catch (Exception e) { return null; }
            }
            public Instant start(long pid) {
                return ProcessHandle.of(pid).flatMap(p -> p.info().startInstant()).orElse(null);
            }
            public String javaVersion() { return Runtime.version().toString(); }
            public String javaFolder() { return System.getProperty("java.home"); }
            public String realPath(String path) {
                try { return Path.of(path).toRealPath().toString(); } catch (Exception e) { return null; }
            }
            public Instant now() { return Instant.now(); }
            public ZoneId zone() { return ZoneId.systemDefault(); }
        };
    }
}
