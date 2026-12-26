package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The package branch (PkgBranch): reading it and changing it.
 *
 * The fake system does what pkg does (libpkg/pkg_config.c, read on 03/10/2026): it starts from
 * /etc/pkg/FreeBSD.conf of FreeBSD 15.0 RELEASE (quarterly, modules with the minor version,
 * FreeBSD-base off), then reads the *.conf files of /usr/local/etc/pkg/repos in alphabetical
 * order, and each block overwrites the fields of the repository with the same name; ${ABI} and
 * ${VERSION_MINOR} are expanded. pkg -vv prints it as print_repository. This way the branch
 * change and its restores are tested against the real rules: the panel's file that wins
 * because it is the last, a user's file read after it that wins instead, a catalog that
 * cannot be downloaded.
 *
 * The texts of the server are compared in English, read by key from the language files.
 *
 * Usage: java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PkgBranchTest
 */
public class PkgBranchTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final String STOCK = """
            FreeBSD-ports: {
              url: "pkg+https://pkg.FreeBSD.org/${ABI}/quarterly",
              mirror_type: "srv",
              signature_type: "fingerprints",
              fingerprints: "/usr/share/keys/pkg",
              enabled: yes
            }
            FreeBSD-ports-kmods: {
              url: "pkg+https://pkg.FreeBSD.org/${ABI}/kmods_quarterly_${VERSION_MINOR}",
              mirror_type: "srv",
              signature_type: "fingerprints",
              fingerprints: "/usr/share/keys/pkg",
              enabled: yes
            }
            FreeBSD-base: {
              url: "pkg+https://pkg.FreeBSD.org/${ABI}/base_release_${VERSION_MINOR}",
              mirror_type: "srv",
              signature_type: "fingerprints",
              fingerprints: "/usr/share/keys/pkgbase-${VERSION_MAJOR}",
              enabled: no
            }
            """;

    /** A fake FreeBSD, with the pkg configuration in memory. */
    static class FakeSystem implements PkgBranch.OsAccess {
        String stock = STOCK;
        final TreeMap<String, String> folder = new TreeMap<>();   // name -> content, in order like scandir
        String unreachable = null;                               // a piece of the address that "pkg update" does not download
        boolean pkgBroken = false, writeBroken = false;
        final List<String> lineLog = new ArrayList<>();
        int updates = 0;
        String latestVersions = "nginx-1.28.0_3,3          <   needs updating (remote has 1.28.1,3)\n"
                + "php84-8.4.13                <   needs updating (remote has 8.4.14)\n";
        String quarterlyVersions = "nginx-1.28.1,3          >   succeeds index (remote has 1.28.0_3,3)\n"
                + "php84-8.4.14                >   succeeds index (remote has 8.4.13)\n"
                + "curl-8.16.0                 <   needs updating (remote has 8.16.0_1)\n";

        /** The rules of pkg_config.c: each block overwrites the fields it names. */
        Map<String, Map<String, String>> config() {
            Map<String, Map<String, String>> repos = new LinkedHashMap<>();
            merge(repos, stock);
            for (String f : folder.keySet()) if (f.endsWith(".conf") && !f.startsWith(".")) merge(repos, folder.get(f));
            return repos;
        }

        static void merge(Map<String, Map<String, String>> repos, String text) {
            // The braces of ${ABI} do not close the block: they are set aside before splitting it.
            text = text.replaceAll("\\$\\{(\\w+)\\}", "\u0001$1\u0002");
            Matcher b = Pattern.compile("(?m)^\\s*([A-Za-z0-9._-]+)\\s*:\\s*\\{([^}]*)\\}").matcher(text);
            while (b.find()) {
                Map<String, String> r = repos.computeIfAbsent(b.group(1), k -> new LinkedHashMap<>(Map.of("enabled", "yes", "priority", "0")));
                r.put("priority", "0");   // add_repo: a block without priority resets it to 0
                Matcher c = Pattern.compile("(\\w+)\\s*:\\s*(\"[^\"]*\"|[\\w-]+)").matcher(b.group(2));
                while (c.find()) r.put(c.group(1), c.group(2).replace("\"", "").replaceAll("\u0001(\\w+)\u0002", "\\${$1}"));
            }
        }

        static String expand(String url) {
            return url.replace("${ABI}", "FreeBSD:15:amd64").replace("${VERSION_MINOR}", "0").replace("${VERSION_MAJOR}", "15");
        }

        public String pkgVv() {
            if (pkgBroken) return null;
            StringBuilder o = new StringBuilder("Version                 : 2.3.1\nPKG_DBDIR = \"/var/db/pkg\";\n\nRepositories:\n");
            for (Map.Entry<String, Map<String, String>> e : config().entrySet()) {
                Map<String, String> r = e.getValue();
                o.append("  ").append(e.getKey()).append(": { \n")
                 .append("    url             : \"").append(expand(r.getOrDefault("url", ""))).append("\",\n")
                 .append("    enabled         : ").append("no".equals(r.get("enabled")) ? "no" : "yes").append(",\n")
                 .append("    priority        : ").append(r.get("priority"));
                o.append(",\n    mirror_type     : \"SRV\",\n    signature_type  : \"FINGERPRINTS\"");
                if (r.containsKey("ip_version")) o.append(",\n    ip_version      : ").append(r.get("ip_version"));
                o.append("\n  }\n");
            }
            return o.toString();
        }
        public String read(Path p) {
            return p.getParent().equals(PkgBranch.FOLDER) ? folder.get(p.getFileName().toString()) : null;
        }
        public List<String> fileConf(Path c) {
            List<String> l = new ArrayList<>();
            for (String f : folder.keySet()) if (f.endsWith(".conf") && !f.startsWith(".")) l.add(f);
            return l;
        }
        public void write(Path p, String content) throws IOException {
            if (writeBroken) throw new IOException("Read-only file system");
            folder.put(p.getFileName().toString(), content);
        }
        public void delete(Path p) { folder.remove(p.getFileName().toString()); }
        public PkgBranch.Result pkgUpdate(PkgBranch.LineLog r) {
            updates++;
            for (Map.Entry<String, Map<String, String>> e : config().entrySet()) {
                if ("no".equals(e.getValue().get("enabled"))) continue;
                String u = expand(e.getValue().get("url"));
                r.line("Updating " + e.getKey() + " repository catalogue...");
                catalogOf(e.getKey(), u, unreachable == null || !u.contains(unreachable));
                if (unreachable != null && u.contains(unreachable)) {
                    r.line("pkg: " + u + "/meta.conf: Not Found");
                    r.line("Error updating repositories!");
                    return new PkgBranch.Result(1, "Not Found");
                }
            }
            r.line("All repositories are up to date.");
            return new PkgBranch.Result(0, "ok");
        }
        public String pkgVersions() {
            String ports = expand(config().get("FreeBSD-ports").get("url"));
            return ports.endsWith("/latest") ? latestVersions : quarterlyVersions;
        }
        public Instant now() { return Instant.parse("2026-10-03T12:00:00Z"); }

        // The catalogs on disk, as pkg keeps them: a folder for each repository, whose db knows the address it is of. With
        // another address pkg throws it away before it downloads the new one (measured on 27/12/2026).
        final Path disk = temporary();

        static Path temporary() {
            try {
                return Files.createDirectories(Files.createTempDirectory("branch-catalogs").resolve("repos"));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        public CatalogAside catalogs() { return new CatalogAside(disk, disk.resolveSibling("aside")); }

        String catalog(String repo) {
            try {
                Path db = disk.resolve(repo).resolve("db");
                return Files.exists(db) ? Files.readString(db) : "none";
            } catch (IOException e) {
                return e.toString();
            }
        }

        void catalogOf(String repo, String url, boolean downloads) {
            try {
                Path db = Files.createDirectories(disk.resolve(repo)).resolve("db");
                if (Files.exists(db) && !Files.readString(db).equals(url)) Files.delete(db);
                Files.writeString(db.resolveSibling("lock"), "");
                if (downloads) Files.writeString(db, url);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        String branchSeen() { return PkgBranch.status(this).optString("branch"); }
    }

    static PkgBranch.LineLog logOf(FakeSystem f) { return f.lineLog::add; }

    public static void main(String[] args) throws Exception {
        I18n.setProcessLanguage("en");
        System.out.println("\n== Reading the repositories from pkg -vv ==");
        FakeSystem f = new FakeSystem();
        JSONObject st = PkgBranch.status(f);
        check("stock FreeBSD 15: quarterly branch", st.getBoolean("success") && st.getString("branch").equals("quarterly"));
        JSONArray rep = st.getJSONArray("repository");
        check("three repositories: packages, kernel modules, base system (disabled)", rep.length() == 3
                && rep.getJSONObject(0).getString("type").equals("packages") && rep.getJSONObject(1).getString("type").equals("kmods")
                && rep.getJSONObject(2).getString("type").equals("base") && !rep.getJSONObject(2).getBoolean("enabled"));
        check("it can be changed, to latest", st.getBoolean("changeable") && st.getJSONArray("to").toList().equals(List.of("latest")));
        check("no panel file", !st.getBoolean("panelOwnedFile"));
        PkgBranch.Repo k = PkgBranch.classify("FreeBSD-ports-kmods", "pkg+https://pkg.FreeBSD.org/FreeBSD:15:amd64/kmods_quarterly_0", true, 0, null);
        check("the modules with the minor version: kmods_latest_${VERSION_MINOR}",
                PkgBranch.address(k, "latest").equals("pkg+https://pkg.FreeBSD.org/${ABI}/kmods_latest_${VERSION_MINOR}"));
        PkgBranch.Repo ks = PkgBranch.classify("FreeBSD-ports-kmods", "pkg+https://pkg.FreeBSD.org/FreeBSD:15:amd64/kmods_quarterly", true, 0, null);
        check("on -STABLE the modules without the minor version: kmods_latest",
                PkgBranch.address(ks, "latest").equals("pkg+https://pkg.FreeBSD.org/${ABI}/kmods_latest"));
        PkgBranch.Repo old = PkgBranch.classify("FreeBSD", "pkg+http://pkg.FreeBSD.org/FreeBSD:14:amd64/latest", true, 0, null);
        check("FreeBSD 14 (repository \"FreeBSD\", http): packages, latest branch", old.kind().equals("packages") && old.branch().equals("latest"));
        check("a mirror or an own repository is not official",
                PkgBranch.classify("poudriere", "file:///usr/local/poudriere/data/packages/15amd64-default", true, 0, null).kind().equals("external")
                && PkgBranch.classify("FreeBSD-ports", "pkg+https://mirror.example.org/FreeBSD:15:amd64/quarterly", true, 0, null).kind().equals("external"));

        FakeSystem ownRepo = new FakeSystem();
        ownRepo.folder.put("FreeBSD.conf", "FreeBSD-ports: { enabled: no }\nFreeBSD-ports-kmods: { enabled: no }\n");
        ownRepo.folder.put("poudriere.conf", "poudriere: { url: \"file:///usr/local/poudriere/data/packages/15amd64-default\" }\n");
        st = PkgBranch.status(ownRepo);
        check("packages from an own repository: it is not changed, and it says why", st.getString("branch").equals("none")
                && !st.getBoolean("changeable") && st.getString("reason").equals(I18n.tr("server.branch.notOfficial")));

        FakeSystem mixed = new FakeSystem();
        mixed.folder.put("FreeBSD.conf", "FreeBSD-ports: { url: \"pkg+https://pkg.FreeBSD.org/${ABI}/latest\" }\n");
        st = PkgBranch.status(mixed);
        check("latest packages and quarterly modules: \"mixed\", and it can be aligned to either",
                st.getString("branch").equals("mixed") && st.getJSONArray("to").length() == 2);

        FakeSystem base = new FakeSystem();
        base.folder.put("FreeBSD.conf", "FreeBSD-base: { enabled: yes }\n");
        st = PkgBranch.status(base);
        check("FreeBSD-base enabled: it says so, and leaves it out",
                st.optString("base").equals(I18n.tr("server.branch.base", Map.of("branch", "release"))));

        FakeSystem pr = new FakeSystem();
        pr.pkgBroken = true;
        check("pkg not answering: it says so, no invented branch", !PkgBranch.status(pr).getBoolean("success"));

        System.out.println("\n== Preview ==");
        f = new FakeSystem();
        JSONObject an = PkgBranch.preview(f, "latest");
        check("to latest: possible, with the two new addresses", an.getBoolean("possible") && an.getJSONArray("changes").length() == 2
                && an.getJSONArray("changes").getJSONObject(0).getString("to").equals("pkg+https://pkg.FreeBSD.org/${ABI}/latest"));
        check("the file it would write, with the pkg variables (not today's ABI)", an.getString("content").contains(
                "FreeBSD-ports-kmods: { url: \"pkg+https://pkg.FreeBSD.org/${ABI}/kmods_latest_${VERSION_MINOR}\" }")
                && !an.getString("content").contains("FreeBSD:15"));
        check("FreeBSD-base does not appear in the file", !an.getString("content").contains("FreeBSD-base"));
        check("it says it upgrades no package",
                an.getJSONArray("warnings").getString(0).equals(I18n.tr("server.branch.warn.noUpgrade", Map.of("branch", "latest"))));
        check("to the branch it is already on: no", !PkgBranch.preview(f, "quarterly").getBoolean("possible"));
        check("an invented branch: no", !PkgBranch.preview(f, "weekly").getBoolean("success"));
        check("the preview touches nothing", f.folder.isEmpty() && f.updates == 0);
        FakeSystem withPriority = new FakeSystem();
        withPriority.folder.put("FreeBSD.conf", "FreeBSD-ports: { priority: 5, ip_version: 4 }\n");
        check("a priority and an ip_version other than the stock ones are written again unchanged (a block would reset them)",
                PkgBranch.preview(withPriority, "latest").getString("content").contains("latest\", priority: 5, ip_version: 4 }"));

        System.out.println("\n== Changing: quarterly -> latest ==");
        f = new FakeSystem();
        String fingerprint = PkgBranch.status(f).getString("fingerprint");
        JSONObject r = PkgBranch.change(f, logOf(f), "latest", fingerprint);
        check("succeeded: " + r.optString("message", r.optString("error")), r.getBoolean("success") && r.getString("branch").equals("latest"));
        check("pkg now sees latest, for the modules too", f.branchSeen().equals("latest"));
        check("the panel file is there, with the mark", f.folder.get("zz-panel-branch.conf").startsWith(PkgBranch.MARK));
        check("catalog downloaded once", f.updates == 1);
        check("it counts the upgradable ones from the new catalog (2), without upgrading them", r.getInt("upgradable") == 2
                && r.getString("message").startsWith(I18n.tr("server.branch.done", Map.of("branch", "latest"))));

        System.out.println("\n== Changing: latest -> quarterly (the panel file is removed) ==");
        fingerprint = PkgBranch.status(f).getString("fingerprint");
        r = PkgBranch.change(f, logOf(f), "quarterly", fingerprint);
        check("succeeded", r.getBoolean("success") && f.branchSeen().equals("quarterly"));
        check("stock is already quarterly: the panel file is removed, not rewritten", !f.folder.containsKey("zz-panel-branch.conf"));
        check("the packages newer than the branch are named, and stay as they are: " + r.getJSONArray("newer"),
                r.getJSONArray("newer").length() == 2
                && r.getString("message").contains(I18n.trn("server.branch.done.newer", 2, Map.of("branch", "quarterly"))));

        System.out.println("\n== In English, for whoever chose English ==");
        // Outside a request the process speaks Italian here, as it did by default before: the
        // language of the request (English) must win over it.
        I18n.setProcessLanguage("it");
        I18n.setCurrent("en");
        try {
            FakeSystem en = new FakeSystem();
            JSONObject stEn = PkgBranch.status(en);
            check("the status: explanation and roles in English", stEn.getString("explanation").equals(I18n.t("en", "server.branch.explain.quarterly"))
                    && stEn.getJSONArray("repository").getJSONObject(0).getString("role").equals(I18n.t("en", "server.branch.role.packages")));
            JSONObject anEn = PkgBranch.preview(en, "latest");
            check("the preview: the warnings in English",
                    anEn.getJSONArray("warnings").getString(0).equals(I18n.t("en", "server.branch.warn.noUpgrade", Map.of("branch", "latest"))));
            List<String> lineLog = new ArrayList<>();
            JSONObject done = PkgBranch.change(en, lineLog::add, "latest", stEn.getString("fingerprint"));
            check("the change: message and log in English: " + done.optString("message"),
                    done.getBoolean("success") && done.getString("message").startsWith(I18n.t("en", "server.branch.done", Map.of("branch", "latest")))
                    && done.getString("message").contains(I18n.t("en", "server.branch.done.upgradable.other", Map.of("n", 2)))
                    && lineLog.get(0).equals(I18n.t("en", "server.branch.log.start", Map.of("from", "quarterly", "to", "latest"))));
            check("a branch that does not exist: in English", PkgBranch.preview(en, "weekly").getString("error").equals(I18n.t("en", "server.branch.invalid")));
        } finally {
            I18n.clearCurrent();
            I18n.setProcessLanguage("en");
        }

        System.out.println("\n== The user's file is not touched ==");
        FakeSystem u = new FakeSystem();
        String itsBounds = "FreeBSD-ports: { url: \"pkg+https://pkg.FreeBSD.org/${ABI}/latest\" }\nFreeBSD-ports-kmods: { url: \"pkg+https://pkg.FreeBSD.org/${ABI}/kmods_latest_${VERSION_MINOR}\" }\n";
        u.folder.put("FreeBSD.conf", itsBounds);
        fingerprint = PkgBranch.status(u).getString("fingerprint");
        r = PkgBranch.change(u, logOf(u), "quarterly", fingerprint);
        check("latest from the user's FreeBSD.conf -> quarterly: succeeded with a panel file, read after it", r.getBoolean("success")
                && u.branchSeen().equals("quarterly") && u.folder.get("zz-panel-branch.conf").contains("/quarterly\""));
        check("the user's FreeBSD.conf is intact", itsBounds.equals(u.folder.get("FreeBSD.conf")));

        System.out.println("\n== When it fails, everything goes back as it was ==");
        FakeSystem after = new FakeSystem();
        after.folder.put("zzz-mine.conf", "FreeBSD-ports: { url: \"pkg+https://pkg.FreeBSD.org/${ABI}/quarterly\" }\n");
        fingerprint = PkgBranch.status(after).getString("fingerprint");
        check("the preview warns about the file read after", PkgBranch.preview(after, "latest").getJSONArray("warnings").toString().contains("zzz-mine.conf"));
        r = PkgBranch.change(after, logOf(after), "latest", fingerprint);
        check("a file read after the panel's one puts quarterly back: refused, and it names it — " + r.optString("error"),
                !r.getBoolean("success") && r.getString("error").contains("zzz-mine.conf"));
        check("the panel file did not stay, the catalog was not downloaded", !after.folder.containsKey("zz-panel-branch.conf")
                && after.updates == 0 && after.branchSeen().equals("quarterly"));

        FakeSystem network = new FakeSystem();
        network.unreachable = "kmods_latest";
        fingerprint = PkgBranch.status(network).getString("fingerprint");
        r = PkgBranch.change(network, logOf(network), "latest", fingerprint);
        check("the catalog of the latest modules does not download: refused — " + r.optString("error"),
                !r.getBoolean("success") && r.getString("error").startsWith(
                        I18n.tr("server.branch.err.download", Map.of("branch", "latest", "code", 1, "seen", "quarterly"))));
        check("the configuration is back to quarterly and the panel file is not there", network.branchSeen().equals("quarterly")
                && !network.folder.containsKey("zz-panel-branch.conf"));
        check("the log has the pkg error", String.join("\n", network.lineLog).contains("Not Found"));

        FakeSystem away = new FakeSystem();
        away.pkgUpdate(x -> { });
        String wasPorts = away.catalog("FreeBSD-ports"), wasKmods = away.catalog("FreeBSD-ports-kmods");
        away.unreachable = "latest";
        r = PkgBranch.change(away, logOf(away), "latest", PkgBranch.status(away).getString("fingerprint"));
        check("the package servers do not answer: the catalogs of the branch of now are there as before, and it says so (" + away.catalog("FreeBSD-ports") + ")",
                !r.getBoolean("success") && wasPorts.endsWith("/quarterly") && away.catalog("FreeBSD-ports").equals(wasPorts)
                && away.catalog("FreeBSD-ports-kmods").equals(wasKmods) && r.getString("error").endsWith(I18n.tr("server.branch.err.catalogBack")));
        check("  nothing left aside", !Files.exists(away.disk.resolveSibling("aside")));
        away.unreachable = null;
        r = PkgBranch.change(away, logOf(away), "latest", PkgBranch.status(away).getString("fingerprint"));
        check("  they answer: the new catalogs, and nothing left aside", r.getBoolean("success") && away.catalog("FreeBSD-ports").endsWith("/latest")
                && !Files.exists(away.disk.resolveSibling("aside")));
        FakeSystem none = new FakeSystem();
        none.unreachable = "latest";
        Files.delete(none.disk);
        r = PkgBranch.change(none, logOf(none), "latest", PkgBranch.status(none).getString("fingerprint"));
        check("no catalog to keep: it does not say it is there — " + r.optString("error"), !r.getBoolean("success") && r.getString("error").endsWith(I18n.tr("server.branch.err.catalogGone")));
        // A change cut by a power failure: what it had put aside goes at the start, or at the next change
        FakeSystem cut = new FakeSystem();
        cut.pkgUpdate(x -> { });
        CatalogAside kept = cut.catalogs();
        check("put aside, the folder is root's only and pkg's is empty", kept.put() && Files.getPosixFilePermissions(cut.disk.resolveSibling("aside")).size() == 3
                && cut.catalog("FreeBSD-ports").equals("none"));
        kept.drop();
        check("  dropped: nothing of it is left", !Files.exists(cut.disk.resolveSibling("aside")) && !kept.back());

        FakeSystem alreadyLatest = new FakeSystem();
        alreadyLatest.folder.put("zz-panel-branch.conf", PkgBranch.content(PkgBranch.repository(new FakeSystem().pkgVv()), "latest", alreadyLatest.now()));
        String beforeBreak = alreadyLatest.folder.get("zz-panel-branch.conf");
        alreadyLatest.unreachable = "/quarterly";
        fingerprint = PkgBranch.status(alreadyLatest).getString("fingerprint");
        r = PkgBranch.change(alreadyLatest, logOf(alreadyLatest), "quarterly", fingerprint);
        check("latest (from the panel) -> quarterly that does not download: the panel file comes back, identical", !r.getBoolean("success")
                && beforeBreak.equals(alreadyLatest.folder.get("zz-panel-branch.conf")) && alreadyLatest.branchSeen().equals("latest"));

        FakeSystem ro = new FakeSystem();
        ro.writeBroken = true;
        fingerprint = PkgBranch.status(ro).getString("fingerprint");
        r = PkgBranch.change(ro, logOf(ro), "latest", fingerprint);
        check("folder not writable: error stated by its kind, never the exception's text (r19), nothing downloaded (" + r.optString("error") + ")",
                !r.getBoolean("success") && r.getString("error").contains("(IOException)") && !r.getString("error").contains("Read-only")
                && ro.updates == 0);

        System.out.println("\n== The fingerprint: only what was seen is changed ==");
        FakeSystem changed = new FakeSystem();
        fingerprint = PkgBranch.status(changed).getString("fingerprint");
        changed.folder.put("FreeBSD.conf", "FreeBSD-ports-kmods: { enabled: no }\n");
        r = PkgBranch.change(changed, logOf(changed), "latest", fingerprint);
        check("the configuration changes after the preview: refused without touching anything", !r.getBoolean("success")
                && r.getString("error").equals(I18n.tr("server.branch.changedSincePreview")) && !changed.folder.containsKey("zz-panel-branch.conf"));

        System.out.println("\n== The real file, on disk ==");
        Path dir = Files.createTempDirectory("branch-test");
        PkgBranch.OsAccess real = PkgBranch.real();
        Path p = dir.resolve("zz-panel-branch.conf");
        real.write(p, "test\n");
        check("written, with permissions rw-r--r--, no temporary files left", "test\n".equals(real.read(p))
                && java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(p)).equals("rw-r--r--")
                && real.fileConf(dir).equals(List.of("zz-panel-branch.conf")) && Files.list(dir).count() == 1);
        Files.writeString(dir.resolve("FreeBSD.conf"), "x");
        Files.writeString(dir.resolve("FreeBSD.conf.before"), "x");
        Files.writeString(dir.resolve(".hidden.conf"), "x");
        check("the .conf files as pkg reads them: in order, without hidden ones and other extensions: " + real.fileConf(dir),
                real.fileConf(dir).equals(List.of("FreeBSD.conf", "zz-panel-branch.conf")));
        real.delete(p);
        check("deleted", real.read(p) == null);
        try (var s = Files.list(dir)) { s.forEach(x -> x.toFile().delete()); }
        Files.delete(dir);

        System.out.println("\n== The real file system's write and delete (in a temporary folder) ==");
        {
            java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("pkgbranch");
            java.nio.file.Path file = tmp.resolve("etc/pkg/repos/zz-panel-branch.conf");
            java.nio.file.Files.createDirectories(tmp.resolve("etc"));
            PkgBranch.OsAccess os = PkgBranch.real();
            os.write(file, "FreeBSD-ports: { url: \"x\" }\n");
            String mode = java.nio.file.attribute.PosixFilePermissions.toString(java.nio.file.Files.getPosixFilePermissions(file.getParent()));
            check("written, the folders made as pkg makes them (rwxr-xr-x): " + mode,
                    java.nio.file.Files.isRegularFile(file) && mode.equals("rwxr-xr-x")
                            && java.nio.file.attribute.PosixFilePermissions.toString(java.nio.file.Files.getPosixFilePermissions(file.getParent().getParent())).equals("rwxr-xr-x"));
            os.delete(file);
            check("deleted: the file, and repos/ and pkg/ left empty go with it; the folder above stays",
                    !java.nio.file.Files.exists(tmp.resolve("etc/pkg")) && java.nio.file.Files.isDirectory(tmp.resolve("etc")));
            os.write(file, "x\n");
            java.nio.file.Files.writeString(tmp.resolve("etc/pkg/repos/mine.conf"), "mine\n");
            os.delete(file);
            check("another file in repos/: only the panel's goes, the folders stay",
                    java.nio.file.Files.isRegularFile(tmp.resolve("etc/pkg/repos/mine.conf")) && !java.nio.file.Files.exists(file));
            java.nio.file.Files.delete(tmp.resolve("etc/pkg/repos/mine.conf"));
            java.nio.file.Files.writeString(tmp.resolve("etc/pkg/pkg.conf"), "x\n");
            os.write(file, "x\n");
            os.delete(file);
            check("a file in pkg/: repos/ goes, pkg/ stays", !java.nio.file.Files.exists(tmp.resolve("etc/pkg/repos"))
                    && java.nio.file.Files.isRegularFile(tmp.resolve("etc/pkg/pkg.conf")));
        }

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
