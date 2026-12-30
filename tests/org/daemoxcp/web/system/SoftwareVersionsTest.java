package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The software versions on the Home of the web panel (SoftwareVersions).
 *
 * A fake system answers with the REAL outputs of the programs on FreeBSD (nginx -v, php-fpm -v,
 * mysqld --version, python3 --version, sqlite3 --version, openssl version, freebsd-version,
 * service kafka status, pkg which, pkg query): every version is recognized, the package is
 * found from the binary, "restart needed" appears when and only when it is known (nginx from
 * the pidfile, Kafka and Kafka Connect from the pid that rc.subr prints, MySQL and Java from the
 * direct comparison), Debezium is read from the jar name, SQLite is the panel's and not the
 * system command. Then the odd cases and the thirty-second cache.
 *
 * The texts of the server are compared in English, read by key from the language files.
 *
 * Usage: java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.SoftwareVersionsTest
 */
public class SoftwareVersionsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final ZoneId ROME = ZoneId.of("Europe/Rome");

    static class FakeSystem implements SoftwareVersions.OsAccess {
        final Set<String> file = new HashSet<>();
        final Map<String, String> outputs = new HashMap<>();
        final Map<String, String> contents = new HashMap<>();
        final Map<String, List<String>> folders = new HashMap<>();
        final Map<Long, Instant> processes = new HashMap<>();
        final Map<String, String> real = new HashMap<>();
        final List<String> launched = new ArrayList<>();
        String mysql = "8.4.6", sqlite = "3.49.1", java = "25.0.1+8-1", javaFolder = "/usr/local/openjdk25";

        public String run(String... argv) {
            String k = String.join(" ", argv);
            launched.add(k);
            if (k.startsWith(SoftwareVersions.PKG + " which ")) return outputs.get("pkg which");
            return outputs.get(k);
        }
        public boolean exists(String p) { return file.contains(p); }
        public String read(String p) { return contents.get(p); }
        public List<String> list(String c) { return folders.getOrDefault(c, List.of()); }
        public String mysqlVersion() { return mysql; }
        public String sqliteVersion() { return sqlite; }
        public Instant start(long pid) { return processes.get(pid); }
        public String javaVersion() { return java; }
        public String javaFolder() { return javaFolder; }
        public String realPath(String p) { return real.get(p); }
        public Instant now() { return Instant.parse("2026-10-03T12:00:00Z"); }
        public ZoneId zone() { return ROME; }
    }

    static long epochOf(String iso) { return Instant.parse(iso).getEpochSecond(); }

    static FakeSystem full() {
        FakeSystem f = new FakeSystem();
        f.file.addAll(Arrays.asList(SoftwareVersions.PKG, "/usr/local/sbin/nginx", "/usr/local/sbin/php-fpm", SoftwareVersions.MYSQLD,
                "/usr/local/etc/rc.d/kafka", "/usr/local/etc/rc.d/kafka_connect", "/usr/local/bin/certbot", "/usr/local/bin/dotnet",
                "/usr/local/bin/zip", "/usr/local/bin/pv", "/usr/local/bin/sqlite3", "/usr/local/bin/python3",
                SoftwareVersions.OPENSSL_BASE, SoftwareVersions.FREEBSD_VERSION, "/usr/local/openjdk25/bin/java"));
        f.real.put("/usr/local/bin/python3", "/usr/local/bin/python3.11");
        f.file.add("/usr/local/bin/python3.11");
        f.outputs.put("pkg which", String.join("\n",
                "/usr/local/sbin/nginx was installed by package nginx-1.28.0_3,3",
                "/usr/local/sbin/php-fpm was installed by package php84-8.4.13",
                "/usr/local/libexec/mysqld was installed by package mysql84-server-8.4.6",
                "/usr/local/etc/rc.d/kafka was installed by package kafka-4.1.0",
                "/usr/local/etc/rc.d/kafka_connect was installed by package kafka-4.1.0",
                "/usr/local/bin/certbot was installed by package py311-certbot-4.2.0,1",
                "/usr/local/bin/dotnet was installed by package dotnet-9.0.8",
                "/usr/local/bin/zip was installed by package zip-3.0_2",
                "/usr/local/bin/pv was installed by package pv-1.9.31",
                "/usr/local/bin/sqlite3 was installed by package sqlite3-3.50.4,1",
                "/usr/local/openjdk25/bin/java was installed by package openjdk25-25.0.1+8.1",
                "/usr/local/bin/python3.11 was installed by package python311-3.11.13", ""));
        StringBuilder q = new StringBuilder();
        q.append("nginx 1.28.0_3,3 ").append(epochOf("2026-10-02T07:00:00Z")).append('\n');
        q.append("php84 8.4.13 ").append(epochOf("2026-09-20T07:00:00Z")).append('\n');
        for (String e : List.of("mysqli", "session", "bcmath", "gmp", "curl", "gd", "intl", "mbstring", "xml", "zip", "pdo",
                "pdo_mysql", "opcache", "iconv", "zlib", "filter", "dom"))
            q.append("php84-").append(e).append(" 8.4.13 ").append(epochOf("2026-09-20T07:00:00Z")).append('\n');
        q.append("php84-pecl-rdkafka 6.0.5 ").append(epochOf("2026-09-20T07:00:00Z")).append('\n');
        q.append("librdkafka 2.11.0 ").append(epochOf("2026-09-20T07:00:00Z")).append('\n');
        q.append("kafka 4.1.0 ").append(epochOf("2026-10-01T07:00:00Z")).append('\n');
        q.append("mysql84-server 8.4.6 ").append(epochOf("2026-09-01T07:00:00Z")).append('\n');
        f.outputs.put(SoftwareVersions.PKG + " query %n %v %t", q.toString());
        f.outputs.put("/usr/local/sbin/nginx -v", "nginx version: nginx/1.28.0\n");
        f.outputs.put("/usr/local/sbin/php-fpm -v", "PHP 8.4.13 (fpm-fcgi) (built: Sep 25 2025 01:23:45)\nCopyright (c) The PHP Group\n");
        f.outputs.put("/usr/local/bin/python3 --version", "Python 3.11.13\n");
        f.outputs.put("/usr/local/bin/sqlite3 --version", "3.50.4 2025-07-30 19:33:53 4d8adfb30e03f9cf27f800a2c1ba3c48fb4ca1b08b0f5ed59a4d5ecbf45e20a3 (64-bit)\n");
        f.outputs.put(SoftwareVersions.OPENSSL_BASE + " version", "OpenSSL 3.5.1 1 Jul 2025\n");
        f.outputs.put(SoftwareVersions.FREEBSD_VERSION + " -u", "15.0-RELEASE-p3\n");
        f.outputs.put(SoftwareVersions.FREEBSD_VERSION + " -r", "15.0-RELEASE-p3\n");
        f.outputs.put(SoftwareVersions.FREEBSD_VERSION + " -k", "15.0-RELEASE-p3\n");
        // nginx started before its package; Kafka before its own; Kafka Connect after.
        f.contents.put("/var/run/nginx.pid", "1100\n");
        f.processes.put(1100L, Instant.parse("2026-09-28T06:15:00Z"));
        f.outputs.put(SoftwareVersions.SERVICE + " kafka status", "kafka is running as pid 2001.\n");
        f.processes.put(2001L, Instant.parse("2026-09-30T08:00:00Z"));
        f.outputs.put(SoftwareVersions.SERVICE + " kafka_connect status", "kafka_connect is running as pid 2002.\n");
        f.processes.put(2002L, Instant.parse("2026-10-01T09:00:00Z"));
        f.folders.put(SoftwareVersions.DEBEZIUM, List.of("debezium-api-3.5.0.Final.jar", "debezium-connector-mysql-3.5.0.Final.jar",
                "debezium-core-3.5.0.Final.jar", "mysql-binlog-connector-java-0.31.4.jar"));
        return f;
    }

    static JSONObject other(JSONObject r, String key) {
        JSONArray a = r.getJSONArray("other");
        for (int i = 0; i < a.length(); i++) if (a.getJSONObject(i).getString("key").equals(key)) return a.getJSONObject(i);
        return null;
    }

    public static void main(String[] args) throws Exception {
        I18n.setProcessLanguage("en");
        System.out.println("\n== The parts ==");
        check("pid from \"service kafka status\" (rc.subr)", Long.valueOf(2001).equals(SoftwareVersions.pidFromStatus("kafka is running as pid 2001.\n")));
        check("service stopped: no pid", SoftwareVersions.pidFromStatus("kafka is not running.\n") == null && SoftwareVersions.pidFromStatus(null) == null);
        Map<String, String[]> p = SoftwareVersions.packages("nginx 1.28.0_3,3 1790000000\nbroken\nphp84 8.4.13 abc\n");
        check("pkg query %n %v %t: name, version, time", p.size() == 1 && p.get("nginx")[0].equals("1.28.0_3,3") && p.get("nginx")[1].equals("1790000000"));
        check("certbot: py311-certbot-4.2.0,1 -> 4.2.0", SoftwareVersions.upstream("py311-certbot-4.2.0,1").equals("4.2.0"));

        System.out.println("\n== The complete web server ==");
        FakeSystem f = full();
        JSONObject r = SoftwareVersions.read(f);
        JSONObject s = r.getJSONObject("services");
        long pkg = f.launched.stream().filter(x -> x.startsWith(SoftwareVersions.PKG)).count();
        check("pkg twice in all: " + pkg, pkg == 2);
        JSONObject ng = s.getJSONObject("nginx");
        check("nginx 1.28.0, package nginx-1.28.0_3,3", ng.getString("version").equals("1.28.0") && ng.getString("package").equals("nginx-1.28.0_3,3"));
        // The two moments as the pages write them, in the language of the process here (21/12/2026: before, dd/MM/yyyy in
        // every language).
        java.util.function.BiFunction<String, String, String> at = (lang, iso) -> java.time.LocalDateTime.parse(iso).atZone(ROME).format(
                java.time.format.DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.MEDIUM, java.time.format.FormatStyle.SHORT)
                        .withLocale(java.util.Locale.forLanguageTag(lang))).replace('\u202f', ' ');
        String here = I18n.current();
        check("nginx started on 28/09, package of 02/10: needs a restart — " + ng.optString("restartNote"), ng.optBoolean("restart")
                && ng.getString("restartNote").contains(at.apply(here, "2026-09-28T08:15")) && ng.getString("restartNote").contains(at.apply(here, "2026-10-02T09:00")));
        check("  the moments in the panel's language, not dd/MM/yyyy", !ng.getString("restartNote").contains("28/09/2026"));
        List<String> noText = new ArrayList<>();
        for (String k : s.keySet()) if (s.getJSONObject(k).getString("role").startsWith("server.")) noText.add(k);
        JSONArray allOther = r.getJSONArray("other");
        for (int i = 0; i < allOther.length(); i++)
            if (allOther.getJSONObject(i).getString("role").startsWith("server.")) noText.add(allOther.getJSONObject(i).getString("key"));
        check("every program has its \"what it is for\" in the language files" + (noText.isEmpty() ? "" : ": missing " + noText), noText.isEmpty());
        // Outside a request the process speaks Italian here, as it did by default before: the
        // language of the request (English) must win over it.
        I18n.setProcessLanguage("it");
        I18n.setCurrent("en");
        JSONObject english = SoftwareVersions.read(full());
        I18n.clearCurrent();
        I18n.setProcessLanguage("en");
        JSONObject ngEn = english.getJSONObject("services").getJSONObject("nginx");
        check("in English: \"" + ngEn.getString("role") + "\", and the note: " + ngEn.optString("restartNote"),
                ngEn.getString("role").equals(I18n.t("en", "server.versions.role.nginx"))
                && ngEn.getString("restartNote").equals(I18n.t("en", "server.versions.restart.started",
                        Map.of("name", "nginx", "started", "Sep 28, 2026, 8:15 AM", "installed", "Oct 2, 2026, 9:00 AM"))));
        check("  and OpenSSL's release day the same way: " + other(english, "openssl").optString("detail"),
                other(english, "openssl").optString("detail").equals(I18n.t("en", "server.versions.released", Map.of("date", "Jul 1, 2025"))));
        JSONObject php = s.getJSONObject("php");
        check("PHP-FPM 8.4.13, with its extensions (18): " + php.optString("detail"), php.getString("version").equals("8.4.13")
                && php.getString("detail").equals(I18n.tr("server.versions.phpExtensions.other", Map.of("n", 18))) && !php.has("restart"));
        JSONObject my = s.getJSONObject("mysql");
        check("MySQL 8.4.6 running, same as the package mysql84-server", my.getString("version").equals("8.4.6")
                && my.optBoolean("running") && !my.has("restart") && my.getString("package").equals("mysql84-server-8.4.6"));
        JSONObject ka = other(r, "kafka");
        check("Kafka 4.1.0 from the package; started on 30/09, package of 01/10: needs a restart", ka.getString("version").equals("4.1.0")
                && ka.optBoolean("restart") && ka.getString("source").startsWith("pkg which"));
        JSONObject kc = other(r, "kafka_connect");
        check("Kafka Connect: same package, started after: nothing to restart", kc.getString("version").equals("4.1.0") && !kc.has("restart"));
        JSONObject dz = other(r, "debezium");
        check("Debezium 3.5.0.Final from the jar name, not from pkg", dz != null && dz.getString("version").equals("3.5.0.Final") && !dz.has("package"));
        check("librdkafka 2.11.0 and the PHP extension rdkafka 6.0.5, by name", other(r, "librdkafka").getString("version").equals("2.11.0")
                && other(r, "php_rdkafka").getString("version").equals("6.0.5"));
        JSONObject sq = other(r, "sqlite");
        check("SQLite: the panel's (3.49.1), with the system command (3.50.4) in the detail",
                sq.getString("version").equals("3.49.1") && sq.optBoolean("running") && sq.getString("detail").contains("3.50.4"));
        JSONObject py = other(r, "python");
        check("Python 3.11.13, package python311 (from the real path of python3)", py.getString("version").equals("3.11.13")
                && py.getString("package").equals("python311-3.11.13"));
        check("certbot 4.2.0, .NET 9.0.8, zip 3.0, pv 1.9.31", other(r, "certbot").getString("version").equals("4.2.0")
                && other(r, "dotnet").getString("version").equals("9.0.8") && other(r, "zip").getString("version").equals("3.0")
                && other(r, "pv").getString("version").equals("1.9.31"));
        check(".NET and certbot are not started (slow): no command launched for them",
                f.launched.stream().noneMatch(x -> x.startsWith("/usr/local/bin/dotnet") || x.startsWith("/usr/local/bin/certbot")));
        check("FreeBSD, OpenSSL and the panel's Java are there", other(r, "freebsd").getString("version").equals("15.0-RELEASE-p3")
                && other(r, "openssl").getString("version").equals("3.5.1") && other(r, "java").optBoolean("running"));
        check("no HTML in the answer", !r.toString().contains("<"));

        System.out.println("\n== A server with fewer things ==");
        FakeSystem little = new FakeSystem();
        little.file.addAll(Arrays.asList(SoftwareVersions.PKG, "/usr/local/sbin/nginx"));
        little.outputs.put("/usr/local/sbin/nginx -v", "nginx version: nginx/1.28.0\n");
        little.mysql = null;
        little.sqlite = null;
        r = SoftwareVersions.read(little);
        check("PHP and MySQL not installed, nginx yes", !r.getJSONObject("services").getJSONObject("php").getBoolean("installed")
                && !r.getJSONObject("services").getJSONObject("mysql").getBoolean("installed")
                && r.getJSONObject("services").getJSONObject("nginx").getBoolean("installed"));
        check("Kafka, Debezium, certbot and the other absent ones do not appear", other(r, "kafka") == null && other(r, "debezium") == null
                && other(r, "certbot") == null && other(r, "librdkafka") == null && other(r, "python") == null);

        System.out.println("\n== PHP only in its jails (PHP-JAILS.md stage 7) ==");
        FakeSystem jailed = new FakeSystem();
        jailed.file.addAll(Arrays.asList(SoftwareVersions.PKG, "/usr/local/sbin/nginx"));
        jailed.folders.put(SoftwareVersions.PHP_JAILS, List.of("php84", "php85", ".zfs", "php83; rm"));
        jailed.outputs.put(SoftwareVersions.PKG + " -j daemoxcp_php84 query %v php84", "8.4.28\n");
        jailed.outputs.put(SoftwareVersions.PKG + " -j daemoxcp_php85 query %v php85", "8.5.13\n");
        r = SoftwareVersions.read(jailed);
        JSONObject jp = r.getJSONObject("services").getJSONObject("php");
        check("no PHP on the server, PHP 8.4 and 8.5 in their jails: the newest shown, both named: " + jp, jp.getBoolean("installed")
                && jp.getString("version").equals("8.5.13") && jp.getString("detail").contains("8.5.13") && jp.getString("detail").contains("8.4.28")
                && jailed.launched.stream().noneMatch(l -> l.contains("rm") || l.contains(".zfs")));
        FakeSystem none = new FakeSystem();
        none.file.add(SoftwareVersions.PKG);
        none.folders.put(SoftwareVersions.PHP_JAILS, List.of("php84"));
        check("  a jail whose pkg says nothing: PHP not installed", !SoftwareVersions.read(none).getJSONObject("services").getJSONObject("php").getBoolean("installed"));

        System.out.println("\n== Odd cases ==");
        FakeSystem st = full();
        st.mysql = null;
        st.outputs.put(SoftwareVersions.MYSQLD + " --version", "/usr/local/libexec/mysqld  Ver 8.4.6 for FreeBSD15.0 on amd64 (Source distribution)\n");
        st.outputs.put(SoftwareVersions.SERVICE + " kafka status", "kafka is not running.\n");
        st.outputs.put("/usr/local/sbin/nginx -v", "<script>x</script>\n");
        r = SoftwareVersions.read(st);
        my = r.getJSONObject("services").getJSONObject("mysql");
        check("MySQL not answering: version from the binary, with the warning", my.getString("version").equals("8.4.6")
                && my.optString("warning").equals(I18n.tr("server.versions.mysqlNotAnswering")));
        check("Kafka stopped: nothing about a restart", !other(r, "kafka").has("restart"));
        check("nginx answers with some HTML: version from the package, and the HTML does not get through",
                r.getJSONObject("services").getJSONObject("nginx").getString("version").equals("1.28.0") && !r.toString().contains("script"));
        FakeSystem oldMy = full();
        oldMy.mysql = "8.4.5";
        JSONObject m2 = SoftwareVersions.read(oldMy).getJSONObject("services").getJSONObject("mysql");
        check("MySQL runs 8.4.5, the package is 8.4.6: needs a restart", m2.optBoolean("restart")
                && m2.getString("restartNote").equals(I18n.tr("server.versions.restart.mysql", Map.of("running", "8.4.5", "installed", "8.4.6"))));

        // 12/12/2026, a clean install: the package mysql84-server 8.4.13.1, its mysqld says 8.4.13, and so does the
        // running server. The package's text against the server's said "restart needed" on every clean install.
        System.out.println("\n== MySQL: the running server against the mysqld on the disk ==");
        String port = "/usr/local/libexec/mysqld was installed by package mysql84-server-8.4.13.1";
        String says13 = "/usr/local/libexec/mysqld  Ver 8.4.13 for FreeBSD15.1 on aarch64 (Source distribution)\n";
        FakeSystem fresh = full();
        fresh.outputs.put("pkg which", fresh.outputs.get("pkg which").replace("/usr/local/libexec/mysqld was installed by package mysql84-server-8.4.6", port));
        fresh.mysql = "8.4.13";
        fresh.outputs.put(SoftwareVersions.MYSQLD + " --version", says13);
        JSONObject m3 = SoftwareVersions.read(fresh).getJSONObject("services").getJSONObject("mysql");
        check("the package 8.4.13.1, its mysqld and the server both 8.4.13: no restart (" + m3.optString("restartNote") + ")",
                m3.getString("version").equals("8.4.13") && !m3.has("restart") && m3.getString("package").equals("mysql84-server-8.4.13.1"));
        FakeSystem replaced = full();
        replaced.outputs.put("pkg which", fresh.outputs.get("pkg which"));
        replaced.mysql = "8.4.12";
        replaced.outputs.put(SoftwareVersions.MYSQLD + " --version", says13);
        JSONObject m4 = SoftwareVersions.read(replaced).getJSONObject("services").getJSONObject("mysql");
        check("  the server still 8.4.12, its mysqld on the disk replaced by 8.4.13: a restart, the binary's version said",
                m4.optBoolean("restart") && m4.getString("restartNote").equals(I18n.tr("server.versions.restart.mysql", Map.of("running", "8.4.12", "installed", "8.4.13"))));
        FakeSystem silent = full();
        silent.outputs.put("pkg which", fresh.outputs.get("pkg which"));
        silent.mysql = "8.4.13";
        check("  the binary not answering: the package's 8.4.13.1 is the server's 8.4.13 with the port's own number, no restart",
                !SoftwareVersions.read(silent).getJSONObject("services").getJSONObject("mysql").has("restart"));
        silent.mysql = "8.4.1";
        silent.outputs.put("pkg which", fresh.outputs.get("pkg which").replace("mysql84-server-8.4.13.1", "mysql84-server-8.4.13"));
        check("  nor 8.4.1 taken for 8.4.13: a restart", SoftwareVersions.read(silent).getJSONObject("services").getJSONObject("mysql").optBoolean("restart"));
        check("the same release: 8.4.13 and 8.4.13.1, 8.4.13 and 8.4.13; never 8.4.1 and 8.4.13, 8.4 and 8.4.13, 8.4.12 and 8.4.13.1, 8.4.13 and 8.4.13.1.2",
                SoftwareVersions.sameRelease("8.4.13", "8.4.13.1") && SoftwareVersions.sameRelease("8.4.13", "8.4.13")
                && !SoftwareVersions.sameRelease("8.4.1", "8.4.13") && !SoftwareVersions.sameRelease("8.4", "8.4.13")
                && !SoftwareVersions.sameRelease("8.4.12", "8.4.13.1") && !SoftwareVersions.sameRelease("8.4.13", "8.4.13.1.2")
                && !SoftwareVersions.sameRelease("8.4.13.1", "8.4.13"));
        check("  a version not known on either side (no numbers): nothing claimed, never a restart nor a block",
                SoftwareVersions.sameRelease("8.4.13", "") && SoftwareVersions.sameRelease("", "8.4.13.1") && SoftwareVersions.sameRelease("8.4.13", "unknown"));
        FakeSystem odd = full();
        odd.outputs.put(SoftwareVersions.MYSQLD + " --version", "/usr/local/libexec/mysqld  Ver unknown\n");
        odd.outputs.put("pkg which", fresh.outputs.get("pkg which").replace("mysql84-server-8.4.13.1", "mysql84-server-unknown"));
        check("  the binary and the package saying no numbers: no restart claimed", !SoftwareVersions.read(odd).getJSONObject("services").getJSONObject("mysql").has("restart"));
        check("  what mysqld says of itself read from its line", "8.4.13".equals(SoftwareVersions.mysqldSays(says13))
                && SoftwareVersions.mysqldSays("mysqld: not found") == null && SoftwareVersions.mysqldSays(null) == null);
        String pre = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/system/Mysql84Preflight.java"));
        check("the MySQL 8.4 check compares the same way: the mysqld on the disk first, then the package, never a prefix of text",
                pre.contains("SoftwareVersions.mysqldSays(SystemApi.out(\"\\\"$1\\\" --version 2>/dev/null\", Mysql84Upgrade.mysqldBin()))")
                && pre.contains("disk != null ? disk : org.daemoxcp.web.system.SoftwareVersions.upstream(pkgVer)")
                && pre.contains("!org.daemoxcp.web.system.SoftwareVersions.sameRelease(runVer, installed)") && !pre.contains("startsWith(pkgBase)"));

        System.out.println("\n== How the page restarts what needs it (18/12/2026: a red button) ==");
        check("MySQL to restart: the Home's service 3", m4.optInt("restartWith") == 3 && !m4.has("restartWhere"));
        check("MySQL with nothing to restart: no button", !m3.has("restartWith"));
        check("nginx to restart: the Home's service 1; PHP-FPM with nothing to restart: none",
                ng.optBoolean("restart") && ng.optInt("restartWith") == 1 && !s.getJSONObject("php").has("restartWith"));
        FakeSystem kernel = full();
        kernel.outputs.put(SoftwareVersions.FREEBSD_VERSION + " -k", "15.0-RELEASE-p4\n");
        JSONObject fb = other(SoftwareVersions.read(kernel), "freebsd");
        check("a new kernel: the reboot is done from the Server page", fb.optBoolean("restart") && "/server".equals(fb.optString("restartWhere"))
                && !fb.has("restartWith"));
        FakeSystem newJava = full();
        String which = newJava.outputs.get("pkg which");
        newJava.outputs.put("pkg which", which.replace("openjdk25-25.0.1+8.1", "openjdk25-25.0.2+10.1"));
        JSONObject jv = other(SoftwareVersions.read(newJava), "java");
        check("the panel's Java to restart: no button, the page cannot restart the panel", !which.equals(newJava.outputs.get("pkg which"))
                && jv.optBoolean("restart") && !jv.has("restartWith") && !jv.has("restartWhere"));
        String action = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/services/ServiceAction.java"));
        java.util.regex.Matcher names = java.util.regex.Pattern.compile("String\\[\\] names = \\{([^}]*)\\}").matcher(action);
        java.util.regex.Matcher web = java.util.regex.Pattern.compile("String\\[\\] webActions = \\{([^}]*)\\}").matcher(action);
        java.util.regex.Matcher mysqlNames = java.util.regex.Pattern.compile("String\\[\\] mysqlActions = \\{([^}]*)\\}").matcher(action);
        List<String> n = names.find() ? Arrays.stream(names.group(1).split(",")).map(x -> x.strip().replace("\"", "")).toList() : List.of();
        List<String> w = web.find() ? Arrays.stream(web.group(1).split(",")).map(x -> x.strip().replace("\"", "")).toList() : List.of();
        List<String> q = mysqlNames.find() ? Arrays.stream(mysqlNames.group(1).split(",")).map(x -> x.strip().replace("\"", "")).toList() : List.of();
        check("each button's number is that service in ServiceAction (" + n + "): " + SoftwareVersions.RESTART_WITH,
                n.size() == 4 && "nginx".equals(n.get(SoftwareVersions.RESTART_WITH.get("nginx")))
                && "php_fpm".equals(n.get(SoftwareVersions.RESTART_WITH.get("php"))) && "mysql-server".equals(n.get(SoftwareVersions.RESTART_WITH.get("mysql"))));
        check("and action 2, the one the page sends, is the restart for all three (" + w + ", " + q + ")",
                w.size() > 2 && q.size() > 2 && "restart".equals(w.get(2)) && "restart".equals(q.get(2)));
        String js = Files.readString(Path.of("src/main/resources/assets/pages/home.js"));
        check("the page sends that number with action 2", js.contains("serviceAction(v.restartWith, 2, b)"));

        System.out.println("\n== The thirty-second cache ==");
        int[] reads = {0};
        JSONObject a = SoftwareVersions.cached(false, () -> { reads[0]++; return new JSONObject().put("n", reads[0]); });
        JSONObject b = SoftwareVersions.cached(false, () -> { reads[0]++; return new JSONObject().put("n", reads[0]); });
        JSONObject c = SoftwareVersions.cached(true, () -> { reads[0]++; return new JSONObject().put("n", reads[0]); });
        check("three requests in a row (\"fresh\" too, within three seconds): a single read", reads[0] == 1 && a == b && b == c);
        SoftwareVersions.invalidate();
        JSONObject d = SoftwareVersions.cached(false, () -> { reads[0]++; return new JSONObject().put("n", reads[0]); });
        check("after an action on a service it reads again", reads[0] == 2 && d.getInt("n") == 2);

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
