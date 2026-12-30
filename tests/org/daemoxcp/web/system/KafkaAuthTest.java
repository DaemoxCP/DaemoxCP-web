package org.daemoxcp.web.system;

import com.sun.net.httpserver.HttpServer;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

/**
 * Kafka's authentication (26/11/2026): only the panel and Kafka Connect get into Kafka. Without Kafka: the files
 * are written in a temporary folder, Kafka Connect is a local HTTP server.
 *
 * <ol>
 *   <li>The pieces added to server.properties and connect-distributed.properties, and taking them away.</li>
 *   <li>The heap setting keeps the REST password's JAAS, and only once.</li>
 *   <li>Debezium's schema history and a connector's MySQL password through files.</li>
 *   <li>The REST API calls carry the panel's password; the check "without" does not.</li>
 *   <li>install_kafka.sh and the sources: the commands with the panel's file, never a password on the command line.</li>
 * </ol>
 *
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.system.KafkaAuthTest)
 *   (it reads src/: run it from a folder with src/ beside it, as the suite does)
 */
public class KafkaAuthTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        pieces();
        javaOpts();
        files();
        rest();
        sources();
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void pieces() {
        System.out.println("== 1. The pieces of the configuration ==");
        String server = KafkaAuth.serverPiece("P4nel", "C0nnect", "C0ntroller");
        check("the broker: SASL_PLAINTEXT with PLAIN on 9092, only on the loopback; its users panel and connect in the configuration",
                server.contains("listeners=SASL_PLAINTEXT://127.0.0.1:9092,CONTROLLER://127.0.0.1:9093\n")
                        && server.contains("sasl.enabled.mechanisms=PLAIN\n") && !server.contains("PLAINTEXT://0.0.0.0")
                        && server.contains("user_panel=\"P4nel\" user_connect=\"C0nnect\"") && !server.contains("SCRAM"));
        check("  the controller's listener asks for a password too",
                server.contains("listener.security.protocol.map=SASL_PLAINTEXT:SASL_PLAINTEXT,CONTROLLER:SASL_PLAINTEXT")
                        && server.contains("sasl.mechanism.controller.protocol=PLAIN") && server.contains("user_controller=\"C0ntroller\""));
        check("  it starts with the marker that says it is the panel's", server.startsWith(KafkaAuth.MARKER + "\n"));
        String connect = KafkaAuth.connectPiece("C0nnect");
        check("Kafka Connect: the worker, its producers, consumers and admin log in as connect",
                connect.contains("\nsecurity.protocol=SASL_PLAINTEXT") && connect.contains("producer.sasl.jaas.config=")
                        && connect.contains("consumer.sasl.jaas.config=") && connect.contains("admin.sasl.jaas.config=")
                        && connect.split("username=\"connect\" password=\"C0nnect\"", -1).length - 1 == 4);
        check("  files read only from the authentication's folder; the REST API with a password",
                connect.contains("config.providers.file.param.allowed.paths=" + KafkaAuth.DIR + "\n")
                        && connect.contains("rest.extension.classes=org.apache.kafka.connect.rest.basic.auth.extension.BasicAuthSecurityRestExtension"));
        String base = "process.roles=broker,controller\nlisteners=PLAINTEXT://127.0.0.1:9092,CONTROLLER://127.0.0.1:9093\n";
        String own = base + "\n" + server.replace("listeners=SASL_PLAINTEXT://127.0.0.1:9092,", "listeners=SASL_PLAINTEXT://192.0.2.5:9092,")
                .replace("user_connect=\"C0nnect\"", "user_connect=\"C0nnect\" user_ann=\"An9\"") + "log.retention.hours=24\n# mine\n";
        String other = KafkaAuth.serverPiece("N3w", "N3wC", "N3wT"), given = KafkaAuth.withPasswords(own, other);
        check("changed by hand: with the same passwords it runs with the panel's", KafkaAuth.runsWith(own, server) && !KafkaAuth.runsWith(own, other));
        check("  other passwords given: only those, every other word stays", given.equals(own.replace("P4nel", "N3w").replace("C0nnect", "N3wC").replace("C0ntroller", "N3wT"))
                && given.contains("192.0.2.5:9092") && given.contains("user_ann=\"An9\"") && given.endsWith("log.retention.hours=24\n# mine\n") && KafkaAuth.runsWith(given, other));
        check("  the page has the lines that differ, and no password", !KafkaAuth.lines(own, server).equals(KafkaAuth.lines(base + "\n" + server, server))
                && KafkaAuth.lines(own, server).contains("listeners=SASL_PLAINTEXT://192.0.2.5:9092,") && KafkaAuth.lines(own, server).contains("user_ann=\"\u2026\"")
                && !KafkaAuth.lines(own, server).contains("P4nel") && !KafkaAuth.lines(own, server).contains("An9") && !KafkaAuth.lines(own, server).contains("log.retention"));
        check("  other passwords are no difference", KafkaAuth.lines(base + "\n" + other, server).equals(KafkaAuth.lines(base + "\n" + server, server)));
        check("  the panel's asked for: its piece, and what was added after it", KafkaAuth.withPiece(own, server).equals(base + "\n" + server + "log.retention.hours=24\n# mine\n")
                && KafkaAuth.withPiece(base, server).equals(base + "\n" + server) && KafkaAuth.withPiece(base + "\n" + other, server).equals(base + "\n" + server));
        check("  a line that says again one of the panel's goes with it", KafkaAuth.withPiece(base + "\n" + server + "listeners=PLAINTEXT://:9092\n", server).equals(base + "\n" + server));
        check("the piece taken away gives back the configuration of before", KafkaAuth.withoutPiece(base + "\n" + server).equals(base)
                && KafkaAuth.withoutPiece(base).equals(base));
        check("a configuration runs with the piece it holds, a line of the administrator's after it or not",
                KafkaAuth.runsWith(base + "\n" + server, server) && KafkaAuth.runsWith(base + "\n" + server + "log.retention.hours=24\n", server));
        check("  not with other passwords (the panel's secrets put back by an update's way back), nor without the piece",
                !KafkaAuth.runsWith(base + "\n" + KafkaAuth.serverPiece("Other", "C0nnect", "C0ntroller"), server)
                        && !KafkaAuth.runsWith(base + "\n" + KafkaAuth.serverPiece("P4nel", "C0nnect", "Other"), server)
                        && !KafkaAuth.runsWith(base, server) && !KafkaAuth.runsWith(base + "\n" + connect, KafkaAuth.connectPiece("Other")));
        check("the panel's commands: with the password, or PLAINTEXT before it is on",
                KafkaAuth.panelClient("P4nel", true).contains("username=\"panel\" password=\"P4nel\"")
                        && KafkaAuth.panelClient("P4nel", false).equals("security.protocol=PLAINTEXT\n"));
        check("a command's output in the log: no password, in any of Kafka's forms",
                !KafkaAuth.redact("Invalid credential property SCRAM_SHA_512=[iterations=8192,password=h40ROgsX]").contains("h40ROgsX")
                        && !KafkaAuth.redact("required username=\"panel\" password=\"Zz9\";").contains("Zz9")
                        && !KafkaAuth.redact("user_controller=\"Qq1\"").contains("Qq1")
                        && KafkaAuth.redact("Completed updating config for user panel.").equals("Completed updating config for user panel."));
        check("the REST API's password file and JAAS", KafkaAuth.restPasswords("R").equals("panel: R\n")
                && KafkaAuth.connectJaas().contains("PropertyFileLoginModule required") && KafkaAuth.connectJaas().contains(KafkaAuth.DIR + "/connect-rest.passwords"));
        check("the panel's secrets: 32 letters and digits (nothing that a JAAS string or a properties file would read otherwise)",
                org.daemoxcp.web.security.PanelSecrets.generated("kafka_test_secret").matches("[A-Za-z0-9]{32}")
                        && org.daemoxcp.web.security.PanelSecrets.generated("kafka_test_secret").equals(org.daemoxcp.web.security.PanelSecrets.generated("kafka_test_secret")));
    }

    static void javaOpts() {
        System.out.println("\n== 2. Kafka Connect's JVM options ==");
        String jaas = "-Djava.security.auth.login.config=" + KafkaAuth.DIR + "/connect-jaas.conf";
        check("the heap and the JAAS", KafkaAuth.connectJavaOpts("-Xms1024m -Xmx1024m", true).equals("-Xms1024m -Xmx1024m " + jaas));
        check("  a new heap keeps the JAAS, once", KafkaAuth.connectJavaOpts("-Xms2048m -Xmx2048m " + jaas, true).equals("-Xms2048m -Xmx2048m " + jaas));
        check("  without the authentication, the heap only", KafkaAuth.connectJavaOpts("-Xms1024m -Xmx1024m " + jaas, false).equals("-Xms1024m -Xmx1024m"));
        check("  no heap set: the JAAS alone, or nothing", KafkaAuth.connectJavaOpts("", true).equals(jaas) && KafkaAuth.connectJavaOpts(null, false).isEmpty());
    }

    /** The message of the IllegalStateException it throws; null if it returns. */
    static String refused(java.util.concurrent.Callable<?> c) {
        try {
            c.call();
            return null;
        } catch (IllegalStateException e) {
            return e.getMessage();
        } catch (Exception e) {
            return "other: " + e;
        }
    }

    static void files() throws Exception {
        System.out.println("\n== 3. Through files ==");
        Path tmp = Files.createTempDirectory("kafka-auth");
        Path savedDir = KafkaAuth.dir, savedEtc = KafkaAuth.etc;
        String savedGroup = KafkaAuth.group;
        try {
            KafkaAuth.dir = Files.createDirectory(tmp.resolve("auth"));
            KafkaAuth.etc = tmp;
            // The files go to Kafka's group; on a system without Kafka another group that is not the folder's (operator,
            // in FreeBSD's base system), so that a file left with the folder's group is seen.
            try {
                tmp.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName("kafka");
            } catch (java.nio.file.attribute.UserPrincipalNotFoundException e) {
                KafkaAuth.group = "operator";
            }
            Files.writeString(tmp.resolve("server.properties"), "process.roles=broker,controller\n");
            String off = refused(() -> KafkaAuth.connectorPassword("mysql-shop-1764150000000", "s3cret"));
            check("without the authentication: nothing for the schema history, and no connector: its MySQL password would go"
                    + " in clear into Connect's configuration (F45): " + off, KafkaAuth.schemaHistory().isEmpty()
                    && off != null && off.equals(org.daemoxcp.web.i18n.I18n.tr("server.kafka.auth.offNoConnector")) && !off.contains("s3cret"));
            Files.writeString(tmp.resolve("server.properties"), "process.roles=broker,controller\n\n" + KafkaAuth.serverPiece("a", "b", "c"));
            var history = KafkaAuth.schemaHistory();
            check("with it: the schema history's producer and consumer log in, their password a ${file:...} reference",
                    history.length() == 6 && history.getString("schema.history.internal.producer.sasl.jaas.config")
                            .equals("${file:" + KafkaAuth.DIR + "/connect-client.properties:sasl.jaas.config}")
                            && !history.toString().contains("password=\""));
            String odd = "p@ss=wo:rd#!\\\"x é";
            String ref = KafkaAuth.connectorPassword("mysql-shop-1764150000000", odd);
            Path secret = KafkaAuth.dir.resolve("connector-mysql-shop-1764150000000.properties");
            Properties p = new Properties();
            p.load(new java.io.StringReader(Files.readString(secret)));
            check("a connector's MySQL password: a reference in its configuration, the password in its file, read back the same",
                    ref.equals("${file:" + secret + ":password}") && odd.equals(p.getProperty("password")));
            var attrs = Files.readAttributes(secret, java.nio.file.attribute.PosixFileAttributes.class);
            check("  the file: root and the kafka group only (0640), of group " + attrs.group().getName() + " (wanted " + KafkaAuth.group + ")",
                    PosixFilePermissions.toString(attrs.permissions()).equals("rw-r-----") && attrs.group().getName().equals(KafkaAuth.group));
            String badName = refused(() -> KafkaAuth.connectorPassword("x;rm -rf /", "s3cret"));
            check("  a connector name the panel does not accept: no file, refused, the password nowhere: " + badName,
                    badName != null && !badName.contains("s3cret") && !Files.exists(KafkaAuth.dir.resolve("connector-x;rm -rf /.properties")));
            // Since 18/12/2026 the new file has a name nobody can guess (AtomicReplace): the write is made to fail by a
            // full folder where the file goes.
            Path blocked = KafkaAuth.dir.resolve("connector-mysql-blocked-1.properties");
            Files.createDirectory(blocked);
            Files.writeString(blocked.resolve("inside"), "x");
            String notWritten = refused(() -> KafkaAuth.connectorPassword("mysql-blocked-1", "s3cret"));
            check("  its file not written (here a full folder where it goes): refused, not the password in clear: "
                    + notWritten, notWritten != null && notWritten.equals(org.daemoxcp.web.i18n.I18n.tr("server.kafka.auth.secretNotWritten")));
            try (var left = Files.list(KafkaAuth.dir)) {
                check("  and no new file of it left beside the folder",
                        left.noneMatch(f -> f.getFileName().toString().startsWith(".connector-mysql-blocked-1.properties.")));
            }
            Files.delete(blocked.resolve("inside"));
            Files.delete(blocked);
            KafkaAuth.removeConnectorSecret("mysql-shop-1764150000000");
            check("  the file goes with its connector", !Files.exists(secret));
            // The commands' client file (18/12/2026): on a server without Kafka, building a command made Kafka's folders.
            Path client = KafkaAuth.dir.resolve("panel-client.properties");
            String written = KafkaAuth.clientFile();
            check("the commands' client file, missing where Kafka is installed: written, root's only (0600), with the"
                    + " password since the authentication is on here", written.equals(client.toString()) && Files.isRegularFile(client)
                    && PosixFilePermissions.toString(Files.getPosixFilePermissions(client)).equals("rw-------")
                    && Files.readString(client).contains("security.protocol=SASL_PLAINTEXT"));
            // Kafka's passwords as the panel's secrets give them, or others (20/12/2026): the next start gives them again.
            String pp = org.daemoxcp.web.security.PanelSecrets.generated(org.daemoxcp.web.security.PanelSecrets.KAFKA_PANEL_PASSWORD);
            String cp = org.daemoxcp.web.security.PanelSecrets.generated(org.daemoxcp.web.security.PanelSecrets.KAFKA_CONNECT_PASSWORD);
            String tp = org.daemoxcp.web.security.PanelSecrets.generated(org.daemoxcp.web.security.PanelSecrets.KAFKA_CONTROLLER_PASSWORD);
            Path srv = tmp.resolve("server.properties"), wrk = tmp.resolve("connect-distributed.properties");
            Files.writeString(srv, "process.roles=broker,controller\n\n" + KafkaAuth.serverPiece(pp, cp, tp));
            boolean same = KafkaAuth.samePasswords();
            Files.writeString(wrk, "group.id=connect-cluster\n\n" + KafkaAuth.connectPiece(cp));
            boolean sameWithConnect = KafkaAuth.samePasswords();
            Files.writeString(wrk, "group.id=connect-cluster\n\n" + KafkaAuth.connectPiece("an old one"));
            boolean connectOther = KafkaAuth.samePasswords();
            Files.writeString(wrk, "group.id=connect-cluster\n\n" + KafkaAuth.connectPiece(cp));
            Files.writeString(srv, "process.roles=broker,controller\n\n" + KafkaAuth.serverPiece("an old one", cp, tp));
            boolean serverOther = KafkaAuth.samePasswords();
            check("Kafka and Kafka Connect with the panel's passwords: the same; with others in either (its secrets put back): not",
                    same && sameWithConnect && !connectOther && !serverOther);
            Files.delete(wrk);
            Path noKafka = tmp.resolve("no-kafka");
            KafkaAuth.etc = noKafka;
            KafkaAuth.dir = noKafka.resolve("auth");
            String path = KafkaAuth.clientFile();
            check("  on a server without Kafka (no folder of its own): the path for the command, and nothing created",
                    path.equals(noKafka.resolve("auth/panel-client.properties").toString()) && !Files.exists(noKafka));
        } finally {
            KafkaAuth.dir = savedDir;
            KafkaAuth.etc = savedEtc;
            KafkaAuth.group = savedGroup;
            try (var w = Files.walk(tmp)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(x -> x.toFile().delete()); }
        }
    }

    static void rest() throws Exception {
        System.out.println("\n== 4. Kafka Connect's REST API with the panel's password ==");
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        HttpServer fake = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        fake.createContext("/", ex -> {
            String a = ex.getRequestHeaders().getFirst("Authorization");
            seen.add(a == null ? "none" : a);
            byte[] b = "[]".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(a == null ? 401 : 200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        fake.start();
        String saved = KafkaConnect.base;
        KafkaConnect.base = "http://127.0.0.1:" + fake.getAddress().getPort();
        try {
            org.daemoxcp.web.security.PanelSecrets.set(org.daemoxcp.web.security.PanelSecrets.KAFKA_REST_PASSWORD, "");
            KafkaConnect.connectors();
            check("a call with no password yet (Kafka not installed) makes none in the panel's secrets",
                    org.daemoxcp.web.security.PanelSecrets.get(org.daemoxcp.web.security.PanelSecrets.KAFKA_REST_PASSWORD).isEmpty());
            seen.clear();
            String expected = "Basic " + Base64.getEncoder().encodeToString(("panel:"
                    + org.daemoxcp.web.security.PanelSecrets.generated(org.daemoxcp.web.security.PanelSecrets.KAFKA_REST_PASSWORD)).getBytes(StandardCharsets.UTF_8));
            check("every call carries Basic panel:<the panel's REST password>", KafkaConnect.connectors() != null && seen.get(0).equals(expected));
            check("  the check of what anyone else gets carries nothing", KafkaConnect.callWithout("GET", "/connectors").status() == 401
                    && seen.get(seen.size() - 1).equals("none"));
        } finally {
            fake.stop(0);
            KafkaConnect.base = saved;
        }
    }

    static void sources() throws Exception {
        System.out.println("\n== 5. install_kafka.sh and the sources ==");
        String s = new org.daemoxcp.web.scripts.KafkaScript().getScriptContent();
        check("a reinstall puts the authentication back (the users are in the configuration: a new cluster has them too)",
                s.contains("if [ -f \"${AUTH_DIR}/server-auth.properties\" ]; then")
                        && s.contains("cat \"${AUTH_DIR}/server-auth.properties\" >> \"${KAFKA_ETC}/server.properties\""));
        check("  server.properties and connect-distributed.properties: root and kafka only",
                s.contains("chmod 640 \"${KAFKA_ETC}/server.properties\"") && s.contains("chmod 640 \"${KAFKA_ETC}/connect-distributed.properties\""));
        check("  its commands with the panel's file; the REST API answering 401 is up",
                s.split("\\$\\{CLIENT_CONF\\}", -1).length - 1 >= 4 && s.contains("\"${REST_CODE}\" = \"401\""));
        check("  no password on a command line (--add-scram, --add-config with a password)",
                !s.contains("--add-scram") && !s.contains("password=$"));
        Path root = Path.of("src/main/java/org/daemoxcp/web");
        if (!Files.isDirectory(root)) { check("the sources are next to the test (src/)", false); return; }
        // The web server and its handlers, which have a file each since CLASS-SPLIT.md stage 1.
        StringBuilder all = new StringBuilder();
        for (String dir : java.util.List.of("webserver", "handlers"))
            try (var files = Files.walk(root.resolve(dir))) {
                for (Path p : files.filter(x -> x.toString().endsWith(".java")).toList()) all.append(Files.readString(p));
            }
        String web = all.toString();
        String auth = Files.readString(root.resolve("system/KafkaAuth.java"));
        int bare = 0;
        for (String l : web.split("\n")) if (l.contains("--bootstrap-server") && !l.trim().startsWith("//") && !l.trim().startsWith("*")) bare++;
        check("every Kafka command of the panel goes through KafkaAuth's arguments (no --bootstrap-server of its own left: " + bare + ")",
                web.contains("class KafkaApi") && web.contains("class KafkaEventStream") && bare == 0);
        check("KafkaAuth never puts a password on a command line (no kafka-configs --add-config, no --add-scram)",
                !auth.contains("--add-config") && !auth.contains("--add-scram"));
        int on = auth.indexOf("            if (on()) {\n                writeFiles(true);"), same = auth.indexOf("boolean same = samePasswords();", on);
        check("at every start, Kafka on with passwords that are not the panel's: given the panel's again, as at the switch",
                on > 0 && same > on && auth.indexOf("return turnOn(whole);", same) > same
                        && auth.indexOf("return turnOn(whole);", same) < auth.indexOf("LOGGER.info(\"[KafkaAuth] Kafka has no authentication yet"));
        // Since 06/12/2026 the services script names only the Home's services (PAGES-SHAPE.md section 9): no Kafka command
        // left in it to authenticate (until then kafka-topics with the panel's file and curl with the REST password, -K).
        String script = new org.daemoxcp.web.scripts.Services().getScriptContent();
        check("the services script: no Kafka command and no curl in it, only service(8) for nginx, PHP-FPM and MySQL",
                !script.toLowerCase(java.util.Locale.ROOT).contains("kafka") && !script.contains("curl")
                        && !script.contains("--bootstrap-server") && script.contains("if service \"$name\" \"$verb\""));
    }
}
