package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.FileText;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The branch of the official packages, quarterly or latest: which one it is, and changing it.
 *
 * Sources, read in the source code on 03/10/2026:
 *  - FreeBSD 15.0, usr.sbin/pkg/FreeBSD.conf.quarterly-release (the /etc/pkg/FreeBSD.conf of a
 *    RELEASE): FreeBSD-ports ".../${ABI}/quarterly", FreeBSD-ports-kmods
 *    ".../${ABI}/kmods_quarterly_${VERSION_MINOR}", FreeBSD-base disabled. On -STABLE the modules
 *    are ".../kmods_quarterly", without the minor version.
 *  - pkg, libpkg/pkg_config.c: the *.conf files of each folder of REPOS_DIR are read in alphabetical
 *    order; an already defined repository is overwritten field by field and the last one wins;
 *    ${ABI} and ${VERSION_MINOR} are parser variables. A block that overwrites sets "priority"
 *    back to its own value (0 if it has none) and "ip_version" to the global one: if pkg -vv
 *    shows other values, the panel's file writes them again unchanged.
 *  - pkg, src/update.c: "pkg update" is strict, if a repository does not update it exits with an error;
 *    libpkg/repo/binary/update.c puts the previous catalog back, but only while the address stays the same: with
 *    another one it has already thrown it away (CatalogAside keeps it).
 *
 * Changing branch here means: writing a panel file, the last one in the folder
 * /usr/local/etc/pkg/repos, which changes only the address of the official repositories; checking
 * with pkg -vv that it really takes effect; downloading the catalog of the new branch. If a step fails,
 * everything goes back to how it was. No package is upgraded: the upgrades are decided afterwards, from
 * their plan. Other people's files are never touched, and neither is the base system (FreeBSD-base).
 */
public final class PkgBranch {
    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(PkgBranch.class.getName());


    private PkgBranch() {}

    public static final Path FOLDER = Path.of("/usr/local/etc/pkg/repos");
    /** "zz": pkg reads the files in alphabetical order and the last one wins. */
    public static final Path FILE = FOLDER.resolve("zz-panel-branch.conf");
    static final String MARK = "# Written by the panel";
    static final String PKG = "/usr/local/sbin/pkg";
    public static final List<String> BRANCHES = List.of("quarterly", "latest");

    /** The system to act on: the real one, or a fake one in the tests. */
    public interface OsAccess {
        /** The output of "pkg -vv", or null if pkg does not answer. */
        String pkgVv();
        /** The content of a small file, or null if it does not exist. */
        String read(Path p);
        /** The *.conf files of the folder, in the order in which pkg reads them. */
        List<String> fileConf(Path folder);
        void write(Path p, String content) throws IOException;
        void delete(Path p) throws IOException;
        /** "pkg update -f", line by line into the log. */
        Result pkgUpdate(LineLog lineLog);
        /** "pkg version -U -vRL=": the packages that differ from the catalog, without downloading anything. */
        String pkgVersions();
        Instant now();
        /** The catalogs of now, kept while the new ones are downloaded. */
        CatalogAside catalogs();
    }

    public record Result(int exitCode, String output) {}

    /** Where the account of a branch change goes (the job log). */
    public interface LineLog { void line(String text); }

    /** A repository as pkg -vv shows it, with what can be understood from it. */
    record Repo(String name, String url, boolean enabled, int priority, String ipVersion,
                String kind, String branch, boolean withMinor) {}

    private static final Pattern OFFICIAL =
            Pattern.compile("^pkg\\+https?://pkg\\.freebsd\\.org/[^/]+/([A-Za-z0-9_]+)/?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern KMODS = Pattern.compile("^kmods_(quarterly|latest)(_\\d+)?$");
    private static final Pattern BASE = Pattern.compile("^base_(release|latest|weekly)(_\\d+)?$");
    private static final Pattern NAME_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    /** The repositories from the output of pkg -vv (print_repository in src/utils.c). */
    static List<Repo> repository(String pkgVv) {
        List<Repo> list = new ArrayList<>();
        if (pkgVv == null) return list;
        String name = null, url = null, ip = null;
        boolean enabled = false, inside = false;
        int priority = 0;
        for (String line : pkgVv.split("\n")) {
            if (line.startsWith("Repositories:")) { inside = true; continue; }
            if (!inside) continue;
            Matcher m = Pattern.compile("^\\s+(\\S+):\\s*\\{").matcher(line);
            if (m.find()) { name = m.group(1); url = null; ip = null; enabled = false; priority = 0; continue; }
            if (name == null) continue;
            Matcher mu = Pattern.compile("^\\s*url\\s*:\\s*\"([^\"]*)\"").matcher(line);
            if (mu.find()) url = mu.group(1);
            Matcher ma = Pattern.compile("^\\s*enabled\\s*:\\s*(\\w+)").matcher(line);
            if (ma.find()) enabled = "yes".equalsIgnoreCase(ma.group(1));
            Matcher mp = Pattern.compile("^\\s*priority\\s*:\\s*(-?\\d{1,6})").matcher(line);
            if (mp.find()) priority = Integer.parseInt(mp.group(1));
            Matcher mi = Pattern.compile("^\\s*ip_version\\s*:\\s*([46])").matcher(line);
            if (mi.find()) ip = mi.group(1);
            if (line.trim().startsWith("}")) {
                if (url != null && NAME_PATTERN.matcher(name).matches()) list.add(classify(name, url, enabled, priority, ip));
                name = null;
            }
        }
        return list;
    }

    static Repo classify(String name, String url, boolean enabled, int priority, String ip) {
        Matcher u = OFFICIAL.matcher(url);
        if (!u.matches()) return new Repo(name, url, enabled, priority, ip, "external", "", false);
        String piece = u.group(1);
        if (BRANCHES.contains(piece)) return new Repo(name, url, enabled, priority, ip, "packages", piece, false);
        Matcher k = KMODS.matcher(piece);
        if (k.matches()) return new Repo(name, url, enabled, priority, ip, "kmods", k.group(1), k.group(2) != null);
        Matcher b = BASE.matcher(piece);
        if (b.matches()) return new Repo(name, url, enabled, priority, ip, "base", b.group(1), b.group(2) != null);
        return new Repo(name, url, enabled, priority, ip, "other", piece, false);
    }

    /** The only enabled repository of that type, or null (also if there is more than one). */
    private static Repo firstEnabled(List<Repo> repos, String kind) {
        Repo found = null;
        for (Repo r : repos) {
            if (!r.enabled() || !r.kind().equals(kind)) continue;
            if (found != null) return null;
            found = r;
        }
        return found;
    }

    private static long countEnabled(List<Repo> repos, String kind) {
        return repos.stream().filter(r -> r.enabled() && r.kind().equals(kind)).count();
    }

    /** The branch in effect: that of the packages, "mixed" if the kernel modules go their own way. */
    static String branch(List<Repo> repos) {
        Repo p = firstEnabled(repos, "packages"), k = firstEnabled(repos, "kmods");
        if (p == null) return "none";
        if (k != null && !k.branch().equals(p.branch())) return "mixed";
        return p.branch();
    }

    static String explanation(String branch) {
        return I18n.tr(switch (branch) {
            case "quarterly" -> "server.branch.explain.quarterly";
            case "latest" -> "server.branch.explain.latest";
            case "mixed" -> "server.branch.explain.mixed";
            default -> "server.branch.explain.none";
        });
    }

    /** The state: the repositories, the branch, the panel's file and whether it can be changed. */
    public static JSONObject status(OsAccess s) {
        String vv = s.pkgVv();
        if (vv == null)
            return new JSONObject().put("success", false).put("error", I18n.tr("server.branch.noPkg"));
        List<Repo> repos = repository(vv);
        if (repos.isEmpty())
            return new JSONObject().put("success", false).put("error", I18n.tr("server.branch.noRepos"));
        String branch = branch(repos);
        String ours = s.read(FILE);
        JSONObject r = new JSONObject().put("success", true).put("branch", branch).put("explanation", explanation(branch))
                .put("repository", json(repos)).put("file", FILE.toString()).put("panelOwnedFile", ours != null)
                .put("fingerprint", fingerprint(repos, ours));
        if (ours != null) r.put("fileContent", ours.length() > 4000 ? ours.substring(0, 4000) : ours);
        List<String> after = filesAfter(s);
        if (!after.isEmpty()) r.put("fileAfter", new JSONArray(after));
        Repo base = firstEnabled(repos, "base");
        if (base != null) r.put("base", I18n.tr("server.branch.base", Map.of("branch", base.branch())));
        String reason = reasonNot(repos);
        r.put("changeable", reason == null);
        if (reason != null) r.put("reason", reason);
        else {
            JSONArray to = new JSONArray();
            for (String x : BRANCHES) if (!x.equals(branch)) to.put(x);
            r.put("to", to);
        }
        return r;
    }

    /** Why the branch cannot be changed from here, or null if it can. */
    static String reasonNot(List<Repo> repos) {
        long p = countEnabled(repos, "packages"), k = countEnabled(repos, "kmods");
        if (p == 0) return I18n.tr("server.branch.notOfficial");
        if (p > 1 || k > 1) return I18n.tr("server.branch.ambiguous");
        return null;
    }

    private static JSONArray json(List<Repo> repos) {
        JSONArray a = new JSONArray();
        for (Repo r : repos) {
            a.put(new JSONObject().put("name", r.name()).put("url", r.url()).put("enabled", r.enabled())
                    .put("type", r.kind()).put("branch", r.branch()).put("official", !r.kind().equals("external"))
                    .put("role", I18n.tr(switch (r.kind()) {
                        case "packages" -> "server.branch.role.packages";
                        case "kmods" -> "server.branch.role.kmods";
                        case "base" -> "server.branch.role.base";
                        case "external" -> "server.branch.role.external";
                        default -> "server.branch.role.official";
                    })));
        }
        return a;
    }

    /** The .conf files of the folder read AFTER the panel's: if they change the address, they win. */
    static List<String> filesAfter(OsAccess s) {
        List<String> after = new ArrayList<>();
        String ours = FILE.getFileName().toString();
        for (String f : s.fileConf(FOLDER)) if (f.compareTo(ours) > 0) after.add(f);
        return after;
    }

    /** Fingerprint of what the preview read: if it changes before the confirmation, it does not proceed. */
    static String fingerprint(List<Repo> repos, String ourFile) {
        StringBuilder b = new StringBuilder();
        for (Repo r : repos) b.append(r.name()).append('|').append(r.url()).append('|').append(r.enabled()).append('\n');
        b.append(ourFile == null ? "-" : ourFile);
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(b.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h).substring(0, 16);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The address of an official repository on the wanted branch, with the pkg variables as in the stock file. */
    static String address(Repo r, String to) {
        if (r.kind().equals("kmods"))
            return "pkg+https://pkg.FreeBSD.org/${ABI}/kmods_" + to + (r.withMinor() ? "_${VERSION_MINOR}" : "");
        return "pkg+https://pkg.FreeBSD.org/${ABI}/" + to;
    }

    /** The panel's file for a branch: only the address, plus what a block would rewrite by default. */
    static String content(List<Repo> repos, String to, Instant when) {
        StringBuilder b = new StringBuilder();
        b.append(MARK).append(" on ").append(DateTimeFormatter.ofPattern("yyyy-MM-dd 'at' HH:mm").format(when.atZone(ZoneOffset.UTC)))
         .append(" (UTC): package branch \"").append(to).append("\".\n")
         .append("# pkg reads the files of this folder in alphabetical order, and for every field the\n")
         .append("# last one wins: that is why the name starts with \"zz\". It changes only the address\n")
         .append("# of the official repositories; the rest of the configuration stays the one of\n")
         .append("# /etc/pkg/FreeBSD.conf and the other files. It is changed from the panel (Package\n")
         .append("# branch); deleting this file goes back to the default branch.\n");
        for (String kind : List.of("packages", "kmods")) {
            Repo r = firstEnabled(repos, kind);
            if (r == null) continue;
            b.append(r.name()).append(": { url: \"").append(address(r, to)).append('"');
            if (r.priority() != 0) b.append(", priority: ").append(r.priority());
            if (r.ipVersion() != null) b.append(", ip_version: ").append(r.ipVersion());
            b.append(" }\n");
        }
        return b.toString();
    }

    /** What the branch change would do, without doing it. */
    public static JSONObject preview(OsAccess s, String to) {
        JSONObject st = status(s);
        if (!st.optBoolean("success")) return st;
        if (!BRANCHES.contains(to)) return new JSONObject().put("success", false).put("error", I18n.tr("server.branch.invalid"));
        JSONObject r = new JSONObject().put("success", true).put("from", st.getString("branch")).put("to", to)
                .put("fingerprint", st.getString("fingerprint"));
        if (!st.optBoolean("changeable")) return r.put("possible", false).put("reason", st.getString("reason"));
        if (to.equals(st.getString("branch")))
            return r.put("possible", false).put("reason", I18n.tr("server.branch.already", Map.of("branch", to)));
        List<Repo> repos = repository(s.pkgVv());
        JSONArray changes = new JSONArray();
        for (String kind : List.of("packages", "kmods")) {
            Repo x = firstEnabled(repos, kind);
            if (x != null) changes.put(new JSONObject().put("name", x.name()).put("from", x.url()).put("to", address(x, to)));
        }
        JSONArray warnings = new JSONArray();
        warnings.put(I18n.tr("server.branch.warn.noUpgrade", Map.of("branch", to)));
        warnings.put(I18n.tr(to.equals("quarterly") ? "server.branch.warn.backToQuarterly" : "server.branch.warn.latest"));
        JSONArray after = st.optJSONArray("fileAfter");
        if (after != null && !after.isEmpty())
            warnings.put(I18n.tr("server.branch.warn.laterFiles", Map.of("dir", FOLDER.toString(), "files", String.join(", ", strings(after)))));
        return r.put("possible", true).put("changes", changes).put("warnings", warnings).put("file", FILE.toString())
                .put("content", content(repos, to, s.now()))
                .put("howBack", st.optBoolean("panelOwnedFile") ? I18n.tr("server.branch.howBack", Map.of("branch", to)) : "");
    }

    private static List<String> strings(JSONArray a) {
        List<String> l = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) l.add(a.getString(i));
        return l;
    }

    /** The branch that pkg sees now, reading pkg -vv again. */
    private static String effective(OsAccess s) {
        List<Repo> repos = repository(s.pkgVv());
        return repos.isEmpty() ? "unreadable" : branch(repos);
    }

    /**
     * Changes branch. Must be called while holding the turn of the package jobs (PackageQueue). Each step
     * ends up in the log; if a step fails, the panel's file goes back to how it was.
     */
    public static JSONObject change(OsAccess s, LineLog log, String to, String fingerprint) {
        JSONObject st = status(s);
        if (!st.optBoolean("success")) return st;
        if (!BRANCHES.contains(to)) return error(log, I18n.tr("server.branch.invalid"));
        if (!st.optBoolean("changeable")) return error(log, st.getString("reason"));
        if (!st.getString("fingerprint").equals(fingerprint)) return error(log, I18n.tr("server.branch.changedSincePreview"));
        String da = st.getString("branch");
        if (to.equals(da)) return error(log, I18n.tr("server.branch.already", Map.of("branch", to)));
        List<Repo> repos = repository(s.pkgVv());
        String before = s.read(FILE);
        log.line(I18n.tr("server.branch.log.start", Map.of("from", da, "to", to)));
        try {
            boolean done = false;
            if (before != null) {
                log.line(I18n.tr("server.branch.log.removeFile", Map.of("file", FILE.toString())));
                s.delete(FILE);
                String unfixable = effective(s);
                log.line("      " + I18n.tr("server.branch.log.withoutFile", Map.of("branch", unfixable)));
                done = to.equals(unfixable);
                if (done) log.line("      " + I18n.tr("server.branch.log.keptRemoved"));
            }
            if (!done) {
                log.line(I18n.tr("server.branch.log.writing", Map.of("file", FILE.toString())));
                String fresh = content(repos, to, s.now());
                for (String line : fresh.split("\n")) if (!line.startsWith("#")) log.line("      " + line);
                s.write(FILE, fresh);
            }
            log.line(I18n.tr("server.branch.log.checking"));
            String current = effective(s);
            log.line("      " + I18n.tr("server.branch.log.pkgSees", Map.of("branch", current)));
            if (!to.equals(current)) {
                restore(s, before);
                List<String> after = filesAfter(s);
                return error(log, I18n.tr("server.branch.err.notApplied", Map.of("seen", current, "branch", to))
                        + (after.isEmpty() ? "" : " " + I18n.tr("server.branch.err.laterFile", Map.of("files", String.join(", ", after))))
                        + " " + I18n.tr("server.branch.restored"));
            }
            log.line(I18n.tr("server.branch.log.downloading", Map.of("branch", to)));
            CatalogAside catalogs = s.catalogs();
            catalogs.put();
            Result u = s.pkgUpdate(log);
            if (u.exitCode() != 0) {
                boolean kept = catalogs.back();
                restore(s, before);
                String back = effective(s);
                return error(log, I18n.tr("server.branch.err.download", Map.of("branch", to, "code", u.exitCode(), "seen", back)) + " "
                        + I18n.tr(kept ? "server.branch.err.catalogBack" : "server.branch.err.catalogGone"));
            }
            catalogs.drop();
        } catch (IOException e) {
            try { restore(s, before); } catch (IOException ignored) { /* reported below */ }
            LOGGER.log(java.util.logging.Level.WARNING, "the repositories' folder not written", e);
            return error(log, I18n.tr("server.branch.err.write", Map.of("dir", FOLDER.toString(), "kind", e.getClass().getSimpleName())));
        }
        // What changes for the installed packages, from the catalog just downloaded.
        int upgradable = 0;
        List<String> newest = new ArrayList<>();
        String v = s.pkgVersions();
        if (v != null) {
            Matcher m = Pattern.compile("^(\\S+)\\s+([<>=?!])\\s", Pattern.MULTILINE).matcher(v);
            while (m.find()) {
                if (m.group(2).equals("<")) upgradable++;
                else if (m.group(2).equals(">")) newest.add(m.group(1));
            }
        }
        StringBuilder msg = new StringBuilder(I18n.tr("server.branch.done", Map.of("branch", to)));
        if (v == null) msg.append(' ').append(I18n.tr("server.branch.done.uncounted"));
        else {
            msg.append(' ').append(upgradable == 0 ? I18n.tr("server.branch.done.noneNewer")
                    : I18n.trn("server.branch.done.upgradable", upgradable, Map.of()));
            if (!newest.isEmpty())
                msg.append(' ').append(I18n.trn("server.branch.done.newer", newest.size(), Map.of("branch", to)));
        }
        log.line("");
        log.line(msg.toString());
        JSONObject r = new JSONObject().put("success", true).put("branch", to).put("message", msg.toString());
        if (v != null) {
            r.put("upgradable", upgradable).put("newer", new JSONArray(newest.size() > 30 ? newest.subList(0, 30) : newest));
            if (!newest.isEmpty())
                log.line(I18n.tr("server.branch.log.newer", Map.of("list", String.join(", ", newest.size() > 30 ? newest.subList(0, 30) : newest))));
        }
        return r;
    }

    private static void restore(OsAccess s, String before) throws IOException {
        if (before == null) s.delete(FILE);
        else s.write(FILE, before);
    }

    private static JSONObject error(LineLog log, String text) {
        log.line(I18n.tr("server.branch.log.error", Map.of("message", text)));
        return new JSONObject().put("success", false).put("error", text);
    }

    /** At the panel's start (CatalogAside is this package's). */
    public static void dropCatalogsLeft() {
        CatalogAside.dropLeft();
    }

    // ===== The real system =====

    public static OsAccess real() {
        return new OsAccess() {
            public String pkgVv() {
                Result e = run(null, 60, PKG, "-vv");
                return e.exitCode() == 0 ? e.output() : null;
            }
            public String read(Path p) {
                try {
                    if (!Files.isRegularFile(p) || Files.size(p) > 65536) return null;
                    return FileText.read(p);
                } catch (Exception e) {
                    return null;
                }
            }
            public List<String> fileConf(Path folder) {
                List<String> l = new ArrayList<>();
                if (!Files.isDirectory(folder)) return l;
                try (Stream<Path> s = Files.list(folder)) {
                    s.map(x -> x.getFileName().toString())
                     .filter(n -> !n.startsWith(".") && n.length() > 5 && n.endsWith(".conf"))
                     .sorted().forEach(l::add);
                } catch (IOException e) {
                    // an unreadable folder behaves as empty: pkg -vv will say so
                }
                return l;
            }
            public void write(Path p, String content) throws IOException {
                // The folders pkg keeps (usr/local/etc/pkg/repos), made as pkg would: 0755, set after making them
                // (the mode given to mkdir goes through the umask, 077 in the panel's service: they came out 0700).
                java.util.List<Path> made = new java.util.ArrayList<>();
                for (Path d = p.getParent(); d != null && !Files.exists(d, java.nio.file.LinkOption.NOFOLLOW_LINKS); d = d.getParent()) made.add(0, d);
                for (Path d : made) {
                    Files.createDirectory(d);
                    try { Files.setPosixFilePermissions(d, PosixFilePermissions.fromString("rwxr-xr-x")); }
                    catch (UnsupportedOperationException ignored) { /* not POSIX: only in the tests */ }
                }
                // The temporary file starts with a dot: if it stayed there, pkg would not read it.
                p = org.daemoxcp.web.util.LinkTarget.of(p);
                Path tmp = p.getParent().resolve("." + p.getFileName() + ".tmp");
                Files.write(tmp, FileText.bytes(content));
                try { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-r--r--")); }
                catch (UnsupportedOperationException ignored) { /* not POSIX: only in the tests */ }
                Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            }
            public void delete(Path p) throws IOException {
                Files.deleteIfExists(p);
                // The folders the file was written in, when nothing else is left in them (the panel made them for
                // it: until 28/11/2026 going back to the default branch left usr/local/etc/pkg/repos empty).
                // Two levels: repos/, then pkg/; never usr/local/etc.
                Path repos = p.getParent(), pkgDir = repos == null ? null : repos.getParent();
                for (Path d : new Path[]{repos, pkgDir}) {
                    if (d == null || !Files.isDirectory(d, java.nio.file.LinkOption.NOFOLLOW_LINKS)) break;
                    try (Stream<Path> s = Files.list(d)) {
                        if (s.findAny().isPresent()) break;
                    }
                    Files.deleteIfExists(d);
                }
            }
            public Result pkgUpdate(LineLog lineLog) { return run(lineLog, CatalogRefresh.LIMIT_SECONDS, PKG, "update", "-f"); }
            public String pkgVersions() {
                Result e = run(null, 120, PKG, "version", "-U", "-vRL=");
                return e.exitCode() == 0 ? e.output() : null;
            }
            public Instant now() { return Instant.now(); }
            public CatalogAside catalogs() { return CatalogAside.real(); }
        };
    }

    /**
     * A command with separate arguments (no shell), with a maximum time watched from
     * outside: a pkg stuck on a network that does not answer must not hold the turn forever.
     */
    static Result run(LineLog lineLog, int seconds, String... argv) {
        // Shell.pour: the panel's full PATH (started by rc.d it may have a short one), each line to the log as it
        // comes, the first 256 KB kept, pkg and what it started stopped at the limit.
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.pour(java.time.Duration.ofSeconds(seconds),
                java.util.List.of(argv), java.util.Map.of(), lineLog == null ? null : l -> lineLog.line("      " + l));
        return new Result(r.timedOut() || r.exitCode() < 0 ? -1 : r.exitCode(), r.output());
    }
}
