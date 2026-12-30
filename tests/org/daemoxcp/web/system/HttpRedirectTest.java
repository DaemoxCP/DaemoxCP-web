package org.daemoxcp.web.system;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Port 80 (26/11/2026): closed by default, or open only to send every name to its https:// address. Without nginx
 * and without pf: the files are temporary, nginx is a fake, pf is never touched.
 *
 * <ol>
 *   <li>The server on 80: a 301 to the same name over https, IPv6 too when the kernel has it, nothing else.</li>
 *   <li>The include in nginx.conf: after the virtual hosts' one, once; never in a nginx.conf that is not the panel's.</li>
 *   <li>The switch: on writes the file and the include; off takes the file away; nginx -t refusing puts everything back;
 *       pf follows after nginx.</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.HttpRedirectTest
 */
public class HttpRedirectTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final class FakeNginx implements VirtualHost.Nginx {
        boolean testOk = true;
        int probes = 0, reloads = 0;
        @Override public VirtualHost.Outcome probe() { probes++; return new VirtualHost.Outcome(testOk, testOk ? "test is successful" : "nginx: [emerg] duplicate default server for 0.0.0.0:80"); }
        @Override public VirtualHost.Outcome reload() { reloads++; return new VirtualHost.Outcome(true, ""); }
    }

    static final String CONF = "http {\n    include mime.types;\n\n    # Include virtual hosts\n    include " + VirtualHost.VHOSTS + "/*.conf;\n}\n";

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. The server on 80 ==");
        String both = HttpRedirect.serverText(true), v4 = HttpRedirect.serverText(false);
        check("every name to its https:// address, with a 301", both.contains("return 301 https://$host$request_uri;"));
        check("  on IPv4 and IPv6, the default server of the port", both.contains("listen 80 default_server;") && both.contains("listen [::]:80 default_server;"));
        check("  without IPv6 in the kernel, IPv4 only", !v4.contains("[::]") && v4.contains("listen 80 default_server;"));
        check("  nothing else: no root, no PHP, no location", !both.contains("root ") && !both.contains("fastcgi") && !both.contains("location"));

        System.out.println("\n== 2. The include in nginx.conf ==");
        String with = HttpRedirect.withInclude(CONF);
        check("after the virtual hosts' include, with its indentation",
                with.contains("    include " + VirtualHost.VHOSTS + "/*.conf;\n    " + HttpRedirect.INCLUDE + "\n}"));
        check("  once: a second time the same text", HttpRedirect.withInclude(with).equals(with));
        check("a nginx.conf that is not the panel's: nothing (null)", HttpRedirect.withInclude("http {\n    include mime.types;\n}\n") == null);
        check("  the include only in a comment is not the panel's either",
                HttpRedirect.withInclude("http {\n    # include " + VirtualHost.VHOSTS + "/*.conf;\n}\n") == null);

        System.out.println("\n== 3. The switch ==");
        Path tmp = Files.createTempDirectory("http-redirect");
        Path savedDir = HttpRedirect.dir, savedConf = HttpRedirect.nginxConf;
        Runnable savedPf = HttpRedirect.pf;
        VirtualHost.Nginx savedNginx = VirtualHost.nginx;
        FakeNginx nginx = new FakeNginx();
        int[] pfRuns = {0};
        try {
            HttpRedirect.dir = tmp.resolve("daemoxcp-http.d");
            HttpRedirect.nginxConf = tmp.resolve("nginx.conf");
            HttpRedirect.pf = () -> pfRuns[0]++;
            VirtualHost.nginx = nginx;
            Files.writeString(HttpRedirect.nginxConf, CONF);

            nginx.testOk = false;
            HttpRedirect.set(true);
            check("on, but nginx -t refuses: nginx.conf as it was, no file, pf not touched",
                    Files.readString(HttpRedirect.nginxConf).equals(CONF) && !Files.exists(HttpRedirect.file()) && pfRuns[0] == 0 && nginx.reloads == 0);

            nginx.testOk = true;
            HttpRedirect.set(true);
            check("on: the include, the file, nginx reloaded, then pf",
                    Files.readString(HttpRedirect.nginxConf).contains(HttpRedirect.INCLUDE) && Files.isRegularFile(HttpRedirect.file())
                            && nginx.reloads == 1 && pfRuns[0] == 1);

            HttpRedirect.set(false);
            check("off: the file goes, the include stays (an empty folder is fine for nginx), nginx reloaded, pf again",
                    !Files.exists(HttpRedirect.file()) && Files.readString(HttpRedirect.nginxConf).contains(HttpRedirect.INCLUDE)
                            && nginx.reloads == 2 && pfRuns[0] == 2);

            HttpRedirect.set(true);
            String theirs = Files.readString(HttpRedirect.file()).replace("server_name _;", "server_name _;\n    access_log off;");
            Files.writeString(HttpRedirect.file(), theirs);
            check("changed by hand: the page has it", HandEdits.list(java.util.List.of(HttpRedirect.place())).size() == 1);
            nginx.testOk = false;
            HttpRedirect.set(false);
            check("  off, but nginx -t refuses: their file back, as it was", Files.readString(HttpRedirect.file()).equals(theirs) && HttpRedirect.dir.toFile().list().length == 1);
            nginx.testOk = true;
            HttpRedirect.set(false);
            java.util.List<String> kept = new java.util.ArrayList<>();
            try (var w = Files.walk(HandEdits.folder().resolve("by-hand"))) {
                for (Path p : w.filter(Files::isRegularFile).toList()) if (Files.readString(p).equals(theirs)) kept.add(p.toString());
            }
            check("  off: it goes, with a copy of it put aside", HttpRedirect.dir.toFile().list().length == 0 && !kept.isEmpty());
            Files.writeString(tmp.resolve("mine.conf"), theirs);
            Files.createSymbolicLink(HttpRedirect.file(), tmp.resolve("mine.conf"));
            HttpRedirect.set(false);
            check("  a link: the link goes, their file stays", !Files.isSymbolicLink(HttpRedirect.file()) && Files.readString(tmp.resolve("mine.conf")).equals(theirs));

            check("an include with a # before it does not count", !HttpRedirect.included("http {\n    # " + HttpRedirect.INCLUDE + "\n}\n") && HttpRedirect.included("http {\n    " + HttpRedirect.INCLUDE + " # mine\n}\n"));

            Files.writeString(HttpRedirect.nginxConf, "http {\n    include mime.types;\n}\n");
            int probes = nginx.probes;
            var r = HttpRedirect.set(true);
            check("a nginx.conf that is not the panel's: refused, said, nothing written, nginx not even tested",
                    !r.optBoolean("success") && !r.optString("error").isEmpty() && !Files.exists(HttpRedirect.file()) && nginx.probes == probes);
        } finally {
            HttpRedirect.dir = savedDir;
            HttpRedirect.nginxConf = savedConf;
            HttpRedirect.pf = savedPf;
            VirtualHost.nginx = savedNginx;
            try (var w = Files.walk(tmp)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(x -> x.toFile().delete()); }
        }

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
