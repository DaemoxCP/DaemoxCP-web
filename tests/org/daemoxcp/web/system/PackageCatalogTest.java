package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Tests the date of the package catalog: SystemStatus.dateCatalog() and catalogNote(),
 * and what the report's email makes from it (ReportMail.catalogValue, catalogRepositories and packageLine).
 *
 * It works on a pkg folder built here, with the FreeBSD 15 layout and dates decided by
 * the test: where the catalog is and what date it has there is stated by the pkg source
 * (libpkg/repo/binary/common.c: "repos/%s/db"; update.c: the date is the server's).
 * The output of pkg -vv has the exact shape of print_repository() in src/utils.c.
 *
 * The case that motivated it: the report said "Package catalog: age unknown"
 * because it looked for *.sqlite files, the name used by old versions of pkg. At the end the
 * test puts that search back in front of the same folder and shows that it finds nothing.
 *
 * The texts of the server are compared in English, read by key from the language files.
 */
public class PackageCatalogTest {

    static int failed = 0;

    static void require(String what, boolean condition) {
        System.out.println((condition ? "  OK   " : "  FAILED ") + what);
        if (!condition) failed++;
    }

    static final long NOW = 1_790_000_000L;   // a fixed instant: the ages do not depend on the day of the test

    /** A file with the chosen date, as pkg leaves it. */
    static void file(Path p, long hoursAgo) throws Exception {
        Files.createDirectories(p.getParent());
        if (!Files.exists(p)) Files.writeString(p, "SQLite format 3");
        Files.setLastModifiedTime(p, FileTime.from(Instant.ofEpochSecond(NOW - hoursAgo * 3600)));
    }

    /** A repository as "pkg -vv" prints it (print_repository with pad). */
    static String block(String name, String url, boolean enabled) {
        return "  " + name + ": { \n"
             + "    url             : \"" + url + "\",\n"
             + "    enabled         : " + (enabled ? "yes" : "no") + ",\n"
             + "    priority        : 0,\n"
             + "    mirror_type     : \"SRV\",\n"
             + "    signature_type  : \"FINGERPRINTS\",\n"
             + "    fingerprints    : \"/usr/share/keys/pkg\"\n"
             + "  }\n";
    }

    static final String PKG_VV = "Version                 : 2.3.1\n"
            + "PKG_DBDIR = \"/var/db/pkg\";\n"
            + "\nRepositories:\n"
            + block("FreeBSD-ports", "pkg+https://pkg.FreeBSD.org/FreeBSD:15:aarch64/quarterly", true)
            + block("FreeBSD-ports-kmods", "pkg+https://pkg.FreeBSD.org/FreeBSD:15:aarch64/kmods_quarterly_1", true)
            + block("FreeBSD-base", "pkg+https://pkg.FreeBSD.org/FreeBSD:15:aarch64/base_release_1", false);

    public static void main(String[] a) throws Exception {
        I18n.setProcessLanguage("en");
        Path root = Files.createTempDirectory("catalog-test");
        try {
            prove(root);
        } finally {
            try (Stream<Path> s = Files.walk(root)) {
                s.sorted((x, y) -> y.compareTo(x)).forEach(p -> p.toFile().delete());
            }
        }
        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        if (failed > 0) System.exit(1);
    }

    static void prove(Path root) throws Exception {
        JSONObject repo = SystemStatus.readRepository(PKG_VV);
        require("pkg -vv read: 3 repositories, quarterly branch", repo.optBoolean("measured")
                && repo.getJSONArray("list").length() == 3 && "quarterly".equals(repo.optString("branch")));

        System.out.println("\n== FreeBSD 15: two repositories enabled, one disabled with an old catalog ==");
        Path pkg = root.resolve("db1");
        file(pkg.resolve("repos/FreeBSD-ports/db"), 26);
        file(pkg.resolve("repos/FreeBSD-ports-kmods/db"), 50);
        file(pkg.resolve("repos/FreeBSD-base/db"), 24 * 90);   // disabled: it does not count
        file(pkg.resolve("repos/FreeBSD/db"), 24 * 400);       // the name before FreeBSD 15
        file(pkg.resolve("local.sqlite"), 0);                  // the INSTALLED packages, not the catalog
        file(pkg.resolve("vuln.xml"), 2);
        JSONObject c = SystemStatus.dateCatalog(pkg.toString(), repo, NOW);
        require("dated", c.optBoolean("dated"));
        require("the oldest of the enabled ones counts: FreeBSD-ports-kmods, 50 hours -> " + c.optString("oldest")
                + ", " + c.optLong("hours"), "FreeBSD-ports-kmods".equals(c.optString("oldest")) && c.optLong("hours") == 50);
        require("readable age: " + c.optString("age"), I18n.tr("server.systemStatus.age.3", Map.of("p", "2")).equals(c.optString("age")));
        require("the file is repos/FreeBSD-ports-kmods/db", c.optString("file").endsWith("repos/FreeBSD-ports-kmods/db"));
        JSONArray el = c.getJSONArray("repository");
        require("only the two enabled ones, neither FreeBSD-base nor FreeBSD: " + names(el),
                names(el).equals(List.of("FreeBSD-ports", "FreeBSD-ports-kmods")));
        require("each with its own date", el.getJSONObject(0).optLong("hours") == 26
                && !el.getJSONObject(0).optString("date").isEmpty());
        String note = SystemStatus.catalogNote(c);
        System.out.println("  note: " + note);
        require("the note states the two dates and which one counts", note.contains(repoOn(el, "FreeBSD-ports"))
                && note.contains(repoOn(el, "FreeBSD-ports-kmods"))
                && note.contains(I18n.tr("server.systemStatus.cat.oldest", Map.of("name", "FreeBSD-ports-kmods"))));
        require("and that the date is the server's, not of the last check", note.contains(I18n.tr("server.systemStatus.cat.serverDate")));
        require("local.sqlite is never the catalog", !c.toString().contains("local.sqlite"));

        System.out.println("\n== an enabled repository without a downloaded catalog ==");
        Path pkg2 = root.resolve("db2");
        file(pkg2.resolve("repos/FreeBSD-ports/db"), 3);
        c = SystemStatus.dateCatalog(pkg2.toString(), repo, NOW);
        require("dated with what there is (3 hours): " + c.optLong("hours"), c.optBoolean("dated") && c.optLong("hours") == 3);
        require("and FreeBSD-ports-kmods among the missing ones: " + c.optJSONArray("missing"),
                c.getJSONArray("missing").toList().equals(List.of("FreeBSD-ports-kmods")));
        note = SystemStatus.catalogNote(c);
        String missingText = I18n.tr("server.systemStatus.cat.missing.one", Map.of("list", "FreeBSD-ports-kmods"));
        require("the note says so: " + note.substring(Math.max(0, note.indexOf(missingText))),
                note.contains(missingText));

        System.out.println("\n== no catalog: it says where it looked ==");
        Path pkg3 = root.resolve("db3");
        file(pkg3.resolve("local.sqlite"), 0);
        c = SystemStatus.dateCatalog(pkg3.toString(), repo, NOW).put("folder", pkg3.toString());
        require("not dated, hours -1", !c.optBoolean("dated") && c.optLong("hours") == -1);
        note = SystemStatus.catalogNote(c);
        System.out.println("  note: " + note);
        require("the note names the files searched for", note.contains("repos/FreeBSD-ports/db") && note.contains("repos/FreeBSD-ports-kmods/db"));

        System.out.println("\n== old pkg: repo-<name>.sqlite ==");
        Path pkg4 = root.resolve("db4");
        file(pkg4.resolve("repo-FreeBSD.sqlite"), 30);
        JSONObject old = SystemStatus.readRepository("Repositories:\n"
                + block("FreeBSD", "pkg+http://pkg.FreeBSD.org/FreeBSD:14:amd64/quarterly", true));
        c = SystemStatus.dateCatalog(pkg4.toString(), old, NOW);
        require("found under the earlier name too: " + c.optString("file"),
                c.optBoolean("dated") && c.optString("file").endsWith("repo-FreeBSD.sqlite") && c.optLong("hours") == 30);

        System.out.println("\n== pkg -vv does not answer: the catalogs that are there are taken ==");
        JSONObject notMeasured = new JSONObject().put("measured", false);
        c = SystemStatus.dateCatalog(pkg.toString(), notMeasured, NOW);
        require("it finds them all, even those of repositories that may be disabled: " + names(c.getJSONArray("repository")),
                names(c.getJSONArray("repository")).equals(List.of("FreeBSD", "FreeBSD-base", "FreeBSD-ports", "FreeBSD-ports-kmods")));
        require("and it says so (fromPkg false)", !c.optBoolean("fromPkg"));

        System.out.println("\n== a repository name that does not belong in a path ==");
        JSONObject odd = new JSONObject().put("measured", true).put("list", new JSONArray()
                .put(new JSONObject().put("name", "../../etc").put("enabled", true))
                .put(new JSONObject().put("name", "FreeBSD-ports").put("enabled", true)));
        c = SystemStatus.dateCatalog(pkg.toString(), odd, NOW);
        require("not used in a path, and reported: " + c.getJSONArray("repository").getJSONObject(0),
                c.getJSONArray("repository").getJSONObject(0).has("error")
                && !c.getJSONArray("repository").getJSONObject(0).has("file"));

        System.out.println("\n== a clock behind the server ==");
        Path pkg5 = root.resolve("db5");
        file(pkg5.resolve("repos/FreeBSD-ports/db"), -2);   // two hours "in the future"
        c = SystemStatus.dateCatalog(pkg5.toString(), repo, NOW);
        require("age 0, not negative (which to the reader would mean unknown): " + c.optLong("hours"), c.optLong("hours") == 0);
        // Two hours is past the tolerance: the clock is behind, and the catalog says so instead of "less than an hour ago".
        require("the clock is 2 hours behind: " + c.optLong("clockBehindHours"), c.optLong("clockBehindHours") == 2);
        require("the note names the file and is part of the catalog sentence",
                c.optString("clockBehindNote").contains(pkg5.resolve("repos/FreeBSD-ports/db").toString())
                && SystemStatus.catalogNote(c).contains(c.optString("clockBehindNote")));
        require("the age reads as dated ahead of the clock, not as fresh: " + c.optString("age"),
                I18n.tr("server.systemStatus.age.future").equals(c.optString("age")));
        Path pkg6 = root.resolve("db6");
        Files.createDirectories(pkg6.resolve("repos/FreeBSD-ports"));
        Files.writeString(pkg6.resolve("repos/FreeBSD-ports/db"), "SQLite format 3");
        Files.setLastModifiedTime(pkg6.resolve("repos/FreeBSD-ports/db"), FileTime.from(Instant.ofEpochSecond(NOW + 1800)));
        c = SystemStatus.dateCatalog(pkg6.toString(), repo, NOW);
        require("half an hour ahead is within the tolerance: no clock note", c.optLong("clockBehindHours") == 0
                && c.optString("clockBehindNote").isEmpty() && !SystemStatus.catalogNote(c).contains("ntpd"));

        System.out.println("\n== the age of a file from the network (the vulnerability database) ==");
        JSONObject a = SystemStatus.ageOf(NOW + 15 * 3600, NOW);
        require("15 hours in the future: age 0 and the clock 15 hours behind, not \"missing\": " + a,
                a.getLong("hours") == 0 && a.getLong("clockBehindHours") == 15);
        a = SystemStatus.ageOf(NOW - 50 * 3600, NOW);
        require("50 hours old: age 50, clock fine: " + a, a.getLong("hours") == 50 && a.getLong("clockBehindHours") == 0);
        a = SystemStatus.ageOf(NOW + 3600, NOW);
        require("exactly one hour ahead: still within the tolerance: " + a, a.getLong("clockBehindHours") == 0);

        System.out.println("\n== the report ==");
        c = SystemStatus.dateCatalog(pkg.toString(), repo, NOW);
        String value = ReportMail.catalogValue("en", c);
        List<String> repos = ReportMail.catalogRepositories("en", c);
        System.out.println("    " + value);
        repos.forEach(x -> System.out.println("    - " + x));
        require("no more \"unknown age\"", !value.contains(I18n.t("en", "server.systemStatus.age.1"))
                && !value.equals(I18n.t("en", "mail.report.fact.catalogUnknown")));
        require("two catalogs: the oldest in the row", value.equals(I18n.t("en", "mail.report.fact.oldestPublished",
                Map.of("howMuch", c.optString("age"), "date", c.optString("date")))));
        require("  and one line per repository, with the date",
                repos.contains(publishedOn(c.getJSONArray("repository"), "FreeBSD-ports"))
                && repos.contains(publishedOn(c.getJSONArray("repository"), "FreeBSD-ports-kmods")));
        c = SystemStatus.dateCatalog(pkg2.toString(), repo, NOW);
        value = ReportMail.catalogValue("en", c);
        repos = ReportMail.catalogRepositories("en", c);
        System.out.println("    " + value);
        repos.forEach(x -> System.out.println("    - " + x));
        require("with a single catalog: its date and age in the row", value.equals(I18n.t("en", "mail.report.fact.published",
                Map.of("date", repoField(c.getJSONArray("repository"), "FreeBSD-ports", "date"),
                        "howMuch", I18n.t("en", "server.systemStatus.age.hours", Map.of("n", "3"))))));
        require("  and the repository without a catalog has its own line, saying its packages are not counted",
                repos.equals(List.of(I18n.t("en", "mail.report.repositoryNoCatalog", Map.of("name", "FreeBSD-ports-kmods")))));
        require("no catalog data at all: the date is unknown, said", ReportMail.catalogValue("en", null)
                .equals(I18n.t("en", "mail.report.fact.catalogUnknown")) && ReportMail.catalogRepositories("en", null).isEmpty());

        require("package: \"curl-8.21.0 -> 8.22.0\"", "curl-8.21.0 -> 8.22.0".equals(ReportMail.packageLine(
                new JSONObject().put("package", "curl-8.21.0").put("detail", "needs updating (remote has 8.22.0)"))));
        require("with \"index has\" too", "kafka-4.3.0 -> 4.3.1".equals(ReportMail.packageLine(
                new JSONObject().put("package", "kafka-4.3.0").put("detail", "needs updating (index has 4.3.1)"))));
        require("a different detail stays as it is", "x-1: other".equals(ReportMail.packageLine(
                new JSONObject().put("package", "x-1").put("detail", "other"))));

        System.out.println("\n== the earlier search, in front of the FreeBSD 15 folder ==");
        String before = howItSearchedBefore(pkg);
        require("it found nothing (\"" + before + "\"), hence \"unknown age\"", before.isEmpty());
    }

    /** A field of the repository with that name in the catalog's list (the date and the age it measured). */
    static String repoField(JSONArray el, String name, String field) {
        for (int i = 0; i < el.length(); i++)
            if (name.equals(el.getJSONObject(i).optString("name"))) return el.getJSONObject(i).optString(field);
        return "(" + name + " missing)";
    }

    /** "name on date (age)" of a repository, as the note writes it. */
    static String repoOn(JSONArray el, String name) {
        return I18n.tr("server.systemStatus.cat.repoOn",
                Map.of("name", name, "date", repoField(el, name, "date"), "ago", repoField(el, name, "age")));
    }

    /** "name: published on date" of a repository, as the report's email writes it. */
    static String publishedOn(JSONArray el, String name) {
        return I18n.t("en", "mail.report.repositoryPublished", Map.of("name", name, "date", repoField(el, name, "date")));
    }

    static List<String> names(JSONArray el) {
        List<String> n = new ArrayList<>();
        for (int i = 0; i < el.length(); i++) n.add(el.getJSONObject(i).getString("name"));
        return n;
    }

    /** find <dir> -maxdepth 3 -type f -name '*.sqlite' ! -name 'local.sqlite', the most recent. */
    static String howItSearchedBefore(Path dir) throws Exception {
        try (Stream<Path> s = Files.walk(dir, 3)) {
            return s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".sqlite"))
                    .filter(p -> !p.getFileName().toString().equals("local.sqlite"))
                    .max((x, y) -> x.toFile().lastModified() < y.toFile().lastModified() ? -1 : 1)
                    .map(Path::toString).orElse("");
        }
    }
}
