package org.daemoxcp.web.handlers.kafka;

import org.daemoxcp.web.system.KafkaOperation;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Debezium's client certificate of the CA in use (DebeziumTls.ensureCurrentCa, 30/11/2026). Until then it was made again
 * only when a connector was created: after a new CA MySQL refused Debezium. When it is stale (with the real openssl:
 * a keystore and a certificate of another CA, or none); what is done (nothing with an imported CA, nothing more when
 * the files cannot be made, only the connectors that use the keystore restarted, with the Kafka turn, and not when
 * another operation keeps it); and in the sources, where it is called.
 *
 * Runs anywhere with /usr/bin/openssl; Kafka Connect, the keystore's real folder and MySQL are never touched (their
 * seams are replaced). From the project's folder: it reads src/.
 */
public class DebeziumCaTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static int openssl(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("/usr/bin/openssl");
        cmd.addAll(List.of(args));
        return new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor();
    }

    static void ca(Path dir) throws Exception {
        openssl("genrsa", "-out", dir.resolve("ca-key.pem").toString(), "2048");
        openssl("req", "-new", "-x509", "-key", dir.resolve("ca-key.pem").toString(), "-days", "3650", "-subj", "/CN=CA " + dir.getFileName(),
                "-out", dir.resolve("ca-cert.pem").toString());
    }

    /** Debezium's certificate in ssl/clients/debezium/, signed by the CA in dir. */
    static void debezium(Path ssl, Path caDir) throws Exception {
        debezium(ssl, caDir, org.daemoxcp.web.system.DebeziumUser.CERT_SUBJECT);
    }

    /** Debezium's certificate in ssl/clients/debezium/ with this subject, signed by the CA in dir. */
    static void debezium(Path ssl, Path caDir, String subject) throws Exception {
        Path d = Files.createDirectories(ssl.resolve("clients/debezium"));
        openssl("genrsa", "-out", d.resolve("debezium-key.pem").toString(), "2048");
        openssl("req", "-new", "-key", d.resolve("debezium-key.pem").toString(), "-subj", subject, "-out", d.resolve("r.pem").toString());
        openssl("x509", "-req", "-in", d.resolve("r.pem").toString(), "-days", "3650", "-CA", caDir.resolve("ca-cert.pem").toString(),
                "-CAkey", caDir.resolve("ca-key.pem").toString(), "-set_serial", "0x1234", "-out", d.resolve("debezium-cert.pem").toString());
    }

    static List<String> restarted = new ArrayList<>();
    static int remakes = 0;

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("debeziumca");
        try {
            Path ssl = Files.createDirectory(base.resolve("ssl")), other = Files.createDirectory(base.resolve("other"));
            ca(ssl);
            ca(other);
            DebeziumTls.sslDir = ssl.toString();
            DebeziumTls.keystoreFile = base.resolve("debezium-keystore.jks").toString();
            DebeziumTls.pause = java.time.Duration.ofMillis(1);
            DebeziumTls.remake = () -> { remakes++; return true; };
            DebeziumTls.ourCa = () -> true;
            DebeziumTls.restartConnector = n -> { restarted.add(n); return true; };
            Map<String, JSONObject> configs = Map.of(
                    "uses-it", new JSONObject().put("database.ssl.keystore", DebeziumTls.DEBEZIUM_KEYSTORE),
                    "old-path", new JSONObject().put("database.ssl.keystore", ssl + "/debezium-keystore.jks"),
                    "no-tls", new JSONObject());
            DebeziumTls.connectorConfig = n -> configs.getOrDefault(n, new JSONObject());
            DebeziumTls.connectorNames = () -> List.of("uses-it", "old-path", "no-tls");

            System.out.println("== 1. When it is stale ==");
            debezium(ssl, ssl);
            check("no keystore (Debezium does not connect with TLS here): not stale, nothing done",
                    !DebeziumTls.staleCa() && DebeziumTls.ensureCurrentCa() == null && remakes == 0);
            Files.writeString(Path.of(DebeziumTls.keystoreFile), "keystore");
            check("a keystore, its certificate of the CA in use: not stale, nothing done",
                    !DebeziumTls.staleCa() && DebeziumTls.ensureCurrentCa() == null && remakes == 0 && restarted.isEmpty());
            debezium(ssl, other);
            check("its certificate of another CA (the CA made again): stale", DebeziumTls.staleCa());
            debezium(ssl, ssl, "/CN=debezium");
            check("its certificate of the CA in use with another subject than the users require (the panel of before's): stale",
                    DebeziumTls.staleCa());
            Files.delete(ssl.resolve("clients/debezium/debezium-cert.pem"));
            check("a keystore without its certificate: stale", DebeziumTls.staleCa());
            debezium(ssl, other);

            System.out.println("\n== 2. What is done ==");
            DebeziumTls.ourCa = () -> false;
            String r = DebeziumTls.ensureCurrentCa();
            check("an imported CA: said, nothing made, nothing restarted (" + r + ")", r != null && r.startsWith("NOT remade") && r.contains("imported")
                    && remakes == 0 && restarted.isEmpty());
            DebeziumTls.ourCa = () -> true;
            DebeziumTls.remake = () -> { remakes++; return false; };
            r = DebeziumTls.ensureCurrentCa();
            check("the files not made: said, nothing restarted (" + r + ")", r != null && r.startsWith("NOT remade") && remakes == 1 && restarted.isEmpty());
            DebeziumTls.remake = () -> { remakes++; return true; };
            r = DebeziumTls.ensureCurrentCa();
            check("made: only the connector that uses the keystore restarted (" + r + ")", r != null && r.startsWith("DONE")
                    && remakes == 2 && restarted.equals(List.of("uses-it")) && r.endsWith("connectors restarted: uses-it"));
            check("  the Kafka turn released", KafkaOperation.holder() == null);
            restarted.clear();
            DebeziumTls.restartConnector = n -> false;
            r = DebeziumTls.ensureCurrentCa();
            check("a restart refused by Connect: said, with its name (" + r + ")", r != null && r.contains("NOT uses-it"));
            DebeziumTls.restartConnector = n -> { restarted.add(n); return true; };
            DebeziumTls.connectorNames = () -> null;
            r = DebeziumTls.ensureCurrentCa();
            check("Connect not answering: made, said, nothing restarted (" + r + ")", r != null && r.startsWith("DONE") && r.contains("not answering") && restarted.isEmpty());
            DebeziumTls.connectorNames = () -> List.of("old-path", "no-tls");
            r = DebeziumTls.ensureCurrentCa();
            check("no connector uses it: nothing restarted (" + r + ")", r != null && r.endsWith("no connector uses it") && restarted.isEmpty());
            DebeziumTls.connectorNames = () -> List.of("uses-it");
            check("(another operation holds the Kafka turn)", KafkaOperation.take("someone-else", "a reset") == null);
            r = DebeziumTls.ensureCurrentCa();
            check("  waited for it, then said, nothing restarted (" + r + ")", r != null && r.contains("NOT restarted, another Kafka operation kept the turn")
                    && restarted.isEmpty());
            check("  its turn untouched: " + KafkaOperation.holder(), String.valueOf(KafkaOperation.holder()).startsWith("a reset"));
            KafkaOperation.release("someone-else");

            System.out.println("\n== 3. In the sources ==");
            String tls = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/kafka/DebeziumTls.java"));
            String actions = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/mysql/MysqlTlsActions.java"));
            String start = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"));
            check("the files made by one at a time (a connector's creation and a new CA)", tls.contains("static synchronized boolean ensureDebeziumJks()"));
            int restart = actions.indexOf("MysqlConfigApi.restarter.getAsBoolean()"), after = actions.indexOf("DebeziumTls.ensureCurrentCaInBackground(");
            check("MySQL's TLS settings: after MySQL's restart", restart > 0 && after > restart);
            check("every start: after the keystore's move of before", start.indexOf("DebeziumTls.ensureCurrentCaInBackground(") > start.indexOf("DebeziumTls.migrateTls();")
                    && start.indexOf("DebeziumTls.migrateTls();") > 0);
            String jks = tls.substring(tls.indexOf("static synchronized boolean ensureDebeziumJks()"));
            String valid = jks.substring(jks.indexOf("boolean certValid ="), jks.indexOf("if (!certValid)"));
            check("the certificate made again when not of the CA, not of the subject the users require, or revoked",
                    valid.contains("opensslVerifyCert(caPath, certPath)") && valid.contains("DebeziumUser.CERT_SUBJECT.equals(subjectOf(certPath))")
                    && valid.contains("!org.daemoxcp.web.system.MysqlCrl.revoked().contains(org.daemoxcp.web.system.MysqlCrl.serialOf("));
            check("  made with that subject", jks.contains("\"-subj\",org.daemoxcp.web.system.DebeziumUser.CERT_SUBJECT}"));
            String ks = tls.substring(tls.indexOf("public static JSONObject keystore()"), tls.indexOf("public static JSONObject withKeystore("));
            check("the keystore's answer names the CA's subject, and none is given without it",
                    ks.contains("String issuer = org.daemoxcp.web.system.MysqlAccountCert.caSubject();") && ks.contains("if (issuer == null) {")
                    && ks.indexOf("return null;", ks.indexOf("if (issuer == null) {")) < ks.indexOf(".put(\"issuer\", issuer)"));
            JSONObject given = DebeziumTls.withKeystore(new JSONObject().put("database.ssl.mode", "preferred").put("database.user", "cdc_x_0123456789ab"),
                    new JSONObject().put("keystore", DebeziumTls.DEBEZIUM_KEYSTORE).put("truststore", DebeziumTls.DEBEZIUM_TRUSTSTORE).put("password", "pw1"));
            check("a configuration given the keystore: verify_ca, both stores, their password everywhere, the rest kept; it then presents it",
                    "verify_ca".equals(given.optString("database.ssl.mode")) && DebeziumTls.presents(given, "pw1")
                    && "cdc_x_0123456789ab".equals(given.optString("database.user")));
            check("  not presented: another password, a store missing, a mode that does not check MySQL, no password at all",
                    !DebeziumTls.presents(given, "pw2") && !DebeziumTls.presents(new JSONObject(given.toString()).put("database.ssl.truststore", ""), "pw1")
                    && !DebeziumTls.presents(new JSONObject(given.toString()).put("database.ssl.mode", "required"), "pw1")
                    && !DebeziumTls.presents(given, "") && !DebeziumTls.presents(given, null));
            boolean eachCounts = true;
            for (String[] one : new String[][]{{"database.ssl.keystore.password", "x"}, {"database.ssl.truststore.password", "x"},
                    {"database.ssl.keystore.key.password", "x"}, {"database.ssl.keystore", "/tmp/other.jks"},
                    {"database.ssl.truststore", "/tmp/other.jks"}, {"database.ssl.mode", "preferred"}}) {
                boolean shown = DebeziumTls.presents(new JSONObject(given.toString()).put(one[0], one[1]), "pw1");
                if (shown) System.out.println("    still presented with " + one[0] + " changed");
                eachCounts &= !shown;
            }
            check("  each of the three passwords, both stores and the mode counts alone", eachCounts
                    && DebeziumTls.presents(new JSONObject(given.toString()).put("database.ssl.mode", "verify_identity"), "pw1"));
        } finally {
            try (Stream<Path> s = Files.walk(base)) {
                for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q);
            }
        }
        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
