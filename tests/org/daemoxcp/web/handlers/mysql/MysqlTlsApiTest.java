package org.daemoxcp.web.handlers.mysql;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.handlers.kafka.KafkaApi;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.PemTls;
import org.daemoxcp.web.system.FakeExchange;
import org.daemoxcp.web.system.MysqlCrl;
import org.daemoxcp.web.system.SystemSeams;
import org.daemoxcp.web.webserver.WebSessions;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * MySQL's TLS page on /kafka_api (set_mysql_ssl_options, get_mysql_ssl_config, mysql_ssl_generate_selfsigned, the
 * client certificate's actions, mysql_ssl_diagnostics) in the pages' shape (PAGES-SHAPE.md section 8), and the move of
 * MySQL's own certificate back on the panel's CA at the start (MysqlServerCertMove, MYSQL-ACCOUNT-CERTS.md 3.3b), with
 * the real handler and the real openssl, and, of this run: MySQL's TLS folder (three levels deep, so the folders a client
 * passes through are the test's too), the settings put in use (MysqlTlsActions.apply), the CRL taken by MySQL
 * (MysqlTlsClientCert.crlApply) and the new files taken by the running MySQL (MysqlServerCertMove.taking). Not even a
 * fault planted in the handlers can write the VM's certificates, restart its MySQL or change its users: the VM's folder
 * and MySQL's configuration are compared before and after.
 *
 * <p>Each value refused as it came (rule r4) with its status; the certificates made aside and put in place only when
 * every step worked; the steps said in the panel's words, without a folder's path (rule r19), and given with a refusal as
 * its output; every action in the audit log (rule r22).
 *
 * <p>As root on the VM. Prints ALL GREEN, exit 1 otherwise.
 */
public class MysqlTlsApiTest {

    static final PrintStream OUT = System.out;
    static int failures = 0;
    static String csrf;
    static Path base, ssl;
    static String realOpenssl;

    static final List<String> applies = Collections.synchronizedList(new ArrayList<>());
    static volatile MysqlTlsActions.Applied next = new MysqlTlsActions.Applied(true, 0);
    static volatile String crlAnswer;
    static final AtomicInteger crlCalls = new AtomicInteger();
    static final AtomicInteger takings = new AtomicInteger();

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failures++;
    }

    static FakeExchange act(String action, Object... kv) throws Exception {
        JSONObject b = new JSONObject().put("action", action);
        for (int i = 0; i < kv.length; i += 2) {
            if (kv[i + 1] != null) b.put((String) kv[i], kv[i + 1]);
        }
        return FakeExchange.run(new KafkaApi(), new FakeExchange("POST", "/kafka_api", b.toString()).withCookie().withToken(csrf));
    }

    static FakeExchange act(String action, Map<String, Object> fields) throws Exception {
        List<Object> kv = new ArrayList<>();
        for (Map.Entry<String, Object> e : fields.entrySet()) {
            kv.add(e.getKey());
            kv.add(e.getValue());
        }
        return act(action, kv.toArray());
    }

    static JSONObject json(FakeExchange ex) {
        try { return ex.json(); } catch (Exception e) { return new JSONObject(); }
    }

    /** A refusal of the pages' shape: the status, JSON with its charset, {"success": false, "error": text}, nothing else. */
    static boolean refused(FakeExchange ex, int status, String text) {
        JSONObject j = json(ex);
        String type = ex.responseHeaders.getFirst("Content-Type");
        return ex.status == status && "application/json; charset=utf-8".equalsIgnoreCase(type) && j.length() == 2
                && !j.optBoolean("success", true) && text.equals(j.optString("error"));
    }

    /** A refusal with the steps as its output: the output, or null when the refusal is not that one. */
    static String refusedWithOutput(FakeExchange ex, int status, String text) {
        JSONObject j = json(ex);
        String type = ex.responseHeaders.getFirst("Content-Type");
        boolean shape = ex.status == status && "application/json; charset=utf-8".equalsIgnoreCase(type) && j.length() == 3
                && !j.optBoolean("success", true) && text.equals(j.optString("error")) && j.opt("output") instanceof String;
        return shape ? j.getString("output") : null;
    }

    static String tr(String key) { return I18n.tr(key); }

    static String tr(String key, Map<String, Object> values) { return I18n.tr(key, values); }

    static List<String> audit(String action) throws Exception {
        return FakeExchange.audit(action);
    }

    static String lastAudit(String action) throws Exception {
        List<String> all = audit(action);
        return all.isEmpty() ? "" : all.getLast();
    }

    /** One statement on this run's own database (its folder's): a trigger that refuses a write. */
    static void sql(String statement) throws Exception {
        try (java.sql.Statement st = Main.dbManager.get_connection().createStatement()) {
            st.executeUpdate(statement);
        }
    }

    static JSONObject cfgDb() {
        return Main.dbManager.getMysqlSslConfigDb();
    }

    // ---- files ----

    static String sha256(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    /** A folder or a file as it is, never through a link: each entry's owner, group, rights, time and content's hash. */
    static String tree(Path p) throws Exception {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return p + " absent\n";
        List<Path> all;
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
            try (var w = Files.walk(p)) { all = w.sorted().toList(); }
        } else {
            all = List.of(p);
        }
        StringBuilder sb = new StringBuilder();
        for (Path q : all) {
            PosixFileAttributes a = Files.readAttributes(q, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            sb.append(q).append(' ').append(a.owner().getName()).append(':').append(a.group().getName()).append(' ')
                    .append(PosixFilePermissions.toString(a.permissions())).append(' ').append(a.lastModifiedTime()).append(' ');
            if (a.isSymbolicLink()) sb.append("-> ").append(Files.readSymbolicLink(q));
            else if (a.isRegularFile()) sb.append(sha256(Files.readAllBytes(q)));
            sb.append('\n');
        }
        return sb.toString();
    }

    /** What the VM has of MySQL's TLS: never to be changed by this run. Compared, never printed. */
    static String realState() throws Exception {
        StringBuilder sb = new StringBuilder(tree(Path.of(MysqlTlsFiles.MYSQL_SSL_DIR)));
        for (String c : MysqlCrl.CONF_PATHS) sb.append(tree(Path.of(c)));
        for (String m : List.of("/usr/local/etc/mysql/my.cnf", "/etc/mysql/my.cnf", "/etc/my.cnf")) sb.append(tree(Path.of(m)));
        return sb.toString();
    }

    /** The hashes of these files of the TLS folder ("absent" for one not there). */
    static String hashes(String... names) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (String n : names) {
            Path p = ssl.resolve(n);
            sb.append(n).append('=').append(Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) ? sha256(Files.readAllBytes(p)) : "absent").append(' ');
        }
        return sb.toString();
    }

    static final String[] IN_USE = {"ca-key.pem", "ca-cert.pem", "server-key.pem", "server-cert.pem"};

    static String rights(Path p) throws Exception {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
    }

    static String group(Path p) throws Exception {
        return Files.readAttributes(p, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS).group().getName();
    }

    static Path script(String name, String text) throws Exception {
        Path p = base.resolve(name);
        Files.writeString(p, text, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwx------"));
        return p;
    }

    /** openssl itself, for the test's own certificates: true when it answered 0. */
    static boolean openssl(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("/usr/bin/openssl");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        return p.waitFor(120, TimeUnit.SECONDS) && p.exitValue() == 0;
    }

    /** A CA of the test's (ca-key.pem, ca-cert.pem in dir), valid 30 days. */
    static void ca(Path dir, String cn) throws Exception {
        Files.createDirectories(dir);
        if (!openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", dir + "/ca-key.pem", "-out", dir + "/ca-cert.pem",
                "-days", "30", "-subj", "/CN=" + cn))
            throw new IllegalStateException("the test's CA not made");
    }

    /** A certificate signed by the CA in caDir, for the name given (its SAN), with its key: dir/cert.pem, dir/privkey.pem. */
    static void leaf(Path caDir, Path dir, String cn, String san, String serial) throws Exception {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("ext.cnf"), "subjectAltName=DNS:" + san + "\n");
        if (!openssl("req", "-newkey", "rsa:2048", "-nodes", "-keyout", dir + "/privkey.pem", "-out", dir + "/req.pem", "-subj", "/CN=" + cn)
                || !openssl("x509", "-req", "-in", dir + "/req.pem", "-CA", caDir + "/ca-cert.pem", "-CAkey", caDir + "/ca-key.pem",
                        "-set_serial", serial, "-days", "30", "-out", dir + "/cert.pem", "-extfile", dir + "/ext.cnf"))
            throw new IllegalStateException("the test's certificate not made");
    }

    static X509Certificate certOf(String pem) {
        try { return PemTls.certificates(pem).get(0); } catch (Exception e) { return null; }
    }

    static X509Certificate certAt(Path p) {
        try { return certOf(Files.readString(p)); } catch (Exception e) { return null; }
    }

    static boolean fits(X509Certificate c, Path key) {
        try { return c != null && PemTls.keyFits(c, Files.readString(key)); } catch (Exception e) { return false; }
    }

    static String hex(X509Certificate c) {
        return c.getSerialNumber().toString(16).toUpperCase(java.util.Locale.ROOT);
    }

    static Map<String, String> unzip(String base64) {
        Map<String, String> out = new LinkedHashMap<>();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(base64)))) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) out.put(e.getName(), new String(z.readAllBytes(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return Map.of();
        }
        return out;
    }

    static JSONObject savedRow(JSONObject info, String user) {
        JSONArray saved = info.optJSONArray("saved");
        for (int i = 0; saved != null && i < saved.length(); i++)
            if (user.equals(saved.getJSONObject(i).optString("username"))) return saved.getJSONObject(i);
        return null;
    }

    static JSONObject savedSerial(JSONObject info, String serial) {
        JSONArray saved = info.optJSONArray("saved");
        for (int i = 0; saved != null && i < saved.length(); i++)
            if (serial.equals(saved.getJSONObject(i).optString("serial"))) return saved.getJSONObject(i);
        return null;
    }

    /** How many saved certificates of the user are in that state. */
    static int rows(JSONObject info, String user, String state) {
        JSONArray saved = info.optJSONArray("saved");
        int n = 0;
        for (int i = 0; saved != null && i < saved.length(); i++)
            if (user.equals(saved.getJSONObject(i).optString("username")) && state.equals(saved.getJSONObject(i).optString("state"))) n++;
        return n;
    }

    static JSONObject info() throws Exception {
        return json(act("mysql_ssl_client_cert_info"));
    }

    // ---- the run ----

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        PrintStream realOut = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        FakeExchange.auditTable();
        Main.sessionsManager = new WebSessions();
        String sid = (String) Main.sessionsManager.Add_Session(FakeExchange.UA, FakeExchange.IP)[1];
        Main.sessionsManager.setUsername(sid, "Admin");
        String prefix;
        try (var rs = Main.dbManager.get_data_config()) { rs.next(); prefix = rs.getString("panel_sessions_prefix"); }
        System.setOut(realOut);
        FakeExchange.cookie = prefix + "=" + sid;
        csrf = Main.sessionsManager.getCsrfToken(sid);

        base = Files.createTempDirectory("mtls");
        ssl = base.resolve("conf/mysql/ssl");
        Files.createDirectories(ssl);
        // Every seam first: the state of the VM is read with the real places they give back.
        Path realSsl = SystemSeams.mysqlSslDirAt(ssl);
        MysqlTlsActions.Apply realApply = MysqlTlsActions.apply;
        MysqlTlsClientCert.CrlApply realCrl = MysqlTlsClientCert.crlApply;
        java.util.function.Supplier<Path> realConf = MysqlServerCertMove.conf;
        java.util.function.Supplier<String> realTaking = MysqlServerCertMove.taking;
        realOpenssl = MysqlTlsServerCert.openssl;
        MysqlTlsActions.apply = (mode, verify, require) -> {
            applies.add(mode + " " + verify + " " + require);
            return next;
        };
        MysqlTlsClientCert.crlApply = () -> {
            crlCalls.incrementAndGet();
            return crlAnswer;
        };
        Path conf = Files.writeString(base.resolve("panel-ssl.cnf"), "[mysqld]\n");
        MysqlServerCertMove.conf = () -> conf;
        MysqlServerCertMove.taking = () -> {
            takings.incrementAndGet();
            return "taken by the test";
        };
        String before = realState();
        try {
            options();
            selfSigned();
            clientCerts();
            moves();
        } catch (Throwable t) {
            check("the run reached its end (" + t.getClass().getSimpleName() + ": " + t.getMessage() + ")", false);
            t.printStackTrace(OUT);
        } finally {
            MysqlTlsActions.apply = realApply;
            MysqlTlsClientCert.crlApply = realCrl;
            MysqlServerCertMove.conf = realConf;
            MysqlServerCertMove.taking = realTaking;
            MysqlTlsServerCert.openssl = realOpenssl;
            SystemSeams.mysqlSslDirAt(realSsl);
            check("the VM's MySQL TLS folder and its configuration as they were", before.equals(realState()));
            try (var walk = Files.walk(base)) {
                for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
        OUT.println(failures == 0 ? "\nALL GREEN" : "\n" + failures + " CHECKS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    // ---- set_mysql_ssl_options, get_mysql_ssl_config ----

    static Map<String, Object> good() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sslMode", "required");
        m.put("verifyServer", 0);
        m.put("requireClient", 0);
        m.put("port", "3306");
        m.put("publicHost", "db.bench.test");
        return m;
    }

    static Map<String, Object> good(Object... kv) {
        Map<String, Object> m = good();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    static void options() throws Exception {
        OUT.println("set_mysql_ssl_options:");
        FakeExchange ex = act("set_mysql_ssl_options", good());
        check("the settings as the page sends them: saved", ex.status == 200 && json(ex).optBoolean("success"));
        JSONObject start = cfgDb();
        int audits = audit("MYSQL_TLS_OPTIONS_SET").size();
        applies.clear();
        Object[][] bad = {
            {"modeBad", "sslMode", "REQUIRED"}, {"modeBad", "sslMode", 1}, {"modeBad", "sslMode", null}, {"modeBad", "sslMode", "required "},
            {"verifyBad", "verifyServer", "1"}, {"verifyBad", "verifyServer", 2}, {"verifyBad", "verifyServer", true}, {"verifyBad", "verifyServer", null},
            {"requireBad", "requireClient", "0"}, {"requireBad", "requireClient", -1}, {"requireBad", "requireClient", 0.5},
            {"portBad", "port", "03306"}, {"portBad", "port", "65536"}, {"portBad", "port", 3306}, {"portBad", "port", " 3306"}, {"portBad", "port", ""},
            {"hostBad", "publicHost", " db.bench.test"}, {"hostBad", "publicHost", "db bench"}, {"hostBad", "publicHost", 5}, {"hostBad", "publicHost", null},
        };
        for (Object[] b : bad) {
            ex = act("set_mysql_ssl_options", good(b[1], b[2]));
            check("  " + b[1] + " " + (b[2] == null ? "missing" : JSONObject.valueToString(b[2])) + ": refused (400), said, nothing saved",
                    refused(ex, 400, tr("server.mysqlSsl." + b[0])) && cfgDb().similar(start));
        }
        check("  none of them put in use or in the audit log", applies.isEmpty() && audit("MYSQL_TLS_OPTIONS_SET").size() == audits);

        ex = act("set_mysql_ssl_options", good("port", "3307"));
        check("a new port: saved, said as saved, nothing put in use", ex.status == 200 && json(ex).keySet().equals(Set.of("success", "message"))
                && json(ex).optString("message").equals(tr("server.mysqlSsl.saved")) && applies.isEmpty() && cfgDb().optString("port").equals("3307"));
        check("  in the audit log, nothing to restart", lastAudit("MYSQL_TLS_OPTIONS_SET").contains("port=3307 publicHost=db.bench.test nothing to restart"));

        ex = act("set_mysql_ssl_options", good("sslMode", "optional", "port", "3307"));
        check("the mode changed: put in use once, said as reconfigured", ex.status == 200
                && json(ex).optString("message").equals(tr("server.mysqlSsl.reconfigured")) && applies.equals(List.of("optional 0 0")));
        check("  in the audit log, restarted", lastAudit("MYSQL_TLS_OPTIONS_SET").contains("mode=optional")
                && lastAudit("MYSQL_TLS_OPTIONS_SET").contains("restarted=yes usersLeft=0"));

        applies.clear();
        next = new MysqlTlsActions.Applied(false, 0);
        ex = act("set_mysql_ssl_options", good("port", "3307"));
        check("MySQL not restarting: 500, said, the settings saved", refused(ex, 500, tr("server.mysqlSsl.savedNoRestart"))
                && cfgDb().optString("sslMode").equals("required") && applies.equals(List.of("required 0 0")));
        check("  in the audit log, not restarted", lastAudit("MYSQL_TLS_OPTIONS_SET").contains("restarted=no"));

        applies.clear();
        next = new MysqlTlsActions.Applied(true, 2);
        ex = act("set_mysql_ssl_options", good("requireClient", 1));
        check("users left as they were: said, with how many", ex.status == 200 && json(ex).optString("message").equals(
                tr("server.mysqlSsl.reconfigured") + " " + tr("server.mysqlSsl.usersLeft", Map.of("n", 2))) && applies.equals(List.of("required 0 1")));
        check("  in the audit log, with how many", lastAudit("MYSQL_TLS_OPTIONS_SET").contains("usersLeft=2"));

        applies.clear();
        next = new MysqlTlsActions.Applied(true, -1);
        ex = act("set_mysql_ssl_options", good("verifyServer", 1));
        check("the users not reached: said", ex.status == 200 && json(ex).optString("message").equals(
                tr("server.mysqlSsl.reconfigured") + " " + tr("server.mysqlSsl.usersNotReached")) && applies.equals(List.of("required 1 0"))
                && cfgDb().optInt("verifyServer") == 1);

        // The verification of MySQL's certificate is the clients' (the panel's, Debezium's): MySQL reads it from no file.
        applies.clear();
        ex = act("set_mysql_ssl_options", good("verifyServer", 0));
        check("only the verification changed: saved, said as saved, nothing put in use", ex.status == 200
                && json(ex).optString("message").equals(tr("server.mysqlSsl.saved")) && applies.isEmpty() && cfgDb().optInt("verifyServer") == 0);

        applies.clear();
        next = new MysqlTlsActions.Applied(true, 0);
        ex = act("set_mysql_ssl_options", good("publicHost", ""));
        check("no address: saved as none, \"-\" in the audit log", ex.status == 200 && cfgDb().optString("publicHost").isEmpty()
                && lastAudit("MYSQL_TLS_OPTIONS_SET").contains("publicHost=-") && applies.isEmpty());
        ex = act("set_mysql_ssl_options", good());
        check("  the address back, for the certificates made next", ex.status == 200 && cfgDb().optString("publicHost").equals("db.bench.test"));
        applies.clear();

        ex = act("get_mysql_ssl_config");
        JSONObject j = json(ex);
        check("get_mysql_ssl_config, no certificates yet: their expiry empty, their paths the folder's", ex.status == 200
                && j.optString("caExpiry").isEmpty() && j.optString("serverExpiry").isEmpty()
                && j.optString("caCertPath").equals(ssl + "/ca-cert.pem") && j.optString("sslMode").equals("required"));
    }

    // ---- the self-signed set ----

    static final String[] SELF_STEPS = {"caKey", "caCert", "serverKey", "serverRequest", "serverCert"};

    static void selfSigned() throws Exception {
        OUT.println("mysql_ssl_generate_selfsigned:");
        int made = audit("MYSQL_TLS_SELFSIGNED_MADE").size();
        FakeExchange ex = act("mysql_ssl_generate_selfsigned");
        JSONObject j = json(ex);
        check("made with openssl and put in use: 200, said as reconfigured", ex.status == 200 && j.optBoolean("success")
                && j.optString("message").equals(tr("server.mysqlSsl.reconfigured")) && applies.equals(List.of("required 0 0")));
        X509Certificate ca = certAt(ssl.resolve("ca-cert.pem")), server = certAt(ssl.resolve("server-cert.pem"));
        check("  the server's certificate signed by the CA, for this machine and the address",
                ca != null && server != null && MysqlTlsActions.signedBy(server, ssl.resolve("ca-cert.pem"))
                        && PemTls.names(server).containsAll(List.of("localhost", "db.bench.test")));
        check("  each key its certificate's", fits(server, ssl.resolve("server-key.pem")) && fits(ca, ssl.resolve("ca-key.pem")));
        String log = j.optString("log");
        boolean steps = true;
        for (String s : SELF_STEPS) steps &= log.contains(tr("server.mysqlSsl.log.stepDone", Map.of("step", tr("server.mysqlSsl.step." + s))));
        check("  each step said in the panel's words, no folder's path", steps && !log.contains(base.toString()));
        check("  no folder of a new set left", !Files.exists(ssl.resolve(MysqlTlsServerCert.NEW), LinkOption.NOFOLLOW_LINKS));
        check("  the type saved", cfgDb().optString("certType").equals("selfsigned"));
        check("  in the audit log, restarted", audit("MYSQL_TLS_SELFSIGNED_MADE").size() == made + 1
                && lastAudit("MYSQL_TLS_SELFSIGNED_MADE").contains("restarted=yes usersLeft=0"));
        check("  the CA's key root's alone, the server's key mysqld's group's", rights(ssl.resolve("ca-key.pem")).equals("rw-------")
                && rights(ssl.resolve("server-key.pem")).equals("rw-r-----") && group(ssl.resolve("server-key.pem")).equals("mysql"));

        ex = act("get_mysql_ssl_config");
        String expected = java.time.format.DateTimeFormatter.ISO_LOCAL_DATE.withZone(java.time.ZoneOffset.UTC).format(ca.getNotAfter().toInstant());
        check("get_mysql_ssl_config: the CA's expiry, the day in UTC as yyyy-MM-dd (the page writes it in the panel's language)",
                json(ex).optString("caExpiry").equals(expected) && json(ex).optString("serverExpiry").matches("20[0-9]{2}-[01][0-9]-[0-3][0-9]"));
        String caPem = json(ex).optString("caPem");
        check("  the CA's certificate, for the clients from outside: the CA in use, one certificate, no key", ca != null
                && ca.equals(certOf(caPem)) && caPem.split("-----BEGIN ", -1).length == 2 && !caPem.contains("PRIVATE"));
        Path mixed = Files.writeString(base.resolve("mixed.pem"), "a note\n" + Files.readString(ssl.resolve("ca-cert.pem"))
                + Files.readString(ssl.resolve("ca-key.pem")));
        Path link = Files.createSymbolicLink(base.resolve("link.pem"), ssl.resolve("ca-cert.pem"));
        check("  a CA's file with a text before it and its key after it: the certificate alone; a link, a key, nothing: none",
                MysqlTlsActions.caPem(mixed).equals(caPem) && MysqlTlsActions.caPem(link).isEmpty()
                        && MysqlTlsActions.caPem(ssl.resolve("ca-key.pem")).isEmpty() && MysqlTlsActions.caPem(base.resolve("none.pem")).isEmpty());
        Files.delete(mixed);
        Files.delete(link);

        // A step failing: the server's key.
        String inUse = hashes(IN_USE);
        applies.clear();
        int notMade = audit("MYSQL_TLS_SELFSIGNED_NOT_MADE").size();
        MysqlTlsServerCert.openssl = script("openssl-no-server-key.sh", """
                #!/bin/sh
                case "$*" in
                  genrsa*server-key.pem*) exit 3 ;;
                esac
                exec /usr/bin/openssl "$@"
                """).toString();
        ex = act("mysql_ssl_generate_selfsigned");
        MysqlTlsServerCert.openssl = realOpenssl;
        String out = refusedWithOutput(ex, 500, tr("server.mysqlSsl.genFailed"));
        check("a step failing: 500, said, the steps as its output", out != null
                && out.contains(tr("server.mysqlSsl.log.stepDone", Map.of("step", tr("server.mysqlSsl.step.caCert"))))
                && out.contains(tr("server.mysqlSsl.log.stepFailed", Map.of("step", tr("server.mysqlSsl.step.serverKey"), "code", 3)))
                && !out.contains(base.toString()));
        check("  the set in use left whole, nothing put in use, no folder left", hashes(IN_USE).equals(inUse) && applies.isEmpty()
                && !Files.exists(ssl.resolve(MysqlTlsServerCert.NEW), LinkOption.NOFOLLOW_LINKS));
        check("  in the audit log", audit("MYSQL_TLS_SELFSIGNED_NOT_MADE").size() == notMade + 1);

        // MySQL not restarting with a new set.
        next = new MysqlTlsActions.Applied(false, 0);
        ex = act("mysql_ssl_generate_selfsigned");
        next = new MysqlTlsActions.Applied(true, 0);
        check("MySQL not restarting with the new set: 500, said", refused(ex, 500, tr("server.mysqlSsl.certNoRestart"))
                && !hashes(IN_USE).equals(inUse));
        check("  in the audit log, not restarted", lastAudit("MYSQL_TLS_SELFSIGNED_MADE").contains("restarted=no"));
        applies.clear();

        // The diagnostics of this set.
        Path debezium = ssl.resolve("clients/debezium/debezium-cert.pem");
        Files.createDirectories(debezium.getParent());
        Files.writeString(debezium, "not a certificate\n");
        ex = act("mysql_ssl_diagnostics");
        check("diagnostics on a server without Kafka: the CA and the server's certificate, Debezium's not named",
                ex.status == 200 && json(ex).getJSONObject("diagnostics").getJSONArray("items").length() == 2 && !ex.text().toLowerCase().contains("debezium"));
        org.daemoxcp.web.Main.dbManager.setServiceInstalled("kafka", true);
        ex = act("mysql_ssl_diagnostics");
        JSONArray items = json(ex).optJSONObject("diagnostics") == null ? new JSONArray()
                : json(ex).getJSONObject("diagnostics").getJSONArray("items");
        check("  with it: the CA and the server's certificate valid, signed by the CA", ex.status == 200 && items.length() == 3
                && items.getJSONObject(0).optBoolean("ok") && items.getJSONObject(1).optBoolean("ok")
                && items.getJSONObject(1).optBoolean("signedByCurrentCa"));
        check("  no row for the panel's client certificate of before (19/12/2026: there is none)", items.length() == 3
                && !items.toString().contains("/client/client-cert.pem"));
        check("  Debezium's not readable: said, without an exception's text", items.length() == 3 && items.getJSONObject(2).optBoolean("exists")
                && !items.getJSONObject(2).optBoolean("ok") && items.getJSONObject(2).optString("detail").equals(tr("server.mysqlSsl.cert.unreadable"))
                && !ex.text().contains("Exception"));
        org.daemoxcp.web.Main.dbManager.setServiceInstalled("kafka", false);
        Files.delete(debezium);
        Files.delete(debezium.getParent());
        Files.delete(debezium.getParent().getParent());

        // Why MySQL's TLS status was not read, as the Home and the diagnostics show it (rule r19): MySQL's error code,
        // or the exception's kind alone, never its text (sockets, paths, hosts).
        java.lang.reflect.Method kind = org.daemoxcp.web.system.MysqlTlsStatus.class.getDeclaredMethod("kind", Exception.class);
        kind.setAccessible(true);
        String secret = "/var/db/mysql/mysql.sock on db.secret.test";
        Object coded = kind.invoke(null, new java.sql.SQLException(secret, "28000", 1045));
        Object uncoded = kind.invoke(null, new java.sql.SQLException(secret));
        Object other = kind.invoke(null, new java.io.IOException(secret));
        check("the status not read: MySQL's code, else the exception's kind, never its text (" + coded + "; " + uncoded + "; " + other + ")",
                tr("server.tls.mysqlError", Map.of("code", 1045)).equals(coded) && "SQLException".equals(uncoded) && "IOException".equals(other));
    }

    // ---- client certificates ----

    /** One of the panel's accounts, as MysqlAccountCert keeps it: its folder in accounts/. */
    static void account(String user) throws Exception {
        Files.createDirectories(ssl.resolve(org.daemoxcp.web.system.MysqlAccountCert.FOLDER).resolve(user));
    }

    static String madeFor(String user) throws Exception {
        account(user);
        FakeExchange ex = act("mysql_ssl_generate_client_cert", "username", user);
        return ex.status == 200 ? unzip(json(ex).optString("zip")).get("client-cert.pem") : null;
    }

    /** The files OpenSSL's database folder holds while a certificate for outside is made. */
    static List<String> madeAside() throws Exception {
        Path db = ssl.resolve("crl");
        if (!Files.isDirectory(db)) return List.of();
        try (var ls = Files.list(db)) {
            return ls.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("outside-")).toList();
        }
    }

    static void clientCerts() throws Exception {
        OUT.println("client certificates:");
        int made = audit("MYSQL_CLIENT_CERT_MADE").size(), notMade = audit("MYSQL_CLIENT_CERT_NOT_MADE").size();
        account("ivan");
        Object[] badUsers = {"", "a b", 7, "x".repeat(65), "ivan\n", "élan", " ivan", "IVAN", "nobody", "../ivan", null};
        for (Object u : badUsers)
            check("  the user " + (u == null ? "missing" : JSONObject.valueToString(u)) + ": refused (400), said",
                    refused(act("mysql_ssl_generate_client_cert", "username", u), 400, tr("server.mysqlSsl.client.notAccount")));
        check("  none of them made or in the audit log, nothing saved", audit("MYSQL_CLIENT_CERT_MADE").size() == made
                && audit("MYSQL_CLIENT_CERT_NOT_MADE").size() == notMade && !Files.exists(ssl.resolve("clients"), LinkOption.NOFOLLOW_LINKS)
                && info().optJSONArray("saved") != null && info().getJSONArray("saved").isEmpty());
        check("info: the panel's accounts offered, nothing else", info().optJSONArray("accounts") != null
                && info().getJSONArray("accounts").toList().equals(List.of("ivan")));

        account("alice");
        FakeExchange ex = act("mysql_ssl_generate_client_cert", "username", "alice");
        JSONObject j = json(ex);
        Map<String, String> zip = unzip(j.optString("zip"));
        X509Certificate alice = certOf(zip.getOrDefault("client-cert.pem", ""));
        check("made: 200, its ZIP with the certificate signed by the CA, its key and the CA", ex.status == 200
                && zip.keySet().equals(Set.of("client-cert.pem", "client-key.pem", "ca-cert.pem")) && alice != null
                && MysqlTlsActions.signedBy(alice, ssl.resolve("ca-cert.pem")) && PemTls.keyFits(alice, zip.get("client-key.pem"))
                && zip.get("ca-cert.pem").equals(Files.readString(ssl.resolve("ca-cert.pem"))));
        // As OpenSSL writes /CN=alice/OU=account/O=Panel/C=IT (RFC 2253 lists the last first).
        check("  named after the account, as its own certificate is (MySQL takes it as the account's)", alice != null
                && alice.getSubjectX500Principal().equals(new javax.security.auth.x500.X500Principal("C=IT,O=Panel,OU=account,CN=alice")));
        long days = alice == null ? 0 : java.time.Duration.between(alice.getNotBefore().toInstant(), alice.getNotAfter().toInstant()).toDays();
        check("  two years (" + days + " days), ECDSA P-256, a client's alone", days == org.daemoxcp.web.system.MysqlAccountCert.OUTSIDE_DAYS
                && alice.getPublicKey().getAlgorithm().equals("EC") && alice.getBasicConstraints() == -1
                && alice.getExtendedKeyUsage() != null && alice.getExtendedKeyUsage().equals(List.of("1.3.6.1.5.5.7.3.2")));
        check("  the ZIP's name the account's", j.optString("filename").equals("alice-mysql-client-certificate.zip"));
        check("  its key in no file: nothing in clients/, nothing left in OpenSSL's folder, the account's folder untouched",
                !Files.exists(ssl.resolve("clients"), LinkOption.NOFOLLOW_LINKS) && madeAside().isEmpty()
                && Files.list(ssl.resolve("accounts/alice")).count() == 0);
        check("  kept in the database without its key: no warning", !j.has("warning") && keyless("alice"));
        check("  in the audit log with its serial", alice != null && lastAudit("MYSQL_CLIENT_CERT_MADE").startsWith("Admin|")
                && lastAudit("MYSQL_CLIENT_CERT_MADE").contains("|user=alice serial=" + hex(alice) + "|"));
        check("  the key not in the audit log", alice != null && !String.join("\n", audit("MYSQL_CLIENT_CERT_MADE")).contains("PRIVATE KEY"));
        Map<String, String> again = unzip(json(act("mysql_ssl_generate_client_cert", "username", "alice")).optString("zip"));
        check("  made again: a new key and a new serial, the first one still valid", !again.isEmpty()
                && !again.get("client-key.pem").equals(zip.get("client-key.pem"))
                && !hex(certOf(again.get("client-cert.pem"))).equals(hex(alice)) && !MysqlCrl.revoked().contains(hex(alice)));
        // Its days left in the list, for the page's warning 60 days before its end (MYSQL-ACCOUNT-CERTS.md stage 5).
        JSONObject aliceRow = alice == null ? null : savedSerial(info(), hex(alice));
        check("  listed valid with its days left (" + (aliceRow == null ? "none" : aliceRow.opt("daysLeft")) + ")", aliceRow != null
                && "valid".equals(aliceRow.optString("state")) && aliceRow.optLong("daysLeft", -1) >= org.daemoxcp.web.system.MysqlAccountCert.OUTSIDE_DAYS - 2
                && aliceRow.optLong("daysLeft", -1) <= org.daemoxcp.web.system.MysqlAccountCert.OUTSIDE_DAYS);
        String alicePem = again.get("client-cert.pem");
        X509Certificate second = certOf(alicePem);
        check("  days left: whole days, 0 once ended, none for what cannot be read", second != null
                && MysqlTlsClientCert.daysLeft(alicePem, second.getNotAfter().toInstant().minus(java.time.Duration.ofHours(61 * 24 - 1))) == 60
                && MysqlTlsClientCert.daysLeft(alicePem, second.getNotAfter().toInstant().minus(java.time.Duration.ofHours(59 * 24 + 1))) == 59
                && MysqlTlsClientCert.daysLeft(alicePem, second.getNotAfter().toInstant().plusSeconds(86400)) == 0
                && MysqlTlsClientCert.daysLeft("not a certificate", java.time.Instant.now()) == null && MysqlTlsClientCert.ENDING_DAYS == 60);

        // The accounts made by hand bound to their own certificate (MYSQL-ACCOUNT-CERTS.md 3.1, stage 5): a bound one gets
        // more certificates for outside from the same form. Binding itself, on the real MySQL, is MysqlAccountsTest's.
        check("a bound account made by hand: among those a certificate for outside can be made for", Main.dbManager.bindAccount("handy", "{}")
                && info().getJSONArray("accounts").toList().contains("handy") && !Main.dbManager.bindAccount("handy", "{}"));
        Map<String, String> handyZip = unzip(json(act("mysql_ssl_generate_client_cert", "username", "handy")).optString("zip"));
        X509Certificate handy = certOf(handyZip.get("client-cert.pem"));
        check("  one made for it: the account's subject, its key in the ZIP only, no folder of the panel's", handy != null
                && handy.getSubjectX500Principal().getName().equals("C=IT,O=Panel,OU=account,CN=handy") && handyZip.containsKey("client-key.pem")
                && !Files.exists(ssl.resolve(org.daemoxcp.web.system.MysqlAccountCert.FOLDER).resolve("handy"), LinkOption.NOFOLLOW_LINKS)
                && savedSerial(info(), hex(handy)) != null && keyless("handy"));
        check("  no longer bound: refused as not an account", Main.dbManager.unbindAccount("handy")
                && refused(act("mysql_ssl_generate_client_cert", "username", "handy"), 400, tr("server.mysqlSsl.client.notAccount"))
                && !info().getJSONArray("accounts").toList().contains("handy"));
        MysqlHandAccounts.Opener keepOpener = MysqlHandAccounts.opener;
        MysqlHandAccounts.opener = () -> { throw new java.sql.SQLException("planted: no MySQL"); };
        try {
            check("the accounts made by hand, MySQL not answering: 503 in words of its own, never an empty list",
                    refused(act("mysql_hand_accounts"), 503, tr("server.mysqlSsl.hand.unread")));
            check("  binding: a name the panel cannot write or not a name refused (400) before MySQL is asked; MySQL not answering: 500,"
                    + " in the audit log", refused(act("mysql_bind_account", "username", "a b"), 400, tr("server.mysqlSsl.hand.refused.name"))
                    && refused(act("mysql_bind_account", "username", 5), 400, tr("server.mysqlSsl.hand.refused.name"))
                    && refused(act("mysql_bind_account", "username", "handy"), 500, tr("server.mysqlSsl.hand.bindFailed"))
                    && lastAudit("MYSQL_ACCOUNT_NOT_BOUND").contains("|user=handy|"));
            check("  giving back: the same", refused(act("mysql_unbind_account", "username", "a b"), 400, tr("server.mysqlSsl.hand.refused.name"))
                    && refused(act("mysql_unbind_account"), 400, tr("server.mysqlSsl.hand.refused.name"))
                    && refused(act("mysql_unbind_account", "username", "handy"), 500, tr("server.mysqlSsl.hand.unbindFailed"))
                    && lastAudit("MYSQL_ACCOUNT_NOT_UNBOUND").contains("|user=handy|"));
        } finally {
            MysqlHandAccounts.opener = keepOpener;
        }
        // What the actions do with the bind and the way back (MysqlBoundAccounts, on a real MySQL in MysqlAccountsTest): the
        // certificate given once in the ZIP, the audit log, the refusals in words, the lock of the CA's writers held.
        MysqlHandAccounts.Binder keepBinder = MysqlHandAccounts.binder;
        MysqlHandAccounts.Unbinder keepUnbinder = MysqlHandAccounts.unbinder;
        MysqlHandAccounts.Switch keepSwitch = MysqlHandAccounts.clientSwitch;
        List<String> seen = new ArrayList<>();
        try {
            MysqlHandAccounts.opener = () -> null;   // no MySQL: the bind below is this test's
            MysqlHandAccounts.binder = (c, u) -> {
                seen.add("bind " + u + " " + Thread.holdsLock(MysqlTlsServerCert.WRITING));
                return org.daemoxcp.web.system.MysqlAccountCert.outside(u, true);
            };
            FakeExchange bound = act("mysql_bind_account", "username", "handy");
            JSONObject bj = json(bound);
            Map<String, String> bz = unzip(bj.optString("zip"));
            X509Certificate bc = certOf(bz.get("client-cert.pem"));
            check("bound: 200, the certificate made for it given once in the ZIP with its key, under its name, said",
                    bound.status == 200 && bj.optBoolean("success") && bc != null && bz.containsKey("client-key.pem")
                            && bc.getSubjectX500Principal().getName().equals("C=IT,O=Panel,OU=account,CN=handy")
                            && "handy-mysql-client-certificate.zip".equals(bj.optString("filename")) && hex(bc).equals(bj.optString("serial"))
                            && tr("server.mysqlSsl.hand.bound", Map.of("user", "handy")).equals(bj.optString("message")));
            check("  in the audit log with its serial; bound while the CA's writers wait (" + seen + ")",
                    lastAudit("MYSQL_ACCOUNT_BOUND").contains("|user=handy serial=" + hex(bc) + "|") && seen.equals(List.of("bind handy true")));
            int[] codes = new int[3];
            String[] words = new String[3];
            int i = 0;
            for (Exception e : List.of(new org.daemoxcp.web.system.MysqlBoundAccounts.Refused("connector"),
                    new org.daemoxcp.web.system.MysqlBoundAccounts.Refused("name"), new IllegalStateException("planted: no CA"))) {
                MysqlHandAccounts.binder = (c, u) -> { throw e; };
                FakeExchange r = act("mysql_bind_account", "username", "handy");
                codes[i] = r.status;
                words[i++] = json(r).optString("error");
            }
            check("  refused: why in words, 409 (a connector), 400 (a name), the CA not the panel's 409 (" + java.util.Arrays.toString(codes) + ")",
                    codes[0] == 409 && words[0].equals(MysqlHandAccounts.refusal("connector")) && codes[1] == 400
                            && words[1].equals(MysqlHandAccounts.refusal("name")) && codes[2] == 409 && words[2].equals(tr("server.mysqlSsl.client.noCaKey")));
            MysqlHandAccounts.unbinder = (c, u, client) -> {
                seen.add("unbind " + u + " " + client + " " + Thread.holdsLock(MysqlTlsServerCert.WRITING));
                return u + " unbound: 2 host(s)";
            };
            MysqlHandAccounts.clientSwitch = () -> true;
            FakeExchange back = act("mysql_unbind_account", "username", "handy");
            MysqlHandAccounts.clientSwitch = () -> false;
            FakeExchange back2 = act("mysql_unbind_account", "username", "handy");
            check("given back: 200, said, in the audit log; the switch passed as it is, the CA's writers waiting (" + seen + ")",
                    back.status == 200 && back2.status == 200 && tr("server.mysqlSsl.hand.unbound", Map.of("user", "handy")).equals(json(back).optString("message"))
                            && lastAudit("MYSQL_ACCOUNT_UNBOUND").contains("|user=handy (handy unbound: 2 host(s))|")
                            && seen.subList(1, seen.size()).equals(List.of("unbind handy true true", "unbind handy false true")));
            MysqlHandAccounts.unbinder = (c, u, client) -> { throw new org.daemoxcp.web.system.MysqlBoundAccounts.Refused("notBound"); };
            FakeExchange notBound = act("mysql_unbind_account", "username", "handy");
            check("  not bound: 409, said", refused(notBound, 409, MysqlHandAccounts.refusal("notBound")));
        } finally {
            MysqlHandAccounts.opener = keepOpener;
            MysqlHandAccounts.binder = keepBinder;
            MysqlHandAccounts.unbinder = keepUnbinder;
            MysqlHandAccounts.clientSwitch = keepSwitch;
        }
        java.util.Set<String> said = new java.util.HashSet<>();
        for (String r : List.of("name", "panel", "already", "none", "host", "connector", "outside", "notBound")) said.add(MysqlHandAccounts.refusal(r));
        check("every reason for a refusal in words of its own, none a key left untranslated", said.size() == 8
                && said.stream().noneMatch(x -> x.startsWith("server.")) && MysqlHandAccounts.refusal("ca").equals(tr("server.mysqlSsl.client.noCaKey")));

        // The database not keeping it (a trigger on this run's own table): made and given, and said, never listed.
        account("hana");
        sql("CREATE TRIGGER mtat_no_client BEFORE INSERT ON mysql_client_certs BEGIN SELECT RAISE(ABORT, 'mtat refused'); END");
        FakeExchange unkept;
        try {
            unkept = act("mysql_ssl_generate_client_cert", "username", "hana");
        } finally {
            sql("DROP TRIGGER IF EXISTS mtat_no_client");
        }
        check("not kept in the database: 200 with its ZIP, the warning said, not listed, in the audit log as not kept", unkept.status == 200
                && unzip(json(unkept).optString("zip")).containsKey("client-cert.pem")
                && json(unkept).optString("warning").equals(tr("server.mysqlSsl.client.notSaved")) && savedRow(info(), "hana") == null
                && lastAudit("MYSQL_CLIENT_CERT_MADE").contains("|user=hana serial=") && lastAudit("MYSQL_CLIENT_CERT_MADE").contains(" not kept in the database|"));

        // A step failing: OpenSSL cannot write the key (a folder in its place).
        account("bob");
        Path blocker = ssl.resolve("crl").resolve("outside-key.new");
        Files.createDirectories(blocker);
        ex = act("mysql_ssl_generate_client_cert", "username", "bob");
        check("a step failing: 500, said, no path nor exception in the answer", refused(ex, 500, tr("server.mysqlSsl.clientGenFailed"))
                && !ex.text().contains(base.toString()) && !ex.text().contains("Exception"));
        check("  nothing kept, nothing left aside, in the audit log", madeAside().isEmpty() && savedRow(info(), "bob") == null
                && lastAudit("MYSQL_CLIENT_CERT_NOT_MADE").contains("user=bob"));
        Files.deleteIfExists(blocker);

        // An account named as Debezium: its subject the account's (OU=account), never Debezium's own.
        account("debezium");
        X509Certificate namesake = certOf(String.valueOf(madeFor("debezium")));
        check("an account named debezium: made, its subject the account's, not Debezium's", namesake != null
                && namesake.getSubjectX500Principal().equals(new javax.security.auth.x500.X500Principal("C=IT,O=Panel,OU=account,CN=debezium"))
                && !Files.exists(ssl.resolve("clients"), LinkOption.NOFOLLOW_LINKS));

        JSONObject info = info();
        JSONObject row = alice == null ? null : savedSerial(info, hex(alice));
        check("info: alice's listed, valid, with its serial, no folder nor path", row != null && row.optString("state").equals("valid")
                && "alice".equals(row.optString("username")) && !row.has("dir") && !row.has("certPath"));
        check("  nothing of the panel's own certificate, its rights or certificates marked exposed (gone 19/12/2026)",
                !info.has("certInfo") && !info.has("perms") && !info.has("exposed"));
        check("  revocation offered (the panel's own CA), the database read", info.optBoolean("canRevoke") && !info.has("savedUnread"));

        // «Download latest certificate» gave a kept key again: gone with the keys (19/12/2026).
        check("the download of before: no longer an action (400)", refused(act("mysql_ssl_client_cert_download"), 400, tr("server.common.unknownRequest")));
        // The rights of the panel's bundle (client/) and their button went with it (19/12/2026).
        ex = act("mysql_ssl_fix_client_cert_perms");
        check("the rights' button of before: no longer an action (400), nothing made", refused(ex, 400, tr("server.common.unknownRequest"))
                && !Files.exists(ssl.resolve("client"), LinkOption.NOFOLLOW_LINKS));

        revocation(alice);
    }

    /** Every saved row of the user without a key nor a path to one. */
    static boolean keyless(String user) throws Exception {
        try (var ps = Main.dbManager.get_connection().prepareStatement(
                "SELECT COUNT(*), SUM(key_pem = '' AND key_path = '' AND cert_dir = '' AND cert_path = '') FROM mysql_client_certs WHERE username = ?")) {
            ps.setString(1, user);
            try (var rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0 && rs.getInt(1) == rs.getInt(2);
            }
        }
    }

    static void revocation(X509Certificate alice) throws Exception {
        OUT.println("revocation:");
        // A serial alone (the certificates marked exposed, until 19/12/2026) is no longer a way to revoke.
        Object[][] badIds = {{"certId", 5}, {"certId", "05"}, {"certId", "0"}, {"certId", "1 "}, {"exposedSerial", "AB"},
            {"exposedSerial", 10}, {}, {"certId", "05", "exposedSerial", "AB"}};
        for (Object[] b : badIds)
            check("  " + new JSONObject(b.length == 0 ? Map.of() : b.length == 2 ? Map.of(b[0], b[1]) : Map.of(b[0], b[1], b[2], b[3]))
                    + ": refused (400), said", refused(act("mysql_ssl_revoke_client_cert", b), 400, tr("server.mysqlSsl.revoke.badId")));
        check("an unknown certificate: 404", refused(act("mysql_ssl_revoke_client_cert", "certId", "99999"), 404, tr("server.mysqlSsl.revoke.notFound")));
        // alice has two: the first one, by its serial.
        String aliceId = String.valueOf(savedSerial(info(), hex(alice)).getInt("id"));
        String serial = hex(alice);

        // Debezium's certificate sharing alice's serial (serials repeated before 30/11/2026).
        Path own = ssl.resolve("clients/debezium/debezium-cert.pem");
        Files.createDirectories(own.getParent());
        Path twin = base.resolve("twin");
        Files.createDirectories(twin);
        Files.copy(ssl.resolve("ca-cert.pem"), twin.resolve("ca-cert.pem"));
        Files.copy(ssl.resolve("ca-key.pem"), twin.resolve("ca-key.pem"));
        leaf(twin, twin.resolve("leaf"), "debezium", "localhost", "0x" + serial);
        Files.copy(twin.resolve("leaf/cert.pem"), own, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        FakeExchange ex = act("mysql_ssl_revoke_client_cert", "certId", aliceId);
        check("a serial Debezium's certificate has too: 409, said, nothing revoked", refused(ex, 409,
                tr("server.mysqlSsl.revoke.shared", Map.of("whose", tr("server.mysqlSsl.revoke.debeziumCert")))) && !MysqlCrl.revoked().contains(serial));
        Files.delete(own);
        Files.delete(own.getParent());

        crlCalls.set(0);
        crlAnswer = null;
        ex = act("mysql_ssl_revoke_client_cert", "certId", aliceId);
        JSONObject j = json(ex);
        check("revoked: 200, said, its serial", ex.status == 200 && j.optString("message").equals(tr("server.mysqlSsl.revoke.done", Map.of("subject", "alice")))
                && j.optString("serial").equals(serial) && j.optJSONArray("alsoRevoked") != null && j.getJSONArray("alsoRevoked").isEmpty());
        check("  in the panel's CRL, and the CRL handed to MySQL", MysqlCrl.revoked().contains(serial) && crlCalls.get() == 1
                && Files.isRegularFile(ssl.resolve("ca-crl.pem"), LinkOption.NOFOLLOW_LINKS));
        check("  in the audit log", lastAudit("MYSQL_CERT_REVOKED").contains("serial " + serial) && !lastAudit("MYSQL_CERT_REVOKED").contains("not yet"));
        check("  listed as revoked, her second one still valid", savedSerial(info(), serial).optString("state").equals("revoked")
                && rows(info(), "alice", "valid") == 1);
        check("  a revoked one carries no days left: nothing to warn about", !savedSerial(info(), serial).has("daysLeft"));
        ex = act("mysql_ssl_revoke_client_cert", "certId", aliceId);
        check("revoked again: 200, said already revoked", ex.status == 200
                && json(ex).optString("message").equals(tr("server.mysqlSsl.revoke.already", Map.of("subject", "alice"))) && crlCalls.get() == 1);

        // carol, with eve saved under the same certificate; MySQL not taking the CRL now.
        String carolPem = madeFor("carol");
        X509Certificate carol = certOf(carolPem);
        Main.dbManager.insertClientCert("eve", "", "", "", "", carol.getSubjectX500Principal().getName(), carol.getIssuerX500Principal().getName(),
                carol.getSerialNumber().toString(), "", "", carolPem, "", "");
        crlAnswer = "MySQL not reached";
        ex = act("mysql_ssl_revoke_client_cert", "certId", String.valueOf(savedRow(info(), "carol").getInt("id")));
        crlAnswer = null;
        j = json(ex);
        check("revoked with another saved under its serial: both said", ex.status == 200 && j.optJSONArray("alsoRevoked") != null
                && j.getJSONArray("alsoRevoked").toList().equals(List.of("eve"))
                && j.optString("message").contains(tr("server.mysqlSsl.revoke.alsoRevoked", Map.of("users", "eve"))));
        check("  MySQL not taking the CRL now: said, in the audit log", j.optString("message").endsWith(tr("server.mysqlSsl.revoke.notApplied"))
                && lastAudit("MYSQL_CERT_REVOKED").contains("the same serial as eve") && lastAudit("MYSQL_CERT_REVOKED").contains("not yet in use by MySQL"));

        // dave, every user could read his certificate until 30/11/2026: no longer offered by the page, revoked at the start.
        String davePem = madeFor("dave");
        X509Certificate dave = certOf(davePem);
        MysqlCrl.markExposed(davePem);
        ex = act("mysql_ssl_revoke_client_cert", "exposedSerial", hex(dave));
        check("a certificate marked exposed: not offered, not revoked by its serial (400)", !info().has("exposed")
                && refused(ex, 400, tr("server.mysqlSsl.revoke.badId")) && !MysqlCrl.revoked().contains(hex(dave)));
        for (java.nio.file.Path mark : MysqlCrl.exposed()) Files.delete(mark);

        // frank, then a new set: frank's certificate is the old CA's.
        madeFor("frank");
        check("a new self-signed set", act("mysql_ssl_generate_selfsigned").status == 200);
        applies.clear();
        String frankId = String.valueOf(savedRow(info(), "frank").getInt("id"));
        check("a certificate of the CA no longer in use: 409, said; listed so", refused(act("mysql_ssl_revoke_client_cert", "certId", frankId), 409,
                tr("server.mysqlSsl.revoke.oldCa")) && savedRow(info(), "frank").optString("state").equals("oldCa"));
    }

    // ---- MySQL's own certificate put back on the panel's CA at the start (MysqlServerCertMove) ----

    /** Let's Encrypt's certificate for db.bench.test, as the page of before put it: the server's, and its chain. */
    static void letsEncryptInPlace(Path le) throws Exception {
        Files.copy(le.resolve("db/cert.pem"), ssl.resolve("server-cert.pem"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.copy(le.resolve("db/privkey.pem"), ssl.resolve("server-key.pem"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.copy(le.resolve("ca-cert.pem"), ssl.resolve("le-chain.pem"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Main.dbManager.updateMysqlSslConfigDb("db.bench.test", "required", 0, 0, "letsencrypt", "db.bench.test", "3306");
    }

    /** The server's certificate in the folder signed by the CA in the folder, its key the server's. */
    static boolean serverOfCa() {
        X509Certificate ca = certAt(ssl.resolve("ca-cert.pem")), server = certAt(ssl.resolve("server-cert.pem"));
        try {
            server.verify(ca.getPublicKey());
            return fits(server, ssl.resolve("server-key.pem")) && fits(ca, ssl.resolve("ca-key.pem"));
        } catch (Exception e) {
            return false;
        }
    }

    static void moves() throws Exception {
        OUT.println("MysqlServerCertMove (the first start after the update):");
        // At every start, after MySQL's TLS configuration is readable and before the certificates the CA signs there.
        String start = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"));
        int conf0 = start.indexOf("MysqlTlsConf.ensureAtBoot();"), move = start.indexOf("MysqlServerCertMove.ensureAtBoot();"),
                shared = start.indexOf("MysqlSharedCerts.storesAtBoot();"), crl = start.indexOf("MysqlCrl.ensureAtBoot();");
        check("at every start: after MySQL's TLS configuration, before the shared certificates' revocation and the CRL",
                conf0 >= 0 && move > conf0 && shared > move && crl > shared && !start.contains("MysqlPanelCert"));
        applies.clear();
        String inUse = hashes(IN_USE);
        check("the panel's own certificate already: nothing done, nothing taken", MysqlServerCertMove.move() == null
                && hashes(IN_USE).equals(inUse) && takings.get() == 0);

        // The panel's CA's, without the names clients check it by, as the installation made it until 27/12/2026; then a public
        // address set after the certificate was made. The CA, and what it signed, stay.
        String caKept = hashes("ca-cert.pem", "ca-key.pem"), publicHost = cfgDb().optString("publicHost");
        if (!openssl("req", "-new", "-key", ssl + "/server-key.pem", "-out", base + "/nameless.csr", "-subj", "/CN=DaemoxCP-Web-Server")
                || !openssl("x509", "-req", "-in", base + "/nameless.csr", "-CA", ssl + "/ca-cert.pem", "-CAkey", ssl + "/ca-key.pem",
                        "-set_serial", "1", "-days", "30", "-out", ssl + "/server-cert.pem"))
            throw new IllegalStateException("the certificate without names not made");
        String n = MysqlServerCertMove.move();
        X509Certificate named = certAt(ssl.resolve("server-cert.pem"));
        check("the installation's certificate, without names: a new one with them, of the same CA, taken once (" + n + ")", n != null
                && n.contains("with the names clients check it by") && n.contains("taken by the test") && !n.contains("the TLS page gives") && !n.contains("NOT")
                && takings.get() == 1 && serverOfCa() && hashes("ca-cert.pem", "ca-key.pem").equals(caKept)
                && sans(named).containsAll(List.of("127.0.0.1", "0:0:0:0:0:0:0:1", "localhost")) && named.getSerialNumber().bitLength() > 64);
        check("  the next start: nothing done", MysqlServerCertMove.move() == null && takings.get() == 1);
        for (String host : List.of("198.51.100.7", "2001:db8::10", "db2.bench.test")) {
            int before = takings.get();
            Main.dbManager.updateMysqlSslConfigDb(host, "required", 0, 0, "selfsigned", "", "3306");
            n = MysqlServerCertMove.move();
            check("a public address set after (" + host + "): a new certificate that names it, once, the CA kept", n != null && takings.get() == before + 1
                    && MysqlServerCertMove.move() == null && takings.get() == before + 1 && hashes("ca-cert.pem", "ca-key.pem").equals(caKept)
                    && org.daemoxcp.web.system.MysqlSslDir.names(certAt(ssl.resolve("server-cert.pem")), host));
        }
        Main.dbManager.updateMysqlSslConfigDb(publicHost, "required", 0, 0, "selfsigned", "", "3306");
        MysqlServerCertMove.move();
        check("  the address as it was: named again, the next start nothing to do", MysqlServerCertMove.move() == null);
        takings.set(0);

        // Let's Encrypt's, as the page of before put it; a certificate the CA signed before, as an account's.
        Path le = base.resolve("le");
        ca(le, "Bench LE R11");
        leaf(le, le.resolve("db"), "db.bench.test", "db.bench.test", "4097");
        leaf(ssl, base.resolve("signed"), "carol", "carol", "0x5EED");
        String caBefore = hashes("ca-cert.pem", "ca-key.pem");
        letsEncryptInPlace(le);
        String leInUse = hashes(IN_USE);

        java.util.function.Supplier<Path> conf = MysqlServerCertMove.conf;
        MysqlServerCertMove.conf = () -> null;
        String r = MysqlServerCertMove.move();
        MysqlServerCertMove.conf = conf;
        check("MySQL's TLS not configured by the panel: nothing done", r == null && hashes(IN_USE).equals(leInUse) && takings.get() == 0);

        MysqlTlsServerCert.openssl = script("openssl-no-move.sh", """
                #!/bin/sh
                case "$*" in
                  genrsa*server-key.pem*) exit 3 ;;
                esac
                exec /usr/bin/openssl "$@"
                """).toString();
        r = MysqlServerCertMove.move();
        MysqlTlsServerCert.openssl = realOpenssl;
        check("Let's Encrypt's, openssl failing: not moved, said as NOT, everything as it was, nothing taken (" + r + ")",
                r != null && r.startsWith("NOT moved") && hashes(IN_USE).equals(leInUse) && Files.exists(ssl.resolve("le-chain.pem"))
                        && cfgDb().optString("certType").equals("letsencrypt") && takings.get() == 0
                        && !Files.exists(ssl.resolve(MysqlTlsServerCert.NEW), LinkOption.NOFOLLOW_LINKS));

        r = MysqlServerCertMove.move();
        X509Certificate server = certAt(ssl.resolve("server-cert.pem"));
        check("Let's Encrypt's: a new server certificate of the panel's CA, its chain removed, the settings put back, taken once ("
                + r + ")", r != null && r.contains("a new server certificate signed by the panel's CA") && r.contains("Let's Encrypt's chain removed")
                && r.contains("(they named letsencrypt)") && r.contains("taken by the test") && r.contains("the TLS page gives")
                && !r.contains("NOT") && takings.get() == 1);
        check("  the CA and its key kept: what it signed before still checks", hashes("ca-cert.pem", "ca-key.pem").equals(caBefore)
                && serverOfCa() && verifies(certAt(base.resolve("signed/cert.pem")), certAt(ssl.resolve("ca-cert.pem"))));
        check("  the server's certificate for the public address, with a serial of its own (not 1)", server != null
                && sans(server).contains("db.bench.test") && server.getSerialNumber().bitLength() > 64);
        check("  the chain gone, the type the panel's, the address kept", !Files.exists(ssl.resolve("le-chain.pem"), LinkOption.NOFOLLOW_LINKS)
                && cfgDb().optString("certType").equals("selfsigned") && cfgDb().optString("domain").isEmpty()
                && cfgDb().optString("publicHost").equals("db.bench.test") && !Files.exists(ssl.resolve(MysqlTlsServerCert.NEW), LinkOption.NOFOLLOW_LINKS));
        inUse = hashes(IN_USE);
        check("  the next start: nothing done", MysqlServerCertMove.move() == null && hashes(IN_USE).equals(inUse) && takings.get() == 1);

        Main.dbManager.updateMysqlSslConfigDb("db.bench.test", "required", 0, 0, "import", "", "3306");
        r = MysqlServerCertMove.move();
        check("the settings alone naming another type: put back, no file touched, nothing taken (" + r + ")",
                "the settings name the panel's own certificate (they named import)".equals(r) && hashes(IN_USE).equals(inUse)
                        && takings.get() == 1 && cfgDb().optString("certType").equals("selfsigned"));
        Files.writeString(ssl.resolve("le-chain.pem"), "left\n");
        r = MysqlServerCertMove.move();
        check("Let's Encrypt's chain alone left: removed, nothing taken (" + r + ")", "Let's Encrypt's chain removed".equals(r)
                && !Files.exists(ssl.resolve("le-chain.pem"), LinkOption.NOFOLLOW_LINKS) && takings.get() == 1);

        // The settings not kept (a trigger on this run's own table): the files moved, said as NOT saved, done at the next start.
        // As the start runs it: its line in the log, a warning when part of it was not done.
        letsEncryptInPlace(le);
        List<java.util.logging.LogRecord> lines = Collections.synchronizedList(new ArrayList<>());
        java.util.logging.Handler catcher = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord rec) {
                if (rec.getMessage() != null && rec.getMessage().startsWith("[MysqlServerCertMove]")) lines.add(rec);
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        KafkaApi.LOGGER.addHandler(catcher);
        sql("CREATE TRIGGER mtat_no_config BEFORE UPDATE ON config BEGIN SELECT RAISE(ABORT, 'mtat refused'); END");
        try {
            MysqlServerCertMove.ensureAtBoot();
        } finally {
            sql("DROP TRIGGER IF EXISTS mtat_no_config");
            KafkaApi.LOGGER.removeHandler(catcher);
        }
        r = lines.size() == 1 ? lines.get(0).getMessage() : null;
        check("the settings not saved: the certificate moved anyway, taken, said in the log as a warning with NOT saved (" + r + ")",
                r != null && lines.get(0).getLevel() == java.util.logging.Level.WARNING
                && r.contains("; NOT saved in the settings (they name letsencrypt)") && serverOfCa() && takings.get() == 2
                && cfgDb().optString("certType").equals("letsencrypt"));
        r = MysqlServerCertMove.move();
        check("  the next start: the settings put back, nothing taken (" + r + ")",
                "the settings name the panel's own certificate (they named letsencrypt)".equals(r) && takings.get() == 2);

        // An import: its CA in place of the panel's, the panel's key left (the page of before refused client certificates).
        Path imp = base.resolve("import");
        ca(imp, "Bench Import CA");
        leaf(imp, imp.resolve("db"), "db.bench.test", "db.bench.test", "7");
        Files.copy(imp.resolve("ca-cert.pem"), ssl.resolve("ca-cert.pem"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.copy(imp.resolve("db/cert.pem"), ssl.resolve("server-cert.pem"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.copy(imp.resolve("db/privkey.pem"), ssl.resolve("server-key.pem"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Main.dbManager.updateMysqlSslConfigDb("db.bench.test", "required", 0, 0, "import", "", "3306");
        account("gina");
        check("an import of before: no client certificate could be made (409)",
                refused(act("mysql_ssl_generate_client_cert", "username", "gina"), 409, tr("server.mysqlSsl.client.noCaKey")));
        String keyBefore = hashes("ca-key.pem");
        lines.clear();
        KafkaApi.LOGGER.addHandler(catcher);
        try {
            MysqlServerCertMove.ensureAtBoot();
        } finally {
            KafkaApi.LOGGER.removeHandler(catcher);
        }
        r = lines.size() == 1 ? lines.get(0).getMessage() : null;
        check("  moved: a new CA and server certificate, the type the panel's, taken, said in the log as DONE (" + r + ")", r != null
                && lines.get(0).getLevel() == java.util.logging.Level.INFO && r.startsWith("[MysqlServerCertMove] DONE: ")
                && r.contains("a new CA and server certificate") && !r.contains("NOT") && serverOfCa() && !hashes("ca-key.pem").equals(keyBefore)
                && MysqlTlsClientCert.caKeyFits(ssl.toString()) && cfgDb().optString("certType").equals("selfsigned") && takings.get() == 3);
        FakeExchange ex = act("mysql_ssl_generate_client_cert", "username", "gina");
        check("  a client certificate made again by the panel's CA", ex.status == 200 && json(ex).optBoolean("success")
                && verifies(certOf(unzip(json(ex).optString("zip")).getOrDefault("client-cert.pem", "")), certAt(ssl.resolve("ca-cert.pem"))));
        check("  the next start: nothing done", MysqlServerCertMove.move() == null && takings.get() == 3);
        check("nothing of the TLS page put in use by the moves (the start takes the files itself)", applies.isEmpty());
    }

    static boolean verifies(X509Certificate c, X509Certificate ca) {
        try {
            c.verify(ca.getPublicKey());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static List<String> sans(X509Certificate c) {
        List<String> out = new ArrayList<>();
        try {
            if (c.getSubjectAlternativeNames() != null)
                for (List<?> n : c.getSubjectAlternativeNames()) out.add(String.valueOf(n.get(1)));
        } catch (Exception e) {
            return out;
        }
        return out;
    }
}
