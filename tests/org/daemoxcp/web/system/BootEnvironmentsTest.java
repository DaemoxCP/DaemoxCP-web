package org.daemoxcp.web.system;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * BootEnvironments.listed and exists: a boot environment is there only with exactly its name (MAIL-PARITY.md stage 3,
 * as DaemoxCP Mail did on 16/12/2026). Until 18/12/2026 the way back of a FreeBSD update was checked after
 * {@code bectl create} with a line of {@code bectl list} that began with its name, and a deletion with {@code grep -qx},
 * where a dot matched any letter.
 *
 * <ol>
 *   <li>The list as {@code bectl list -H} writes it: the exact name found; a prefix of it, a longer name, a name with a
 *       dot where the list has another letter, the name in another column, a line without the five columns, an empty
 *       name, a name with a tab or a new line: not.</li>
 *   <li>The sources: the update and the patches check their boot environment with exists(), no line compared by its
 *       beginning; the deletion checks with listed(), no grep.</li>
 *   <li>On FreeBSD with bectl (the VM), read only: the boot environment in use is there, its name with one more letter
 *       or one letter less is not.</li>
 * </ol>
 *
 * Runs anywhere for 1 and 2 (from a folder with the project's src/); 3 only where /sbin/bectl is. It creates no boot
 * environment. Created by Pietro Giuseppe D'Amico.
 */
public class BootEnvironmentsTest {

    private static int failed = 0;

    /** A Java source without its block comments and its whole-line // comments. */
    static String code(String source) {
        return source.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)^\\s*//.*$", "");
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. The list ==");
        String list = String.join("\n",
                "default\tNR\t/\t8.10G\t2026-11-01 10:00",
                "before-patches-20261218-001000-old\t-\t-\t1.20G\t2026-12-18 00:05",
                "before-jump-15-1-20261217-221500\t-\t-\t900M\t2026-12-17 22:15",
                "15.1-RELEASE_2026-12-17_224658\t-\t-\t100M\t2026-12-17 22:46",
                "mounted-elsewhere\t-\t/before-patches-20261218-001000\t10M\t2026-12-18 00:06",
                "short-line\t-\t-",
                "");
        check("the exact name: there", BootEnvironments.listed(list, "default")
                && BootEnvironments.listed(list, "before-jump-15-1-20261217-221500")
                && BootEnvironments.listed(list, "15.1-RELEASE_2026-12-17_224658"));
        check("  a name another one begins with (before-patches-20261218-001000, the list has ...-old): not there",
                !BootEnvironments.listed(list, "before-patches-20261218-001000"));
        check("  a longer name, a shorter one: not there", !BootEnvironments.listed(list, "defaults")
                && !BootEnvironments.listed(list, "defaul") && !BootEnvironments.listed(list, "before-jump-15-1"));
        check("  a dot where the list has another letter (15x1-RELEASE..., 15.1-RELEASE_2026-12-17.224658): not there",
                !BootEnvironments.listed(list.replace("15.1-RELEASE", "15x1-RELEASE"), "15.1-RELEASE_2026-12-17_224658")
                        && !BootEnvironments.listed(list, "15.1-RELEASE_2026-12-17.224658"));
        check("  the name only as a mountpoint: not there", !BootEnvironments.listed(list, "/before-patches-20261218-001000"));
        check("  a line without the five columns: not there", !BootEnvironments.listed(list, "short-line"));
        check("  an empty name, null, a name with a tab or a new line, an empty or null list: not there",
                !BootEnvironments.listed(list, "") && !BootEnvironments.listed(list, null)
                        && !BootEnvironments.listed(list, "default\tNR") && !BootEnvironments.listed(list, "default\nx")
                        && !BootEnvironments.listed("", "default") && !BootEnvironments.listed(null, "default"));
        check("  spaces around a name are not taken away: \" default\" is not default", !BootEnvironments.listed(list, " default"));

        System.out.println("\n== 2. The sources ==");
        // The code only: the comments tell how it was before (BootEnvironments' Javadoc names the old grep -qx).
        // The patches as a step of a job since UPDATES-LIKE-MAIL.md stage 3 (OsPatchSteps): its bectl is a field the tests
        // replace, so it reads bectl's own list and looks the name up with listed(), as exists() does.
        String patches = code(Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/OsPatchSteps.java")));
        String jump = code(Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/FreebsdPreparation.java")));
        String be = code(Files.readString(Path.of("src/main/java/org/daemoxcp/web/system/BootEnvironments.java")));
        check("the patches and the version jump check their way back by its exact name (listed() on bectl's list, exists(beName))",
                patches.contains("!listed.success() || !BootEnvironments.listed(listed.output(), be)")
                        && jump.contains("if (!BootEnvironments.exists(beName))"));
        check("  no line compared by its beginning with the name", !patches.contains("startsWith(be") && !jump.contains("startsWith(beName)"));
        check("  the deletion checks with listed(), only when bectl could list, no grep",
                be.contains("boolean cleared = after.succeeded() && !listed(after.output(), name);") && !be.contains("grep -qx"));

        System.out.println("\n== 3. On this system (read only) ==");
        if (!Files.isExecutable(Path.of("/sbin/bectl"))) {
            System.out.println("  SKIPPED: no /sbin/bectl here (the VM has it)");
        } else {
            org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(30), "/sbin/bectl", "list", "-H");
            String inUse = null;
            for (String line : r.output().split("\n")) {
                String[] c = line.split("\t");
                if (c.length >= 5 && c[1].contains("N")) inUse = c[0];
            }
            check("bectl lists the boot environment in use: " + inUse, r.success() && inUse != null);
            if (inUse != null) {
                check("  exists(" + inUse + ")", BootEnvironments.exists(inUse));
                check("  with one more letter, one letter less: not there", !BootEnvironments.exists(inUse + "x")
                        && !BootEnvironments.exists(inUse.substring(0, inUse.length() - 1)));
            }
        }

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
