package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.daemoxcp.web.i18n.I18n;

/**
 * The exact plan of an upgrade and the answer to "is the fix there?".
 *
 * The outputs below have the shape the pkg source prints (src/utils.c for the plan,
 * src/audit.c for the JSON): sections with the entries indented by a tab, the totals at the
 * bottom, " (vulnerable!)" next to target versions that are still vulnerable, the VuXML
 * ranges like "&gt;= a : &lt; b".
 *
 * The case that motivated the class is at the end of the fix group: nginx 1.30.4,3,
 * catalog stuck at the same one, VuXML saying "&lt; 1.30.5,3". The card said at the same
 * time "protected: the patch will not be applied" and "no update in your branch", and it
 * was not clear whether the patch was there.
 *
 * With the argument `simulation` it also tests the database copy, against a fake pkg: it
 * must be run from tests/pkg-simulation-test.sh, which puts the fake one in the PATH. The
 * argument and the FAKE_DB variable are the names that script passes: they change only
 * together with it.
 *
 * The texts of the server are compared in English, read by key from the language files.
 */
public class PackagePlanTest {

    private static int failed = 0;

    /** Simplified comparison for the tests: epoch after the comma, revision after "_", then the numbers. */
    static final PackagePlan.VersionComparator CMP = (a, b) -> {
        String[] ea = a.split(","), eb = b.split(",");
        int epa = ea.length > 1 ? Integer.parseInt(ea[1]) : 0, epb = eb.length > 1 ? Integer.parseInt(eb[1]) : 0;
        if (epa != epb) return Integer.compare(epa, epb);
        String[] ra = ea[0].split("_"), rb = eb[0].split("_");
        String[] pa = ra[0].split("[.+]"), pb = rb[0].split("[.+]");
        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            long x = i < pa.length ? Long.parseLong(pa[i]) : 0, y = i < pb.length ? Long.parseLong(pb[i]) : 0;
            if (x != y) return Long.compare(x, y);
        }
        int rva = ra.length > 1 ? Integer.parseInt(ra[1]) : 0, rvb = rb.length > 1 ? Integer.parseInt(rb[1]) : 0;
        return Integer.compare(rva, rvb);
    };

    public static void main(String[] args) throws Exception {
        I18n.setProcessLanguage("en");
        if (args.length > 0 && args[0].equals("simulation")) { simulation(); finish(); return; }

        // ---------------- the plan ----------------

        JSONObject p = PackagePlan.readPlan(String.join("\n",
            "Updating database digests format: . done",
            "Checking integrity... done (0 conflicting)",
            "The following 1 package(s) will be affected (of 0 checked):",
            "",
            "Installed packages to be UPGRADED:",
            "\tkafka: 4.3.0 -> 4.3.1",
            "",
            "Number of packages to be upgraded: 1",
            "",
            "81 MiB to be downloaded."));
        check("kafka alone: measured", p.getBoolean("measured"));
        JSONObject k = p.getJSONArray("changes").getJSONObject(0);
        check("kafka alone: 4.3.0 -> 4.3.1",
            "upgrade".equals(k.getString("type")) && "kafka".equals(k.getString("name"))
            && "4.3.0".equals(k.getString("from")) && "4.3.1".equals(k.getString("to")));
        check("kafka alone: not still vulnerable", !k.getBoolean("stillVulnerable"));

        String big = String.join("\n",
            "The following 5 package(s) will be affected (of 0 checked):",
            "",
            "Installed packages to be REMOVED:",
            "\tphp84-pecl-rdkafka: 6.0.3_1 (conflicts with php84-pecl-rdkafka6)",
            "",
            "New packages to be INSTALLED:",
            "\tpcre2: 10.45",
            "",
            "Installed packages to be REINSTALLED:",
            "\tphp84-8.4.19 (direct dependency changed: pcre2)",
            "",
            "Installed packages to be UPGRADED:",
            "\tnginx: 1.30.4,3 -> 1.30.5,3",
            "\topenssl35: 3.5.2 -> 3.5.3 (vulnerable!)",
            "",
            "Number of packages to be removed: 1",
            "Number of packages to be installed: 1",
            "Number of packages to be upgraded: 2",
            "Number of packages to be reinstalled: 1",
            "",
            "The process will require 2 MiB more space.",
            "12 MiB to be downloaded.");
        p = PackagePlan.readPlan(big);
        check("big plan: measured and with 5 changes", p.getBoolean("measured") && p.getJSONArray("changes").length() == 5);
        check("big plan: the removal has name, version and reason",
            find(p, "php84-pecl-rdkafka").getString("type").equals("remove")
            && find(p, "php84-pecl-rdkafka").getString("from").equals("6.0.3_1")
            && find(p, "php84-pecl-rdkafka").getString("reason").startsWith("conflicts with"));
        check("big plan: the new installation", "10.45".equals(find(p, "pcre2").getString("to")));
        check("big plan: the reinstallation splits name and version",
            "8.4.19".equals(find(p, "php84").getString("from")) && find(p, "php84").getString("reason").contains("pcre2"));
        check("big plan: nginx with the epoch", "1.30.5,3".equals(find(p, "nginx").getString("to")));
        check("big plan: openssl still vulnerable after the upgrade",
            find(p, "openssl35").getBoolean("stillVulnerable") && "3.5.3".equals(find(p, "openssl35").getString("to")));

        // pkg 2.9.4's own answer on the bench, 22/12/2026: the reason of a new package after its repository.
        p = PackagePlan.readPlan(String.join("\n",
            "The following 4 package(s) will be affected (of 0 checked):",
            "",
            "New packages to be INSTALLED:",
            "\tpy312-fail2ban: 1.1.1_1 [FreeBSD-ports]",
            "\tpy312-sqlite3: 3.12.16_10 [FreeBSD-ports] (required by py312-fail2ban)",
            "\tsqlite-icu: 3.55.0,1 [FreeBSD-ports] (required by php84-pdo_sqlite, php84-sqlite3)",
            "\told: 1.0 [FreeBSD-ports] (required by x) (vulnerable!)",
            "",
            "Number of packages to be installed: 4",
            "",
            "The process will require 8 MiB more space."));
        check("pkg 2.9, a new package with its reason: measured, 4 changes", p.getBoolean("measured") && p.getJSONArray("changes").length() == 4);
        check("  the version, the repository and the reason, each in its place", "3.55.0,1".equals(find(p, "sqlite-icu").getString("to"))
            && "FreeBSD-ports".equals(find(p, "sqlite-icu").getString("repo"))
            && "required by php84-pdo_sqlite, php84-sqlite3".equals(find(p, "sqlite-icu").getString("reason")));
        check("  the one asked for has none", find(p, "py312-fail2ban").getString("reason").isEmpty());
        check("  the reason and the vulnerable mark together", find(p, "old").getBoolean("stillVulnerable")
            && "required by x".equals(find(p, "old").getString("reason")) && !find(p, "sqlite-icu").getBoolean("stillVulnerable"));

        p = PackagePlan.readPlan(String.join("\n",
            "Installed packages LOCKED:",
            "\tPackage openjdk21-21.0.8+9.1 is locked and may not be upgraded to version 21.0.9+10.1",
            "",
            "Installed packages to be UPGRADED:",
            "\tkafka: 4.3.0 -> 4.3.1",
            "",
            "Number of packages to be upgraded: 1"));
        check("locked in the plan: measured", p.getBoolean("measured"));
        JSONObject b = p.getJSONArray("lockedPackages").getJSONObject(0);
        check("locked in the plan: name, version and where it would go",
            "openjdk21".equals(b.getString("name")) && "21.0.8+9.1".equals(b.getString("version"))
            && "21.0.9+10.1".equals(b.getString("to")));

        p = PackagePlan.readPlan(String.join("\n",
            "Checking integrity... done (0 conflicting)",
            "",
            "php84-pecl-rdkafka-6.0.3_1 is locked and may not be modified",
            "Your packages are up to date."));
        check("locked as an event (older pkg): the name with the dashes",
            p.getJSONArray("lockedPackages").length() == 1
            && "php84-pecl-rdkafka".equals(p.getJSONArray("lockedPackages").getJSONObject(0).getString("name")));

        p = PackagePlan.readPlan("Checking for upgrades (1 candidates): 100%\nYour packages are up to date.");
        check("nothing to do", p.getBoolean("measured") && p.getBoolean("nothingToDo") && p.getJSONArray("changes").isEmpty());

        p = PackagePlan.readPlan("pkg: No packages available to upgrade matching 'kafka' have been found in the repositories");
        check("pkg error reported, not hidden", p.getJSONArray("pkgErrors").length() == 1);

        p = PackagePlan.readPlan(String.join("\n",
            "Installed packages to be UPGRADED:",
            "\tnginx: 1.30.4,3 -> 1.30.5,3 [FreeBSD-latest]",
            "",
            "Number of packages to be upgraded: 1"));
        check("with several repositories: the repository name", "FreeBSD-latest".equals(find(p, "nginx").getString("repo")));

        // Counts that do not add up do not become a "complete" plan.
        p = PackagePlan.readPlan(String.join("\n",
            "Installed packages to be UPGRADED:",
            "\tkafka: 4.3.0 -> 4.3.1",
            "",
            "Number of packages to be upgraded: 2"));
        check("different total: not measured", !p.getBoolean("measured"));
        p = PackagePlan.readPlan(String.join("\n",
            "Installed packages to be UPGRADED:",
            "\tkafka 4.3.0 4.3.1",
            "",
            "Number of packages to be upgraded: 1"));
        check("unreadable line: not measured", !p.getBoolean("measured") && p.getJSONArray("unreadable").length() == 1);
        p = PackagePlan.readPlan(String.join("\n",
            "Installed packages to be UPGRADED:",
            "\tkafka: 4.3.0 -> 4.3.1"));
        check("missing total: not measured", !p.getBoolean("measured"));

        // ---------------- the fingerprint ----------------

        JSONObject a1 = PackagePlan.readPlan(big).put("unlockedPackages", new JSONArray().put("nginx"));
        String g2 = big.replace("\tnginx: 1.30.4,3 -> 1.30.5,3\n\topenssl35: 3.5.2 -> 3.5.3 (vulnerable!)",
                                   "\topenssl35: 3.5.2 -> 3.5.3 (vulnerable!)\n\tnginx: 1.30.4,3 -> 1.30.5,3");
        JSONObject a2 = PackagePlan.readPlan(g2).put("unlockedPackages", new JSONArray().put("nginx"));
        check("signature: same plan in another order, same signature", PackagePlan.signature(a1).equals(PackagePlan.signature(a2)));
        JSONObject a3 = PackagePlan.readPlan(big.replace("1.30.5,3", "1.30.6,3")).put("unlockedPackages", new JSONArray().put("nginx"));
        check("signature: a different version changes the signature", !PackagePlan.signature(a1).equals(PackagePlan.signature(a3)));
        JSONObject a4 = PackagePlan.readPlan(big).put("unlockedPackages", new JSONArray().put("nginx").put("php84"));
        check("signature: one more lock to remove changes the signature", !PackagePlan.signature(a1).equals(PackagePlan.signature(a4)));

        // ---------------- is there a fix? ----------------

        String audit = """
            {
                "pkg_count": 2,
                "packages": {
                    "nginx": {
                        "version": "1.30.4,3",
                        "issue_count": 1,
                        "issues": [
                            {
                                "Affected versions": [
                                    ">= 1.25.0 : < 1.30.5,3"
                                ],
                                "description": "nginx -- buffer overflow when using ngx_http_v3_module",
                                "cve": [
                                    "CVE-2026-90439"
                                ],
                                "url": "https://vuxml.FreeBSD.org/freebsd/0f2a9d3c-9a3d-11f1-9d0e-001b217b3468.html"
                            }
                        ],
                        "reverse dependencies": []
                    },
                    "curl": {
                        "version": "8.15.0",
                        "issue_count": 2,
                        "issues": [
                            { "Affected versions": ["< 8.16.0"], "description": "curl -- one", "cve": ["CVE-2026-1"], "url": "u1" },
                            { "Affected versions": ["< 8.17.0"], "description": "curl -- two", "cve": ["CVE-2026-2"], "url": "u2" }
                        ],
                        "reverse dependencies": ["git"]
                    }
                }
            }""";
        JSONObject va = PackagePlan.readAudit(audit);
        check("audit: two packages read", va.length() == 2);
        JSONArray nginxIssues = va.getJSONObject("nginx").getJSONArray("issues");
        check("audit: the nginx range", ">= 1.25.0 : < 1.30.5,3".equals(nginxIssues.getJSONObject(0).getJSONArray("ranges").getString(0)));
        check("audit: no vulnerable package", PackagePlan.readAudit("{\n    \"pkg_count\": 0\n}").length() == 0);

        // THE REAL CASE: installedVersion 1.30.4,3, catalog stuck at the same one, VuXML "< 1.30.5,3".
        JSONObject v = PackagePlan.assessFix("1.30.4,3", "1.30.4,3", nginxIssues, CMP);
        check("nginx: the fix exists but not on the branch", "fix-outside-branch".equals(v.getString("verdict")));
        check("nginx: from 1.30.5,3", "1.30.5,3".equals(v.getString("firstFixed")));
        check("nginx: the text says the lock has nothing to do with it", v.getString("explanation").equals(
            I18n.tr("server.packagePlan.assessFix.6", Map.of("firstFixed", "1.30.5,3", "p", "1.30.4,3"))));

        v = PackagePlan.assessFix("1.30.4,3", "1.30.5,3", nginxIssues, CMP);
        check("nginx with 1.30.5,3 in the catalog: upgrading fixes it", "fixed-by-upgrade".equals(v.getString("verdict")));

        JSONArray curl = va.getJSONObject("curl").getJSONArray("issues");
        v = PackagePlan.assessFix("8.15.0", "8.16.0", curl, CMP);
        check("curl: 8.16.0 closes only one of the two", "upgrade-not-enough".equals(v.getString("verdict"))
            && "8.17.0".equals(v.getString("firstFixed")) && v.getString("explanation").contains("curl -- two"));
        v = PackagePlan.assessFix("8.15.0", "8.17.0", curl, CMP);
        check("curl: 8.17.0 closes both", "fixed-by-upgrade".equals(v.getString("verdict")));
        v = PackagePlan.assessFix("8.15.0", "", curl, CMP);
        check("curl: catalog without the package, fix from 8.17.0",
            "fix-outside-branch".equals(v.getString("verdict")) && "8.17.0".equals(v.getString("firstFixed")));

        v = PackagePlan.assessFix("2.1", "2.1", issues(">= 0"), CMP);
        check("no upper bound: no fix", "no-fix".equals(v.getString("verdict")));
        v = PackagePlan.assessFix("2.1", "2.1", issues("<= 2.1"), CMP);
        check("'<=': fix not stated", "fix-not-stated".equals(v.getString("verdict")));
        v = PackagePlan.assessFix("2.1", "2.1", issues("= 2.1"), CMP);
        check("'=': only that version, but the catalog has no other one", "fix-outside-branch".equals(v.getString("verdict")));
        // Several ranges: the one that counts is the one installedVersion falls in, not the first.
        v = PackagePlan.assessFix("1.27.5", "1.27.5", issues("< 1.26.3", ">= 1.27.0 : < 1.28.1"), CMP);
        check("two version branches: the fix of the right branch", "1.28.1".equals(v.getString("firstFixed")));
        v = PackagePlan.assessFix("1.27.5", "1.28.0", issues("< 1.26.3", ">= 1.27.0 : < 1.28.1"), CMP);
        check("two version branches: 1.28.0 is not enough", "upgrade-not-enough".equals(v.getString("verdict")));
        v = PackagePlan.assessFix("3.0", "3.0", issues("< 2.0"), CMP);
        check("version outside every range: unknown, nothing invented", "unknown".equals(v.getString("verdict")));
        PackagePlan.VersionComparator broken = (x, y) -> { throw new IllegalStateException("pkg does not answer"); };
        v = PackagePlan.assessFix("1.30.4,3", "1.30.4,3", nginxIssues, broken);
        check("broken comparison: unknown, said by the exception's kind, never its text (r19) (" + v.optString("explanation") + ")",
                "unknown".equals(v.getString("verdict")) && v.getString("explanation").contains("(IllegalStateException)")
                        && !v.getString("explanation").contains("pkg does not answer"));

        check("bounds: one", PackagePlan.bounds("< 1.30.5,3").size() == 1);
        check("bounds: two", PackagePlan.bounds(">= 1.25.0 : < 1.30.5,3").size() == 2);


        // ---------------- the package overview ----------------
        // Lines taken from FreeBSD 15.1 (pkg 2.6): "<" with the catalog version, "?" not in the
        // catalog, ">" newer, "=" does not appear with -L=.
        java.util.Map<String, String> upgrades = PackagePlan.toUpgrade(String.join("\n",
            "FreeBSD-acct-15.1                  ?   orphaned: base/FreeBSD-acct",
            "nginx-1.28.3,3                     <   needs updating (remote has 1.30.5_1,3)",
            "php84-mbstring-8.4.19              <   needs updating (remote has 8.4.26)",
            "openjdk25-25.0.4+7.f.1_1           <   needs updating (remote has 25.0.5+3.f.1)",
            "sqlite3-3.53.4,1                   >   succeeds remote (remote has 3.53.3,1)",
            "broken-1.0                         <   needs updating (remote has ; rm -rf /)",
            ""));
        check("overview: the '<' lines give the name and the catalog version", "1.30.5_1,3".equals(upgrades.get("nginx"))
            && "8.4.26".equals(upgrades.get("php84-mbstring")) && "25.0.5+3.f.1".equals(upgrades.get("openjdk25")));
        check("overview: '?' and '>' are not upgrades", !upgrades.containsKey("FreeBSD-acct") && !upgrades.containsKey("sqlite3"));
        check("overview: a version with odd characters stays out", !upgrades.containsKey("broken") && upgrades.size() == 3);
        java.util.Map<String, String[]> ins = PackagePlan.installed("nginx\t1.28.3,3\t1\nphp84\t8.4.19\t0\nbad\t1 2\t0\n\n");
        check("overview: pkg query gives version and lock", ins.size() == 2 && "1".equals(ins.get("nginx")[1])
            && "8.4.19".equals(ins.get("php84")[0]) && "0".equals(ins.get("php84")[1]));
        I18n.setCurrent("en");
        check("overview: the kind of change reads in the language of whoever is looking",
            "upgrade".equals(PackagePlan.kindName("upgrade")) && "remove".equals(PackagePlan.kindName("remove")));

        finish();
    }

    /**
     * The database copy against a fake pkg: it unlocks in the copy, extends the list with the
     * protected dependencies that pkg names, leaves the real database intact and deletes the copy.
     */
    static void simulation() throws Exception {
        String db = System.getenv("FAKE_DB");
        if (db == null) { check("FAKE_DB set (run tests/pkg-simulation-test.sh)", false); return; }
        Path locked = Path.of(db, "locked");
        Set<String> lockedPackages = Set.of("kafka", "openjdk21", "nginx");
        // What interrupted simulations left: one of a panel of before (mktemp's letters), one of this one; and one in use.
        Path oldOne = Files.createDirectory(Path.of("/var/tmp/daemoxcp-simulation.aB3dE6")), ofOurs = Files.createDirectory(Path.of("/var/tmp/daemoxcp-simulation.1234567890123"));
        Path inUse = Files.createDirectory(Path.of("/var/tmp/daemoxcp-simulation.9876543210987"));
        for (Path left : List.of(oldOne, ofOurs, inUse)) Files.writeString(left.resolve("local.sqlite"), "a copy");
        for (Path left : List.of(oldOne, ofOurs)) Files.setLastModifiedTime(left, FileTime.from(Instant.now().minus(PackagePlan.COPY_AGE).minusSeconds(60)));
        Files.setLastModifiedTime(inUse, FileTime.from(Instant.now().minus(PackagePlan.COPY_AGE).plusSeconds(600)));
        int copiesBefore = copiesLeft() - 2;

        JSONObject p = PackagePlan.planFor(List.of("kafka"), lockedPackages, x -> null);
        check("simulation: the copies interrupted ones left are gone, one that may be in use stays",
                !Files.exists(oldOne) && !Files.exists(ofOurs) && Files.exists(inUse.resolve("local.sqlite")));
        check("simulation: succeeded and measured", p.optBoolean("success") && p.optBoolean("measured"));
        check("simulation: pkg named openjdk21 and it was added",
            p.getJSONArray("unlockedPackages").toList().equals(List.of("kafka", "openjdk21")));
        check("simulation: the final plan upgrades kafka and openjdk21",
            find(p, "kafka") != null && find(p, "openjdk21") != null && p.getJSONArray("lockedPackages").isEmpty());
        // pkg upgrades itself before everything else, but with -n it does not say so: the plan must.
        JSONObject first = p.getJSONArray("changes").getJSONObject(0);
        check("simulation: pkg upgrading itself is at the top of the plan",
            "pkg".equals(first.getString("name")) && "2.1.0".equals(first.getString("from")) && "2.2.0".equals(first.getString("to")));
        check("simulation: runnable and with a signature", p.getBoolean("runnable") && p.getString("signature").length() == 16);
        check("simulation: the REAL database is still locked",
            Files.exists(locked.resolve("kafka")) && Files.exists(locked.resolve("openjdk21")));
        check("simulation: the copy was deleted", copiesLeft() == copiesBefore);

        p = PackagePlan.planFor(List.of("kafka"), lockedPackages,
                x -> x.getString("name").equals("openjdk21") && x.getString("to").equals("21.0.9+10.1")
                     ? "it is the JDK the panel runs on" : null);
        check("simulation: the panel's JDK stays a blocker with its reason",
            p.getJSONArray("blockers").length() == 1
            && p.getJSONArray("blockers").getJSONObject(0).getString("reason").contains("JDK"));
        check("simulation: with a blocker it is not runnable", !p.getBoolean("runnable"));
        check("simulation: here too the copy is gone", copiesLeft() == copiesBefore);

        p = PackagePlan.planFor(List.of("nginx"), lockedPackages, x -> null);
        check("simulation: nginx has no upgrades, and it says so", p.getJSONArray("unchangedPackages").toList().equals(List.of("nginx"))
            && !p.getBoolean("runnable"));

        JSONObject s = PackagePlan.simulate(List.of("ka fka"), List.of("kafka"));
        check("simulation: a name with a space does not reach the shell", !s.optBoolean("success"));
        Files.delete(inUse.resolve("local.sqlite"));
        Files.delete(inUse);
    }

    private static int copiesLeft() throws Exception {
        try (var st = Files.list(Path.of("/var/tmp"))) {
            // The prefix of the copy is the one PackagePlan gives it on the server.
            return (int) st.filter(x -> x.getFileName().toString().startsWith("daemoxcp-simulation.")).count();
        }
    }

    private static JSONArray issues(String... ranges) {
        return new JSONArray().put(new JSONObject().put("ranges", new JSONArray(List.of(ranges)))
                .put("description", "test").put("cve", new JSONArray()).put("url", ""));
    }

    private static JSONObject find(JSONObject plan, String name) {
        JSONArray c = plan.getJSONArray("changes");
        for (int i = 0; i < c.length(); i++) if (name.equals(c.getJSONObject(i).getString("name"))) return c.getJSONObject(i);
        return null;
    }

    private static void finish() {
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        if (failed > 0) System.exit(1);
    }

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "  ok   " : "  NO   ") + name);
        if (!ok) failed++;
    }
}
