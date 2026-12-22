package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * The mirror DNS names for a FreeBSD upgrade runs nothing (security review 01/12/2026, F29). The check of whether a
 * release is published asks DNS the SRV record freebsd-update uses and fetches the manifest from the host it names; that
 * name went into a root {@code sh -c} between single quotes, and a DNS label may hold any byte: whoever answers this
 * server's DNS queries (or forges the answer) ran commands as root with a quote in the name. Now only a host name goes
 * on, and fetch is run with arguments of its own, without a shell.
 *
 * <p>DNS is answered by the test (FreebsdRelease.srvTarget): forged names each with a command that would leave a file
 * if a shell ran it, then a good name, which must reach fetch (it does not answer: "could not check", with its URL).
 *
 * Run it on the VM as root (publication() runs uname, reads /etc/freebsd-update.conf and runs fetch):
 *   java -cp tests:daemoxcp-web.jar org.daemoxcp.web.system.UpgradeMirrorTest
 */
public class UpgradeMirrorTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        source();
        if (!Files.isExecutable(Path.of("/usr/bin/fetch"))) {
            System.out.println("  (no fetch here: the check is run on the VM)");
        } else {
            forged();
        }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void source() throws Exception {
        System.out.println("\n== 1. The source ==");
        String src = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/FreebsdRelease.java"));
        int pub = src.indexOf("public static JSONObject publication(String target)");
        int end = src.indexOf("\n    }\n", pub);
        String body = pub < 0 || end < 0 ? "" : src.substring(pub, end);
        check("publication() is there", !body.isEmpty());
        check("  the mirror is checked as a host name before any use",
                body.indexOf("SafeNames.hostName(m)") > 0 && body.indexOf("SafeNames.hostName(m)") < body.indexOf("r.put(\"mirror\", m)"));
        check("  fetch with arguments of its own, no shell", body.contains("\"/usr/bin/fetch\", \"-q\", \"-o\", \"/dev/null\", \"-T\", \"15\", url")
                && !body.contains("run(\"fetch") && !body.contains("+ url + \"'"));
    }

    static void forged() throws Exception {
        System.out.println("\n== 2. Forged answers of DNS ==");
        Path trace = Files.createTempDirectory(Path.of("/var/tmp"), "upgrade-mirror-test-");
        try {
            String m = trace.resolve("ran").toString();
            String[] forged = {
                    "x'&touch " + m + "&'.example",
                    "x';touch " + m + ";'",
                    "x$(touch " + m + ").example",
                    "x`touch " + m + "`.example",
                    "x.example/'$(touch " + m + ")'",
                    "x.example\ntouch " + m,
                    "-o" + m,
                    "x..example",
            };
            for (String name : forged) {
                FreebsdRelease.srvTarget = server -> name;
                JSONObject r = FreebsdRelease.publication("15.1");
                String expected = I18n.tr("server.os.publication.badMirror", Map.of("server", r.optString("server")));
                check("refused, nothing run: " + name.replace("\n", "\\n") + " -> " + r.optString("error"),
                        !r.optBoolean("checked") && r.optString("error").equals(expected) && !r.has("mirror") && !r.has("url")
                                && !Files.exists(Path.of(m)));
            }

            System.out.println("\n== 3. A good name goes on ==");
            FreebsdRelease.srvTarget = server -> "mirror.invalid";
            JSONObject r = FreebsdRelease.publication("15.1");
            check("it reaches fetch, which cannot reach it: \"could not check\", with the URL: " + r.optString("error"),
                    !r.optBoolean("checked") && "mirror.invalid".equals(r.optString("mirror"))
                            && r.optString("url").startsWith("http://mirror.invalid/15.1-RELEASE/")
                            && r.optString("error").contains(r.optString("url")));
            FreebsdRelease.srvTarget = server -> "";
            r = FreebsdRelease.publication("15.1");
            check("no SRV record: \"could not check\", not \"not published\"",
                    !r.optBoolean("checked") && r.optString("error").equals(I18n.tr("server.os.publication.3", Map.of("server", r.optString("server")))));
        } finally {
            new ProcessBuilder("rm", "-rf", trace.toString()).start().waitFor();
        }
    }
}
