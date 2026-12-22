package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where the system stands: version, support, packages, vulnerabilities, and whether the panel
 * comes back up on its own after a reboot.
 *
 * <p><strong>It only reads.</strong> No command here modifies anything, and none of those used
 * touches the network: it is a card of the Home, and the Home must not be left spinning.
 *
 * <h2>What it does NOT do, and why</h2>
 * It does not run {@code pkg update} nor {@code pkg upgrade -n} nor {@code pkg audit -F}: those
 * are the commands that go to the network and can take minutes. It reads the catalog and the
 * vulnerability database <em>already downloaded</em>, and next to every number it puts <strong>the
 * age of the source</strong>: an exact count derived from data three weeks old looks like a
 * measurement and is not. The real simulation stays on its own page, where it can afford to be
 * slow.
 */
public final class SystemStatus {

    private SystemStatus() { }

    // ---------- commands ----------

    /** What a command wrote and how it ended: both are needed. */
    public record Result(String output, int exitCode, boolean succeeded) {
        public boolean isEmpty() { return output.isBlank(); }
    }

    /**
     * A command through sh, stopped after {@code seconds} (security review 01/12/2026, F58: the output was read to its
     * end first, and only then was the time limit looked at, so a command that never ended was waited for ever).
     */
    static Result run(String script, int seconds, String... values) {
        // The script is fixed text, the values its positional parameters (Shell.runShellWith, MAIL-PARITY.md stage 5).
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.runShellWith(java.time.Duration.ofSeconds(seconds), script, values);
        return new Result(r.outputTrim(), r.exitCode(), r.success());
    }

    // ---------- end of support: a snapshot, and it says so ----------

    /**
     * When the table below was copied by hand from https://www.FreeBSD.org/security/.
     *
     * <p>That page cannot be queried by a program, so this is a constant written by
     * hand — and the card declares it next to the data instead of passing off as a live
     * reading something that is a snapshot.
     */
    public static final String TABLE_READ_ON = "03/09/2026";
    public static final String SUPPORT_SOURCE = "https://www.FreeBSD.org/security/";

    /** series, type, release date, expected end of support. */
    private static final String[][] SUPPORT_END = {
        {"15.1", "RELEASE", "16/06/2026", "31/03/2027"},
        {"15.0", "RELEASE", "02/12/2025", "30/09/2026"},
        {"14.4", "RELEASE", "10/03/2026", "31/12/2026"},
    };

    /**
     * What we know about the support of a series.
     *
     * <p>The case that matters is the one in which the series <strong>is not there</strong>: an
     * empty field reads as "nothing to report", while it is exactly the moment in which the
     * table should be reread. So it says so.
     */
    public static JSONObject supportOf(String series) {
        JSONObject r = new JSONObject()
                .put("series", series)
                .put("tableReadOn", TABLE_READ_ON)
                .put("source", SUPPORT_SOURCE);
        for (String[] e : SUPPORT_END) {
            if (!e[0].equals(series)) continue;
            r.put("known", true).put("type", e[1]).put("release", e[2]).put("endOfSupport", e[3]);
            Long days = daysTo(e[3]);
            if (days != null) {
                r.put("daysToEnd", days);
                r.put("lapsed", days < 0);
            }
            return r.put("note", I18n.tr("server.systemStatus.supportOf.1", java.util.Map.of("tableReadOn", String.valueOf(TABLE_READ_ON), "supportSource", String.valueOf(SUPPORT_SOURCE))));
        }
        return r.put("known", false)
                .put("note", I18n.tr("server.systemStatus.supportOf.2", java.util.Map.of("series", String.valueOf(series), "tableReadOn", String.valueOf(TABLE_READ_ON), "supportSource", String.valueOf(SUPPORT_SOURCE))));
    }

    private static Long daysTo(String data) {
        try {
            LocalDate d = LocalDate.parse(data, DateTimeFormatter.ofPattern("dd/MM/yyyy"));
            return java.time.temporal.ChronoUnit.DAYS.between(LocalDate.now(), d);
        } catch (Exception e) {
            return null;
        }
    }

    // ---------- version ----------

    /**
     * Installed kernel, running kernel and userland, kept separate.
     *
     * <p>During a release upgrade the first two diverge and that is exactly what you want
     * to see: {@code freebsd-version -k} gives the <em>installed</em> kernel even before the
     * reboot, {@code -r} the one really running, {@code -u} the userland
     * (freebsd-version(1) of this system).
     */
    public static JSONObject version() {
        JSONObject r = new JSONObject();
        Result k = run("freebsd-version -k", 15);
        Result ru = run("freebsd-version -r", 15);
        Result u = run("freebsd-version -u", 15);
        Result arch = run("uname -m", 10);
        Result ident = run("uname -i", 10);
        Result rel = run("uname -r", 10);

        boolean measured = k.succeeded() && ru.succeeded() && u.succeeded();
        r.put("measured", measured);
        if (!measured) {
            r.put("error", I18n.tr("server.systemStatus.noFreebsdVersion", java.util.Map.of("out", String.valueOf((k.succeeded() ? "" : k.output()) + (ru.succeeded() ? "" : " " + ru.output()) + (u.succeeded() ? "" : " " + u.output())))));
        }
        r.put("kernelInstalled", k.output())
         .put("kernelRunning", ru.output())
         .put("userland", u.output())
         .put("unameR", rel.output())
         .put("arch", arch.output())
         .put("kernelIdent", ident.output());

        boolean reboot = measured && !k.output().isEmpty() && !ru.output().isEmpty()
                && !k.output().equals(ru.output());
        r.put("restartNeeded", reboot);
        if (reboot) {
            r.put("restartNote", I18n.tr("server.systemStatus.version.1", java.util.Map.of("output", String.valueOf(k.output()), "runningOutput", String.valueOf(ru.output()))));
        }

        String series = seriesOf(u.output().isEmpty() ? rel.output() : u.output());
        r.put("series", series);
        r.put("label", (u.output().isEmpty() ? "?" : u.output())
                + (arch.output().isEmpty() ? "" : " " + arch.output())
                + (ident.output().isEmpty() ? "" : " " + ident.output()));
        return r;
    }

    /** "15.1-RELEASE-p3" -> "15.1". Empty string if it is not recognized. */
    static String seriesOf(String version) {
        Matcher m = Pattern.compile("^([0-9]+\\.[0-9]+)").matcher(version == null ? "" : version.trim());
        return m.find() ? m.group(1) : "";
    }

    // ---------- packages ----------

    /** Where pkg keeps its databases. Asked of pkg, not guessed. */
    static String pkgFolder() {
        Result e = run("pkg config PKG_DBDIR", 15);
        return e.succeeded() && !e.isEmpty() ? e.output().trim() : "/var/db/pkg";
    }

    /** When a file last changed, in seconds since the epoch, or -1 if it is not there. */
    static long mtimeOf(String file) {
        Result e = run("stat -f %m \"$1\" 2>/dev/null", 10, file);
        if (!e.succeeded() || e.isEmpty()) return -1;
        try {
            return Long.parseLong(e.output().trim());
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    /**
     * A file dated more than this after the server's clock is not a fresh file: the clock is behind. The
     * vulnerability database and the catalogs come from the network with the date of their source, so a clock a
     * few minutes off is normal, an hour is not.
     */
    static final long CLOCK_TOLERANCE_S = 3600;

    /**
     * The age of a file that comes from the network: {@code hours}, never negative, and {@code clockBehindHours},
     * how far the file is dated after this server's clock (0 when it is not). A date in the future does not mean
     * "missing" nor "fresh": it means this server's clock is behind, and every age worked out from it is wrong.
     * Until 25/11/2026 a negative age was taken for a missing file: with the clock 15 hours behind, the System
     * page said the vulnerability database was not there and counted no vulnerability.
     */
    static JSONObject ageOf(long mtime, long now) {
        long ahead = mtime - now;
        return new JSONObject().put("hours", Math.max(0, (now - mtime) / 3600))
                .put("clockBehindHours", ahead > CLOCK_TOLERANCE_S ? ahead / 3600 : 0);
    }

    /** The sentence that says this server's clock is behind the date of a file from the network. */
    static String clockBehindNote(String file, long mtime, long behindHours) {
        return I18n.trn("server.systemStatus.clockBehind", behindHours,
                java.util.Map.of("file", file, "date", dateOf(mtime)));
    }

    static String age(long hours) {
        if (hours < 0) return I18n.tr("server.systemStatus.age.1");
        if (hours < 1) return I18n.tr("server.systemStatus.age.2");
        if (hours < 48) return I18n.tr("server.systemStatus.age.hours", java.util.Map.of("n", String.valueOf(hours)));
        return I18n.tr("server.systemStatus.age.3", java.util.Map.of("p", String.valueOf((hours / 24))));
    }

    /** How a date is written in the cards and in the report. */
    static String dateOf(long epochSeconds) {
        return DateTimeFormatter.ofPattern(I18n.tr("server.report.dateTime"))
                .format(Instant.ofEpochSecond(epochSeconds).atZone(ZoneId.systemDefault()));
    }

    /** A repository name ends up in a path: only these characters, and not too many. */
    private static final Pattern REPO_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}");

    /**
     * Where the already downloaded package catalog is, and when it is from.
     *
     * <p>Where it is located is stated by the pkg source ({@code libpkg/repo/binary/common.c}):
     * each repository has its catalog in {@code $PKG_DBDIR/repos/<nome>/db}, with no extension.
     * Before, this looked for a {@code *.sqlite} file other than {@code local.sqlite}, that is the
     * name used by old versions of pkg ({@code repo-<nome>.sqlite}): on FreeBSD 15 that file
     * does not exist, and the card and the report said "unknown age".
     *
     * <p>The date of that file is <strong>not</strong> that of the last {@code pkg update}.
     * At the end of an update pkg gives it the date of the catalog on the server, taken from the
     * response ("Set mtime from http request if possible", {@code libpkg/repo/binary/update.c}),
     * and if the server answers that it has not changed it does not touch it. So it is the
     * <strong>publication</strong> date of the list pkg compares against: exactly the reference
     * point of the count, and it can be read without going to the network.
     *
     * <p>Only enabled repositories count: a disabled one may have left an old catalog, but it
     * does not take part in the comparison. If there is more than one the oldest counts, because
     * the count is only as fresh as its least fresh list.
     */
    public static JSONObject catalog() {
        String dir = pkgFolder();

        // Is the catalog there and readable? Ask pkg: rquery reads the already downloaded
        // catalog, and -U forbids it from going to the network to redo it. If it answers with
        // a package name, the catalog is there; if it does not answer, it is not.
        Result probe = run("pkg rquery -U '%n' 2>&1 | head -3", 60);
        boolean usable = probe.succeeded() && !probe.isEmpty()
                && probe.output().lines().anyMatch(l -> l.matches("[A-Za-z0-9][A-Za-z0-9._+-]*"));

        JSONObject r = dateCatalog(dir, repository(), System.currentTimeMillis() / 1000)
                .put("folder", dir).put("usable", usable).put("testOutput", probe.output());

        if (usable) return r.put("found", true).put("note", catalogNote(r));

        // Not usable: show what is really there, so it is clear why instead of being
        // left with a "not found" that cannot be diagnosed.
        Result content = run("ls -la \"$1\" 2>&1 | head -30", 20, dir);
        return r.put("found", false)
                .put("folderContent", content.output())
                .put("note", I18n.tr("server.systemStatus.catalog.2"));
    }

    /**
     * When the catalog of each enabled repository is from, from the dates of the files in the
     * pkg folder. It runs no commands: it reads file dates. It stands on its own so that the
     * tests can check it on a folder they build themselves, with the dates they choose.
     *
     * @param repository what {@link #repository()} returns: the enabled names come from there.
     *                   If pkg -vv did not answer, the catalogs that exist are taken.
     * @param now        the current time in seconds since 1970, UTC
     */
    static JSONObject dateCatalog(String dir, JSONObject repository, long now) {
        List<String> names = new ArrayList<>();
        boolean fromPkg = repository != null && repository.optBoolean("measured");
        if (fromPkg) {
            JSONArray el = repository.optJSONArray("list");
            for (int i = 0; el != null && i < el.length(); i++) {
                JSONObject o = el.getJSONObject(i);
                if (o.optBoolean("enabled")) names.add(o.optString("name"));
            }
        } else {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(Paths.get(dir, "repos"))) {
                for (Path p : ds)
                    if (Files.isRegularFile(p.resolve("db"))) names.add(p.getFileName().toString());
            } catch (Exception e) { /* no repos folder: try the old name */ }
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(Paths.get(dir), "repo-*.sqlite")) {
                for (Path p : ds) {
                    String f = p.getFileName().toString();
                    String n = f.substring("repo-".length(), f.length() - ".sqlite".length());
                    if (!names.contains(n)) names.add(n);
                }
            } catch (Exception e) { /* not even that */ }
            Collections.sort(names);
        }

        JSONArray list = new JSONArray();
        JSONArray missing = new JSONArray();
        JSONObject oldest = null;
        JSONObject clockBehind = null;
        for (String name : names) {
            JSONObject o = new JSONObject().put("name", name);
            list.put(o);
            if (!REPO_NAME.matcher(name).matches()) {
                o.put("found", false).put("error", I18n.tr("server.systemStatus.dateCatalog.1"));
                missing.put(name);
                continue;
            }
            // First the current location, then the one of old versions of pkg.
            Path file = null;
            for (Path p : List.of(Paths.get(dir, "repos", name, "db"), Paths.get(dir, "repo-" + name + ".sqlite")))
                if (Files.isRegularFile(p)) { file = p; break; }
            long published = -1;
            try {
                if (file != null) published = Files.getLastModifiedTime(file).to(TimeUnit.SECONDS);
            } catch (Exception e) { /* stays -1 */ }
            if (published < 0) {
                o.put("found", false).put("searched", Paths.get(dir, "repos", name, "db").toString());
                missing.put(name);
                continue;
            }
            // A clock behind the pkg server's gives a date in the future: the age is 0, never negative (which
            // would read as "unknown"), and how far behind the clock is gets said, once, for the whole catalog.
            JSONObject a = ageOf(published, now);
            long hours = a.getLong("hours"), behind = a.getLong("clockBehindHours");
            o.put("found", true).put("file", file.toString()).put("published", published)
             .put("date", dateOf(published))
             .put("hours", hours).put("age", behind > 0 ? I18n.tr("server.systemStatus.age.future") : age(hours));
            if (behind > 0 && (clockBehind == null || behind > clockBehind.getLong("hours")))
                clockBehind = new JSONObject().put("hours", behind).put("file", file.toString()).put("published", published);
            if (oldest == null || hours > oldest.getLong("hours")) oldest = o;
        }

        long hours = oldest == null ? -1 : oldest.getLong("hours");
        return new JSONObject().put("repository", list).put("missing", missing).put("fromPkg", fromPkg)
                .put("clockBehindHours", clockBehind == null ? 0 : clockBehind.getLong("hours"))
                .put("clockBehindNote", clockBehind == null ? "" : clockBehindNote(clockBehind.getString("file"),
                        clockBehind.getLong("published"), clockBehind.getLong("hours")))
                .put("hours", hours).put("age", oldest == null ? age(hours) : oldest.getString("age")).put("dated", hours >= 0)
                .put("date", oldest == null ? "" : oldest.getString("date"))
                .put("file", oldest == null ? "" : oldest.getString("file"))
                .put("oldest", oldest == null ? "" : oldest.getString("name"));
    }

    /** The catalog sentence, for the card and the report: only one, written here. */
    static String catalogNote(JSONObject c) {
        JSONArray el = c.optJSONArray("repository");
        JSONArray missing = c.optJSONArray("missing");
        StringBuilder t = new StringBuilder();
        if (c.optBoolean("dated")) {
            List<String> date = new ArrayList<>();
            for (int i = 0; el != null && i < el.length(); i++) {
                JSONObject o = el.getJSONObject(i);
                if (o.optBoolean("found"))
                    date.add(I18n.tr("server.systemStatus.cat.repoOn", java.util.Map.of("name", String.valueOf(o.getString("name")), "date", String.valueOf(o.getString("date")), "ago", String.valueOf(o.getString("age")))));
            }
            t.append(date.size() == 1
                     ? I18n.tr("server.systemStatus.cat.published.one", java.util.Map.of("list", String.valueOf(String.join("; ", date))))
                     : I18n.tr("server.systemStatus.cat.published.other", java.util.Map.of("list", String.valueOf(String.join("; ", date)))));
            if (date.size() > 1)
                t.append(" ").append(I18n.tr("server.systemStatus.cat.oldest", java.util.Map.of("name", String.valueOf(c.optString("oldest")))));
            t.append(" ").append(I18n.tr("server.systemStatus.cat.serverDate"));
        } else if (c.optBoolean("fromPkg") && (el == null || el.length() == 0)) {
            t.append(I18n.tr("server.systemStatus.cat.noRepo"));
        } else {
            List<String> searched = new ArrayList<>();
            for (int i = 0; el != null && i < el.length(); i++)
                searched.add(el.getJSONObject(i).optString("searched", el.getJSONObject(i).optString("name")));
            t.append(searched.isEmpty()
                     ? I18n.tr("server.systemStatus.cat.undatedNoRepos", java.util.Map.of("dir", String.valueOf(c.optString("folder"))))
                     : I18n.tr("server.systemStatus.cat.undatedMissing", java.util.Map.of("list", String.valueOf(String.join(", ", searched)))));
        }
        if (c.optBoolean("dated") && missing != null && missing.length() > 0) {
            List<String> n = new ArrayList<>();
            for (int i = 0; i < missing.length(); i++) n.add(missing.getString(i));
            t.append(" ").append(n.size() == 1
                     ? I18n.tr("server.systemStatus.cat.missing.one", java.util.Map.of("list", String.valueOf(n.get(0))))
                     : I18n.tr("server.systemStatus.cat.missing.other", java.util.Map.of("list", String.valueOf(String.join(", ", n)))));
        }
        if (!c.optString("clockBehindNote").isEmpty()) t.append(" ").append(c.getString("clockBehindNote"));
        return t.toString();
    }

    /**
     * How many packages have a newer version in the already downloaded catalog.
     *
     * <p>Two clarifications that come from the pkg-version(8) manual of this system, not from
     * habit:
     * <ul>
     *   <li><strong>Only {@code <} is counted</strong>, "installed older than the current
     *       version". {@code >} (newer than the index), {@code ?} (not present in the index)
     *       and {@code !} (versions that cannot be compared) are <em>not</em> available
     *       updates: counting them too inflates the number.</li>
     *   <li><strong>{@code -U} is needed</strong>. The manual says that with {@code -R} the
     *       catalog is updated from the network automatically when the command runs with write
     *       permissions, unless this is disabled with {@code -U}. Without it, this card would go
     *       to the network every time the Home is opened.</li>
     * </ul>
     */
    public static JSONObject packages() {
        JSONObject r = new JSONObject();
        Result e = run("pkg version -v -R -U -L '='", 60);
        if (!e.succeeded()) {
            return r.put("measured", false)
                    .put("error", (e.exitCode() < 0
                            ? I18n.tr("server.systemStatus.exitError", java.util.Map.of("cmd", String.valueOf("pkg version")))
                            : I18n.tr("server.systemStatus.exitCode", java.util.Map.of("cmd", String.valueOf("pkg version"), "c", String.valueOf(e.exitCode()))))
                            + (e.isEmpty() ? "" : ": " + e.output()))
                    .put("note", I18n.tr("server.systemStatus.packages.1"));
        }

        int toUpgrade = 0, newer = 0, notInCatalog = 0, notComparable = 0;
        int linesTotal = 0, linesParsed = 0;
        JSONArray list = new JSONArray();
        // "name-version   <   needs updating (index has X)" — the status character is the
        // first isolated symbol after the name.
        Pattern line = Pattern.compile("^(\\S+)\\s+([<>=?!])\\s*(.*)$");
        for (String l : e.output().split("\n")) {
            if (l.isBlank()) continue;
            linesTotal++;
            Matcher m = line.matcher(l.trim());
            if (!m.find()) continue;
            linesParsed++;
            switch (m.group(2)) {
                case "<" -> {
                    toUpgrade++;
                    if (list.length() < 50) list.put(new JSONObject()
                            .put("package", m.group(1)).put("detail", m.group(3)));
                }
                case ">" -> newer++;
                case "?" -> notInCatalog++;
                case "!" -> notComparable++;
                default -> { }
            }
        }

        // If pkg wrote lines and none was interpreted, the "0" is not a count: it is a
        // format I do not recognize. Say so, instead of handing over a reassuring zero.
        if (linesTotal > 0 && linesParsed == 0) {
            return r.put("measured", false)
                    .put("error", I18n.tr("server.systemStatus.packages.2", java.util.Map.of("linesTotal", String.valueOf(linesTotal))))
                    .put("output", e.output().length() > 4000
                            ? e.output().substring(0, 4000) + "\n[...]" : e.output());
        }

        JSONObject catalog = catalog();
        long hours = catalog.optLong("hours", -1);

        // A count without knowing against WHAT it was made is not a measurement. If the
        // catalog is not found the number is shown anyway, but marked: on the real server
        // the card said "0 to update" and "catalog of unknown age" in the same row.
        return r.put("measured", true)
                .put("catalog", catalog)
                .put("catalogReliable", catalog.optBoolean("found"))
                .put("linesTotal", linesTotal)
                .put("linesParsed", linesParsed)
                .put("output", e.output().length() > 4000
                        ? e.output().substring(0, 4000) + "\n[...]" : e.output())
                .put("toUpdate", toUpgrade)
                .put("newer", newer)
                .put("outsideCatalog", notInCatalog)
                .put("notComparable", notComparable)
                .put("list", list)
                .put("catalogHours", hours)
                .put("catalogAge", catalog.optString("age", age(hours)))
                .put("clockBehindHours", catalog.optLong("clockBehindHours"))
                .put("catalogDate", catalog.optString("date"))
                .put("note", I18n.tr("server.systemStatus.countNote", java.util.Map.of("newer", String.valueOf(newer), "out", String.valueOf(notInCatalog), "nc", String.valueOf(notComparable))) + " "
                        // The sentence about the catalog is written by catalog(), the only
                        // place that knows what state it is in: composing it here too gave
                        // things like "updated unknown age ()" when the catalog was there but
                        // could not be dated — a case this copy did not foresee.
                        + catalog.optString("note")
                        + (catalog.optBoolean("found")
                            ? " " + I18n.tr("server.systemStatus.countDescribes")
                            : " " + I18n.tr("server.systemStatus.countNotEnough")));
    }


    // ---------- which repositories the packages come from ----------

    /**
     * The repositories configured for pkg, with the <strong>branch</strong> they take packages from.
     *
     * <p>It serves to explain something that without it looks like a contradiction: "0 packages to
     * update" and "3 vulnerable packages" on the same card. The {@code quarterly} branch is
     * stabilized and receives fixes weeks later than {@code latest}: you can perfectly well
     * be aligned with your own catalog and still have vulnerabilities for which the fix
     * already exists elsewhere. As long as the branch is not written anywhere, whoever looks
     * at the card thinks one of the two numbers is wrong.
     *
     * <p>The branch is <strong>not</strong> a configuration field: pkg does not expose it. It
     * is deduced from the last piece of the address, and the response states that it is a
     * deduction, not a reading.
     *
     * <p>Source: {@code pkg -vv}, which prints the effective configuration (pkg.conf(5)).
     * Read-only, and it does not touch the network.
     */
    public static JSONObject repository() {
        JSONObject r = new JSONObject();
        Result e = run("pkg -vv 2>&1", 30);
        if (!e.succeeded()) {
            return r.put("measured", false)
                    .put("error", I18n.tr("server.systemStatus.repository.1", java.util.Map.of("exitCode", String.valueOf(e.exitCode()), "output", String.valueOf(e.output()))));
        }
        return readRepository(e.output());
    }

    /**
     * The part that interprets the output of {@code pkg -vv}, kept separate so it can be
     * tested on a real output instead of only on the server that has it.
     */
    static JSONObject readRepository(String output) {
        JSONObject r = new JSONObject();
        JSONArray list = new JSONArray();
        String name = null, url = null, enabled = null;
        boolean inside = false;
        for (String line : output.split("\n")) {
            if (line.startsWith("Repositories:")) { inside = true; continue; }
            if (!inside) continue;
            Matcher m = Pattern.compile("^\\s+(\\S+):\\s*\\{").matcher(line);
            if (m.find()) { name = m.group(1); url = null; enabled = null; continue; }
            if (name == null) continue;
            Matcher mu = Pattern.compile("url\\s*:\\s*\"([^\"]+)\"").matcher(line);
            if (mu.find()) url = mu.group(1);
            Matcher ma = Pattern.compile("enabled\\s*:\\s*(\\w+)").matcher(line);
            if (ma.find()) enabled = ma.group(1);
            if (line.trim().startsWith("}") && url != null) {
                list.put(new JSONObject().put("name", name).put("url", url)
                        .put("enabled", "yes".equalsIgnoreCase(String.valueOf(enabled)))
                        .put("branch", branchFrom(url)));
                name = null;
            }
        }
        if (list.length() == 0) {
            return r.put("measured", false)
                    .put("error", I18n.tr("server.systemStatus.readRepository.1"))
                    .put("output", output.length() > 4000
                            ? output.substring(0, 4000) + "\n[...]" : output);
        }
        // The branch that matters is that of the ENABLED repositories: a disabled one
        // brings no packages.
        String main = "";
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.getJSONObject(i);
            if (o.optBoolean("enabled") && !"?".equals(o.optString("branch"))) {
                if (main.isEmpty()) main = o.optString("branch");
                else if (!main.equals(o.optString("branch"))) main = "mixed";
            }
        }
        return r.put("measured", true).put("list", list).put("branch", main)
                .put("note", "quarterly".equals(main)
                    ? I18n.tr("server.systemStatus.readRepository.2")
                    : I18n.tr("server.systemStatus.readRepository.3"));
    }

    /** The branch deduced from the last piece of a repository's address. */
    static String branchFrom(String url) {
        String u = url == null ? "" : url.toLowerCase();
        int slash = u.lastIndexOf('/');
        String last = slash >= 0 ? u.substring(slash + 1) : u;
        if (last.contains("quarterly")) return "quarterly";
        if (last.contains("latest")) return "latest";
        if (last.contains("release")) return "release";
        return last.isEmpty() ? "?" : last;
    }

    // ---------- vulnerabilities' ----------

    /**
     * The detail of each vulnerability: which CVEs, the link to VuXML, and whether the
     * <strong>configured catalog</strong> has a newer version or not.
     *
     * <p>It is the distinction that was missing. {@code pkg audit} says that three packages are
     * vulnerable and puts them on the same level, but there are two cases, and they are opposite:
     * <ul>
     *   <li>the catalog has a newer version: updating <em>might</em> fix it, and there is
     *       something to do;</li>
     *   <li>the catalog does not have it: updating is no use, and insisting is time wasted.</li>
     * </ul>
     * On the real server the three vulnerable packages were all {@code =}, that is already aligned:
     * a card that shows them all alike sends you looking for an update that does not exist.
     *
     * <p><strong>What this check does NOT know</strong> is whether the fix exists outside the
     * configured branch. The local vulnerability database says which versions are vulnerable,
     * the catalog says what is in its own branch, and neither of the two says what is in a
     * different branch. For that the VuXML link is needed, which is in fact reported.
     *
     * <p>It does not touch the network: {@code pkg audit} without {@code -F} and
     * {@code pkg version -U} work on the copies already downloaded.
     */
    public static JSONObject vulnerabilityDetails() {
        Result a = run("pkg audit 2>&1", 90);
        // pkg audit exits with 1 when it FINDS vulnerabilities: only a code other than 0 and 1
        // is a failure.
        if (a.exitCode() != 0 && a.exitCode() != 1) {
            return new JSONObject().put("measured", false)
                    .put("error", (a.exitCode() < 0
                            ? I18n.tr("server.systemStatus.exitError", java.util.Map.of("cmd", String.valueOf("pkg audit")))
                            : I18n.tr("server.systemStatus.exitCode", java.util.Map.of("cmd", String.valueOf("pkg audit"), "c", String.valueOf(a.exitCode()))))
                            + (a.isEmpty() ? "" : ": " + a.output()));
        }
        Result v = run("pkg version -v -R -U 2>/dev/null", 180);
        JSONObject d = readDetails(a.output(), v.succeeded() ? v.output() : null);
        // "Is there a fix?" is answered by the VuXML ranges placed next to the catalog:
        // from which version it is fixed, and whether the catalog has it. Before, this page
        // could only say "if it exists, it is outside your branch".
        if (d.optBoolean("measured") && d.optInt("count", 0) > 0) {
            JSONObject fixes = PackagePlan.fixes();
            if (fixes.optBoolean("success")) {
                JSONArray pk = d.getJSONArray("packages");
                for (int i = 0; i < pk.length(); i++) {
                    JSONObject p = pk.getJSONObject(i);
                    JSONObject c = fixes.getJSONObject("packages").optJSONObject(p.getString("name"));
                    if (c != null) p.put("fix", c);
                }
            } else {
                d.put("fixesError", fixes.optString("error"));
            }
        }
        return d;
    }

    /**
     * The part that interprets, kept separate so it can be tested on the real output of both commands.
     *
     * @param audit   the output of {@code pkg audit} (non-quiet)
     * @param version the output of {@code pkg version -v -R -U}, or {@code null} if it did not answer
     */
    static JSONObject readDetails(String audit, String version) {
        JSONObject r = new JSONObject();

        // The state relative to the catalog, package by package. If pkg version did not
        // answer the map stays empty and every row will say so about itself: better than a
        // made-up symbol.
        java.util.Map<String, String> state = new java.util.HashMap<>();
        if (version != null) {
            Pattern pv = Pattern.compile("^(\\S+?)-([0-9]\\S*)\\s+([<>=?!])\\s");
            for (String l : version.split("\n")) {
                Matcher m = pv.matcher(l);
                if (m.find()) state.put(m.group(1), m.group(3));
            }
        }

        JSONArray packages = new JSONArray();
        JSONObject current = null;
        JSONArray issues = null;
        JSONObject issue = null;
        int totalIssues = 0;
        long declaredIssues = -1, declaredPackages = -1;

        Pattern header = Pattern.compile("^(\\S+?)-([0-9]\\S*) is vulnerable:\\s*$");
        Pattern totals = Pattern.compile("^(\\d+) problem\\(s\\) in (\\d+) package\\(s\\) found\\.\\s*$");

        for (String l : audit.split("\n")) {
            Matcher mi = header.matcher(l);
            if (mi.find()) {
                issues = new JSONArray();
                current = new JSONObject().put("name", mi.group(1)).put("version", mi.group(2))
                        .put("issues", issues);
                packages.put(current);
                issue = null;
                continue;
            }
            Matcher mf = totals.matcher(l.trim());
            if (mf.find()) {
                declaredIssues = Long.parseLong(mf.group(1));
                declaredPackages = Long.parseLong(mf.group(2));
                continue;
            }
            if (current == null) continue;
            String t = l.trim();
            if (t.isEmpty()) { issue = null; continue; }
            if (t.startsWith("CVE:")) {
                // One CVE line per CVE: all of them, not the last one.
                if (issue != null) issue.put("cve", issue.has("cve") ? issue.getString("cve") + ", " + t.substring(4).trim() : t.substring(4).trim());
                continue;
            }
            if (t.startsWith("WWW:")) {
                if (issue != null) issue.put("link", t.substring(4).trim());
                continue;
            }
            // Any other line inside a block is the title of a new problem.
            issue = new JSONObject().put("title", t);
            issues.put(issue);
            totalIssues++;
        }

        // pkg audit counts by itself at the end: it is a free cross-check, and not using it
        // would mean taking our own parser at its word.
        if (declaredPackages < 0) {
            return r.put("measured", false)
                    .put("error", I18n.tr("server.systemStatus.readDetails.1"))
                    .put("output", audit);
        }
        if (declaredPackages != packages.length() || declaredIssues != totalIssues) {
            return r.put("measured", false)
                    .put("error", I18n.tr("server.systemStatus.readDetails.2", java.util.Map.of("declaredIssues", String.valueOf(declaredIssues), "declaredPackages", String.valueOf(declaredPackages), "totalIssues", String.valueOf(totalIssues), "length", String.valueOf(packages.length()))))
                    .put("output", audit);
        }

        // Now, and only now, the part that says whether there is anything to do.
        int withRemedy = 0;
        for (int i = 0; i < packages.length(); i++) {
            JSONObject p = packages.getJSONObject(i);
            String s = state.get(p.getString("name"));
            if (version == null) {
                p.put("catalog", "?").put("remedy", "unknown")
                 .put("explanation", I18n.tr("server.systemStatus.readDetails.3"));
            } else if (s == null) {
                p.put("catalog", "?").put("remedy", "unknown")
                 .put("explanation", I18n.tr("server.systemStatus.readDetails.4"));
            } else if ("<".equals(s)) {
                withRemedy++;
                p.put("catalog", s).put("remedy", "maybe")
                 .put("explanation", I18n.tr("server.systemStatus.readDetails.5"));
            } else if ("=".equals(s)) {
                p.put("catalog", s).put("remedy", "no")
                 .put("explanation", I18n.tr("server.systemStatus.readDetails.6"));
            } else {
                p.put("catalog", s).put("remedy", "unknown")
                 .put("explanation", I18n.tr("server.systemStatus.readDetails.7", java.util.Map.of("s", String.valueOf(s))));
            }
        }

        return r.put("measured", true)
                .put("packages", packages)
                .put("count", packages.length())
                .put("issues", totalIssues)
                .put("withRemedy", withRemedy)
                .put("versionsRead", version != null)
                .put("limit", I18n.tr("server.systemStatus.readDetails.8"));
    }

    /**
     * How many installed packages have a known vulnerability in the already downloaded database.
     *
     * <p><strong>It is another question, not a subset of the one above.</strong> A package can
     * have a vulnerability without there being a version that fixes it, and it can have a newer
     * version without having any vulnerability. The two numbers do not have to match — and if
     * the card does not say so, whoever looks thinks one of the two is wrong.
     */
    public static JSONObject vulnerabilities() {
        JSONObject r = new JSONObject();
        String cat = pkgFolder();
        String db = cat + "/vuln.xml";
        long mtime = mtimeOf(db);
        // Without -F: it uses the local copy and does not touch the network
        // (pkg-audit(8)).
        Result e = run("pkg audit -q", 60);
        // pkg audit exits with 1 when it FINDS vulnerabilities: the code does not tell
        // "I found some" from "I could not look". The database tells them apart.
        if (mtime < 0) {
            return r.put("measured", false)
                    .put("database", db)
                    .put("error", I18n.tr("server.systemStatus.vulnerabilities.1", java.util.Map.of("db", String.valueOf(db))))
                    .put("output", e.output());
        }
        // A database dated after this server's clock is there, and pkg audit reads it all the same: the count
        // stands, but the age does not, and the card says why (the clock, not the database).
        JSONObject dbAgeOf = ageOf(mtime, System.currentTimeMillis() / 1000);
        long hours = dbAgeOf.getLong("hours"), behind = dbAgeOf.getLong("clockBehindHours");
        String dbAge = behind > 0 ? I18n.tr("server.systemStatus.age.future") : age(hours);
        String clockNote = behind > 0 ? " " + clockBehindNote(db, mtime, behind) : "";
        if (!e.succeeded() && e.exitCode() != 1) {
            return r.put("measured", false)
                    .put("database", db).put("databaseHours", hours).put("databaseAge", dbAge).put("clockBehindHours", behind)
                    .put("error", (e.exitCode() < 0
                            ? I18n.tr("server.systemStatus.exitError", java.util.Map.of("cmd", String.valueOf("pkg audit")))
                            : I18n.tr("server.systemStatus.exitCode", java.util.Map.of("cmd", String.valueOf("pkg audit"), "c", String.valueOf(e.exitCode()))))
                            + (e.isEmpty() ? "" : ": " + e.output()));
        }

        // The format of "pkg audit -q" is defined by the pkg source (src/audit.c): in
        // quiet mode it prints ONLY "name-version", one line per package —
        //     if (quiet) { pkg_printf("%n-%v\\n", pkg, pkg); continue; }
        // and the phrase " is vulnerable" is printed only when it is NOT quiet. The previous
        // parser looked for exactly that phrase: with -q it never matched and the count
        // came out zero anyway, always. It was not a measurement, it was a silent defect.
        JSONArray names = new JSONArray();
        int linesTotal = 0;
        Pattern nameVersion = Pattern.compile("^(\\S+?)-[0-9][^\\s]*$");
        for (String l : e.output().split("\n")) {
            String t = l.trim();
            if (t.isEmpty()) continue;
            linesTotal++;
            Matcher m = nameVersion.matcher(t);
            if (m.find()) names.put(m.group(1));
        }

        // The exit code says WHETHER it found some (0 = none, 1 = found); the lines say
        // WHICH. If the two contradict each other the more convenient one is not chosen: we say
        // it could not be measured. That is exactly how a false zero had passed as good.
        boolean foundSome = e.exitCode() == 1;
        if (foundSome && names.length() == 0) {
            return r.put("measured", false)
                    .put("database", db).put("databaseHours", hours).put("databaseAge", dbAge).put("clockBehindHours", behind)
                    .put("error", I18n.tr("server.systemStatus.vulnerabilities.2", java.util.Map.of("linesTotal", String.valueOf(linesTotal))))
                    .put("output", e.output());
        }
        if (!foundSome && names.length() > 0) {
            return r.put("measured", false)
                    .put("database", db).put("databaseHours", hours).put("databaseAge", dbAge).put("clockBehindHours", behind)
                    .put("error", I18n.tr("server.systemStatus.vulnerabilities.3", java.util.Map.of("length", String.valueOf(names.length()))))
                    .put("output", e.output());
        }

        return r.put("measured", true)
                .put("count", names.length())
                .put("packages", names)
                .put("database", db)
                .put("databaseHours", hours)
                .put("databaseAge", dbAge)
                .put("clockBehindHours", behind)
                .put("output", e.output())
                .put("linesTotal", linesTotal)
                .put("note", I18n.tr("server.systemStatus.vulnerabilities.4", java.util.Map.of("p", dbAge)) + clockNote);
    }

    // ---------- base system patches ----------

    /**
     * What patch level the base system is at, and since when.
     *
     * <p>{@code freebsd-version -u} returns {@code 15.0-RELEASE-p3} when the patches have
     * been applied, and {@code 15.0-RELEASE} with no suffix when none has been applied:
     * that is level p0, that is the release as it came out.
     *
     * <p>The number of months is derived from the release date, which comes from the table
     * copied by hand: it is a snapshot, and that is stated.
     */
    public static JSONObject patchLevel() {
        JSONObject v = version();
        JSONObject r = new JSONObject().put("measured", v.optBoolean("measured"));
        if (!v.optBoolean("measured"))
            return r.put("error", v.optString("error"));

        String u = v.optString("userland", "");
        int i = u.indexOf("-p");
        String level = i >= 0 ? u.substring(i + 1) : "p0";
        r.put("level", level).put("noPatch", i < 0).put("userland", u);

        String series = v.optString("series", "");
        JSONObject sup = supportOf(series);
        if (sup.optBoolean("known")) {
            String release = sup.optString("release");
            r.put("release", release).put("releaseFromTableReadOn", TABLE_READ_ON);
            try {
                LocalDate d = LocalDate.parse(release, DateTimeFormatter.ofPattern("dd/MM/yyyy"));
                long days = java.time.temporal.ChronoUnit.DAYS.between(d, LocalDate.now());
                r.put("daysSinceRelease", days).put("monthsSinceRelease", days / 30);
            } catch (Exception ignored) { }
        }

        // Is the base system distributed as packages (pkgbase)? It is measured, not assumed:
        // it changes whether pkg audit covers it or not.
        Result base = run("pkg query '%n' 2>/dev/null | grep -c '^FreeBSD-'", 60);
        long count = -1;
        try { count = Long.parseLong(base.output().trim()); } catch (Exception ignored) { }
        boolean baseInPkg = count > 0;
        r.put("baseInPkg", baseInPkg).put("basePackages", count);

        // In plain words. The previous version was correct and unreadable: whoever
        // read it had to decipher it, and that is worth as much as not writing it.
        String note;
        if (i < 0) {
            long months = r.optLong("monthsSinceRelease", -1);
            String when = r.has("release") ? r.optString("release") : I18n.tr("server.systemStatus.release150");
            note = months >= 0
                 ? I18n.tr("server.systemStatus.noFixesMonths", java.util.Map.of("when", String.valueOf(when), "m", String.valueOf(months)))
                 : I18n.tr("server.systemStatus.noFixes", java.util.Map.of("when", String.valueOf(when)));
        } else {
            note = I18n.tr("server.systemStatus.patchLevel.1", java.util.Map.of("level", String.valueOf(level)));
        }
        if (!baseInPkg) {
            // "The zero above" was true when I wrote it and stopped being true as soon as
            // the count became 3: a sentence that takes for granted a value that changes.
            // Now it does not name the number, so it stays true whatever it is.
            note += I18n.tr("server.systemStatus.patchLevel.2");
        }
        return r.put("note", note)
                .put("explanation", i < 0
                    ? I18n.tr("server.systemStatus.patchLevel.3")
                    : "");
    }

    // ---------- the summary ----------

}
