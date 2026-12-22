package org.daemoxcp.web.system;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The file and boot environment names the panel wrote in Italian until 24/11/2026 (r26). What an earlier version wrote
 * must still be found: the jump's inventory after the reboot, a copy of MySQL 8.0 weeks later, a boot environment as
 * the way back. And the newest way back is chosen by its creation date, not by its name, or every old "prima-di-..."
 * would win over every new "before-jump-...".
 *
 * Usage: java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.LegacyNamesTest
 */
public class LegacyNamesTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static String row(String name, String active, String created) {
        return name + "\t" + active + "\t-\t1.2G\t" + created + "\n";
    }

    public static void main(String[] args) throws Exception {
        // The old names (`servizi-prima.txt`, `pacchetti.txt`, `prima-di-...`, `prima-delle-patch-...`) and the old
        // content are input in the old format, written by an earlier version: they stay as they are.
        System.out.println("\n== A file under its new or its old name ==");
        Path old = Files.createTempDirectory("inventory-old");
        Files.writeString(old.resolve("servizi-prima.txt"), "nginx attivo\n");
        check("written by an earlier version: found under its old name",
                LegacyNames.either(old, "services-before.txt", "servizi-prima.txt").equals(old.resolve("servizi-prima.txt")));

        Path now = Files.createTempDirectory("inventory-new");
        Files.writeString(now.resolve("services-before.txt"), "nginx active\n");
        check("written by this version: found under its new name",
                LegacyNames.either(now, "services-before.txt", "servizi-prima.txt").equals(now.resolve("services-before.txt")));

        Files.writeString(now.resolve("servizi-prima.txt"), "nginx attivo\n");
        check("both names there: the new one wins",
                LegacyNames.either(now, "services-before.txt", "servizi-prima.txt").equals(now.resolve("services-before.txt")));

        Path none = Files.createTempDirectory("inventory-none");
        check("neither there: the new name, which does not exist (the caller says what is missing)",
                LegacyNames.either(none, "packages.txt", "pacchetti.txt").equals(none.resolve("packages.txt"))
                        && !Files.exists(none.resolve("packages.txt")));

        System.out.println("\n== The newest boot environment the panel made ==");
        String list = row("default", "-", "2026-01-10 09:00")
                + row("before-jump-15-1-20261124-2010", "-", "2026-11-24 20:10")
                + row("prima-di-15-0-20260901-1000", "-", "2026-09-01 10:00")
                + row("prima-delle-patch-20261001-0800", "-", "2026-10-01 08:00")
                + row("15.1-RELEASE_2026-11-24_201500", "NR", "2026-11-24 20:15");
        check("the newest jump copy wins over an older one with the old name (sorted by name it would lose)",
                "before-jump-15-1-20261124-2010".equals(LegacyNames.newestBootEnvironment(list, "before-jump-", "prima-di-")));
        check("only old names: the old one is found",
                "prima-di-15-0-20260901-1000".equals(LegacyNames.newestBootEnvironment(
                        row("prima-di-15-0-20260901-1000", "-", "2026-09-01 10:00") + row("default", "NR", "2026-01-10 09:00"),
                        "before-jump-", "prima-di-")));
        String patches = row("prima-delle-patch-20261001-0800", "-", "2026-10-01 08:00")
                + row("before-patches-20261120-0700", "-", "2026-11-20 07:00")
                + row("prima-di-15-0-20260901-1000", "-", "2026-09-01 10:00");
        check("any copy the panel made: the newest of all kinds",
                "before-patches-20261120-0700".equals(LegacyNames.newestBootEnvironment(patches, "before-jump-", "before-patches-", "prima-")));
        check("freebsd-update's own copies and default are never taken",
                "".equals(LegacyNames.newestBootEnvironment(row("default", "NR", "2026-01-10 09:00")
                        + row("15.1-RELEASE_2026-11-24_201500", "-", "2026-11-24 20:15"), "before-jump-", "prima-di-")));
        check("a line without the five columns is skipped, an empty list gives nothing",
                "".equals(LegacyNames.newestBootEnvironment("before-jump-x\tNR\n\n", "before-jump-"))
                        && "".equals(LegacyNames.newestBootEnvironment(null, "before-jump-")));
        check("same minute: the later name wins, the same way every time",
                "before-jump-15-1-b".equals(LegacyNames.newestBootEnvironment(row("before-jump-15-1-a", "-", "2026-11-24 20:10")
                        + row("before-jump-15-1-b", "-", "2026-11-24 20:10"), "before-jump-")));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
