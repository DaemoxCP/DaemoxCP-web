package org.daemoxcp.web.system;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The move from FreeBSD Web Panel: which sites read its shared client certificate, whether each is ready for a
 * certificate of its own, and which of the panel's accounts each uses (MYSQL-ACCOUNT-CERTS.md 3.6, 19/12/2026).
 *
 * <p>FreeBSD Web Panel left one client certificate and its key in {@code configurations_files/mysql/ssl/client/},
 * readable by every user of the machine, and its sites read it there (most of them, on a real server). At its first
 * start this panel revokes it and removes the folder (MysqlSharedCerts), runs each site's PHP as the site's own user,
 * and binds each account a site uses to a certificate of its own, a copy of which it places in the site's folder,
 * {@code mysql_tls/<user>.pem} (SiteMysqlTls). FreeBSD Web Panel recorded no site for its accounts, though: a site
 * that still named only the shared certificate would stop reaching MySQL, and the update, which compares every site's
 * answer before and after, would go back by itself with MySQL's accounts already changed.
 *
 * <p>So before anything changes the update program (daemoxcp-web-update upgrade, as root) runs this jar with
 * {@code --sites-before-update <panel folder> <file>}. Read only, it lists the sites whose files name the shared
 * certificate and says each one ready only when every such file names the site's own folder of certificates as well
 * ({@code mysql_tls/}), and the site names {@code mysql_tls/<user>.pem} for accounts of the panel's only, none named by
 * another site: the code then uses its own certificate once it is there, the shared one until then. The update stops
 * unless every one is ready. The accounts so named are written to the file, "user site" per line, which the update
 * program puts in the panel's data folder; at the first start {@link #giveSites} gives each of those accounts that has
 * no site its site, before the accounts are written (MysqlAccounts.atBoot), so each site finds its certificate at once.
 *
 * <p>A site may hold a copy of that certificate, or of another client certificate of MySQL's CA, in its own folder
 * instead (the rehearsal's copy of the real server does): the panel revokes every client certificate of before at its
 * first start (MysqlSharedCerts, MysqlOldClientCerts), so such a site uses it as well, and is ready only on the same
 * terms. The code that reads a copy names no path the check could find, so a site that holds one must name
 * {@code mysql_tls/<user>.pem} somewhere.
 *
 * <p>Outside the sites, in the panel's folder, a folder whose files name the shared certificate (a program of the
 * owner's, a site's folder no site of the panel serves) stops the update too: no account opens with it after the update,
 * and the check cannot tell what uses it. Nothing can make such a folder ready but its owner: a certificate of its own
 * from the SSL page after the update, or the line removed. A copy of a client certificate there is only said: a folder
 * of copies is the owner's backup as often as not. The machine outside the panel's folder is not read.
 *
 * <p>The owner may name such a folder with {@value #AFTER}: what is in it gets a certificate of its own from the SSL page
 * after the update, and stays without MySQL until then (his choice for a program of his, 20/12/2026). It is said, and
 * no longer stops. A name that is no such folder stops, so a typo lets nothing through, and a site is never named so: its
 * files are changed, since the update compares its answer before and after.
 *
 * <p>After the update every account of the panel's asks for an encrypted connection, and one of this machine or of a site
 * for its own certificate too; FreeBSD Web Panel let an account connect with neither. So each account must be named by
 * one site ({@code mysql_tls/<user>.pem}, used once it is there, the connection of before until then), whether or not that
 * site ever used a certificate: an account no site names is listed and stops the update, since what uses it cannot be
 * told and would stop reaching MySQL (24/12/2026: six test sites without encryption did, after a check that had said
 * ready). The owner may name such an account with {@value #ACCOUNT_AFTER}: nothing uses it, or what does is changed after.
 *
 * <p>Only names are taken out of a file: whether it names one path or the other, whether it holds a certificate MySQL's
 * CA signed, and the account in {@code mysql_tls/<user>.pem}. No line, no password, nothing else of its content is said
 * or kept. Regular files only,
 * never through a link nor into another file system, at most 1 MiB each, text only (no NUL in their first 8 KiB); the
 * folders of a site the panel writes (logs, temporary files, backups, the copies) are left out; a site too large to
 * read within the limits counts as not ready.
 */
public final class SitesBeforeUpdate {

    private static final Logger LOGGER = Logger.getLogger(SitesBeforeUpdate.class.getName());

    private SitesBeforeUpdate() {}

    /** The command line's flag, in the update program and in Main. */
    public static final String FLAG = "--sites-before-update";
    /** The update program's flag, once per folder outside the sites the owner gives a certificate of its own after it. */
    public static final String AFTER = "--own-cert-after";
    /** Such a folder's name, as the update program takes it too: a name in the panel's folder, never a path. */
    static final Pattern FOLDER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    static final int AFTERS = 32;
    /** The update program's flag, once per account no site names that the owner looks after once the update is done. */
    public static final String ACCOUNT_AFTER = "--account-after";
    static final int ACCOUNTS_AFTER = 256;
    /** The shared certificate's folder as the sites name it. */
    public static final String OLD_PATH = "configurations_files/mysql/ssl/client";
    /** A site's own folder of certificates as its code names it. */
    static final String OWN = SiteUser.MYSQL_TLS + "/";
    /** An account's copy as a site's code names it (SafeNames.mysqlUser's characters). */
    static final Pattern ACCOUNT = Pattern.compile(Pattern.quote(OWN) + "([A-Za-z0-9_][A-Za-z0-9_.-]{0,31})\\.pem");
    /** The CA's copy in the same folder, never an account. */
    static final String CA_NAME = "ca";
    /** MySQL's CA in the panel's folder, which signed every client certificate of before. */
    static final String CA_FILE = "configurations_files/mysql/ssl/ca-cert.pem";
    /** A certificate written in a text, and how many of one file are looked at. */
    static final Pattern PEM = Pattern.compile("-----BEGIN CERTIFICATE-----[A-Za-z0-9+/=\\s]{1,16384}?-----END CERTIFICATE-----");
    static final int PEMS = 50;
    /** The folders of a site the panel writes, never the site's code. */
    static final Set<String> SKIPPED = Set.of(SiteUser.SITE_LOGS, "logs", "tmp", "filemanager_backups", SiteUser.MYSQL_TLS);
    static final long MAX_FILE = 1L << 20;
    static final int HEAD = 8192;
    /** Files said per site, the rest counted. */
    static final int SAID = 20;
    /** What one site may take: entries visited, bytes read; and the whole check's time. Tests lower them. */
    static volatile int maxEntries = 500_000;
    static volatile long maxBytes = 1L << 30;
    static volatile Duration time = Duration.ofMinutes(15);

    /** The file the update program leaves in the panel's data folder for the first start, and its largest size. */
    public static final String HANDOFF = "mysql-sites-before.txt";
    static final long MAX_HANDOFF = 64 * 1024;
    static volatile Path dataDir = Path.of(RcService.DATA_DIR);

    /** Gives the accounts their sites in the panel's list: the accounts given, from either part. A test's own. */
    @FunctionalInterface
    interface Setter { List<String> set(JSONArray pairs) throws IOException; }

    static volatile Setter setter = SitesBeforeUpdate::setInList;

    /**
     * One site (or one folder outside the sites) as read: the files that name the shared certificate, those of them that
     * do not name the site's own as well, the files that hold a client certificate MySQL's CA signed, the panel's
     * accounts it names and the names that are not the panel's, and why it could not be read whole.
     */
    record Site(String name, List<String> naming, List<String> notOwn, List<String> copies, Set<String> accounts, Set<String> unknown,
            String unread) {
        boolean uses() { return !naming.isEmpty() || !copies.isEmpty() || unread != null; }
    }

    /**
     * The sites read, the accounts named by more than one of them, the folders outside the sites that name the shared
     * certificate or hold a copy, or could not be read whole, the folders the owner named with AFTER, the panel's accounts
     * and the ones the owner named with ACCOUNT_AFTER.
     */
    record Result(List<Site> sites, Map<String, List<String>> twice, List<Site> outside, Set<String> after, Set<String> accounts,
            Set<String> accountsAfter) {
        Result(List<Site> sites, Map<String, List<String>> twice, List<Site> outside) {
            this(sites, twice, outside, Set.of(), Set.of(), Set.of());
        }

        List<Site> using() { return sites.stream().filter(Site::uses).toList(); }

        /** The sites that name their own certificate and never used the shared one: to be said, and given their accounts. */
        List<Site> own() { return sites.stream().filter(s -> !s.uses() && !s.accounts.isEmpty()).toList(); }

        /** The accounts the sites name. */
        private Set<String> named() {
            Set<String> out = new TreeSet<>();
            for (Site s : sites) out.addAll(s.accounts);
            return out;
        }

        /** The panel's accounts no site names and the owner did not name either: each one stops. */
        List<String> unnamed() {
            Set<String> named = named();
            return new TreeSet<>(accounts).stream().filter(a -> !named.contains(a) && !accountsAfter.contains(a)).toList();
        }

        /** The accounts the owner looks after once the update is done. */
        List<String> laterAccounts() {
            Set<String> named = named();
            return new TreeSet<>(accountsAfter).stream().filter(a -> accounts.contains(a) && !named.contains(a)).toList();
        }

        /** The names the owner gave that are no account of the panel's without a site: each one stops. */
        List<String> wrongAccounts() {
            List<String> later = laterAccounts();
            return new TreeSet<>(accountsAfter).stream().filter(a -> !later.contains(a)).toList();
        }

        /** A folder outside the sites stops the update when its files name the shared certificate, unless the owner named it. */
        boolean stops(Site o) { return !o.naming.isEmpty() && !after.contains(o.name); }

        /** The folders the owner named that name the shared certificate: they get a certificate of their own after the update. */
        List<String> later() {
            return outside.stream().filter(o -> !o.naming.isEmpty() && after.contains(o.name)).map(Site::name).toList();
        }

        /** The names the owner gave that are no folder outside the sites naming the shared certificate: each one stops. */
        List<String> wrongAfter() {
            List<String> later = later();
            return new TreeSet<>(after).stream().filter(n -> !later.contains(n)).toList();
        }

        boolean ready(Site s) {
            if (!s.uses()) return s.accounts.stream().noneMatch(twice::containsKey);
            if (s.unread != null || !s.notOwn.isEmpty() || !s.unknown.isEmpty() || s.accounts.isEmpty()) return false;
            for (String a : s.accounts) if (twice.containsKey(a)) return false;
            return true;
        }

        boolean ready() {
            for (Site s : sites) if (!ready(s)) return false;
            for (Site o : outside) if (stops(o)) return false;
            return wrongAfter().isEmpty() && unnamed().isEmpty() && wrongAccounts().isEmpty();
        }

        /** Each account a ready site names, with its site; none from a site that is not ready. */
        Map<String, String> pairs() {
            Map<String, String> out = new TreeMap<>();
            for (Site s : sites) if (ready(s)) for (String a : s.accounts) out.put(a, s.name);
            return out;
        }
    }

    static Site scan(Path folder, String name, Set<String> accounts, Instant until) {
        return scan(folder, name, accounts, null, until);
    }

    /**
     * One site's folder read, within the limits. The panel's accounts are the names it may give; MySQL's CA, when there
     * is one, tells a client certificate of before.
     */
    static Site scan(Path folder, String name, Set<String> accounts, X509Certificate ca, Instant until) {
        List<String> naming = new ArrayList<>(), notOwn = new ArrayList<>(), copies = new ArrayList<>();
        Set<String> named = new TreeSet<>(), unknown = new TreeSet<>();
        String[] unread = {null};
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS))
            return new Site(name, naming, notOwn, copies, named, unknown, null);   // no folder: nothing of it can name anything
        Object device;
        try {
            device = Files.getAttribute(folder, "unix:dev", LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
            return new Site(name, naming, notOwn, copies, named, unknown, "its folder could not be read (" + e.getClass().getSimpleName() + ")");
        }
        long[] seen = {0, 0};   // entries, bytes
        try {
            // walkFileTree follows no link by default: a link is visited as itself, and skipped.
            Files.walkFileTree(folder, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    if (!dir.equals(folder)) {
                        if (dir.getParent().equals(folder) && SKIPPED.contains(dir.getFileName().toString())) return FileVisitResult.SKIP_SUBTREE;
                        if (!device.equals(Files.getAttribute(dir, "unix:dev", LinkOption.NOFOLLOW_LINKS))) return FileVisitResult.SKIP_SUBTREE;
                    }
                    return over(dir) ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (over(file)) return FileVisitResult.TERMINATE;
                    // Larger ones are not even opened (text() refuses them too, should one grow after this look).
                    if (!attrs.isRegularFile() || attrs.size() > MAX_FILE) return FileVisitResult.CONTINUE;
                    seen[1] += attrs.size();
                    if (seen[1] > maxBytes) {
                        unread[0] = "more than " + (maxBytes >> 20) + " MiB of files to read";
                        return FileVisitResult.TERMINATE;
                    }
                    String text = text(file);
                    if (text == null) return FileVisitResult.CONTINUE;
                    String shown = folder.relativize(file).toString();
                    boolean old = text.contains(OLD_PATH);
                    if (old) {
                        naming.add(shown);
                        if (!text.contains(OWN)) notOwn.add(shown);
                    }
                    if (ca != null && clientOf(ca, text)) copies.add(shown);
                    Matcher m = ACCOUNT.matcher(text);
                    while (m.find()) {
                        String a = m.group(1);
                        if (CA_NAME.equals(a)) continue;
                        if (accounts.contains(a)) named.add(a);
                        else unknown.add(a);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException e) {
                    // One that cannot be read cannot be said ready or not: the site is not ready.
                    if (unread[0] == null) unread[0] = folder.relativize(file) + " could not be read (" + e.getClass().getSimpleName() + ")";
                    return FileVisitResult.CONTINUE;
                }

                private boolean over(Path p) {
                    if (++seen[0] > maxEntries) {
                        unread[0] = "more than " + maxEntries + " files and folders";
                        return true;
                    }
                    if (Instant.now().isAfter(until)) {
                        unread[0] = "not read within " + time.toMinutes() + " minutes";
                        return true;
                    }
                    return false;
                }
            });
        } catch (IOException | RuntimeException e) {
            if (unread[0] == null) unread[0] = "its folder could not be read (" + e.getClass().getSimpleName() + ")";
        }
        // A name that is no account of the panel's matters only in a site that uses the shared certificate, or a copy of
        // one: in another it takes nothing away. The accounts it names are its own either way.
        if (naming.isEmpty() && copies.isEmpty() && unread[0] == null) unknown.clear();
        return new Site(name, naming, notOwn, copies, named, unknown, unread[0]);
    }

    /**
     * Whether a text holds a client certificate the CA signed: a certificate that is no CA (a copy of the CA itself is
     * harmless, it stays), checked with the CA's key. What does not parse is no certificate.
     */
    static boolean clientOf(X509Certificate ca, String text) {
        if (!text.contains("-----BEGIN CERTIFICATE-----")) return false;
        Matcher m = PEM.matcher(text);
        CertificateFactory f;
        try {
            f = CertificateFactory.getInstance("X.509");
        } catch (Exception e) {
            return false;
        }
        for (int i = 0; i < PEMS && m.find(); i++) {
            try {
                for (Certificate c : f.generateCertificates(new ByteArrayInputStream(m.group().getBytes(StandardCharsets.ISO_8859_1)))) {
                    if (!(c instanceof X509Certificate x) || x.getBasicConstraints() != -1) continue;
                    try {
                        x.verify(ca.getPublicKey());
                        return true;
                    } catch (Exception notByIt) {
                        // another CA's
                    }
                }
            } catch (Exception notOne) {
                // not a certificate
            }
        }
        return false;
    }

    /**
     * A regular file's text, never through a link (opened without following one, so a link put in its place after the
     * walk saw it is refused), at most MAX_FILE bytes; null for a binary file (a NUL in its head), a larger one or one
     * that is no longer a regular file.
     */
    static String text(Path file) throws IOException {
        byte[] b;
        try (InputStream in = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            b = in.readNBytes((int) MAX_FILE + 1);
        } catch (IOException e) {
            // A link in its place (ELOOP), or gone: not read, never followed.
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
            throw e;
        }
        if (b.length > MAX_FILE) return null;
        for (int i = 0; i < Math.min(b.length, HEAD); i++) if (b[i] == 0) return null;
        return new String(b, StandardCharsets.ISO_8859_1);
    }

    static Result check(Path panelDir, List<String> sites, Set<String> accounts) {
        return check(panelDir, sites, accounts, Set.of(), Set.of());
    }

    static Result check(Path panelDir, List<String> sites, Set<String> accounts, Set<String> after) {
        return check(panelDir, sites, accounts, after, Set.of());
    }

    /**
     * Every site read, then every other folder of the panel's folder but the panel's own; the accounts named by more than
     * one site; the folders the owner named with AFTER and the accounts named with ACCOUNT_AFTER.
     */
    static Result check(Path panelDir, List<String> sites, Set<String> accounts, Set<String> after, Set<String> accountsAfter) {
        Instant until = Instant.now().plus(time);
        X509Certificate ca = MysqlCerts.read(panelDir.resolve(CA_FILE));
        List<Site> read = new ArrayList<>();
        Set<String> taken = new TreeSet<>();
        for (String s : sites) {
            if (!org.daemoxcp.web.security.SafeNames.site(s) || VirtualHost.PANEL_ENTRIES.contains(s)) continue;
            read.add(scan(panelDir.resolve(s), s, accounts, ca, until));
            taken.add(s);
        }
        List<Site> outside = new ArrayList<>();
        try (var list = Files.list(panelDir)) {
            for (Path d : list.sorted().toList()) {
                String n = d.getFileName().toString();
                if (taken.contains(n) || VirtualHost.PANEL_ENTRIES.contains(n) || n.startsWith(Product.SLUG + ".")
                        || !Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) continue;
                Site o = scan(d, n, accounts, ca, until);
                if (o.uses()) outside.add(o);
            }
        } catch (IOException e) {
            outside.add(new Site(".", List.of(), List.of(), List.of(), Set.of(), Set.of(), "the panel's folder could not be listed ("
                    + e.getClass().getSimpleName() + ")"));
        }
        Map<String, List<String>> by = new TreeMap<>();
        for (Site s : read) for (String a : s.accounts) by.computeIfAbsent(a, k -> new ArrayList<>()).add(s.name);
        Map<String, List<String>> twice = new LinkedHashMap<>();
        by.forEach((a, list) -> { if (list.size() > 1) twice.put(a, list); });
        return new Result(read, twice, outside, Set.copyOf(after), Set.copyOf(accounts), Set.copyOf(accountsAfter));
    }

    /** Up to SAID of the files, each with what it is, and how many more. */
    static void files(List<String> out, List<String> files, String what) {
        int n = 0;
        for (String f : files) {
            if (n++ == SAID) {
                out.add("    and " + (files.size() - SAID) + " more");
                break;
            }
            out.add("    " + f + ": " + what);
        }
    }

    /** The accounts of a site that another site names too, each with the sites that do. */
    private static void twice(List<String> out, Result r, Site s) {
        for (String a : s.accounts) if (r.twice.containsKey(a))
            out.add("    " + a + " is named by " + String.join(" and ", r.twice.get(a)) + " too: each site needs an account of its own");
    }

    /**
     * What the owner reads: the sites that use the shared certificate and those that name their own, each ready or what is
     * missing, and the panel's accounts no site names. Names only.
     */
    static List<String> report(Result r) {
        List<String> out = new ArrayList<>();
        List<Site> using = r.using(), own = r.own();
        List<String> later = r.later(), wrong = r.wrongAfter(), unnamed = r.unnamed(), laterAccounts = r.laterAccounts();
        if (using.isEmpty() && own.isEmpty() && r.outside.isEmpty() && wrong.isEmpty() && r.accounts.isEmpty() && r.accountsAfter.isEmpty()) {
            out.add("No site names FreeBSD Web Panel's shared client certificate (" + OLD_PATH + ") or holds a client certificate"
                    + " of MySQL's CA: nothing to prepare.");
            return out;
        }
        if (using.isEmpty()) out.add("No site names FreeBSD Web Panel's shared client certificate (" + OLD_PATH + ") or holds a"
                + " client certificate of MySQL's CA.");
        else out.add("Sites that name FreeBSD Web Panel's shared client certificate (" + OLD_PATH + "), which every user of the"
                + " machine can read, or hold a client certificate of MySQL's CA: " + using.size() + ". At its first start the new"
                + " panel revokes every client certificate of before, and each site's MySQL account opens only with the site's own"
                + " certificate, " + OWN + "<user>.pem in the site's folder.");
        for (Site s : using) {
            if (r.ready(s)) {
                out.add("  " + s.name + ": ready, its account" + (s.accounts.size() == 1 ? " " : "s ") + String.join(", ", s.accounts));
                continue;
            }
            out.add("  " + s.name + ": NOT READY");
            if (s.unread != null) out.add("    not read whole: " + s.unread);
            files(out, s.notOwn, "names the shared certificate, and not " + OWN);
            files(out, s.copies, "a client certificate of MySQL's CA, revoked at the first start");
            for (String u : s.unknown) out.add("    names " + OWN + u + ".pem: " + u + " is not one of the panel's MySQL accounts");
            if (s.accounts.isEmpty() && s.unread == null) out.add("    names no " + OWN + "<user>.pem of the panel's MySQL accounts");
            twice(out, r, s);
        }
        if (!own.isEmpty()) out.add("Sites that name a certificate of their own and never used one of before: " + own.size() + ".");
        for (Site s : own) {
            out.add("  " + s.name + (r.ready(s) ? ": ready, its account" + (s.accounts.size() == 1 ? " " : "s ") + String.join(", ", s.accounts)
                    : ": NOT READY"));
            twice(out, r, s);
        }
        if (!unnamed.isEmpty()) {
            out.add("MySQL accounts of the panel's that no site names: " + unnamed.size() + ". After the update every account asks for an"
                    + " encrypted connection, and one of this machine for its own certificate too: what uses one of these without"
                    + " them stops reaching MySQL.");
            for (String a : unnamed) out.add("  " + a + ": NOT READY");
        }
        for (String a : laterAccounts) out.add("  " + a + ": no site names it: after the update, as you chose (" + ACCOUNT_AFTER + ")");
        if (!r.outside.isEmpty()) out.add("Outside the panel's sites, in its folder (the rest of the machine is not read):");
        for (Site o : r.outside) {
            boolean after = later.contains(o.name);
            out.add("  " + o.name + (r.stops(o) ? ": NOT READY" : after ? ": after the update, as you chose (" + AFTER + ")" : ": said only"));
            files(out, o.naming, after ? "names the shared certificate: stops reaching MySQL at the update, until it uses a certificate"
                    + " of its own" : "names the shared certificate: no account opens with it after the update");
            files(out, o.copies, "a client certificate of MySQL's CA, revoked at the first start");
            if (o.unread != null) out.add("    not read whole: " + o.unread);
        }
        boolean sitesReady = r.sites.stream().allMatch(r::ready), outsideReady = r.outside.stream().noneMatch(r::stops);
        Set<String> siteNames = new TreeSet<>();
        for (Site s : r.sites) siteNames.add(s.name);
        for (String n : wrong) out.add("NOT READY: " + AFTER + " " + n + ": no folder by that name outside the panel's sites names the"
                + " shared certificate" + (siteNames.contains(n) ? " (" + n + " is one of the panel's sites: change its files instead)" : "")
                + ", so it lets nothing through.");
        for (String a : r.wrongAccounts()) out.add("NOT READY: " + ACCOUNT_AFTER + " " + a + ": "
                + (r.accounts.contains(a) ? "a site names that account already" : "no MySQL account of the panel's by that name")
                + ", so it lets nothing through.");
        if (!later.isEmpty()) out.add("After the update, " + String.join(", ", later) + (later.size() == 1 ? " stops" : " stop") + " reaching"
                + " MySQL until " + (later.size() == 1 ? "it uses" : "each uses") + " a certificate of its own for its MySQL account, from the"
                + " SSL page (tools/upgrade/README.md, \"From FreeBSD Web Panel\"), as you chose with " + AFTER + ".");
        if (r.ready()) out.add(!using.isEmpty() ? "Every site that uses it names its own certificate as well: ready."
                : later.isEmpty() && laterAccounts.isEmpty() ? "Nothing that would stop reaching MySQL: ready." : "No site to prepare: ready.");
        if (!sitesReady) out.add("NOT READY: change each site above so that it uses " + OWN + "<user>.pem and " + OWN + "ca.pem in"
                + " its folder when they are there, and its certificate of before until then (tools/upgrade/README.md, \"From"
                + " FreeBSD Web Panel\"); then run the update again.");
        if (!unnamed.isEmpty()) out.add("NOT READY: for each account above, make the site that uses it connect with " + OWN + "<user>.pem and "
                + OWN + "ca.pem in its folder when they are there, and as it does now until then (tools/upgrade/README.md, \"From FreeBSD"
                + " Web Panel\"); for one that no site uses, add " + ACCOUNT_AFTER + " and its name. Then run the update again.");
        if (!outsideReady) out.add("NOT READY: what reads the shared certificate outside the sites stops reaching MySQL after the"
                + " update, until it uses a certificate of its own from the SSL page; remove the line if nothing uses it"
                + " (tools/upgrade/README.md, \"From FreeBSD Web Panel\").");
        return out;
    }

    /** The folders accountsOf makes in java.io.tmpdir: createTempDirectory's prefix and its number. */
    private static final java.util.regex.Pattern LEFTOVERS = java.util.regex.Pattern.compile("sites-before[0-9]{1,20}");

    /**
     * The panel's MySQL accounts as its database lists them: read from a copy, opened read only, never from the file
     * the panel of before is using. Null when no database or no answer; empty when it has no account. A copy that a
     * check stopped half way left behind is removed first (AtomicReplace.removeLeftoverFolders).
     */
    static Set<String> accountsOf(Path databaseDir) {
        Path db = null;
        for (String n : List.of(Product.SLUG + ".db", "web_panel.db")) {
            Path p = databaseDir.resolve(n);
            if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                db = p;
                break;
            }
        }
        if (db == null) return null;
        Path tmp = null;
        try {
            // The copy of a check stopped half way (the panel's database, in a folder of root's alone) goes first.
            Path base = Path.of(System.getProperty("java.io.tmpdir"));
            AtomicReplace.removeLeftoverFolders(base, LEFTOVERS, Instant.now());
            tmp = Files.createTempDirectory(base, "sites-before");
            Path copy = tmp.resolve("panel.db");
            for (String suffix : List.of("", "-wal", "-shm")) {
                Path from = db.resolveSibling(db.getFileName() + suffix);
                if (Files.isRegularFile(from, LinkOption.NOFOLLOW_LINKS))
                    Files.copy(from, tmp.resolve("panel.db" + suffix), LinkOption.NOFOLLOW_LINKS, StandardCopyOption.COPY_ATTRIBUTES);
            }
            Set<String> out = new TreeSet<>();
            java.util.Properties p = new java.util.Properties();
            p.setProperty("open_mode", "1");   // SQLITE_OPEN_READONLY
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + copy, p); Statement st = c.createStatement()) {
                try (ResultSet rs = st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'mysql_users'")) {
                    if (!rs.next()) return out;
                }
                try (ResultSet rs = st.executeQuery("SELECT DISTINCT username FROM mysql_users")) {
                    while (rs.next()) {
                        String u = rs.getString(1);
                        if (org.daemoxcp.web.security.SafeNames.mysqlUser(u)) out.add(u);
                    }
                }
            }
            return out;
        } catch (Exception e) {
            return null;
        } finally {
            if (tmp != null) try (var s = Files.walk(tmp)) {
                for (Path q : s.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(q);
            } catch (IOException ignored) { }
        }
    }

    /**
     * The update program's check: 0 when every site that names the shared certificate is ready (or none does), with the
     * pairs written to the file; 3 when one is not, with nothing written; 2 when it could not be done. The file must be
     * there already (the update program's mktemp), a regular file of root's, and is never followed. After them, AFTER and
     * a folder's name, once per folder the owner gives a certificate of its own after the update, and ACCOUNT_AFTER and an
     * account's name, once per account no site uses.
     */
    public static int cli(String[] args, PrintStream out) {
        Set<String> after = new TreeSet<>(), accountsAfter = new TreeSet<>();
        boolean words = args.length >= 3 && FLAG.equals(args[0]) && (args.length - 3) % 2 == 0;
        for (int i = 3; words && i < args.length; i += 2) {
            String name = args[i + 1];
            if (AFTER.equals(args[i]) && FOLDER.matcher(name).matches() && after.size() < AFTERS) after.add(name);
            else if (ACCOUNT_AFTER.equals(args[i]) && org.daemoxcp.web.security.SafeNames.mysqlUser(name) && accountsAfter.size() < ACCOUNTS_AFTER)
                accountsAfter.add(name);
            else words = false;
        }
        if (!words) {
            out.println("usage: java -jar daemoxcp-web.jar " + FLAG + " <panel folder> <file> [" + AFTER + " <folder>]... ["
                    + ACCOUNT_AFTER + " <account>]...");
            return 2;
        }
        Path panel = Path.of(args[1]), file = Path.of(args[2]);
        if (!Files.isDirectory(panel, LinkOption.NOFOLLOW_LINKS)) {
            out.println("STOPPED: " + panel + " is not a folder");
            return 2;
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            out.println("STOPPED: " + file + " is not a regular file");
            return 2;
        }
        Set<String> accounts = accountsOf(panel.resolve("database"));
        if (accounts == null) {
            out.println("STOPPED: the panel's MySQL accounts could not be read from " + panel.resolve("database"));
            return 2;
        }
        List<String> sites = VirtualHost.inventoryRead(panel.resolve(VirtualHost.VHOSTS_IN_PANEL));
        if (sites == null) {
            out.println("STOPPED: the panel's sites could not be read");
            return 2;
        }
        Result r = check(panel, sites, accounts, after, accountsAfter);
        for (String l : report(r)) out.println(l);
        if (!r.ready()) return 3;
        StringBuilder b = new StringBuilder();
        r.pairs().forEach((a, s) -> b.append(a).append(' ').append(s).append('\n'));
        try (OutputStream o = Files.newOutputStream(file, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
            o.write(b.toString().getBytes(StandardCharsets.US_ASCII));
        } catch (IOException e) {
            out.println("STOPPED: " + file + " could not be written (" + e.getClass().getSimpleName() + ")");
            return 2;
        }
        return 0;
    }

    /**
     * The update's file as its pairs (parse), read and kept; null when there is none, or when it is not the update's (a
     * regular file of root's, at most MAX_HANDOFF bytes): then removed unread, a link as a link, never followed.
     */
    static Map<String, String> handoff() throws IOException {
        Path f = dataDir.resolve(HANDOFF);
        if (!Files.exists(f, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) || Files.size(f) > MAX_HANDOFF
                || !"root".equals(Files.getOwner(f, LinkOption.NOFOLLOW_LINKS).getName())) {
            Files.delete(f);
            LOGGER.warning("[SitesBeforeUpdate] " + f + " was not the update's (a regular file of root's, at most "
                    + MAX_HANDOFF + " bytes): removed, not read");
            return null;
        }
        return parse(Files.readString(f, StandardCharsets.ISO_8859_1));
    }

    /** Makes an account's own certificate for its site and places the site's copy: what was made, or null. A test's own. */
    @FunctionalInterface
    interface Placer { String place(String user, String site) throws IOException; }

    static volatile Placer placer = (user, site) -> {
        String made = MysqlAccountCert.ensure(user, site);
        SiteMysqlTls.add(site, user);
        return made;
    };

    /**
     * At the first start after the move, as root, while a site of before is isolated (SiteUser.isolate, its folder root's
     * by then and nginx not yet sending it to its own PHP): the own certificate of each account the update's file gives it
     * made (one of the panel's accounts with no site yet, or with this one: as giveSites gives them), and its copy placed
     * in the site's mysql_tls/, so that its PHP reads its own the moment it runs as its own user. What each account
     * requires is not changed here: MysqlAccounts does it at the end of the start, and a certificate of the same CA opens
     * an account that requires any of the CA's (REQUIRE X509) as well. The PHP of before (www) cannot read the copy and
     * keeps the shared certificate until the switch. The file stays for giveSites. Measured on 20/12/2026: without this
     * every site prepared as tools/upgrade/README.md says lost MySQL from its isolation to the end of SiteUserGrants'
     * thread (rehearsal try 9: all seven sites, MySQL up), longer where the start's Kafka work waits; with it, none
     * (try 13). An account that could not be done is said as LEFT, never a warning (which would make the update go
     * back), and left to the end of the start; this never stops the isolation. The accounts placed.
     */
    public static List<String> copiesAtIsolation(String site) {
        List<String> placed = new ArrayList<>();
        try {
            Map<String, String> pairs = handoff();
            if (pairs == null) return placed;
            Map<String, String> panel = MysqlAccounts.panel.get();
            if (panel == null) {
                LOGGER.info("[SitesBeforeUpdate] LEFT: the panel's accounts not read at " + site
                        + "'s isolation: MysqlAccounts places the copies at the end of the start");
                return placed;
            }
            for (Map.Entry<String, String> e : pairs.entrySet()) {
                // As giveSites gives them: one of the panel's accounts, with no site yet or with this one.
                if (!e.getValue().equals(site) || !panel.containsKey(e.getKey())
                        || (panel.get(e.getKey()) != null && !panel.get(e.getKey()).equals(site))) continue;
                try {
                    placer.place(e.getKey(), site);
                    placed.add(e.getKey());
                } catch (IOException | RuntimeException x) {
                    LOGGER.info("[SitesBeforeUpdate] LEFT: " + e.getKey() + "'s own certificate not placed in " + site
                            + " at its isolation (" + x.getMessage() + "): MysqlAccounts places it at the end of the start");
                }
            }
            if (!placed.isEmpty())
                LOGGER.info("[SitesBeforeUpdate] DONE: " + site + ": the own certificates of its accounts of before placed at its isolation: "
                        + String.join(", ", placed));
        } catch (IOException | RuntimeException e) {
            LOGGER.info("[SitesBeforeUpdate] LEFT: the update's file not read at " + site + "'s isolation (" + e.getMessage()
                    + "): MysqlAccounts places the copies at the end of the start");
        }
        return placed;
    }

    /** The pairs of the update's file: "user site" lines with names the panel takes; the rest left out. Pure. */
    static Map<String, String> parse(String text) {
        Map<String, String> out = new TreeMap<>();
        for (String l : text.split("\n")) {
            String[] f = l.strip().split(" ");
            if (f.length == 2 && org.daemoxcp.web.security.SafeNames.mysqlUser(f[0]) && org.daemoxcp.web.security.SafeNames.site(f[1])
                    && !CA_NAME.equals(f[0]))
                out.put(f[0], f[1]);
        }
        return out;
    }

    /**
     * At the first start after the move, from MysqlAccounts.atBoot before the accounts are written, as root: each account
     * the update's file names, of the panel's and with no site, given the site whose files name its certificate, if that
     * is one of the panel's sites. The file goes once read and done; when the list could not be changed it stays, for the
     * next start. Silent when there is no file.
     */
    static void giveSites() {
        Path f = dataDir.resolve(HANDOFF);
        try {
            Map<String, String> pairs = handoff();
            if (pairs == null) return;
            Map<String, String> panel = MysqlAccounts.panel.get();
            List<String> sites = MysqlAccounts.sites.get();
            if (panel == null || sites == null) {
                LOGGER.warning("[SitesBeforeUpdate] the panel's accounts or sites not read: the accounts of before get their sites at the next start");
                return;
            }
            JSONArray ask = new JSONArray();
            List<String> not = new ArrayList<>();
            pairs.forEach((user, site) -> {
                if (!panel.containsKey(user)) not.add(user + " (not one of the panel's accounts)");
                else if (panel.get(user) != null) not.add(user + " (its site is " + panel.get(user) + " already)");
                else if (!sites.contains(site)) not.add(user + " (" + site + " is not one of the panel's sites)");
                else ask.put(new JSONObject().put("user", user).put("site", site));
            });
            List<String> given = ask.isEmpty() ? List.of() : setter.set(ask);
            List<String> said = new ArrayList<>();
            for (String u : given) said.add(u + " to " + pairs.get(u));
            for (int i = 0; i < ask.length(); i++) {
                String u = ask.getJSONObject(i).getString("user");
                if (!given.contains(u)) not.add(u + " (not changed in the panel's list)");
            }
            Files.delete(f);
            String text = "the accounts of before given the site whose files name their certificate: "
                    + (said.isEmpty() ? "none" : String.join(", ", said)) + (not.isEmpty() ? "" : "; not given: " + String.join(", ", not));
            if (not.isEmpty()) LOGGER.info("[SitesBeforeUpdate] DONE: " + text);
            else LOGGER.warning("[SitesBeforeUpdate] NOT all done: " + text);
        } catch (IOException | RuntimeException e) {
            LOGGER.warning("[SitesBeforeUpdate] the accounts of before not given their sites now (" + e.getMessage() + "): tried again at the next start");
        }
    }

    /** The panel's list changed where it is: here, or in the work part, which holds it since stage 1 of ROOT-REDUCTION.md. */
    static List<String> setInList(JSONArray pairs) throws IOException {
        if (org.daemoxcp.web.Main.dbManager != null && org.daemoxcp.web.Main.dbManager.mysqlUsersLocal())
            return setHere(pairs);
        JSONArray set = WorkPart.call(CALL, new JSONObject().put("pairs", pairs), 15).optJSONArray("set");
        List<String> out = new ArrayList<>();
        if (set != null) for (int i = 0; i < set.length(); i++) out.add(set.optString(i));
        return out;
    }

    /** The work part's call. */
    public static final String CALL = "mysql_users_sites_before";

    /**
     * Where the list is (the work part's call, or root's own): each account given its site only when it has none. The
     * accounts given. IllegalArgumentException for a pair whose names the panel does not take.
     */
    public static List<String> setHere(JSONArray pairs) {
        if (pairs == null || pairs.length() > 10_000) throw new IllegalArgumentException("not a list of pairs");
        List<String> out = new ArrayList<>();
        for (int i = 0; i < pairs.length(); i++) {
            JSONObject p = pairs.optJSONObject(i);
            String user = p == null ? "" : p.optString("user", ""), site = p == null ? "" : p.optString("site", "");
            if (!org.daemoxcp.web.security.SafeNames.mysqlUser(user) || !org.daemoxcp.web.security.SafeNames.site(site))
                throw new IllegalArgumentException("not an account and a site");
            if (org.daemoxcp.web.Main.dbManager.setMysqlUserSiteIfNone(user, site)) out.add(user);
        }
        return out;
    }

    /** For the work part's call: the accounts given, as the reply. */
    public static JSONObject serve(JSONObject a) {
        return new JSONObject().put("set", new JSONArray(setHere(a.optJSONArray("pairs"))));
    }
}
