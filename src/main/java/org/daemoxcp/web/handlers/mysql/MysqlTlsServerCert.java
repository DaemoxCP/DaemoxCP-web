package org.daemoxcp.web.handlers.mysql;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.handlers.kafka.KafkaApi;
import org.daemoxcp.web.handlers.kafka.KafkaCall;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

/**
 * The server's certificate: always the panel's own, made by its own CA, then put in the configuration.
 *
 * <p>Since 19/12/2026 (MYSQL-ACCOUNT-CERTS.md section 3.3b) there is no other: a certificate of another CA (Let's
 * Encrypt's, or one imported) broke the revocations, since MySQL 8.4 checks its own certificate against its CA and its
 * CRL and refuses it at a reload, and it broke the sites' and the panel's own checks of the server. Clients from outside
 * check MySQL with the panel's CA, which the page gives. {@link MysqlServerCertMove} puts the installs of before back
 * on it at their first start.
 *
 * <p>In the pages' shape since PAGES-SHAPE.md section 8 (06/12/2026): each refusal with its status; the certificates made
 * in a folder of their own and put in place only when every step worked (until then a step that failed left a new CA
 * with the old server certificate); an imported key that is not the certificate's, or a certificate out of its dates,
 * refused before anything is written (MySQL would have started without TLS); openssl's output and the commands, with
 * their paths, no longer sent to the page, each step said in the panel's words; MySQL not restarting said; a line in the
 * audit log.
 *
 * <p>Split out of {@link MysqlTlsActions} (CLASS-SPLIT.md, stage 4).
 */
public final class MysqlTlsServerCert {

    private MysqlTlsServerCert() {}

    /** openssl, run without a shell; a test gives a script of its own. */
    static volatile String openssl = "/usr/bin/openssl";

    /** The folder where a new set of certificates is made, inside MySQL's TLS folder (root's alone). */
    static final String NEW = "selfsigned-new";

    /** Held while MySQL's certificates are written and put in use: two sets never in between one another. */
    static final Object WRITING = new Object();

    /** The only type of MySQL's certificate kept in the settings since 19/12/2026: the panel's own CA's. */
    public static final String PANEL_TYPE = "selfsigned";

    /** The files a self-signed set is made of, put in place together. */
    static final List<String> SET = List.of("ca-key.pem", "ca-cert.pem", "server-key.pem", "server-cert.pem");

    /** The files of the server's own key and certificate, put in place together when the CA stays. */
    static final List<String> SERVER = List.of("server-key.pem", "server-cert.pem");

    /** The action "mysql_ssl_generate_selfsigned". */
    public static JSONObject actionMysqlSslGenerateSelfsigned(KafkaCall call) throws Exception {
        JSONObject response = call.response();
        StringBuilder log = new StringBuilder();
        synchronized (WRITING) {
            boolean made = made(MysqlTlsFiles.sslDir(), log, true);
            if (!made) {
                KafkaApi.audit(call, "MYSQL_TLS_SELFSIGNED_NOT_MADE", "");
                // The steps go with the refusal as its output (a refusal keeps only that): the message points to them.
                return KafkaApi.refuse(response, 500, I18n.tr("server.mysqlSsl.genFailed")).put("output", log.toString());
            }
            response.put("log", log.toString());
            return inUse(call, response, "MYSQL_TLS_SELFSIGNED_MADE");
        }
    }

    /**
     * A new set now in place: the panel's own type saved, the settings put in use (MySQL restarted), a line in the audit
     * log, the answer.
     */
    static JSONObject inUse(KafkaCall call, JSONObject response, String auditAction) {
        JSONObject cur = Main.dbManager.getMysqlSslConfigDb();
        boolean saved = Main.dbManager.updateMysqlSslConfigDb(cur.optString("publicHost", ""), cur.optString("sslMode", "required"),
                cur.optInt("verifyServer", 0), cur.optInt("requireClient", 0), PANEL_TYPE, "", cur.optString("port", "3306"));
        MysqlTlsActions.Applied applied = MysqlTlsActions.apply.run(cur.optString("sslMode", "required"), cur.optInt("verifyServer", 0),
                cur.optInt("requireClient", 0));
        KafkaApi.audit(call, auditAction, (saved ? "" : "type not saved ") + MysqlTlsActions.auditOf(applied));
        if (!saved) return KafkaApi.refuse(response, 500, I18n.tr("server.mysqlSsl.saveError"));
        if (!applied.restarted()) return KafkaApi.refuse(response, 500, I18n.tr("server.mysqlSsl.certNoRestart"));
        return MysqlTlsActions.answered(response, applied, "server.mysqlSsl.reconfigured");
    }

    /** The steps of a self-signed set: the translation key of each, and openssl's arguments (in the folder given). */
    static String[][][] steps(String dir) {
        String[][][] server = serverSteps(dir, dir, "1");
        return new String[][][]{
            {{"server.mysqlSsl.step.caKey"}, {"genrsa", "-out", dir + "/ca-key.pem", "4096"}},
            {{"server.mysqlSsl.step.caCert"}, {"req", "-new", "-x509", "-nodes", "-days", MysqlTlsFiles.CERT_VALIDITY_DAYS, "-key", dir + "/ca-key.pem",
                    "-out", dir + "/ca-cert.pem", "-subj", "/CN=MySQL_CA/O=Panel/C=IT"}},
            server[0], server[1], server[2],
        };
    }

    /**
     * The steps of the server's key and certificate, made in the folder given ({@code dir}, with its server-ext.cnf) and
     * signed by the CA in {@code caDir} with the serial given.
     */
    static String[][][] serverSteps(String dir, String caDir, String serial) {
        return new String[][][]{
            {{"server.mysqlSsl.step.serverKey"}, {"genrsa", "-out", dir + "/server-key.pem", "4096"}},
            {{"server.mysqlSsl.step.serverRequest"}, {"req", "-new", "-key", dir + "/server-key.pem", "-out", dir + "/server-req.pem",
                    "-subj", "/CN=MySQL_Server/O=Panel/C=IT"}},
            {{"server.mysqlSsl.step.serverCert"}, {"x509", "-req", "-in", dir + "/server-req.pem", "-days", MysqlTlsFiles.CERT_VALIDITY_DAYS,
                    "-CA", caDir + "/ca-cert.pem", "-CAkey", caDir + "/ca-key.pem", "-set_serial", serial, "-out", dir + "/server-cert.pem",
                    "-extfile", dir + "/server-ext.cnf"}},
        };
    }

    /**
     * One openssl step, without a shell, its output not read (it named the folder's paths on the page): true when it
     * answered 0 within two minutes. The step said in the log either way.
     */
    static boolean step(String key, String[] args, StringBuilder log) {
        String[] cmd = new String[args.length + 1];
        cmd[0] = openssl;
        System.arraycopy(args, 0, cmd, 1, args.length);
        // Shell keeps what openssl wrote in memory; nothing of it goes to the page or the log.
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(120), cmd);
        if (r.timedOut()) {
            log.append(I18n.tr("server.mysqlSsl.log.stepTimeout", Map.of("step", I18n.tr(key)))).append("\n");
            return false;
        }
        if (r.exitCode() == -2 || r.exitCode() == -3) {
            KafkaApi.LOGGER.warning("openssl not run for " + key);
            log.append(I18n.tr("server.mysqlSsl.log.stepFailed", Map.of("step", I18n.tr(key), "code", r.exitCode() == -2 ? "IOException" : "InterruptedException"))).append("\n");
            return false;
        }
        if (r.exitCode() != 0) {
            log.append(I18n.tr("server.mysqlSsl.log.stepFailed", Map.of("step", I18n.tr(key), "code", r.exitCode()))).append("\n");
            return false;
        }
        log.append(I18n.tr("server.mysqlSsl.log.stepDone", Map.of("step", I18n.tr(key)))).append("\n");
        return true;
    }

    /**
     * A new self-signed set ({@code wholeSet}), or the server's key and certificate alone signed by the CA in the folder
     * (the CA, its key and every certificate it signed kept), made in a folder of their own inside MySQL's TLS folder,
     * then put in place file by file only when every step worked; the folder removed either way. The old files stay
     * whole when a step fails.
     */
    static boolean made(String sslDir, StringBuilder log, boolean wholeSet) {
        Path work = Path.of(sslDir, NEW);
        try {
            Files.createDirectories(Path.of(sslDir));
            // Root writes here only in a folder no one else can write (MysqlSslDir.secure), and puts the rights back after.
            if (!org.daemoxcp.web.system.MysqlSslDir.secureQuietly()) return false;
            removeTree(work);
            Files.createDirectory(work, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));

            // The names the certificate is valid for: this machine, and the public address (an IPv6 one too)
            String san;
            try {
                san = org.daemoxcp.web.system.MysqlSslDir.subjectAltName(Main.dbManager.getMysqlSslConfigDb().optString("publicHost", ""));
            } catch (Exception e) {
                san = org.daemoxcp.web.system.MysqlSslDir.subjectAltName("");
            }
            Files.writeString(work.resolve("server-ext.cnf"), san + "\n", StandardCharsets.UTF_8);
            // The server's certificate alone takes a serial of 128 random bits: its CA signed others before it, and a CRL
            // revokes by serial.
            String[][][] steps = wholeSet ? steps(work.toString())
                    : serverSteps(work.toString(), sslDir, org.daemoxcp.web.system.MysqlCerts.newSerial());
            for (String[][] s : steps)
                if (!step(s[0][0], s[1], log)) return false;
            for (String f : wholeSet ? SET : SERVER)
                Files.move(work.resolve(f), Path.of(sslDir, f), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            org.daemoxcp.web.system.MysqlSslDir.secureQuietly();
            log.append(I18n.tr("server.mysqlSsl.log.generated", Map.of("san", san.replace("subjectAltName = ", "")))).append("\n");
            return true;
        } catch (Exception e) {
            KafkaApi.LOGGER.log(Level.WARNING, "The self-signed certificates not made", e);
            log.append(I18n.tr("server.mysqlSsl.log.notWritten", Map.of("kind", e.getClass().getSimpleName()))).append("\n");
            return false;
        } finally {
            try {
                removeTree(work);
            } catch (Exception e) {
                KafkaApi.LOGGER.warning("The folder of a new self-signed set not removed: " + e.getClass().getSimpleName());
            }
        }
    }

    /** A folder and what it holds, links removed as links (never followed); nothing when it is not there. */
    static void removeTree(Path p) throws java.io.IOException {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
            try (var in = Files.list(p)) {
                for (Path c : in.toList()) removeTree(c);
            }
        }
        Files.delete(p);
    }
}
