package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * The certificates the sites' MySQL accounts log in with, renewed while the panel runs (MysqlAccountRenewal,
 * 27/12/2026): until then only a start of the panel renewed them, so one left running for more than ten months let them
 * end and its sites lost MySQL.
 *
 * <p>In a folder of its own, with certificates made by openssl and the accounts' work pretended: none due, nothing done;
 * one with less than sixty days, or not readable, is due; not before the start has looked at the accounts, not while a
 * package job or a restart has its turn, not with MySQL stopped; after it, the ones still due are tried again; it starts
 * with the panel, in both ways of starting it. It changes nothing on the machine.
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlAccountRenewalTest
 */
public class MysqlAccountRenewalTest {

    private static int failed = 0;

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    private static void certificate(Path accounts, String user, int days) throws Exception {
        Path folder = Files.createDirectories(accounts.resolve(user));
        Shell.Result r = Shell.run(Duration.ofSeconds(60), "/usr/bin/openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256",
                "-nodes", "-keyout", folder.resolve("key").toString(), "-out", folder.resolve("cert").toString(), "-days", String.valueOf(days), "-subj", "/CN=" + user);
        if (!r.success()) throw new IllegalStateException("openssl: " + r.output());
        // the panel's file: the certificate and its key together
        Files.writeString(folder.resolve(MysqlAccountCert.CLIENT), Files.readString(folder.resolve("cert")) + Files.readString(folder.resolve("key")));
    }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("account-renewal-");
        Path before = MysqlSslDir.dir;
        MysqlSslDir.dir = base;
        try {
            Path accounts = base.resolve(MysqlAccountCert.FOLDER);
            AtomicBoolean looked = new AtomicBoolean(true), busy = new AtomicBoolean(false), runs = new AtomicBoolean(true);
            AtomicInteger times = new AtomicInteger();
            boolean[] works = {true};
            MysqlAccountRenewal.startLooked = looked::get;
            MysqlAccountRenewal.busy = busy::get;
            MysqlAccountRenewal.mysqlRuns = runs::get;
            MysqlAccountRenewal.renew = () -> {
                times.incrementAndGet();
                try {
                    if (works[0]) for (String u : MysqlAccountRenewal.due()) certificate(accounts, u, 365);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                return works[0] ? 0 : 1;
            };

            check("no account: nothing to do", !MysqlAccountRenewal.look() && times.get() == 0);
            certificate(accounts, "shop_example", 365);
            certificate(accounts, "blog_example", 61);
            check("a year, and sixty-one days: nothing to do", MysqlAccountRenewal.due().isEmpty() && !MysqlAccountRenewal.look() && times.get() == 0);
            MysqlAccountRenewal.clock = () -> Instant.now().plus(Duration.ofDays(5));
            check("five days later the second one is due", MysqlAccountRenewal.due().equals(List.of("blog_example")));

            AtomicBoolean known = new AtomicBoolean(false), says = new AtomicBoolean(false);
            AtomicInteger asks = new AtomicInteger();
            MysqlAccountRenewal.usersKnown = known::get;
            MysqlAccountRenewal.learn = () -> { asks.incrementAndGet(); if (says.get()) { known.set(true); looked.set(true); } };
            looked.set(false);
            check("the connectors' accounts not known, nor when asked again: not", !MysqlAccountRenewal.look() && times.get() == 0 && asks.get() == 1);
            busy.set(true);
            check("  with a package job at work they are not asked for either", !MysqlAccountRenewal.look() && asks.get() == 1);
            busy.set(false);
            says.set(true);
            works[0] = false;
            check("  the day they are known, at a start or not: renewed", MysqlAccountRenewal.look() && times.get() == 1 && asks.get() == 2);
            check("  and they are not asked for again", MysqlAccountRenewal.look() && asks.get() == 2);
            known.set(false);
            says.set(false);
            check("Kafka Connect does not say them, but they are the ones that may be: the others renewed, and it is asked again", MysqlAccountRenewal.look() && asks.get() == 3 && times.get() == 3);
            known.set(true);
            works[0] = true;
            times.set(0);
            busy.set(true);
            check("while a package job or a restart has its turn: not", !MysqlAccountRenewal.look() && times.get() == 0);
            busy.set(false);
            runs.set(false);
            check("with MySQL stopped: not", !MysqlAccountRenewal.look() && times.get() == 0);
            runs.set(true);
            works[0] = false;
            check("it cannot be made: tried, still due, so tried again the next time", MysqlAccountRenewal.look() && times.get() == 1
                    && !MysqlAccountRenewal.due().isEmpty() && MysqlAccountRenewal.look() && times.get() == 2);
            works[0] = true;
            check("then it is made, and none is due", MysqlAccountRenewal.look() && times.get() == 3 && MysqlAccountRenewal.due().isEmpty());
            check("  and the next look does nothing", !MysqlAccountRenewal.look() && times.get() == 3);
            Files.writeString(accounts.resolve("shop_example").resolve(MysqlAccountCert.CLIENT), "not a certificate");
            check("a file that does not read as a certificate: due", MysqlAccountRenewal.due().equals(List.of("shop_example")));

            System.out.println("\n-- It starts with the panel");
            String start = Files.readString(Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java"));
            check("in both ways of starting it, beside the connectors' look", start.split("MysqlAccountRenewal\\.start\\(\\);", -1).length - 1
                    == start.split("ConnectorRecovery\\.start\\(\\);", -1).length - 1 && start.contains("MysqlAccountRenewal.start();"));
            String boot = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/MysqlAccounts.java"));
            check("the accounts are gone through only once the connectors' users are known, or the ones that may be", boot.indexOf("if (used == null)") > 0
                    && boot.indexOf("lookedAtStart = true;") > boot.indexOf("connectorsUse = java.util.Set.copyOf(used);"));
        } finally {
            MysqlSslDir.dir = before;
            try (Stream<Path> all = Files.walk(base)) {
                for (Path p : all.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
