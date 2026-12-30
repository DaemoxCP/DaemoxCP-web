package org.daemoxcp.web.system;

import com.sun.net.httpserver.HttpServer;
import org.daemoxcp.web.cloudflare.CloudflareManager;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.security.PemTls;
import org.daemoxcp.web.util.Shell;
import org.json.JSONArray;
import org.json.JSONObject;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * VHOST-OVERHAUL.md stage 4: a site's certificate from Let's Encrypt, the safe way. Run on the VM as root, from the
 * project's folder, with the ACME bench of the kit (/root/acme-bench: Pebble, Let's Encrypt's test server, and its DNS
 * server pebble-challtestsrv) and acme.sh installed (user acme). Pebble and two DNS servers (the zone's, which the panel
 * asks, and the one Pebble asks) are started and stopped here, by PID; Cloudflare's API is a server of the test's own,
 * which puts each TXT record in both.
 *
 * <ol>
 * <li>The order's records read from acme.sh's output: only {@code _acme-challenge.<a name of the order>} with a
 *     challenge's value; acme.sh's command: chroot to acme, env -i, no shell, no token, no e-mail.</li>
 * <li>Refused before anything is asked: acme.sh missing, no Cloudflare account, a name in no zone, Cloudflare refusing
 *     the token or not answering (said as such, with its reason; another account's zone still used).</li>
 * <li>A real order on Pebble: the key root's (never in acme's folder), the request root:acme 0750 then removed, the
 *     records written and removed, the certificate checked (key, names, chained to a trusted root) and installed by the
 *     one writer; a name over 64 characters (a request without a subject); names still validated (issued at once, no
 *     record asked).</li>
 * <li>Renewal: due 30 days before the end, a new key, renewDue; a failed automatic try not repeated before 20 hours.</li>
 * <li>Failures, each leaving the site's certificate as it was and no record at Cloudflare: Let's Encrypt finds another
 *     value than the panel saw (said in the server's words), Cloudflare refuses a record,
 *     the name servers never answer, a removal refused (removed at the next start), nginx refuses the install (the
 *     certificate installed later without a new order), a chain that does not lead to a trusted root, a link or another
 *     site's certificate in acme's folder.</li>
 * <li>acme.sh's output bounded: past a megabyte, or its time, it is stopped with everything it started.</li>
 * <li>A deleted site forgotten; a pasted certificate stops the renewals, the certificate in use saved again does not; the
 *     report says each certificate's source; acme.sh's own log rotated while it is installed, also by the daily round;
 *     the sources.</li>
 * </ol>
 */
public class SiteAcmeTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "ok      " : "FAILED  ") + what);
        if (!ok) failed++;
    }

    static final Path BENCH = Path.of("/root/acme-bench");
    static final String ZONE_ID = "0123456789abcdef0123456789abcdef";
    /** The zone's name server, as Cloudflare names it: the bench's on 127.0.0.1 answers for it (CloudflareDns.txt, in main). */
    static final String NS = "ns1.bench.test";
    static final String TOKEN = "bench-token-0123456789abcdefABCDEF", TOKEN2 = "bench-token-2-0123456789abcdefABCD";
    static final String ZONE_ID2 = "fedcba9876543210fedcba9876543210";
    static final DatabaseManager.CloudflareAccount ACCOUNT = new DatabaseManager.CloudflareAccount();
    static final String D = "acme-a.bench.test";
    static final String LONG = "a-name-of-the-bench-that-is-longer-than-sixty-four-characters.bench.test";
    static final String LONE = "another-name-of-the-bench-longer-than-sixty-four-characters-x.bench.test";
    static final String C = "acme-c.bench.test";
    /** A site not made yet (VHOST-OVERHAUL.md stage 5). */
    static final String N = "acme-new.bench.test";
    /** Every name the test orders, forgotten by acme.sh at the end, and at the start: a run ended half-way leaves them. */
    static final List<String> NAMES = List.of(D, LONG, LONE, C, "acme-b.bench.test", N);
    static final Map<String, String> SETTINGS = new HashMap<>();
    static final FakeNginx NGINX = new FakeNginx();

    static Path base, sites;
    static long pebblePid = -1, dnsPid = -1, leDnsPid = -1;

    public static void main(String[] args) throws Exception {
        orderText();
        commandShape();
        if (!"root".equals(System.getProperty("user.name")) || !Files.isDirectory(BENCH) || !AcmeSh.installed()) {
            check("run as root on the VM with /root/acme-bench and acme.sh installed", false);
            finish();
        }
        List<Integer> busy = benchPortsInUse();
        if (!busy.isEmpty()) {
            check("the bench's ports free before it starts (in use: " + busy + "; a bench of an earlier run ended half-way? stop its pebble"
                    + " and pebble-challtestsrv by their PIDs)", false);
            finish();
        }
        // Ended by a signal (a timeout's TERM), the bench goes with the test: the finally below never runs then.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { if (benchRunning) stopBench(); }));
        base = Files.createTempDirectory(Path.of("/var/tmp"), "site-acme.");
        Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwx--x--x"));   // acme reaches its requests' folder
        Path keepV = VirtualHost.vhosts, keepA = VirtualHost.archive, keepS = VirtualHost.sites, keepUS = SiteUser.sites, keepPw = SiteUser.passwd;
        VirtualHost.Nginx keepN = VirtualHost.nginx;
        SitePhp.Settings keepStore = SiteConfig.store, keepSettings = SitePhp.settings;
        Path keepKeys = SiteAcme.keys, keepReq = SiteAcme.requests, keepLogs = SiteAcme.logs;
        String keepServer = AcmeSh.server, keepBundle = AcmeSh.caBundle;
        CloudflareManager keepCf = CloudflareDns.cf;
        var keepAccounts = CloudflareDns.accounts;
        int keepPort = CloudflareDns.port;
        CloudflareDns.TxtQuestion keepTxt = CloudflareDns.txt;
        CloudflareDns.Work keepWork = CloudflareDns.work;
        Duration keepWait = AcmeDns.waitFor, keepEvery = AcmeDns.every;
        List<Path> keepRoots = SiteChain.systemRoots;
        var keepClock = SiteAcme.clock;
        var keepTest = NginxControl.test;
        var keepReload = NginxControl.reload;
        FakeCloudflare cf = null;
        try {
            place();
            cf = new FakeCloudflare();
            cleanAcmeHome("before");   // acme.sh reads account.conf after its command line: a bundle left there wins
            // 12/12/2026: a run ended by timeout left its first name in acme's home, and the next run's three checks that
            // nothing was asked of acme.sh failed on it.
            for (String s : NAMES) AcmeSh.forget(s);
            startBench(0);
            AcmeSh.server = "https://localhost:14000/dir";
            AcmeSh.caBundle = base.resolve("pebble-ca.pem").toString();
            CloudflareDns.cf = new CloudflareManager("http://127.0.0.1:" + cf.port() + "/client/v4");
            CloudflareDns.port = 8053;
            // The zone's name server as Cloudflare says it, a host name (the work part refuses anything else), answered by
            // the bench's own on 127.0.0.1 through the work part's real DNS client: no name of the test's in the system.
            CloudflareDns.txt = (server, port, name) -> server.equals(NS) ? CloudflareDns.jndiTxt(java.net.InetAddress.ofLiteral("127.0.0.1"), port, name) : null;
            // The work part (SITES-OUT-OF-ROOT.md stage 6b) answered in this process, its questions and answers as text
            // as they travel: Cloudflare and the name servers asked from there, root's AcmeDns checking every answer.
            CloudflareDns.work = (a, s) -> new org.json.JSONObject(CloudflareDns.serve(new org.json.JSONObject(a.toString())).toString());
            AcmeDns.waitFor = Duration.ofSeconds(60);
            AcmeDns.every = Duration.ofSeconds(1);
            refused(cf);
            order(cf);
            renewal(cf);
            failures(cf);
            bounded();
            forNew(cf);
            forgotten();
            acmeLog();
        } finally {
            if (cf != null) cf.stop();
            stopBench();
            for (String s : NAMES) AcmeSh.forget(s);
            cleanAcmeHome("afterwards");
            VirtualHost.vhosts = keepV; VirtualHost.archive = keepA; VirtualHost.sites = keepS; SiteUser.sites = keepUS; SiteUser.passwd = keepPw;
            VirtualHost.nginx = keepN; SiteConfig.store = keepStore; SitePhp.settings = keepSettings;
            SiteAcme.keys = keepKeys; SiteAcme.requests = keepReq; SiteAcme.logs = keepLogs;
            AcmeSh.server = keepServer; AcmeSh.caBundle = keepBundle; CloudflareDns.cf = keepCf; CloudflareDns.accounts = keepAccounts;
            CloudflareDns.port = keepPort; CloudflareDns.txt = keepTxt; CloudflareDns.work = keepWork; AcmeDns.waitFor = keepWait; AcmeDns.every = keepEvery; SiteChain.systemRoots = keepRoots;
            SiteAcme.clock = keepClock; NginxControl.test = keepTest; NginxControl.reload = keepReload;
            delete(base);
        }
        sources();
        finish();
    }

    static void finish() {
        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }

    // ===================== 1 =====================

    static final String V1 = "Q8wZ0yA4ycP4mJ1oWb0h1gX6tqzY1d9V6m9GQkNrVhA", V2 = "x-_0123456789abcdefghijklmnopqrstuvwxyzABCD";

    static void orderText() {
        System.out.println("== 1. What acme.sh asks for, and how it is run ==");
        String out = "[Sat Dec  5 14:51:00 CET 2026] Add the following TXT record:\n"
                + "[Sat Dec  5 14:51:00 CET 2026] Domain: '_acme-challenge.a.example.org'\n"
                + "[Sat Dec  5 14:51:00 CET 2026] TXT value: '" + V1 + "'\n"
                + "[Sat Dec  5 14:51:00 CET 2026] Domain: '_acme-challenge.www.a.example.org'\n"
                + "[Sat Dec  5 14:51:00 CET 2026] TXT value: '" + V2 + "'\n"
                + "[Sat Dec  5 14:51:00 CET 2026] Please add the TXT records to the domains, and re-run with --renew.\n";
        List<String> names = List.of("a.example.org", "www.a.example.org");
        List<AcmeOrder.Txt> r = AcmeOrder.records(out, names);
        check("two names, two records in their order", r.equals(List.of(new AcmeOrder.Txt("_acme-challenge.a.example.org", V1),
                new AcmeOrder.Txt("_acme-challenge.www.a.example.org", V2))));
        check("the same pair twice: once", AcmeOrder.records(out + out.split("\n")[1] + "\n" + out.split("\n")[2] + "\n", names).size() == 2);
        check("a name outside the order: the whole order refused", refuses(out.replace("_acme-challenge.www.a.example.org", "_acme-challenge.evil.example.org"), names));
        check("a name without the challenge's prefix: refused", refuses(out.replace("_acme-challenge.www.a.example.org", "www.a.example.org"), names));
        check("a value that is not a challenge's (42 characters): refused", refuses(out.replace(V2, V2.substring(1)), names));
        check("a value with a character outside base64url: refused", refuses(out.replace(V2, V2.substring(1) + "+"), names));
        check("a value with a quote or a space: refused", refuses(out.replace(V2, V2.substring(2) + "\" "), names));
        check("a name without its value: refused", refuses(out.replace("TXT value: '" + V2 + "'", "nothing"), names));
        check("a value without its name: refused", refuses(out.replace("Domain: '_acme-challenge.a.example.org'", "nothing"), names));
        check("a name followed by another name: refused", refuses(out.replace("TXT value: '" + V1 + "'", "nothing"), names));
        String dotted;
        try {
            dotted = AcmeOrder.records(out.replace("'_acme-challenge.a.example.org'", "'_ACME-challenge.A.example.org.'"), names).get(0).name();
        } catch (IllegalArgumentException e) {
            dotted = "refused: " + e.getMessage();
        }
        check("a name written with a final dot or in capitals: the order's own (" + dotted + ")", dotted.equals("_acme-challenge.a.example.org"));
        check("no records in an output without pairs", AcmeOrder.records("[x] Cert success.\n", names).isEmpty());
        check("issuer said as organization and name", SiteAcme.issuer("CN=E7,O=Let's Encrypt,C=US").equals("Let's Encrypt E7")
                && SiteAcme.issuer("CN=Pebble Intermediate CA 12ab").equals("Pebble Intermediate CA 12ab")
                && SiteAcme.issuer("CN=x\\,y,O=A\\, B").equals("A, B x,y"));
        String failedOrder = "[x] Error creating new order. Le_OrderFinalize not found. {\n[x] \"type\": \"urn:ietf:params:acme:error:accountDoesNotExist\",\n"
                + "[x] \"detail\": \"Account https://x/my-account/1 not found.\",\n[x] \"subproblems\": [{\"detail\": \"other\"}]\n[x] }\n"
                + "[x] Please check log file for more details: /var/log/acme.sh.log\n";
        check("a failure said with the server's own words, not acme.sh's pointer to its log (" + SiteAcme.said(failedOrder) + ")",
                SiteAcme.said(failedOrder).equals(" (Account https://x/my-account/1 not found.)"));
        check("  without them, acme.sh's last line other than the pointer", SiteAcme.said("[x] Cannot init API\n[x] Please check log file for more details: /x\n")
                .equals(" (Cannot init API)") && SiteAcme.said("").isEmpty() && SiteAcme.said("[x] caf\u00e9\n").equals(" (caf?)"));
        String notValidated = "[x] Verifying: a.example.org\n[x] a.example.org: Invalid status. Verification error details: Incorrect TXT record found\n"
                + "[x] Please check log file for more details: /var/log/acme.sh.log\n"
                + "[x] The dns manual mode can not renew automatically, you must issue it again manually. You'd better use the other modes instead.\n";
        check("a name the server did not validate: said with the server's words, not acme.sh's advice (" + SiteAcme.said(notValidated) + ")",
                SiteAcme.said(notValidated).equals(" (a.example.org: Incorrect TXT record found)")
                        && SiteAcme.said("[x] b.example.org: Invalid status, Verification error: {x}\n").equals(" (b.example.org: {x})"));
        check("  acme.sh's advice on the manual mode never taken for the reason", SiteAcme.said("[x] Cannot init API\n"
                + "[x] It seems that you are using dns manual mode. please take care: x\n[x] The dns manual mode can not renew automatically, x\n")
                .equals(" (Cannot init API)"));
        check("a chain's first certificate and the rest", SiteAcme.first("") == null && SiteAcme.rest("").isEmpty());
        org.daemoxcp.web.i18n.Translated exit = new AcmeSh.Run(3, "", false, false).why();
        check("acme.sh's end saved in each language: the panel's sentence with its code, in Italian too (" + exit.in("it") + ")",
                exit.english().equals(org.daemoxcp.web.i18n.I18n.t("en", "server.acme.why.exit", Map.of("code", 3)))
                        && exit.in("it").equals(org.daemoxcp.web.i18n.I18n.t("it", "server.acme.why.exit", Map.of("code", 3)))
                        && !exit.in("it").equals(exit.english())
                        && new AcmeSh.Run(0, "", true, false).why().in("it").equals(org.daemoxcp.web.i18n.I18n.t("it", "server.acme.why.timedOut"))
                        && new AcmeSh.Run(0, "", false, true).why().in("it").equals(org.daemoxcp.web.i18n.I18n.t("it", "server.acme.why.tooLong")));
    }

    static boolean refuses(String out, List<String> names) {
        try {
            AcmeOrder.records(out, names);
            return false;
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    static void commandShape() {
        List<String> c = AcmeSh.command(List.of("--renew", "-d", "a.example.org"));
        String all = String.join(" ", c);
        check("acme.sh as acme without a shell: chroot -u acme -g acme -G acme /, env -i in its home with PATH and HOME only (" + all + ")",
                c.subList(0, 8).equals(List.of("/usr/sbin/chroot", "-u", "acme", "-g", "acme", "-G", "acme", "/"))
                        && c.subList(8, 14).equals(List.of("/usr/bin/env", "-i", "-C", "/var/db/acme", "HOME=/var/db/acme", "PATH=" + RunAs.PATH))
                        && c.get(14).equals(AcmeSh.PROGRAM));
        check("  its folders and Let's Encrypt's production server; no shell, no token, no e-mail, no CA bundle of the tests",
                all.contains(" --home /var/db/acme/.acme.sh --cert-home /var/db/acme/certs --server https://acme-v02.api.letsencrypt.org/directory --renew")
                        && !all.contains("sh -c") && !all.contains("CF_") && !all.contains("dns_cf") && !all.contains("accountemail") && !all.contains("--ca-bundle"));
        check("  a name that is not a site's: no folder", !throwsOn(() -> AcmeSh.folder("a.example.org")) && throwsOn(() -> AcmeSh.folder("../etc"))
                && throwsOn(() -> AcmeSh.folder("a b")));
    }

    static boolean throwsOn(Runnable r) {
        try {
            r.run();
            return false;
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    // ===================== the bench =====================

    /** The sites' folders, nginx's folder, the users, the panel's settings, root's folders of the orders: the test's. */
    static void place() throws Exception {
        sites = Files.createDirectories(base.resolve("sites"));
        VirtualHost.vhosts = Files.createDirectories(base.resolve("configurations_files/vhosts"));
        VirtualHost.archive = base.resolve("configurations_files/vhosts_deleted");
        VirtualHost.sites = sites;
        SiteUser.sites = sites;
        SiteUser.passwd = Files.writeString(base.resolve("passwd"), "root:*:0:0:Charlie &:/root:/bin/sh\n");
        VirtualHost.nginx = NGINX;
        NginxControl.test = () -> NGINX.ok ? null : "nginx: [emerg] planted";
        // rc.d's reload tests the files first (reload_precmd): a certificate nginx refuses stops the reload too.
        NginxControl.reload = () -> { NGINX.reloads++; return NGINX.ok && NGINX.reloadOk; };
        SitePhp.Settings store = new SitePhp.Settings() {
            @Override public String get(String k) { return SETTINGS.getOrDefault(k, ""); }
            @Override public void set(String k, String v) { SETTINGS.put(k, v); }
        };
        SiteConfig.store = store;
        SitePhp.settings = store;
        SiteAcme.keys = base.resolve("acme-keys");
        SiteAcme.requests = base.resolve("acme-requests");
        SiteAcme.logs = base.resolve("acme-logs");
        site(D, "www." + D);
        site(LONG, "www." + LONG);
        site(LONE, "");
        site(C, "");
        site("acme-b.bench.test", "");
        ACCOUNT.id = 7;
        ACCOUNT.label = "bench";
        ACCOUNT.apiToken = TOKEN;
        CloudflareDns.accounts = () -> List.of(ACCOUNT);
    }

    /** A site with its own self-signed certificate, drawn by SiteConfig. */
    static void site(String domain, String aliases) throws Exception {
        Path ssl = Files.createDirectories(sites.resolve(domain).resolve("ssl"));
        Files.createDirectories(sites.resolve(domain).resolve("public_html"));
        run(ssl, 60, "/usr/bin/openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-days", "30",
                "-keyout", ssl.resolve(domain + ".key").toString(), "-out", ssl.resolve(domain + ".crt").toString(), "-subj", "/CN=self-signed",
                "-addext", "subjectAltName=DNS:" + domain + (aliases.isEmpty() ? "" : ",DNS:" + aliases));
        SiteConfig.Outcome o = SiteConfig.write(domain, new SiteConfig.Settings(aliases, 0, "production", null), false);
        if (!o.ok()) throw new IllegalStateException("the bench's site not drawn: " + o.why());
    }

    /** Pebble and its DNS server started; {@code reuse}: the percentage of validations Pebble reuses (0: every order validates again). */
    static void startBench(int reuse) throws Exception {
        benchRunning = true;
        Files.copy(BENCH.resolve("pebble.minica.pem"), base.resolve("pebble-ca.pem"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.setPosixFilePermissions(base.resolve("pebble-ca.pem"), PosixFilePermissions.fromString("rw-r--r--"));
        Path dnsPidFile = base.resolve("dns.pid"), leDnsPidFile = base.resolve("le-dns.pid"), pebblePidFile = base.resolve("pebble.pid");
        Files.deleteIfExists(dnsPidFile);
        Files.deleteIfExists(leDnsPidFile);
        Files.deleteIfExists(pebblePidFile);
        run(base, 30, "/usr/sbin/daemon", "-f", "-p", dnsPidFile.toString(), "-o", base.resolve("dns.log").toString(),
                BENCH.resolve("bin/pebble-challtestsrv").toString(), "-defaultIPv4", "127.0.0.1", "-defaultIPv6", "", "-dnsserver", "127.0.0.1:8053",
                "-management", "127.0.0.1:8055", "-http01", "", "-https01", "", "-tlsalpn01", "", "-doh", "");
        // The name server Let's Encrypt asks: the same records (FakeCloudflare writes both), unless a check wants it late.
        run(base, 30, "/usr/sbin/daemon", "-f", "-p", leDnsPidFile.toString(), "-o", base.resolve("le-dns.log").toString(),
                BENCH.resolve("bin/pebble-challtestsrv").toString(), "-defaultIPv4", "127.0.0.1", "-defaultIPv6", "", "-dnsserver", "127.0.0.1:8054",
                "-management", "127.0.0.1:8056", "-http01", "", "-https01", "", "-tlsalpn01", "", "-doh", "");
        run(base, 30, "/usr/sbin/daemon", "-f", "-p", pebblePidFile.toString(), "-o", base.resolve("pebble.log").toString(),
                "/usr/bin/env", "PEBBLE_VA_NOSLEEP=1", "PEBBLE_WFE_NONCEREJECT=0", "PEBBLE_AUTHZREUSE=" + reuse,
                BENCH.resolve("bin/pebble").toString(), "-config", BENCH.resolve("pebble-config.json").toString(), "-dnsserver", "127.0.0.1:8054");
        dnsPid = pid(dnsPidFile);
        leDnsPid = pid(leDnsPidFile);
        pebblePid = pid(pebblePidFile);
        String root = "";
        for (int i = 0; i < 50 && !root.contains("BEGIN CERTIFICATE"); i++) {
            Thread.sleep(200);
            root = run(base, 10, "/usr/local/bin/curl", "-s", "--cacert", base.resolve("pebble-ca.pem").toString(), "https://localhost:15000/roots/0");
        }
        Path roots = Files.writeString(base.resolve("roots.pem"), root);
        SiteChain.systemRoots = List.of(roots);
        check("the bench: Pebble (pid " + pebblePid + "), the zone's name server (pid " + dnsPid + ") and the one Pebble asks (pid " + leDnsPid + ") answer, Pebble's root read", root.contains("BEGIN CERTIFICATE"));
    }

    /** The PID daemon writes in its file (the file is there, empty, a moment before): -1 when none comes in 5 seconds. */
    static long pid(Path file) throws Exception {
        for (int i = 0; i < 50; i++) {
            String t = Files.isRegularFile(file) ? Files.readString(file).trim() : "";
            if (t.matches("[0-9]{1,9}")) return Long.parseLong(t);
            Thread.sleep(100);
        }
        return -1;
    }

    /** Pebble and its DNS server stopped by their PIDs, read again if the start did not get them. */
    static void stopBench() {
        try {
            if (pebblePid <= 0 && base != null) pebblePid = pid(base.resolve("pebble.pid"));
            if (dnsPid <= 0 && base != null) dnsPid = pid(base.resolve("dns.pid"));
            if (leDnsPid <= 0 && base != null) leDnsPid = pid(base.resolve("le-dns.pid"));
        } catch (Exception e) {
            System.out.println("  (bench's PIDs not read: " + e + ")");
        }
        for (long pid : new long[] { pebblePid, dnsPid, leDnsPid }) {
            if (pid <= 0) continue;
            ProcessHandle.of(pid).ifPresent(p -> {
                p.destroy();
                try {
                    p.onExit().get(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Exception e) {
                    System.out.println("  (" + pid + " still running: " + e + ")");
                }
            });
        }
        pebblePid = -1;
        dnsPid = -1;
        leDnsPid = -1;
        benchRunning = false;
    }

    static volatile boolean benchRunning = false;

    /**
     * The bench's ports in use before it starts (Pebble's 14000 and 15000, the name servers' management 8055 and 8056).
     * 12/12/2026: a run ended by timeout left its Pebble and name servers running, and the next run, its own Pebble
     * unable to listen, measured that one, with the earlier run's accounts and validations: five checks failed for it.
     */
    static List<Integer> benchPortsInUse() {
        List<Integer> busy = new java.util.ArrayList<>();
        for (int port : new int[] { 14000, 15000, 8055, 8056 }) {
            try (java.net.Socket s = new java.net.Socket()) {
                s.connect(new java.net.InetSocketAddress("127.0.0.1", port), 1000);
                busy.add(port);
            } catch (java.io.IOException free) {
                // nothing listening: free
            }
        }
        return busy;
    }

    /** acme's home without what the tests leave: a CA bundle in account.conf, the account at Pebble (ca/localhost). */
    static void cleanAcmeHome(String when) {
        Shell.Result r = RunAs.runIn(Duration.ofSeconds(30), AcmeSh.USER, AcmeSh.USER, "/var/db/acme", Map.of("PATH", RunAs.PATH),
                "/usr/bin/sed", "-i", "", "/^CA_BUNDLE=/d", "/var/db/acme/.acme.sh/account.conf");
        String conf = RunAs.run(Duration.ofSeconds(30), AcmeSh.USER, AcmeSh.USER, "/bin/cat", "/var/db/acme/.acme.sh/account.conf").output();
        newAccount();
        check("acme's home without the tests' CA bundle and account " + when + " (" + r.exitCode() + ")", !conf.contains("CA_BUNDLE")
                && !Files.exists(PEBBLE_ACCOUNT, LinkOption.NOFOLLOW_LINKS));
    }

    /** acme.sh's account at Pebble, the bench's server (Let's Encrypt's would be ca/acme-v02.api.letsencrypt.org). */
    static final Path PEBBLE_ACCOUNT = Path.of("/var/db/acme/.acme.sh/ca/localhost");

    /** acme.sh's account at Pebble removed (as acme): the next order registers a new one, with no validation yet. */
    static void newAccount() {
        asAcme("/bin/rm", "-rf", PEBBLE_ACCOUNT.toString());
    }

    /**
     * An order by hand with a new acme.sh account: the server has no validation of it to reuse, so the order asks for a
     * record for every name. Pebble 2.10.3 reuses a valid one 1 time in 100 even with PEBBLE_AUTHZREUSE=0 (wfe.go:
     * {@code rand.Intn(100) > percent}): a check depending on the records asked would otherwise fail by chance.
     */
    static String fresh(String site, AcmeDns.Log log) {
        newAccount();
        return en(SiteAcme.issue(site, false, log));
    }

    // ===================== 2 =====================

    static void refused(FakeCloudflare cf) throws Exception {
        System.out.println("\n== 2. Refused before anything is asked ==");
        String crt = crt(D);
        Path keepHome = AcmeSh.home;
        AcmeSh.home = base;
        String why = en(SiteAcme.issue(D, false, line -> { }));
        AcmeSh.home = keepHome;
        check("acme's home not acme's: acme.sh not installed, said (" + why + ")", why != null && why.contains("acme.sh") && crt(D).equals(crt));
        Path keepProgram = AcmeSh.program;
        AcmeSh.program = base.resolve("no-acme.sh");
        String whyNoProgram = en(SiteAcme.issue(D, false, line -> { }));
        AcmeSh.program = keepProgram;
        check("  no acme.sh program: not installed either (" + whyNoProgram + ")", whyNoProgram != null && whyNoProgram.equals(why) && AcmeSh.installed());
        var keep = CloudflareDns.accounts;
        CloudflareDns.accounts = List::of;
        why = en(SiteAcme.issue(D, false, line -> { }));
        check("no Cloudflare account: said (" + why + ")", why != null && why.contains("Cloudflare"));
        CloudflareDns.accounts = keep;
        cf.zones.clear();
        why = en(SiteAcme.issue(D, false, line -> { }));
        check("a name in no zone of the accounts: said with the name (" + why + ")", why != null && why.contains(D));
        cf.zones.put("bench.test", ZONE_ID);
        DatabaseManager.CloudflareAccount sub = new DatabaseManager.CloudflareAccount();
        sub.id = 8;
        sub.label = "bench-sub";
        sub.apiToken = TOKEN2;
        CloudflareDns.accounts = () -> List.of(ACCOUNT, sub);
        cf.zones2.put("acme-a.bench.test", ZONE_ID2);
        Map<String, AcmeDns.Zone> z = AcmeDns.zones(List.of(D, "www." + D, LONG));
        check("each name in the most specific zone of all the accounts: " + D + " and its www in the second account's zone, " + LONG + " in bench.test",
                z.get(D).zoneName().equals("acme-a.bench.test") && z.get(D).account() == 8 && z.get("www." + D).zoneId().equals(ZONE_ID2)
                        && z.get(LONG).zoneName().equals("bench.test") && z.get(LONG).account() == 7);
        cf.zones2.clear();
        z = AcmeDns.zones(List.of(D));
        check("  the same names with the second account's zone gone: the first account's", z.get(D).zoneName().equals("bench.test") && z.get(D).account() == 7);
        DatabaseManager.CloudflareAccount revoked = new DatabaseManager.CloudflareAccount();
        revoked.id = 9;
        revoked.label = "bench-revoked-\u00e8";
        revoked.apiToken = "bench-token-revoked-0123456789abcdef";
        CloudflareDns.accounts = () -> List.of(revoked);
        cf.posts.set(0);
        why = en(SiteAcme.issue(D, false, line -> { }));
        check("the only account's token refused by Cloudflare: said with the account and Cloudflare's reason (printable, 200 at most), not \"no zone\" (" + why + ")",
                why != null && why.equals(org.daemoxcp.web.i18n.I18n.t("en", "server.acme.cfFailed", Map.of("name", D, "account", "bench-revoked-?",
                        "why", ("Invalid API token ? " + "x".repeat(300)).substring(0, 200) + "..."))));
        check("  nothing written at Cloudflare, nothing asked of acme.sh, the certificate as it was, the state not on",
                cf.posts.get() == 0 && !Files.exists(AcmeSh.folder(D)) && crt(D).equals(crt) && !SiteAcme.state(D).on());
        org.daemoxcp.web.i18n.Translated kept = SiteAcme.state(D).why();
        String shown = SiteAcme.notIssued(kept, Path.of("L"));
        String italian = org.daemoxcp.web.i18n.I18n.t("it", "server.acme.cfFailed", Map.of("name", D, "account", "bench-revoked-?",
                "why", ("Invalid API token ? " + "x".repeat(300)).substring(0, 200) + "..."));
        check("  saved in each language, whatever the language of the one who asked (the test's: Italian), and the job's words go on"
                        + " after the sentence's own full stop (" + shown + ")",
                kept != null && kept.english().equals(why) && kept.in("it").equals(italian) && !italian.equals(why)
                        && SiteAcme.State.of(SiteAcme.state(D).json().toString()).why().equals(kept)
                        && shown.contains(italian + " ") && !twoStops(shown));
        CloudflareDns.accounts = () -> List.of(revoked, ACCOUNT);
        z = AcmeDns.zones(List.of(D));
        check("  another account that holds the zone: its zone, the refused account does not stop the order", z.get(D).account() == 7 && z.get(D).zoneId().equals(ZONE_ID));
        CloudflareDns.accounts = () -> List.of(ACCOUNT);
        var keepClient = CloudflareDns.cf;
        CloudflareDns.cf = new CloudflareManager("http://127.0.0.1:1/client/v4");
        why = en(SiteAcme.issue(D, false, line -> { }));
        CloudflareDns.cf = keepClient;
        String template = org.daemoxcp.web.i18n.I18n.t("en", "server.acme.cfFailed", Map.of("name", D, "account", "bench", "why", "\u0001"));
        int at = template.indexOf('\u0001');
        String reason = why == null || at < 0 || !why.startsWith(template.substring(0, at)) || !why.endsWith(template.substring(at + 1)) ? null
                : why.substring(at, why.length() - (template.length() - at - 1));
        check("Cloudflare not answering at all: said as such, with a reason that is not \"null\" (" + reason + ")",
                reason != null && !reason.isBlank() && !reason.toLowerCase(java.util.Locale.ROOT).contains("null") && !Files.exists(AcmeSh.folder(D)));
        String inItalian = SiteAcme.state(D).why().in("it");
        // The words about Cloudflare are the panel's, sent by the work part as their key and values: in each reader's
        // language, with the exception's kind only, its text in the work part's log (r19). Until 06/12/2026 they were in
        // the work part's language, with the exception's own text.
        String errTemplate = org.daemoxcp.web.i18n.I18n.t("en", "server.cfw.error", Map.of("kind", "\u0001"));
        int kindAt = errTemplate.indexOf('\u0001');
        String kind = reason == null || kindAt < 0 || !reason.startsWith(errTemplate.substring(0, kindAt)) || !reason.endsWith(errTemplate.substring(kindAt + 1)) ? null
                : reason.substring(kindAt, reason.length() - (errTemplate.length() - kindAt - 1));
        check("  the order asked in Italian: the panel's sentence in each language, the words about Cloudflare (\"" + reason
                        + "\") too, the exception's kind only (" + inItalian + ")",
                kind != null && kind.matches("[A-Za-z]{1,80}") && inItalian.equals(org.daemoxcp.web.i18n.I18n.t("it", "server.acme.cfFailed",
                        Map.of("name", D, "account", "bench", "why", org.daemoxcp.web.i18n.I18n.t("it", "server.cfw.error", Map.of("kind", kind))))));
        check("  text from elsewhere kept printable and short: other characters as ?, 200 at most",
                CloudflareDns.plain(" a\u00e8b\n ").equals("a?b") && CloudflareDns.plain("x".repeat(300)).equals("x".repeat(200) + "...") && plainOfNone().isEmpty());
        var failure = CloudflareManager.class.getDeclaredMethod("failure", String.class, Exception.class);
        failure.setAccessible(true);
        List<java.util.logging.LogRecord> logged = new java.util.ArrayList<>();
        java.util.logging.Handler catcher = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) { logged.add(r); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        java.util.logging.Logger cfLog = java.util.logging.Logger.getLogger(CloudflareManager.class.getName());
        cfLog.addHandler(catcher);
        Object boom = failure.invoke(null, "a bench call", new java.io.IOException("boom at /var/db/x"));
        Object closed = failure.invoke(null, "a bench call", new java.nio.channels.ClosedChannelException());
        cfLog.removeHandler(catcher);
        check("  a call that got no answer: the exception's kind only, never its text (r19)",
                boom.equals(CloudflareManager.Reason.of("server.cfw.error", Map.of("kind", "IOException")))
                        && closed.equals(CloudflareManager.Reason.of("server.cfw.error", Map.of("kind", "ClosedChannelException"))));
        check("  its text in the work part's log, with what was asked",
                logged.size() == 2 && logged.get(0).getLevel() == java.util.logging.Level.WARNING && logged.get(0).getMessage().contains("a bench call")
                        && logged.get(0).getThrown() instanceof java.io.IOException io && "boom at /var/db/x".equals(io.getMessage()));
        CloudflareDns.accounts = () -> List.of(ACCOUNT);
        why = en(SiteAcme.issue(LONE, false, line -> { }));
        check("a site whose only name is over 64 characters: refused before the order, with what to do (" + why + ")",
                why != null && why.contains(LONE) && why.contains("www." + LONE) && !Files.exists(SiteAcme.keys.resolve(LONE + ".key")));
        check("  nothing asked of acme.sh, nothing written at Cloudflare, no key made, the certificate as it was",
                cf.posts.get() == 0 && !Files.exists(SiteAcme.keys.resolve(D + ".key")) && crt(D).equals(crt)
                        && !Files.exists(AcmeSh.folder(D)));
        check("  the state: not on (a refused first try does not switch it on), the why kept", !SiteAcme.state(D).on() && !SiteAcme.state(D).ok());

        CloudflareManager.RecordOp r1 = CloudflareDns.cf.addTxtRecord(TOKEN, ZONE_ID, "_acme-challenge.x.bench.test", V1, 60);
        CloudflareManager.RecordOp r2 = CloudflareDns.cf.addTxtRecord(TOKEN, ZONE_ID, "_acme-challenge.x.bench.test", V1, 60);
        check("a TXT record with the same value already there (Cloudflare refuses a second): its id, no second record",
                r1.success && r2.success && r1.recordId.equals(r2.recordId) && cf.posts.get() == 1 && cf.records.size() == 1);
        cf.records.clear();
        FakeCloudflare.dns("clear-txt", new JSONObject().put("host", "_acme-challenge.x.bench.test."));
        cf.posts.set(0);
        cf.names.clear();
        cf.nameServers = new JSONArray(List.of("NS1.Example.org.", "bad name", "ns2.example.org", "x".repeat(300), "n3.example.org", "n4.example.org",
                "n5.example.org", "n6.example.org", "n7.example.org", "n8.example.org", "n9.example.org"));
        CloudflareManager.NameServers ns = CloudflareDns.cf.zoneNameServers(TOKEN, ZONE_ID);
        cf.nameServers = new JSONArray(List.of(NS));
        check("the zone's name servers as Cloudflare says them: host names only, lower case, no final dot, at most 8 (" + ns.names + ")",
                ns.ok && ns.names.equals(List.of("ns1.example.org", "ns2.example.org", "n3.example.org", "n4.example.org", "n5.example.org",
                        "n6.example.org", "n7.example.org", "n8.example.org")));
    }

    // ===================== 3 =====================

    static void order(FakeCloudflare cf) throws Exception {
        System.out.println("\n== 3. A real order on Pebble ==");
        cf.tokens.clear();
        List<String> lines = new ArrayList<>();
        int reloads = NGINX.reloads;
        String why = fresh(D, lines::add);
        String log = String.join("\n", lines);
        check("issued and installed (" + why + ")", why == null);
        if (why != null) System.out.println(log);
        X509Certificate c = PemTls.certificates(crt(D)).get(0);
        check("  the site's certificate is Pebble's, for the name and the alias", c.getIssuerX500Principal().getName().contains("Pebble")
                && PemTls.names(c).containsAll(List.of(D, "www." + D)));
        check("  its key is the site's key", PemTls.check("", crt(D), read(ssl(D).resolve(D + ".key")), "", Instant.now()).errors().isEmpty());
        check("  the chain written apart (Pebble's intermediate), the key root's 0600, nginx reloaded once",
                read(ssl(D).resolve(D + ".ca-bundle.crt")).contains("BEGIN CERTIFICATE") && perms(ssl(D).resolve(D + ".key")).equals("rw-------")
                        && NGINX.reloads == reloads + 1);
        String intermediate = read(ssl(D).resolve(D + ".ca-bundle.crt")), root = read(base.resolve("roots.pem"));
        check("  its chain leads to the trusted root, with the root in the chain too", SiteCertificateCheck.untrusted(crt(D), intermediate, Instant.now()) == null
                && SiteCertificateCheck.untrusted(crt(D), intermediate + root, Instant.now()) == null
                && SiteCertificateCheck.untrusted(crt(D), "", Instant.now()) != null);
        check("  the site's file drawn with the chain (SiteChain's fullchain)", read(VirtualHost.vhosts.resolve(D + ".conf")).contains(D + ".fullchain.crt"));
        check("  two records written at Cloudflare, with the panel's token only, both removed", cf.posts.get() == 2 && cf.records.isEmpty()
                && cf.tokens.equals(java.util.Set.of(TOKEN)) && cf.names.equals(java.util.Set.of("_acme-challenge." + D, "_acme-challenge.www." + D)));
        check("  nothing left to remove (the remembered list empty)", AcmeDns.pending().isEmpty() && SETTINGS.getOrDefault(AcmeDns.PENDING, "").isEmpty());
        check("  the order's key and request removed once installed", !Files.exists(SiteAcme.keys.resolve(D + ".key"))
                && !Files.exists(SiteAcme.requests.resolve(D + ".csr")));
        check("  root's folders: keys 0700 root:wheel, requests 0750 root:acme, logs 0700", owner(SiteAcme.keys).equals("root:wheel rwx------")
                && owner(SiteAcme.requests).equals("root:acme rwxr-x---") && owner(SiteAcme.logs).equals("root:wheel rwx------"));
        String inAcme = run(base, 30, "/bin/ls", "-la", AcmeSh.folder(D).toString());
        check("  acme's folder holds certificates and no key (" + inAcme.replace("\n", " | ").replaceAll("\\s+", " ") + ")",
                inAcme.contains("fullchain.cer") && !inAcme.contains(".key"));
        check("  the state: on, done, by hand", SiteAcme.state(D).on() && SiteAcme.state(D).ok() && !SiteAcme.state(D).automatic());
        check("  the log says the zone, the records, the wait, the checks", log.contains("zone bench.test") && log.contains("written at Cloudflare")
                && log.contains("every name server answers") && log.contains("chained to a root the system trusts") && log.contains("== DONE"));
        check("  the page's answer: the end, the issuer, Let's Encrypt on, acme.sh installed",
                SiteCertificate.inUse(D).optBoolean("letsEncrypt")
                        && SiteCertificate.inUse(D).optString("issuer").contains("Pebble"));

        // Pebble started again forgets every account: acme.sh's saved one is unknown to it, as when Let's Encrypt no
        // longer knows an account. The panel registers it again before the order.
        stopBench();
        startBench(0);
        lines.clear();
        why = en(SiteAcme.issue(LONG, false, lines::add));   // the saved account kept: Pebble no longer knows it
        if (why != null) System.out.println(String.join("\n", lines));
        check("the server no longer knows acme.sh's account: registered again before the order", why == null
                && String.join("\n", lines).contains("acme.sh: Registered"));
        check("a name over 64 characters with its alias (no subject in the request, both names in subjectAltName): issued (" + why + ")",
                why == null && PemTls.names(PemTls.certificates(crt(LONG)).get(0)).containsAll(List.of(LONG, "www." + LONG)));
        lines.clear();
        why = fresh(C, lines::add);
        if (why != null) System.out.println(String.join("\n", lines));
        check("a site with one short name (its subject and its only name): issued (" + why + ")",
                why == null && PemTls.names(PemTls.certificates(crt(C)).get(0)).equals(List.of(C)) && read(ssl(C).resolve(C + ".ca-bundle.crt")).contains("BEGIN"));

        // Let's Encrypt keeps a name validated for a while: an order for names still validated asks for no record and
        // acme.sh issues at once (it ends with 0). Pebble told to reuse every validation, then started again without.
        stopBench();
        startBench(100);
        lines.clear();
        String first = fresh(C, lines::add);
        String keyBefore = read(ssl(C).resolve(C + ".key"));
        int posts = cf.posts.get();
        lines.clear();
        why = en(SiteAcme.issue(C, false, lines::add));
        if (why != null) System.out.println(String.join("\n", lines));
        check("every name still validated: issued at once, no record at Cloudflare (" + first + ", " + why + ")", first == null && why == null
                && String.join("\n", lines).contains("every name was still validated: issued at once") && cf.posts.get() == posts
                && String.join("\n", lines).contains("== DONE"));
        check("  a new key, and the certificate is for it", !read(ssl(C).resolve(C + ".key")).equals(keyBefore)
                && PemTls.check("", crt(C), read(ssl(C).resolve(C + ".key")), "", Instant.now()).errors().isEmpty());
        stopBench();
        startBench(0);
    }

    // ===================== 4 =====================

    static void renewal(FakeCloudflare cf) throws Exception {
        System.out.println("\n== 4. Renewal ==");
        X509Certificate c = PemTls.certificates(crt(D)).get(0);
        Instant end = c.getNotAfter().toInstant();
        SiteAcme.clock = () -> end.minus(Duration.ofDays(31));
        check("31 days before the end: not due", !SiteAcme.due(D));
        SiteAcme.clock = () -> end.minus(Duration.ofDays(29));
        check("29 days before the end: due", SiteAcme.due(D));
        String keyBefore = read(ssl(D).resolve(D + ".key"));
        int posts = cf.posts.get();
        newAccount();
        List<String> renewed = SiteAcme.renewDue();
        check("renewDue renews the due sites Let's Encrypt renews (" + renewed + ")", renewed.contains(D) && renewed.contains(LONG) && renewed.contains(C));
        check("  a new key (never the old one again), a new certificate for it", !read(ssl(D).resolve(D + ".key")).equals(keyBefore)
                && PemTls.check("", crt(D), read(ssl(D).resolve(D + ".key")), "", Instant.now()).errors().isEmpty() && cf.posts.get() > posts);
        check("  the state: done, automatic", SiteAcme.state(D).ok() && SiteAcme.state(D).automatic());
        check("  a site Let's Encrypt does not renew left alone", !renewed.contains("acme-b.bench.test"));
        check("  the renewals' log on disk", count(SiteAcme.logs) > 0);
        // Stopped by hand while its renewal ran: the renewal that installs its certificate leaves it stopped.
        SiteAcme.stop(D);
        String whyStopped = en(SiteAcme.issue(D, true, line -> { }));
        check("a site stopped meanwhile, renewed all the same (" + whyStopped + "): it stays stopped, the try done and automatic",
                whyStopped == null && !SiteAcme.state(D).on() && SiteAcme.state(D).ok() && SiteAcme.state(D).automatic());
        SiteAcme.save(D, new SiteAcme.State(true, SiteAcme.state(D).last(), true, null, true));

        var keepReader = RestartLock.reader;
        try {
            SiteAcme.clock = () -> end.minus(Duration.ofDays(29));
            int before = cf.posts.get();
            RestartLock.reader = now -> new RestartLock.State(true, now + 60_000, true);
            RestartLock.forget();
            boolean waits = SiteAcme.due(D) && SiteAcme.renewDue().isEmpty() && cf.posts.get() == before;
            RestartLock.reader = now -> RestartLock.State.UNKNOWN;
            RestartLock.forget();
            boolean waitsUnknown = SiteAcme.renewDue().isEmpty() && cf.posts.get() == before;
            check("a restart scheduled: the daily round starts nothing, even with sites due; whether one is not known: nothing either",
                    waits && waitsUnknown);
        } finally {
            RestartLock.reader = keepReader;
            RestartLock.forget();
        }

        SiteAcme.save(D, new SiteAcme.State(true, SiteAcme.clock.get().minus(Duration.ofHours(1)).toString(), false, org.daemoxcp.web.i18n.Translated.words("planted"), true));
        check("an automatic try failed an hour ago: not tried again yet", SiteAcme.failedRecently(D) && !SiteAcme.renewDue().contains(D));
        SiteAcme.save(D, new SiteAcme.State(true, SiteAcme.clock.get().minus(Duration.ofHours(21)).toString(), false, org.daemoxcp.web.i18n.Translated.words("planted"), true));
        check("  21 hours ago: tried again", !SiteAcme.failedRecently(D));
        SiteAcme.save(D, new SiteAcme.State(true, SiteAcme.clock.get().minus(Duration.ofHours(1)).toString(), false, org.daemoxcp.web.i18n.Translated.words("planted"), false));
        check("  a try by hand that failed does not hold the renewal back", !SiteAcme.failedRecently(D));
        SiteAcme.clock = Instant::now;
        SiteAcme.save(D, new SiteAcme.State(true, Instant.now().toString(), true, null, false));
    }

    // ===================== 5 =====================

    static void failures(FakeCloudflare cf) throws Exception {
        System.out.println("\n== 5. Failures: the certificate as it was, nothing left at Cloudflare ==");
        String crt = crt(D), key = read(ssl(D).resolve(D + ".key"));
        List<String> lines = new ArrayList<>();

        // The panel's question finds the value at the zone's name servers, Let's Encrypt asks one that still has another
        // (a late server of the zone): Let's Encrypt refuses the order, and the panel says it in the server's words.
        FakeCloudflare.leSeesOther = true;
        String why = fresh(D, lines::add);
        FakeCloudflare.leSeesOther = false;
        if (why == null || !why.contains("Correct value not found")) System.out.println(String.join("\n", lines));
        check("Let's Encrypt finds another value than the panel saw: not issued, said in the server's words, the records removed, the certificate as it was ("
                + why + ")", why != null && why.startsWith("Let's Encrypt did not issue the certificate: acme.sh ended with 1 (")
                && why.contains(": Correct value not found for DNS challenge)") && cf.records.isEmpty()
                && AcmeDns.pending().isEmpty() && crt(D).equals(crt) && SiteAcme.state(D).on() && !SiteAcme.state(D).ok());
        check("  no certificate for the order's key: the key and its request removed", noOrderKey(D));
        lines.clear();

        // The server refuses the account (here: no server where it is said to be).
        String keepServer = AcmeSh.server;
        AcmeSh.server = "https://localhost:14099/dir";
        why = fresh(D, line -> { });
        AcmeSh.server = keepServer;
        check("Let's Encrypt not reached for the account: said, nothing written at Cloudflare, the key and its request removed, the certificate as it was ("
                + why + ")", why != null && why.startsWith("acme.sh's account not known to Let's Encrypt: ") && cf.records.isEmpty()
                && AcmeDns.pending().isEmpty() && noOrderKey(D) && crt(D).equals(crt));

        cf.refuseAfter = 1;
        why = fresh(D, line -> { });
        cf.refuseAfter = -1;
        check("Cloudflare refuses the second record: said, the first removed, the key and its request removed (" + why + ")", why != null
                && why.contains("Cloudflare did not write") && cf.records.isEmpty() && AcmeDns.pending().isEmpty() && noOrderKey(D) && crt(D).equals(crt));
        org.daemoxcp.web.i18n.Translated kept = SiteAcme.state(D).why();
        String shown = SiteAcme.notIssued(kept, Path.of("L"));
        check("  a reason with Cloudflare's words ends with one full stop, saved so in each language, and the job's words read on (" + shown + ")",
                why != null && why.endsWith(".") && !twoStops(why) && kept != null && kept.english().equals(why) && kept.in("it").endsWith(".")
                        && kept.in("it").startsWith(org.daemoxcp.web.i18n.I18n.t("it", "server.acme.why.cfNotWritten", Map.of("name", "@", "why", "")).split("@")[0]) && shown.contains(kept.in("it") + " ") && !twoStops(shown));
        check("  a reason ends with one full stop: added to words without one, \"?\", \"!\" and \"...\" kept; empty: nothing",
                SiteAcme.sentence(" x ").equals("x.") && SiteAcme.sentence("x.").equals("x.") && SiteAcme.sentence("x?").equals("x?")
                        && SiteAcme.sentence("x!").equals("x!") && SiteAcme.sentence("x...").equals("x...") && SiteAcme.sentence(" ").isEmpty());
        StringBuilder each = new StringBuilder();
        boolean oneStop = true;
        for (String lang : org.daemoxcp.web.i18n.I18n.LANGUAGES) {
            org.daemoxcp.web.i18n.I18n.setCurrent(lang);
            try {
                String own = SiteAcme.notIssued(org.daemoxcp.web.i18n.Translated.of("server.acme.why.error", Map.of("why", "boom")), Path.of("L"));
                String panels = SiteAcme.notIssued(org.daemoxcp.web.i18n.Translated.of("server.acme.noAccount"), Path.of("L"));
                oneStop &= own.contains(org.daemoxcp.web.i18n.I18n.t(lang, "server.acme.why.error", Map.of("why", "boom")) + ". ") && !twoStops(own)
                        && panels.contains(org.daemoxcp.web.i18n.I18n.t(lang, "server.acme.noAccount") + " ") && !twoStops(panels);
                each.append(lang).append(": ").append(own).append(' ');
            } finally {
                org.daemoxcp.web.i18n.I18n.clearCurrent();
            }
        }
        check("  in every language, an error of the job's own and a sentence of the panel's: one full stop before what follows (" + each.toString().trim() + ")", oneStop);

        // The name servers still answer with values of an earlier order, for both names: not the ones asked, not seen
        // (with one name only, the other's silence hid a check that took any answer).
        FakeCloudflare.dns("set-txt", new JSONObject().put("host", "_acme-challenge.www." + D + ".").put("value", V1));
        FakeCloudflare.dns("set-txt", new JSONObject().put("host", "_acme-challenge." + D + ".").put("value", V1));
        cf.toDns = false;
        AcmeDns.waitFor = Duration.ofSeconds(4);
        why = fresh(D, line -> { });
        cf.toDns = true;
        FakeCloudflare.dns("clear-txt", new JSONObject().put("host", "_acme-challenge.www." + D + "."));
        FakeCloudflare.dns("clear-txt", new JSONObject().put("host", "_acme-challenge." + D + "."));
        AcmeDns.waitFor = Duration.ofSeconds(60);
        check("the name servers answer only with an earlier order's values: never seen, said, the records removed, acme.sh not told to finish (" + why + ")", why != null
                && why.contains("still does not answer") && cf.records.isEmpty() && AcmeDns.pending().isEmpty() && noOrderKey(D) && crt(D).equals(crt));
        String probe = "_acme-challenge.probe.bench.test";
        FakeCloudflare.dns("set-txt", new JSONObject().put("host", probe + ".").put("value", V2));
        boolean another = CloudflareDns.answers(NS, probe, V1), itsOwn = CloudflareDns.answers(NS, probe, V2);
        FakeCloudflare.dns("clear-txt", new JSONObject().put("host", probe + "."));
        boolean none = CloudflareDns.answers(NS, probe, V2);
        check("  asked directly, the zone's name server: another value is not the one asked, its own is, no record is not (" + another + ", " + itsOwn
                + ", " + none + ")", !another && itsOwn && !none);

        cf.refuseDelete = true;
        why = fresh(D, line -> { });
        cf.refuseDelete = false;
        check("a record Cloudflare does not remove: remembered (" + AcmeDns.pending().size() + "), the certificate installed all the same (" + why + ")",
                why == null && AcmeDns.pending().size() == 2 && cf.records.size() == 2);
        List<String> renewedNow = SiteAcme.renewDue();
        check("  removed by the daily round even when no site is due (" + renewedNow + "): none left, said in its log", renewedNow.isEmpty()
                && cf.records.isEmpty() && AcmeDns.pending().isEmpty() && newestLog().contains("left by an order that did not end"));
        cf.refuseDelete = true;
        why = fresh(D, line -> { });
        cf.refuseDelete = false;
        check("  once more, two left (" + why + ")", why == null && AcmeDns.pending().size() == 2 && cf.records.size() == 2);
        crt = crt(D);
        key = read(ssl(D).resolve(D + ".key"));

        NGINX.ok = false;
        int posts = cf.posts.get();
        why = fresh(D, line -> { });
        NGINX.ok = true;
        check("nginx refuses the install: said, the certificate, the key and the file as they were (" + why + ")", why != null && why.contains("not installed")
                && crt(D).equals(crt) && read(ssl(D).resolve(D + ".key")).equals(key) && perms(ssl(D).resolve(D + ".key")).equals("rw-------"));
        check("  the order's key kept for the next try, root's 0600; its request root:acme 0640 (" + owner(SiteAcme.keys.resolve(D + ".key")) + ", "
                + owner(SiteAcme.requests.resolve(D + ".csr")) + ")", owner(SiteAcme.keys.resolve(D + ".key")).equals("root:wheel rw-------")
                && owner(SiteAcme.requests.resolve(D + ".csr")).equals("root:acme rw-r-----"));
        check("  the records left by the order before removed before this one: none left", cf.records.isEmpty() && AcmeDns.pending().isEmpty());
        // nginx accepts the files but its reload fails (rc.d's own test, or the signal not taken): said as such.
        NGINX.reloadOk = false;
        why = en(SiteAcme.issue(D, false, line -> { }));
        NGINX.reloadOk = true;
        check("  nginx's reload refused: not installed, said as the reload (" + why + "), the certificate and the key as they were",
                why != null && why.contains("nginx did not reload") && crt(D).equals(crt) && read(ssl(D).resolve(D + ".key")).equals(key));
        lines.clear();
        int postsAfterFailure = cf.posts.get();
        why = fresh(D, lines::add);
        check("  the next try installs the certificate acme.sh already has, without a new order (" + why + ")", why == null
                && String.join("\n", lines).contains("without a new order") && cf.posts.get() == postsAfterFailure && postsAfterFailure > posts
                && !crt(D).equals(crt));
        crt = crt(D);

        List<Path> roots = SiteChain.systemRoots;
        SiteChain.systemRoots = List.of(Files.writeString(base.resolve("other-roots.pem"), read(ssl(D).resolve(D + ".crt"))));
        why = fresh(D, line -> { });
        SiteChain.systemRoots = roots;
        check("a chain that leads to no root the system trusts: refused (" + why + ")", why != null && why.contains("does not chain") && crt(D).equals(crt));
        // That refusal kept its key: the next try would install the same certificate without a new order. Gone, for what follows.
        Files.deleteIfExists(SiteAcme.keys.resolve(D + ".key"));

        Path secret = Files.writeString(base.resolve("root-only.pem"), "-----BEGIN CERTIFICATE-----\nROOTONLY\n-----END CERTIFICATE-----\n");
        Files.setPosixFilePermissions(secret, PosixFilePermissions.fromString("rw-------"));
        asAcme("/bin/ln", "-sf", secret.toString(), AcmeSh.folder(D).resolve("fullchain.cer").toString());
        check("a link in acme's folder to a file of root's: read as acme, so not read at all", AcmeSh.chain(D) == null);
        asAcme("/bin/rm", "-f", AcmeSh.folder(D).resolve("fullchain.cer").toString());
        asAcme("/bin/cp", AcmeSh.folder(LONG).resolve("fullchain.cer").toString(), AcmeSh.folder(D).resolve("fullchain.cer").toString());
        Files.writeString(SiteAcme.keys.resolve(D + ".key"), read(ssl(LONG).resolve(LONG + ".key")));
        lines.clear();
        posts = cf.posts.get();
        why = fresh(D, lines::add);
        check("another site's certificate and key in their place: not taken as this site's, a new order made (" + why + ")", why == null
                && !String.join("\n", lines).contains("without a new order") && cf.posts.get() > posts
                && PemTls.names(PemTls.certificates(crt(D)).get(0)).contains(D));

        String before = crt(D);
        why = en(SiteAcme.checked(D, read(ssl(LONG).resolve(LONG + ".crt")) + read(ssl(LONG).resolve(LONG + ".ca-bundle.crt")),
                read(ssl(LONG).resolve(LONG + ".key")), List.of(D, "www." + D), line -> { }).why());
        check("a chain acme.sh hands over that is not this site's (acme's folder is acme's): refused, nothing written (" + why + ")",
                why != null && why.contains("does not fit") && crt(D).equals(before));

        // The remembered list read back from the panel's settings: an entry never decides alone what Cloudflare removes.
        String other = String.format("%032x", 0xdead01L), aRecord = String.format("%032x", 0xdead02L), wrong = String.format("%032x", 0xdead03L);
        String name = "_acme-challenge." + D;
        cf.records.put(other, new JSONObject().put("id", other).put("type", "TXT").put("name", name).put("content", V2));
        cf.records.put(aRecord, new JSONObject().put("id", aRecord).put("type", "A").put("name", "www.bench.test").put("content", "192.0.2.1"));
        // A CNAME of the name whose content is the remembered value itself (a record edited under the same id): only its
        // type tells it from the order's TXT.
        cf.records.put(wrong, new JSONObject().put("id", wrong).put("type", "CNAME").put("name", name).put("content", V1));
        JSONArray crafted = new JSONArray()
                .put(new JSONObject().put("account", 7).put("zone", ZONE_ID).put("record", other).put("name", name).put("value", V1))
                .put(new JSONObject().put("account", 7).put("zone", ZONE_ID).put("record", aRecord).put("name", name).put("value", V1))
                .put(new JSONObject().put("account", 7).put("zone", ZONE_ID).put("record", wrong).put("name", name).put("value", V1))
                .put(new JSONObject().put("account", 7).put("zone", ZONE_ID).put("record", aRecord).put("name", "www.bench.test").put("value", V1))
                .put(new JSONObject().put("account", 7).put("zone", ZONE_ID).put("record", other).put("name", name).put("value", V2 + "+"));
        SETTINGS.put(AcmeDns.PENDING, crafted.toString());
        check("remembered entries not of a challenge (another name, a value that is not one) left out of the list", AcmeDns.pending().size() == 3);
        int deletes = cf.deletes.get();
        lines.clear();
        AcmeDns.removeLeftovers(lines::add);
        check("  a TXT of the name with another value, an A of another name, a CNAME of the name with the value: none removed, all forgotten",
                cf.deletes.get() == deletes && cf.records.size() == 3 && AcmeDns.pending().isEmpty()
                        && String.join("\n", lines).contains("not the order's") && String.join("\n", lines).contains("no longer at Cloudflare"));
        cf.records.clear();

        Path elsewhere = Files.createDirectories(base.resolve("elsewhere")), link = base.resolve("keys-link");
        Files.setPosixFilePermissions(elsewhere, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.createSymbolicLink(link, elsewhere);
        Path keepKeys = SiteAcme.keys;
        SiteAcme.keys = link;
        posts = cf.posts.get();
        try {
            why = fresh(D, line -> { });
        } finally {
            SiteAcme.keys = keepKeys;
        }
        check("root's folder of the keys a link: refused before the order, nothing made where it leads, its rights as they were (" + why + ")",
                why != null && why.contains("not a folder") && count(elsewhere) == 0 && owner(elsewhere).equals("root:wheel rwxr-xr-x") && cf.posts.get() == posts);

        Files.writeString(SiteAcme.keys.resolve(D + ".key"), read(ssl(D).resolve(D + ".key")));
        SiteAcme.clock = () -> Instant.now().plus(Duration.ofDays(20000));
        String expired = SiteCertificateCheck.problems(D, "www." + D, crt(D), read(ssl(D).resolve(D + ".key")), "", SiteAcme.clock.get());
        SiteAcme.clock = Instant::now;
        check("a certificate that has ended is refused by the same check (" + expired + ")", expired != null);
        Files.deleteIfExists(SiteAcme.keys.resolve(D + ".key"));
    }

    static void asAcme(String... cmd) {
        Shell.Result r = RunAs.runIn(Duration.ofSeconds(30), AcmeSh.USER, AcmeSh.USER, "/var/db/acme", Map.of("PATH", RunAs.PATH), cmd);
        if (!r.success()) System.out.println("  (as acme: " + String.join(" ", cmd) + " -> " + r.outputTrim() + ")");
    }

    // ===================== 6 =====================

    static void bounded() throws Exception {
        System.out.println("\n== 6. acme.sh's output and time bounded ==");
        AcmeSh.Run r = AcmeSh.bounded(Duration.ofSeconds(30), RunAs.argv(AcmeSh.USER, AcmeSh.USER, List.of("/usr/bin/yes")));
        check("more than a megabyte: stopped, said (" + r.why() + ")", r.tooLong() && !r.ok() && r.output().length() <= AcmeSh.MAX_OUTPUT);
        Thread.sleep(500);
        check("  no yes of acme's left", run(base, 10, "/bin/pgrep", "-U", "acme", "-x", "yes").isBlank());
        long t0 = System.nanoTime();
        r = AcmeSh.bounded(Duration.ofSeconds(2), RunAs.argv(AcmeSh.USER, AcmeSh.USER, List.of("/bin/sh", "-c", "/bin/sleep 61 & /bin/sleep 62")));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        Thread.sleep(500);
        check("past its time: stopped in " + ms + " ms, with what it started (" + r.why() + ")", r.timedOut() && ms < 15000
                && run(base, 10, "/bin/pgrep", "-U", "acme", "-x", "sleep").isBlank());
    }

    // ===================== 7 =====================

    // ===================== 6b =====================

    /**
     * A new site's certificate, got before anything of the site is written (CreateVhost makes the site after it), and
     * new aliases on a site Let's Encrypt renews: one order for the names, the site's file drawn with them (VHOST-OVERHAUL.md
     * stage 5).
     */
    static void forNew(FakeCloudflare cf) throws Exception {
        System.out.println("\n== 6b. A new site's certificate, then new aliases (VHOST-OVERHAUL.md stage 5) ==");
        List<String> lines = new ArrayList<>();
        int reloads = NGINX.reloads, posts = cf.posts.get();
        SiteAcme.Obtained got = SiteAcme.obtainForNew(N, List.of(N, "www." + N), lines::add);
        String log = String.join("\n", lines);
        if (got.why() != null) System.out.println(log);
        check("got before the site exists (" + (got.why() == null ? "" : got.why().english()) + ")", got.why() == null && !VirtualHost.exists(N));
        X509Certificate c = got.why() == null ? PemTls.certificates(got.leaf()).get(0) : null;
        check("  for both names, its key the order's, the chain apart", c != null && PemTls.names(c).containsAll(List.of(N, "www." + N))
                && PemTls.check("", got.leaf(), got.keyPem(), "", Instant.now()).errors().isEmpty() && got.issuers().contains("BEGIN CERTIFICATE")
                && !got.issuers().contains(got.leaf().strip()));
        check("  nothing of the site written, nginx not reloaded, both records written and removed", !Files.exists(sites.resolve(N))
                && !Files.exists(VirtualHost.vhosts.resolve(N + ".conf")) && NGINX.reloads == reloads && cf.posts.get() == posts + 2 && cf.records.isEmpty());
        check("  the order's key kept for the making, root's 0600; no state yet", perms(SiteAcme.keys.resolve(N + ".key")).equals("rw-------")
                && !SiteAcme.state(N).on() && SETTINGS.getOrDefault(SiteAcme.KEY + N, "").isEmpty());
        check("  the log ends saying it was got, in English", log.endsWith("== GOT: the certificate for " + N + ", www." + N));
        // The state that cannot be saved (the database down): made refuses, and the order's key stays for a try by hand.
        SitePhp.Settings saving = SitePhp.settings;
        SitePhp.settings = new SitePhp.Settings() {
            @Override public String get(String key) { return saving.get(key); }
            @Override public void set(String key, String value) { throw new IllegalStateException("the settings cannot be written"); }
        };
        boolean csrThere = Files.exists(SiteAcme.requests.resolve(N + ".csr")), refused = false;
        try {
            SiteAcme.made(N);
        } catch (IllegalStateException e) {
            refused = true;
        } finally {
            SitePhp.settings = saving;
        }
        check("made with its state not saved: refused, the order's key and request kept, no state", refused
                && Files.exists(SiteAcme.keys.resolve(N + ".key")) && Files.exists(SiteAcme.requests.resolve(N + ".csr")) == csrThere && !SiteAcme.state(N).on());
        SiteAcme.made(N);
        check("made: the order's key and request gone, renewed by the panel from now on (on, done, by hand)",
                !Files.exists(SiteAcme.keys.resolve(N + ".key")) && !Files.exists(SiteAcme.requests.resolve(N + ".csr"))
                        && SiteAcme.state(N).on() && SiteAcme.state(N).ok() && !SiteAcme.state(N).automatic());
        SiteAcme.forget(N);
        check("forgotten (a making undone): no state, no key, no request, acme.sh's folder gone", !SiteAcme.state(N).on()
                && !Files.exists(SiteAcme.keys.resolve(N + ".key")) && !Files.exists(SiteAcme.requests.resolve(N + ".csr"))
                && !Files.exists(AcmeSh.folder(N), LinkOption.NOFOLLOW_LINKS));

        String unknown = "acme-new.nozone.test";
        lines.clear();
        posts = cf.posts.get();
        got = SiteAcme.obtainForNew(unknown, List.of(unknown), lines::add);
        String why = got.why() == null ? null : got.why().english();
        check("a name in no zone of the panel's Cloudflare accounts: not got, said in one sentence, nothing written (" + why + ")",
                why != null && got.leaf() == null && got.keyPem() == null && why.endsWith(".") && !why.endsWith("..") && cf.posts.get() == posts
                        && !Files.exists(SiteAcme.keys.resolve(unknown + ".key")) && String.join("\n", lines).endsWith("== NOT GOT: " + why));
        got = SiteAcme.obtainForNew(N, List.of("www." + N, N), line -> { });
        check("  the names not starting with the site's own: refused, nothing asked", got.why() != null && got.leaf() == null
                && cf.posts.get() == posts && !Files.exists(SiteAcme.keys.resolve(N + ".key")));
        got = SiteAcme.obtainForNew(N, List.of(N, "www." + N + "."), line -> { });
        check("  a name Let's Encrypt cannot be asked for: refused, nothing asked", got.why() != null && cf.posts.get() == posts);

        // New aliases on a site Let's Encrypt renews: the certificate for all of them first, then the site's file with them.
        String before = crt(D), shop = "shop." + D;
        lines.clear();
        why = en(SiteAcme.issue(D, List.of("www." + D, shop), false, lines::add));
        if (why != null) System.out.println(String.join("\n", lines));
        check("new aliases on a Let's Encrypt site: one order for the three names, installed (" + why + ")", why == null && !crt(D).equals(before)
                && PemTls.names(PemTls.certificates(crt(D)).get(0)).containsAll(List.of(D, "www." + D, shop)));
        check("  the site's file drawn with them (its settings too), the state done", read(VirtualHost.vhosts.resolve(D + ".conf")).contains(shop)
                && SiteConfig.settings(D).aliases().contains(shop) && SiteAcme.state(D).ok());
        before = crt(D);
        String conf = read(VirtualHost.vhosts.resolve(D + ".conf"));
        posts = cf.posts.get();
        why = en(SiteAcme.issue(D, List.of("www." + D, "shop.nozone.test"), false, line -> { }));
        check("  an alias in no zone of the panel's: refused, said, the certificate and the file as they were (" + why + ")", why != null
                && crt(D).equals(before) && read(VirtualHost.vhosts.resolve(D + ".conf")).equals(conf) && cf.posts.get() == posts);
    }

    static void forgotten() throws Exception {
        System.out.println("\n== 7. Pasted, deleted ==");
        String inUse = SiteAcme.certificateInUse(C);
        check("the form saved again with the certificate in use pastes nothing: the same certificate, even with its chain after it",
                inUse.equals(crt(C)) && SiteAcme.sameCertificate(inUse, crt(C)) && SiteAcme.sameCertificate(inUse, crt(C) + read(ssl(C).resolve(C + ".ca-bundle.crt")))
                        && SiteAcme.sameCertificate(inUse, "\n" + crt(C).replace("\n", "\r\n")));
        check("  another certificate, an intermediate first, a broken text or none: not the same", !SiteAcme.sameCertificate(inUse, crt(LONG))
                && !SiteAcme.sameCertificate(inUse, read(ssl(C).resolve(C + ".ca-bundle.crt")) + crt(C)) && !SiteAcme.sameCertificate(inUse, "x")
                && !SiteAcme.sameCertificate(inUse, "") && !SiteAcme.sameCertificate(null, inUse) && SiteAcme.certificateInUse("nothing.bench.test").isEmpty());
        SiteAcme.pasted(LONG);
        check("a certificate pasted: no longer renewed (state off, the last try kept)", !SiteAcme.on(LONG) && !SiteAcme.state(LONG).last().isEmpty());
        Files.writeString(SiteAcme.keys.resolve(D + ".key"), "x");
        SiteAcme.forget(D);
        check("a site deleted: its state, the order's key and acme.sh's folder gone", SETTINGS.getOrDefault(SiteAcme.KEY + D, "").isEmpty()
                && !Files.exists(SiteAcme.keys.resolve(D + ".key")) && !Files.exists(AcmeSh.folder(D), LinkOption.NOFOLLOW_LINKS));
        JSONArray report = SiteAcme.reportLines(100000);
        JSONObject pastedLine = null, leLine = null;
        for (int i = 0; i < report.length(); i++) {
            JSONObject o = report.getJSONObject(i);
            if (o.getString("site").equals(LONG)) pastedLine = o;
            if (o.getString("site").equals(C)) leLine = o;
        }
        String le = org.daemoxcp.web.i18n.I18n.tr("server.report.site.le"), notRenewed = org.daemoxcp.web.i18n.I18n.tr("server.report.site.notRenewed");
        check("the report lists each site's certificate with its source: Let's Encrypt, or not renewed by the panel (" + pastedLine + ", " + leLine + ")",
                pastedLine != null && leLine != null && !le.startsWith("server.") && !notRenewed.startsWith("server.")
                        && !pastedLine.getBoolean("letsEncrypt") && pastedLine.getString("text").contains(notRenewed) && !pastedLine.getString("text").contains(le)
                        && leLine.getBoolean("letsEncrypt") && leLine.getString("text").contains(le) && !leLine.getString("text").contains(notRenewed)
                        && report.toString().contains("acme-b.bench.test"));
        SiteAcme.State keep = SiteAcme.state(C);
        String longWhy = "Let's Encrypt did not issue the certificate: " + "y".repeat(300) + ".";
        SiteAcme.save(C, new SiteAcme.State(true, keep.last(), false, org.daemoxcp.web.i18n.Translated.words(longWhy), true));
        JSONObject failedLine = null;
        report = SiteAcme.reportLines(100000);
        for (int i = 0; i < report.length(); i++) if (report.getJSONObject(i).getString("site").equals(C)) failedLine = report.getJSONObject(i);
        SiteAcme.save(C, keep);
        String cut = ReportData.shorten(longWhy, 200);
        check("  a renewal failed: the line says it, a long reason cut as the report cuts, saying how much is left (" + failedLine + ")",
                failedLine != null && !failedLine.getBoolean("lastOk") && cut.length() < longWhy.length()
                        && failedLine.getString("text").endsWith(org.daemoxcp.web.i18n.I18n.tr("server.report.site.lastFailed", Map.of("why", cut))));
        SiteAcme.save(C, new SiteAcme.State(true, keep.last(), false, new AcmeSh.Run(7, "", false, false).why(), true));
        JSONObject italianLine = null;
        org.daemoxcp.web.i18n.I18n.setCurrent("it");
        try {
            report = SiteAcme.reportLines(100000);
        } finally {
            org.daemoxcp.web.i18n.I18n.clearCurrent();
        }
        SiteAcme.save(C, keep);
        for (int i = 0; i < report.length(); i++) if (report.getJSONObject(i).getString("site").equals(C)) italianLine = report.getJSONObject(i);
        String italianWhy = org.daemoxcp.web.i18n.I18n.t("it", "server.acme.why.exit", Map.of("code", 7));
        check("  read in Italian: the reason in Italian, in the line and on its own, never the English one (" + italianLine + ")", italianLine != null
                && italianLine.getString("why").equals(italianWhy) && italianLine.getString("text").endsWith(
                        org.daemoxcp.web.i18n.I18n.t("it", "server.report.site.lastFailed", Map.of("why", italianWhy))));
    }

    // ===================== 7b =====================

    static void acmeLog() throws Exception {
        System.out.println("\n== 7b. acme.sh's own log rotated ==");
        Path keepConf = AcmeLog.conf, keepPackage = AcmeLog.packageConf, keepProgram = AcmeSh.program;
        Path sample = Path.of("/usr/local/etc/newsyslog.conf.d/acme.sh.conf.sample");   // the package's file as it installs it
        Path dir = Files.createTempDirectory(base, "newsyslog.");
        HandEdits.in(Files.createDirectories(dir.resolve("notes")));    // another folder than the renewals' of before: nothing noted of it
        try {
            AcmeLog.conf = dir.resolve("daemoxcp-acme.conf");
            AcmeLog.packageConf = dir.resolve("acme.sh.conf");
            Files.copy(sample, AcmeLog.packageConf);
            check("the package's newsyslog file as installed rotates nothing (its line commented out)", read(sample).contains("#/var/log/acme.sh.log")
                    && !AcmeLog.rotates(read(AcmeLog.packageConf)));
            boolean wrote = AcmeLog.ensure();
            check("acme.sh installed: the panel's file written, root's rw-r--r-- (" + owner(AcmeLog.conf) + ")", wrote && read(AcmeLog.conf).equals(AcmeLog.text())
                    && owner(AcmeLog.conf).equals("root:wheel rw-r--r--"));
            check("  the second time, nothing", !AcmeLog.ensure());
            String n = run(base, 30, "/usr/sbin/newsyslog", "-nv", "-f", AcmeLog.conf.toString());
            check("  newsyslog reads it: acme.sh's log, 14 kept, bzip2, no error (" + n.strip().replace("\n", " | ") + ")",
                    n.contains("/var/log/acme.sh.log <14J>") && !n.toLowerCase().contains("error"));
            Files.writeString(AcmeLog.packageConf, read(sample).replace("#/var/log/acme.sh.log", "/var/log/acme.sh.log"));
            check("the package's line turned on by the server's owner: the panel's file removed (the log rotated once)",
                    AcmeLog.rotates(read(AcmeLog.packageConf)) && AcmeLog.ensure() && !Files.exists(AcmeLog.conf, LinkOption.NOFOLLOW_LINKS) && !AcmeLog.ensure());
            check("  a line for another log or a comment rotates nothing; a line with blanks before it does",
                    !AcmeLog.rotates("/var/log/acme.sh.log.0 acme:acme 640 1 * @T00 J\n  # /var/log/acme.sh.log x\n") && !AcmeLog.rotates(null)
                            && AcmeLog.rotates("\t /var/log/acme.sh.log\tacme:acme 640 90 * @T00 BC\n"));
            Files.copy(sample, AcmeLog.packageConf, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Path elsewhere = Files.writeString(dir.resolve("elsewhere"), "keep");
            Files.createSymbolicLink(AcmeLog.conf, elsewhere);
            check("a link somebody put in the file's place: it stays, what it leads to untouched", !AcmeLog.ensure()
                    && Files.isSymbolicLink(AcmeLog.conf) && read(elsewhere).equals("keep"));
            HandEdits.use(org.daemoxcp.web.system.Redrawn.place(AcmeLog.file()));
            check("  the panel's asked for on the page: a file in its place, what the link led to untouched",
                    Files.isRegularFile(AcmeLog.conf, LinkOption.NOFOLLOW_LINKS) && read(AcmeLog.conf).equals(AcmeLog.text()) && read(elsewhere).equals("keep"));
            AcmeSh.program = dir.resolve("no-acme.sh");
            check("acme.sh not installed: the file removed (newsyslog stops at an unknown owner, and with it every rotation)",
                    AcmeLog.ensure() && !Files.exists(AcmeLog.conf, LinkOption.NOFOLLOW_LINKS) && !AcmeLog.ensure());
            AcmeSh.program = keepProgram;
            boolean noneDue = VirtualHost.inventory().stream().noneMatch(s -> SiteAcme.on(s) && SiteAcme.due(s));
            var keepReader = RestartLock.reader;
            try {
                RestartLock.reader = now -> new RestartLock.State(true, now + 60_000, true);
                RestartLock.forget();
                SiteAcme.renewDue();
                boolean waited = !Files.exists(AcmeLog.conf, LinkOption.NOFOLLOW_LINKS);
                RestartLock.reader = keepReader;
                RestartLock.forget();
                SiteAcme.renewDue();
                check("acme.sh back (put back by hand): the daily round writes the file again, and not while a restart is scheduled (no site due: " + noneDue + ")",
                        noneDue && waited && read(AcmeLog.conf).equals(AcmeLog.text()));
            } finally {
                RestartLock.reader = keepReader;
                RestartLock.forget();
            }
        } finally {
            AcmeLog.conf = keepConf;
            AcmeLog.packageConf = keepPackage;
            AcmeSh.program = keepProgram;
        }
    }

    /** A reason as the panel's log says it (English), or null when there is none. */
    static String en(org.daemoxcp.web.i18n.Translated t) {
        return t == null ? null : t.english();
    }

    /** Two full stops in a row, not three: a sentence's stop after another's. */
    static boolean twoStops(String s) {
        return java.util.regex.Pattern.compile("(?<!\\.)\\.\\.(?!\\.)").matcher(s).find();
    }

    // ===================== 8 =====================

    static void sources() throws Exception {
        System.out.println("\n== 8. In the sources (run from the project's folder) ==");
        Path src = Path.of("src/main/java/org/daemoxcp/web");
        String acme = read(src.resolve("system/AcmeSh.java")), site = read(src.resolve("system/SiteAcme.java")), dns = read(src.resolve("system/AcmeDns.java"));
        check("acme.sh never gets a token or dns_cf, and root never copies acme's files", !acme.contains("CF_Token") && !acme.contains("dns_cf")
                && !site.contains("Files.copy") && !acme.contains("Files.copy") && !acme.contains("Files.read") && !site.contains("AcmeSh.folder("));
        check("the chain read as acme with head -c", acme.contains("List.of(\"/usr/bin/head\", \"-c\", String.valueOf(MAX_OUTPUT + 1), f.toString())"));
        check("the records removed in a finally, after the wait and acme.sh's end", site.indexOf("} finally {\n                AcmeDns.remove(placed, log);")
                > site.indexOf("AcmeSh.finish(site)"));
        // Since stage 6b the work part writes the record: root remembers it before it asks (an answer lost after Cloudflare
        // made it is removed by its name and value), and puts the id in its place once the answer comes.
        check("a record remembered before the work part is asked to write it, its id put in once known",
                dns.indexOf("remember(asked);") > 0 && dns.indexOf("remember(asked);") < dns.indexOf("ask(new JSONObject().put(\"op\", \"add\")")
                        && dns.indexOf("replace(asked, p);") > dns.indexOf("ask(new JSONObject().put(\"op\", \"add\")"));
        String update = read(src.resolve("system/SiteUpdate.java")), vh = read(src.resolve("system/VirtualHost.java"));
        String start = read(src.resolve("RootPartStart.java")), routes = read(src.resolve("webserver/Routes.java")), gate = read(src.resolve("webserver/RootGate.java"));
        check("a pasted certificate stops the renewals, after it is installed, unless it is the certificate the site had (read before the install)",
                update.indexOf("SiteAcme.pasted(domain);") > update.indexOf("SiteCertificateInstall.install(")
                        && update.contains("if (!SiteAcme.sameCertificate(before, certificate)) SiteAcme.pasted(domain);")
                        && update.indexOf("String before = SiteAcme.certificateInUse(domain);") < update.indexOf("SiteCertificateInstall.install("));
        check("a deleted site forgotten by SiteAcme; every start schedules the renewals", vh.contains("SiteAcme.forget(vhost);") && start.contains("SiteAcme.ensureAtBoot();"));
        // The card's work, root's since SITES-OUT-OF-ROOT.md stage 6c (SiteCertificate); the page reads the job's name.
        String api = read(src.resolve("system/SiteCertificate.java")), page = read(src.resolve("handlers/vhost/VhostCertificateApi.java"));
        check("acme.sh's log rotation set at every start and once its package is installed", start.contains("org.daemoxcp.web.system.AcmeLog.ensureQuietly();")
                && api.contains("if (why == null) org.daemoxcp.web.system.AcmeLog.ensureQuietly();"));
        check("the card's last request and the package's reason in the reader's language, the audit log in English (the browser flow reads them in Italian)",
                api.contains(".put(\"why\", s.why() == null ? \"\" : s.why().here())") && api.contains("Translated.of(\"server.acme.why.pkgExit\"")
                        && api.contains("I18n.tr(\"server.acme.notInstalledWhy\", Map.of(\"why\", why.here()))")
                        && api.split(java.util.regex.Pattern.quote("why == null ? null : why.english(), ip);"), -1).length == 3 && !api.contains("ended with"));
        check("an order not done says so with SiteAcme's words, the error of the job's own included (one full stop before what follows)",
                api.contains(": SiteAcme.notIssued(why, file));") && !api.contains("\"server.acme.notIssued\""));
        java.util.regex.Matcher poll = java.util.regex.Pattern.compile("fetch\\('/api/vhost_certificate\\?([A-Za-z]{1,20})=' \\+ encodeURIComponent\\(start\\.jobId\\)\\)")
                .matcher(read(Path.of("src/main/resources/assets/pages/vhost-edit.js")));
        String polled = poll.find() ? poll.group(1) : "";
        java.util.function.Function<String, String> gateOn = q -> org.daemoxcp.web.webserver.RootGate.check(new org.daemoxcp.web.webserver.RootChannel.Request(
                "/api/vhost_certificate", "GET", "/api/vhost_certificate", q, Map.of(), "203.0.113.10", "en", "", null));
        long ms = System.currentTimeMillis();
        check("the page follows a job by the name the handler reads (" + polled + "), and the root part's gate lets the ids it makes through",
                !polled.isEmpty() && page.contains("SiteApi.param(query, \"" + polled + "\")")
                        && api.contains("String id = \"acme-\" + System.currentTimeMillis();") && api.contains("String id = \"acme-install-\" + System.currentTimeMillis();")
                        && gateOn.apply(polled + "=acme-" + ms) == null && gateOn.apply(polled + "=acme-install-" + ms) == null);
        check("the route: sites.view to read, sites.manage to order, system.manage for acme.sh's package; the root part answers it",
                routes.contains("\"/api/vhost_certificate\", Access.apiByAction(SITES_VIEW, Map.of(\"install_acme\", SYSTEM_MANAGE), SITES_MANAGE)")
                        && gate.contains("Map.entry(\"/api/vhost_certificate\", GET_POST)"));
        // VHOST-OVERHAUL.md stage 5: a new site's certificate got before anything of the site is made.
        String create = read(src.resolve("system/SiteMaking.java")), createPage = read(src.resolve("handlers/vhost/CreateVhost.java"));
        int got = create.indexOf("SiteAcme.Obtained got = SiteAcme.obtainForNew(safeDomain, a.names(), SiteAcme.log(file, j::appendLog));"),
                notGot = create.indexOf("SiteAcme.forget(safeDomain);", got), making = create.indexOf("            r = makeSite("),
                unexpected = create.indexOf("String undone = undoCreation(safeDomain, Paths.get(basePath, safeDomain), folderThere);", making),
                undone = create.indexOf("if (!r.optBoolean(\"success\")) SiteAcme.forget(safeDomain);", making),
                made = create.indexOf("SiteAcme.made(safeDomain);", undone), notRecorded = create.indexOf("\"server.acme.madeNotRecorded\"", made);
        check("a new site with Let's Encrypt: the certificate got first, nothing of the site made when it is not; made, or forgotten when the making fails"
                        + " (an exception no step expected too: the site undone, then forgotten); a state not saved said, the site kept",
                got > 0 && notGot > got && notGot < making && create.indexOf("\"server.vhost.leNotGot\"", notGot) < making && unexpected > making
                        && unexpected < undone && undone > making && made > undone && notRecorded > made
                        && create.indexOf("catch (IOException | RuntimeException e)", made) < notRecorded);
        java.util.regex.Matcher follow = java.util.regex.Pattern.compile("fetch\\(url \\+ '\\?([A-Za-z]{1,20})=' \\+ encodeURIComponent\\(start\\.jobId\\)\\)")
                .matcher(read(Path.of("src/main/resources/assets/pages/vhost-add.js")));
        String followed = follow.find() ? follow.group(1) : "";
        java.util.function.Function<String, String> gateOnMake = q -> org.daemoxcp.web.webserver.RootGate.check(new org.daemoxcp.web.webserver.RootChannel.Request(
                "/insert_vhost", "GET", "/insert_vhost", q, Map.of(), "203.0.113.10", "en", "", null));
        check("  the page follows the making by the name the handler reads (" + followed + "), the gate lets the ids it makes through",
                !followed.isEmpty() && createPage.contains("SiteApi.param(query, \"" + followed + "\")")
                        && create.contains("String id = \"site-make-\" + System.currentTimeMillis() + \"-\" + SEQUENCE.incrementAndGet();") && gateOnMake.apply(followed + "=site-make-" + ms + "-1") == null);
        // (update: SiteUpdate.java, read above)
        check("new aliases on a site Let's Encrypt renews: an order for them, only when its certificate is the one sent and fits the aliases of now",
                update.contains("SiteAcme.on(domain) && SiteAcme.sameCertificate(before, certificate)")
                        && update.contains("SiteCertificate.issue(domain, given.names(),")
                        && update.indexOf("SiteCertificate.issue(domain, given.names(),") < update.indexOf("SiteCertificateInstall.install("));
    }

    // ===================== helpers =====================

    static Path ssl(String domain) { return sites.resolve(domain).resolve("ssl"); }

    /** Neither the order's key nor its request left in root's folders. */
    static boolean noOrderKey(String domain) {
        return !Files.exists(SiteAcme.keys.resolve(domain + ".key"), LinkOption.NOFOLLOW_LINKS)
                && !Files.exists(SiteAcme.requests.resolve(domain + ".csr"), LinkOption.NOFOLLOW_LINKS);
    }

    /** The newest log of SiteAcme's folder. */
    static String newestLog() throws Exception {
        try (Stream<Path> s = Files.list(SiteAcme.logs)) {
            Path p = s.max(Comparator.comparingLong(f -> f.toFile().lastModified())).orElse(null);
            return p == null ? "" : read(p);
        }
    }

    static String crt(String domain) throws Exception { return read(ssl(domain).resolve(domain + ".crt")); }

    /** The file's text, "" when it is not there (a check fails, the test goes on). */
    static String read(Path p) throws Exception { return Files.isRegularFile(p) ? Files.readString(p, StandardCharsets.UTF_8) : ""; }

    /** The file's permissions, "" when it is not there (a check fails, the test goes on). */
    static String perms(Path p) throws Exception {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return "";
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
    }

    /** AcmeDns.plain of no text: empty, or the kind of what it threw (a check fails then, the class goes on). */
    static String plainOfNone() {
        try {
            return CloudflareDns.plain(null);
        } catch (RuntimeException e) {
            return e.getClass().getSimpleName();
        }
    }

    /** The owner, the group and the rights; "none" for no file (a check fails then, the class goes on). */
    static String owner(Path p) throws Exception {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return "none";
        PosixFileAttributes a = Files.readAttributes(p, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return a.owner().getName() + ":" + a.group().getName() + " " + PosixFilePermissions.toString(a.permissions());
    }

    static long count(Path dir) throws Exception {
        if (!Files.isDirectory(dir)) return 0;
        try (Stream<Path> s = Files.list(dir)) { return s.count(); }
    }

    static void delete(Path p) throws Exception {
        if (p == null || !Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> s = Files.walk(p)) { for (Path q : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(q); }
    }

    static String run(Path dir, int seconds, String... cmd) throws Exception {
        Shell.Result r = Shell.run(Duration.ofSeconds(seconds), cmd);
        return r.output();
    }

    static final class FakeNginx implements VirtualHost.Nginx {
        volatile boolean ok = true, reloadOk = true;
        volatile int reloads = 0;
        @Override public VirtualHost.Outcome probe() { return new VirtualHost.Outcome(ok, ok ? "syntax is ok" : "nginx: [emerg] planted"); }
        @Override public VirtualHost.Outcome reload() { reloads++; return new VirtualHost.Outcome(ok && reloadOk, ""); }
    }

    /**
     * Cloudflare's API as the panel uses it for an order: the zones, a zone's name servers, the records of a name, a TXT
     * record made (and put in Pebble's DNS server) or removed. It records the tokens it is given and can refuse.
     */
    static final class FakeCloudflare {
        final HttpServer server;
        final Map<String, String> zones = new LinkedHashMap<>(Map.of("bench.test", ZONE_ID)), zones2 = new LinkedHashMap<>();
        final Map<String, JSONObject> records = new java.util.concurrent.ConcurrentHashMap<>();
        final java.util.Set<String> tokens = java.util.concurrent.ConcurrentHashMap.newKeySet(), names = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final AtomicInteger posts = new AtomicInteger(), deletes = new AtomicInteger(), ids = new AtomicInteger();
        volatile int refuseAfter = -1;
        volatile boolean toDns = true, refuseDelete = false;
        volatile JSONArray nameServers = new JSONArray(List.of(NS));

        FakeCloudflare() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/client/v4/", ex -> {
                String auth = ex.getRequestHeaders().getFirst("Authorization");
                String token = auth != null && auth.startsWith("Bearer ") ? auth.substring(7) : "";
                tokens.add(token);
                String path = ex.getRequestURI().getPath().substring("/client/v4".length()), q = ex.getRequestURI().getRawQuery();
                JSONObject out;
                try {
                    out = answer(token, ex.getRequestMethod(), path, q == null ? "" : java.net.URLDecoder.decode(q, StandardCharsets.UTF_8),
                            new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                } catch (Exception e) {
                    out = new JSONObject().put("success", false).put("errors", new JSONArray().put(new JSONObject().put("message", String.valueOf(e))));
                }
                byte[] b = out.toString().getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
                ex.close();
            });
            server.start();
        }

        int port() { return server.getAddress().getPort(); }

        void stop() { server.stop(0); }

        static JSONObject ok(Object result) {
            return new JSONObject().put("success", true).put("result", result).put("result_info", new JSONObject().put("total_pages", 1));
        }

        static JSONObject error(String m) {
            return new JSONObject().put("success", false).put("errors", new JSONArray().put(new JSONObject().put("code", 1000).put("message", m)));
        }

        static String param(String q, String name) {
            for (String p : q.split("&")) if (p.startsWith(name + "=")) return p.substring(name.length() + 1);
            return null;
        }

        JSONObject answer(String token, String method, String path, String q, String body) throws Exception {
            if (!token.equals(TOKEN) && !token.equals(TOKEN2))
                return error(token.startsWith("bench-token-revoked") ? "Invalid API token \u00e8 " + "x".repeat(300) : "Invalid API token");
            if (method.equals("GET") && path.equals("/zones")) {
                String name = param(q, "name");
                Map<String, String> of = token.equals(TOKEN) ? zones : zones2;
                JSONArray a = new JSONArray();
                if (of.containsKey(name)) a.put(new JSONObject().put("id", of.get(name)).put("name", name));
                return ok(a);
            }
            if (!token.equals(TOKEN)) return error("not in the bench for the second account: " + method + " " + path);
            if (method.equals("GET") && path.equals("/zones/" + ZONE_ID))
                return ok(new JSONObject().put("id", ZONE_ID).put("name", "bench.test").put("name_servers", nameServers));
            String recs = "/zones/" + ZONE_ID + "/dns_records";
            if (method.equals("GET") && path.equals(recs)) {
                String name = param(q, "name");
                JSONArray a = new JSONArray();
                for (JSONObject r : records.values()) if (name == null || r.getString("name").equals(name)) a.put(r);
                return ok(a);
            }
            if (method.equals("POST") && path.equals(recs)) {
                JSONObject r = new JSONObject(body);
                if (refuseAfter >= 0 && records.size() >= refuseAfter) return error("planted refusal");
                if (!r.optString("type").equals("TXT")) return error("only TXT in the bench");
                for (JSONObject o : records.values())   // as Cloudflare: code 81058
                    if (o.getString("type").equals("TXT") && o.getString("name").equals(r.getString("name")) && o.getString("content").equals(r.getString("content")))
                        return error("An identical record already exists.");
                posts.incrementAndGet();
                names.add(r.getString("name"));
                String id = String.format("%032x", ids.incrementAndGet() + 0xabc000L);
                r.put("id", id).put("proxied", false);
                records.put(id, r);
                if (toDns) dns("set-txt", new JSONObject().put("host", r.getString("name") + ".").put("value", r.getString("content")));
                return ok(r);
            }
            if (method.equals("DELETE") && path.startsWith(recs + "/")) {
                deletes.incrementAndGet();
                if (refuseDelete) return error("planted: not removed");
                JSONObject r = records.remove(path.substring(recs.length() + 1));
                if (r == null) return error("no such record");
                dns("clear-txt", new JSONObject().put("host", r.getString("name") + "."));
                return ok(new JSONObject().put("id", r.getString("id")));
            }
            return error("not in the bench: " + method + " " + path);
        }

        /** True: the name server Let's Encrypt asks gets another value than the zone's (as a late server of the zone would answer). */
        static volatile boolean leSeesOther = false;

        /** A record put in (or taken out of) both name servers: the zone's (8055) and the one Pebble asks (8056). */
        static void dns(String what, JSONObject body) throws Exception {
            Shell.run(Duration.ofSeconds(10), "/usr/local/bin/curl", "-s", "-X", "POST", "-d", body.toString(), "http://127.0.0.1:8055/" + what);
            JSONObject le = new JSONObject(body.toString());
            if (leSeesOther && le.has("value")) le.put("value", V2);
            Shell.run(Duration.ofSeconds(10), "/usr/local/bin/curl", "-s", "-X", "POST", "-d", le.toString(), "http://127.0.0.1:8056/" + what);
        }
    }
}
