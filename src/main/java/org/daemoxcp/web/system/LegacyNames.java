package org.daemoxcp.web.system;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * The names the panel gave to its files and boot environments in Italian until 24/11/2026 (r26), next to their English
 * ones. What an earlier version wrote must still be found: the inventory taken before a FreeBSD jump is read after the
 * reboot, a copy of MySQL 8.0 is read weeks later to go back, a boot environment is the way back for months.
 */
public final class LegacyNames {

    private LegacyNames() {}

    /** The file under its new name if it is there, otherwise under its old one, otherwise the new (missing) one. */
    public static Path either(Path dir, String now, String old) {
        Path n = dir.resolve(now);
        if (Files.exists(n, LinkOption.NOFOLLOW_LINKS)) return n;
        Path o = dir.resolve(old);
        return Files.exists(o, LinkOption.NOFOLLOW_LINKS) ? o : n;
    }

    /**
     * The newest boot environment whose name starts with one of the prefixes, or an empty string.
     *
     * @param bectlList the output of {@code bectl list -H}: name, active, mountpoint, space, created, separated by tabs
     *                  (bectl(8)); "created" is "YYYY-MM-DD HH:MM", so the text order is the time order
     *
     * <p>By creation, not by name: with two prefixes the name order puts every "prima-di-..." after every
     * "before-...", and the way back offered would be the oldest one.
     */
    public static String newestBootEnvironment(String bectlList, String... prefixes) {
        String best = "", bestCreated = "";
        for (String line : (bectlList == null ? "" : bectlList).split("\n")) {
            String[] c = line.split("\t");
            if (c.length < 5) continue;
            String name = c[0].trim(), created = c[4].trim();
            boolean ours = false;
            for (String p : prefixes) ours |= name.startsWith(p);
            if (!ours || created.isEmpty()) continue;
            if (created.compareTo(bestCreated) > 0 || (created.equals(bestCreated) && name.compareTo(best) > 0)) {
                best = name;
                bestCreated = created;
            }
        }
        return best;
    }
}
