package org.daemoxcp.web.system;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * "pkg update" for the pages (CatalogRefresh): the server's catalog and each PHP jail's, one update at a time, with the
 * package turn, and a wait that ends without ending the update.
 *
 * <p>DaemoxCP Mail found it on 17/12/2026 (#376): with pkg 2.9 an update also loads the list of every package's files,
 * minutes on the test VM; the panel's short limits stopped the shell, not pkg. The web panel had the same: the Updates
 * page's {@code pkg update -q} through {@code sh -c} under five minutes (none outside the slow reads), then a
 * simulation without {@code -U} that started a catalog update of its own; the jails' reads two minutes, their jobs
 * five. Here, with an update the test controls in place of pkg:
 * <ul>
 *   <li>a quick one: refreshed, run once, with the half-hour limit, pkg itself as the command (the server's, a jail's);
 *       one that fails: failed;</li>
 *   <li>a slow one: the wait ends ("still running"), the update goes on holding the package turn, a second request
 *       waits for the same update instead of starting another, a package job asked meanwhile is refused, a jail's
 *       catalog asked meanwhile is "busy", and a wait long enough sees it refreshed; then the turn is free again;</li>
 *   <li>another job holding the turn: no update ("busy"); an update that throws: failed, and the turn is freed;</li>
 *   <li>in the sources: every "pkg update" of the panel goes through here or uses its limit, none through a shell; the
 *       pages wait at most PAGE_WAIT_SECONDS; no simulation starts a catalog update of its own (-U);</li>
 *   <li>with -De2e.vm=yes (the VM, as root, no package job running): the real pkg update of the server's catalog,
 *       which must end refreshed within its limit and leave no pkg running.</li>
 * </ul>
 */
public class CatalogRefreshTest {

    private static int failed = 0;

    private static void check(String name, boolean ok) {
        System.out.println("  " + (ok ? "OK    " : "FAILED") + " " + name);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        org.daemoxcp.web.i18n.I18n.setCurrent("en");
        // The list of an interrupted job in a test folder: the real one belongs to a panel that may be running.
        Path d = Files.createTempDirectory("catalog-refresh-test");
        PackageQueue.list = d.resolve("panel-maintenance-locks");
        PackageQueue.turnLock = d.resolve("package-turn.lock");
        Thread.setDefaultUncaughtExceptionHandler((t, x) -> { });   // the wanted exception does not dirty the output
        CatalogRefresh.Update real = CatalogRefresh.update;

        System.out.println("== 1. A quick update, a failed one");
        AtomicInteger runs = new AtomicInteger();
        List<String> asked = new ArrayList<>();
        CatalogRefresh.update = (jail, limit) -> { runs.incrementAndGet(); asked.add(jail + " " + limit); return true; };
        CatalogRefresh.Outcome o = CatalogRefresh.refresh(10);
        check("refreshed (" + o + ", the page reads \"" + o.word() + "\")", o == CatalogRefresh.Outcome.REFRESHED
                && o.word().equals("refreshed"));
        check("pkg update ran once, for the server, with the half-hour limit (" + asked + ")",
                runs.get() == 1 && asked.equals(List.of("null 1800")) && CatalogRefresh.LIMIT_SECONDS == 1800);
        check("the turn is free again", waitUntilFree());
        o = CatalogRefresh.refresh("daemoxcp_php84", 10);
        check("a jail's catalog: refreshed, its name to the update (" + asked + ")", o == CatalogRefresh.Outcome.REFRESHED
                && asked.get(asked.size() - 1).equals("daemoxcp_php84 1800"));
        check("the command is pkg itself, never a shell: the server's and a jail's (" + String.join(" ", CatalogRefresh.command(null))
                + " / " + String.join(" ", CatalogRefresh.command("daemoxcp_php84")) + ")",
                List.of(CatalogRefresh.command(null)).equals(List.of("/usr/sbin/pkg", "update", "-q"))
                && List.of(CatalogRefresh.command("daemoxcp_php84")).equals(List.of("/usr/sbin/pkg", "-j", "daemoxcp_php84", "update", "-q")));
        check("  and the turn is free again", waitUntilFree());
        CatalogRefresh.update = (jail, limit) -> false;
        o = CatalogRefresh.refresh(10);
        check("an update that fails: failed (" + o + ", \"" + o.word() + "\")", o == CatalogRefresh.Outcome.FAILED
                && o.word().equals("failed"));
        check("  and the turn is free again", waitUntilFree());

        System.out.println("== 2. A slow update");
        CountDownLatch inside = new CountDownLatch(1), leave = new CountDownLatch(1);
        AtomicInteger slowRuns = new AtomicInteger();
        CatalogRefresh.update = (jail, limit) -> {
            slowRuns.incrementAndGet();
            inside.countDown();
            try { return leave.await(60, TimeUnit.SECONDS); } catch (InterruptedException e) { return false; }
        };
        long t0 = System.nanoTime();
        o = CatalogRefresh.refresh(1);
        long waited = (System.nanoTime() - t0) / 1_000_000;
        check("the wait ends after its second, the update does not (" + o + ", \"" + o.word() + "\", " + waited + " ms)",
                o == CatalogRefresh.Outcome.STILL_RUNNING && o.word().equals("running") && waited < 5000
                        && inside.await(5, TimeUnit.SECONDS));
        String holder = PackageQueue.holder();
        check("the update holds the package turn, named (" + holder + ")",
                holder != null && holder.startsWith("download of the package catalog"));
        String refused = PackageQueue.take("job", "maintenance");
        check("a package job asked meanwhile is refused, saying why (" + refused + ")",
                refused != null && refused.contains("download of the package catalog"));
        o = CatalogRefresh.refresh(1);
        check("a second request waits for the same update (" + o + ", " + slowRuns.get() + " started)",
                o == CatalogRefresh.Outcome.STILL_RUNNING && slowRuns.get() == 1);
        o = CatalogRefresh.refresh("daemoxcp_php84", 1);
        check("a jail's catalog asked meanwhile: busy, no second pkg at once (" + o + ", \"" + o.word() + "\", "
                + slowRuns.get() + " started)", o == CatalogRefresh.Outcome.BUSY && o.word().equals("busy") && slowRuns.get() == 1);
        Thread.ofVirtual().start(() -> {
            try { Thread.sleep(500); } catch (InterruptedException ignored) { }
            leave.countDown();
        });
        o = CatalogRefresh.refresh(20);
        check("a wait long enough sees it refreshed (" + o + "), still one update (" + slowRuns.get() + ")",
                o == CatalogRefresh.Outcome.REFRESHED && slowRuns.get() == 1);
        check("then the turn is free again", waitUntilFree());

        System.out.println("== 3. Another job holds the turn; an update that throws");
        AtomicInteger busyRuns = new AtomicInteger();
        CatalogRefresh.update = (jail, limit) -> { busyRuns.incrementAndGet(); return true; };
        check("another job takes the turn", PackageQueue.take("other", "maintenance") == null);
        o = CatalogRefresh.refresh(5);
        check("busy, and no update started (" + o + ", " + busyRuns.get() + ")",
                o == CatalogRefresh.Outcome.BUSY && busyRuns.get() == 0);
        PackageQueue.release("other");
        CatalogRefresh.update = (jail, limit) -> { throw new IllegalStateException("planted"); };
        o = CatalogRefresh.refresh(10);
        check("an update that throws: failed (" + o + ")", o == CatalogRefresh.Outcome.FAILED);
        check("  and the turn is freed", waitUntilFree());

        System.out.println("== 4. Every pkg update of the panel");
        String self = Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/CatalogRefresh.java"));
        check("the update is pkg itself, no shell between (the limit stops pkg)",
                self.contains("Shell.run(Duration.ofSeconds(limit), command(jail))") && !self.contains("runShell"));
        List<String> wrong = new ArrayList<>(), used = new ArrayList<>(), pageWaits = new ArrayList<>(),
                otherWaits = new ArrayList<>(), simulations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path p : files.filter(x -> x.toString().endsWith(".java")).sorted().toList()) {
                boolean itself = p.getFileName().toString().equals("CatalogRefresh.java");
                String[] lines = Files.readString(p).split("\n", -1);
                for (int i = 0; i < lines.length; i++) {
                    String l = lines[i].replaceAll("//.*", "");
                    if (l.trim().startsWith("*") || l.trim().startsWith("/**")) continue;      // documentation
                    String at = p.getFileName() + ":" + (i + 1);
                    boolean update = l.contains("\"pkg update") || l.contains("pkg update -")
                            || (l.contains("\"update\"") && (l.contains("pkg") || l.contains("PKG")))
                            || (l.contains("pkg -j") && l.contains(" update"));
                    if (update && !itself) {
                        if (l.contains("CatalogRefresh.LIMIT_SECONDS")) used.add(at);
                        else wrong.add(at + " " + l.trim());
                    }
                    if (l.contains("CatalogRefresh.refresh(")) {
                        if (l.contains("CatalogRefresh.PAGE_WAIT_SECONDS)")) pageWaits.add(at);
                        else otherWaits.add(at + " " + l.trim());
                    }
                    // A simulation that would start a catalog update of its own, under its own short limit
                    if ((l.contains("upgrade -n") || l.contains("\"upgrade\", \"-n\"")) && !l.contains("-U")) simulations.add(at + " " + l.trim());
                }
            }
        }
        check("every other pkg update (the jails' jobs, a jail's making, the branch change, the search for updates and its"
                + " jails' catalogues) uses CatalogRefresh's limit " + used, used.size() == 6);
        check("none with a limit of its own, none through a shell " + wrong, wrong.isEmpty());
        // The maintenance preview went with the old cards (UPDATES-LIKE-MAIL.md stage 5c, 21/12/2026).
        check("the two page reads (updates, a jail's row) wait at most PAGE_WAIT_SECONDS " + pageWaits,
                pageWaits.size() == 2);
        // The report by email: nobody waits for the automatic one; a test sent from the page waits like a page.
        check("the report's wait: the whole limit when it is sent by itself, a page's otherwise " + otherWaits, otherWaits.size() == 1
                && otherWaits.get(0).startsWith("ReportData.java:") && otherWaits.get(0).contains("CatalogRefresh.refresh(catalogWait)")
                && Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/PeriodicReport.java"))
                        .contains("ReportData.reportData(automatic ? CatalogRefresh.LIMIT_SECONDS : CatalogRefresh.PAGE_WAIT_SECONDS)"));
        check("every simulation on the catalog as it is, -U " + simulations, simulations.isEmpty());

        if ("yes".equals(System.getProperty("e2e.vm"))) {
            System.out.println("== 5. The real pkg update of the server's catalog (the VM)");
            CatalogRefresh.update = real;
            long s0 = System.nanoTime();
            o = CatalogRefresh.refresh(CatalogRefresh.PAGE_WAIT_SECONDS);
            System.out.println("  after the page's wait: " + o);
            if (o == CatalogRefresh.Outcome.STILL_RUNNING) o = CatalogRefresh.refresh(CatalogRefresh.LIMIT_SECONDS);
            long s = (System.nanoTime() - s0) / 1_000_000_000L;
            check("refreshed within the limit (" + o + ", " + s + " s)", o == CatalogRefresh.Outcome.REFRESHED);
            check("  the turn free again", waitUntilFree());
            String ps = org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(10), "/bin/pgrep", "-x", "pkg|pkg-static").outputTrim();
            check("  no pkg left running (" + ps + ")", ps.isEmpty());
        }

        System.out.println(failed == 0 ? "\nALL OK" : "\nFAILED: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    private static boolean waitUntilFree() throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            if (PackageQueue.holder() == null) return true;
            Thread.sleep(50);
        }
        return false;
    }
}
