package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.i18n.Translated;
import org.daemoxcp.web.security.PfPolicy;
import org.daemoxcp.web.util.Shell;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.logging.Logger;

/**
 * The sites' FTP server (pure-ftpd in its jail, {@link FtpJail}) turned on, kept in order and turned off by the panel.
 *
 * <p>Off until somebody turns it on. On, everything it needs is drawn from two files: which name and certificate it answers
 * with ({@code ftp.json}) and who may enter ({@link FtpUsers}). A user added, changed or removed takes effect at once: the
 * list of who enters is written, pf's table replaced, the site's folder put into the jail or taken out, and the connections
 * of a user that may no longer be in are closed. Nothing of that restarts the server.
 */
public final class FtpServer {

    private static final Logger LOGGER = Logger.getLogger(FtpServer.class.getName());

    private FtpServer() {}

    static final String PACKAGE = "ftp/pure-ftpd";
    static Path state = Path.of(RcService.DATA_DIR, "ftp.json");
    static Path rcScript = Path.of("/usr/local/etc/rc.d/" + FtpJail.NAME);
    static final PanelUser SIGN_IN = new PanelUser(FtpSignIn.USER, "DaemoxCP Web FTP sign-in");
    /** The uid of pure-ftpd's half without rights, in the jail only: nobody's on the server. */
    static final int JAIL_UID = 65000;
    /** A certificate of Let's Encrypt is renewed with this many days left, as the sites'. */
    static final int RENEW_DAYS = 30;
    /** Until this many days are left the renewal waits for a day when nobody is connected: it starts the server again. */
    static final int LAST_DAYS = 7;

    /** Where the certificate comes from: Let's Encrypt for the name, or made by the panel and checked by its fingerprint. */
    public enum Certificate { ACME, OWN }

    /** {@code name}: what the clients write, "" for the server's address. {@code passive}: its IPv4 address behind a translation, or "". */
    public record State(boolean on, String name, Certificate certificate, String passive) {
        State with(boolean on) { return new State(on, name, certificate, passive); }
    }

    static final State OFF = new State(false, "", Certificate.OWN, "");

    static State read() {
        StateFiles.Read r = StateFiles.read(state);
        if (!r.found()) return OFF;
        JSONObject o = r.state();
        String name = o.optString("name", ""), passive = o.optString("passive", "");
        if (!name.isEmpty() && !VirtualHost.acceptableName(name)) name = "";
        if (!passive.isEmpty() && !MysqlClients.parse(passive).ok()) passive = "";
        return new State(o.opt("on") instanceof Boolean b && b, name, "ACME".equals(o.optString("certificate")) && !name.isEmpty()
                ? Certificate.ACME : Certificate.OWN, passive);
    }

    private static void save(State s) throws IOException {
        StateFiles.write(state, new JSONObject().put("on", s.on()).put("name", s.name()).put("certificate", s.certificate().name())
                .put("passive", s.passive()), "rw-------");
    }

    /** Whether it is turned on: pf then opens its ports to {@link FtpUsers#PF_TABLE}. */
    public static boolean on() { return read().on(); }

    /** What pf lets in for it, null when it is off: the ports, and the sites' users of who may enter now. */
    public static PfPolicy.Ftp pfPorts() {
        return on() ? new PfPolicy.Ftp(mayEnter()) : null;
    }

    /** The sites' users in the list {@link FtpSignIn} reads: who is let in now, whatever the users' own list says. */
    private static TreeSet<Integer> mayEnter() {
        TreeSet<Integer> out = new TreeSet<>();
        try {
            org.json.JSONArray users = new JSONObject(Files.readString(signInFile())).getJSONArray("users");
            for (int i = 0; i < users.length(); i++) out.add(users.getJSONObject(i).getInt("uid"));
        } catch (IOException | org.json.JSONException e) {
            LOGGER.fine("[FtpServer] nobody may enter yet: " + e.getClass().getSimpleName());
        }
        return out;
    }

    private static Path signInFile() { return FtpJail.conf.resolve("sign-in.json"); }

    /** What can stop what was asked, as a sentence of the page. */
    static final class Stopped extends Exception {
        final Translated why;

        Stopped(Translated why) {
            super(why.english());
            this.why = why;
        }
    }

    private static Stopped stopped(String key, Map<String, ?> values) { return new Stopped(Translated.of(key, values)); }

    // ---------- the server's users, by number ----------

    /** The sites that have their own user, with its numbers. A site without one has no FTP: it would share the server's. */
    static Map<String, FtpUsers.Owner> owners() {
        Map<String, FtpUsers.Owner> out = new HashMap<>();
        for (SiteUser.User u : SiteUser.allUsers()) {
            String site = SiteUser.siteOf(u.name(), u.comment(), u.homeDir());
            if (site != null && !site.isEmpty()) out.put(site, new FtpUsers.Owner(u.uid(), u.gid()));
        }
        return out;
    }

    /** The sites that go into the jail: with a user that is on, their own user, and a public_html that is a folder. */
    static TreeSet<String> sites(List<FtpUsers.User> users, Map<String, FtpUsers.Owner> owners) {
        TreeSet<String> out = new TreeSet<>();
        for (FtpUsers.User u : users)
            if (u.on() && owners.containsKey(u.site()) && Files.isDirectory(FtpJail.siteFolder(u.site()), LinkOption.NOFOLLOW_LINKS)) out.add(u.site());
        return out;
    }

    // ---------- turned on and off ----------

    /**
     * One turning on or off at a time, with the wait for a package or a certificate, which can be minutes. The class's own
     * lock is for the users' list and what is drawn from it, held for moments: who must be stopped never waits for an order.
     * Taken always in this order: this one, then the class's.
     */
    private static final Object TURNING = new Object();

    /**
     * Turned on, or turned on again with another name or certificate: null when it answers, otherwise why not. What was
     * there before stays in use until the new one is whole.
     */
    public static Translated turnOn(State wanted, PhpJails.Log log) {
        synchronized (TURNING) {
            return turnedOn(wanted, log);
        }
    }

    private static Translated turnedOn(State wanted, PhpJails.Log log) {
        try {
            if (!pkgThere()) {
                log.line("== the package " + PACKAGE);
                PackagePlan.Result[] did = new PackagePlan.Result[1];
                String why = PackageOrder.installing(List.of(PACKAGE), n -> false, null, log::line,
                        () -> did[0] = packages(log, "pkg install -y " + PACKAGE + " 2>&1"));
                if (why != null) throw new Stopped(Translated.words(why));
                if (!did[0].succeeded() || !pkgThere()) throw stopped("server.ftp.why.package", Map.of());
            }
            // The package's own service would be a second FTP server, on the server itself and with the server's users.
            Shell.run(Duration.ofSeconds(20), "/usr/sbin/sysrc", "-x", "pureftpd_enable");

            log.line("== the user of the program that says who enters");
            PanelUser.Ensured user = SIGN_IN.ensure();
            if (user.problem() != null) throw new Stopped(Translated.words(user.problem()));

            folder(FtpJail.conf, "rwxr-x---", FtpSignIn.USER);
            running(wanted, certificate(wanted, log), log);
            return null;
        } catch (Stopped e) {
            log.line("== NOT TURNED ON: " + e.why.english());
            stillOff(log);
            return e.why;
        } catch (IOException | RuntimeException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "[FtpServer] not turned on", e);
            log.line("== NOT TURNED ON: " + e.getMessage());
            stillOff(log);
            return Translated.of("server.ftp.why.halfway");
        }
    }

    /** After a turning on that failed: with the server off before it, nothing of it is left running. */
    private static synchronized void stillOff(PhpJails.Log log) {
        if (!on() && !halted(log)) LOGGER.warning("[FtpServer] off, but its jail is still there: stopped again at the next daily round");
    }

    /** Its service stopped and gone; true when nothing of it runs. The script goes last: without it nothing could stop the jail. */
    private static boolean halted(PhpJails.Log log) {
        try {
            if (!Files.isRegularFile(rcScript)) {
                if (!jailRuns()) return true;
                AtomicReplace.text(rcScript, FtpJail.rcScript(RcService.javaPath(), RcService.jarPath()), "rwxr-xr-x");
            }
            step(log, Duration.ofMinutes(2), "/usr/sbin/service", FtpJail.NAME, "onestop");
            Shell.run(Duration.ofSeconds(20), "/usr/sbin/sysrc", "-x", FtpJail.NAME + "_enable");
            if (jailRuns()) return false;
            Files.deleteIfExists(rcScript);
            return true;
        } catch (IOException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "[FtpServer] not stopped", e);
            return !jailRuns();
        }
    }

    /** With everything it needs there: the users of now, the jail's files, started, its ports open. */
    private static synchronized void running(State wanted, String pem, PhpJails.Log log) throws IOException, Stopped {
        AtomicReplace.text(pemFile(), pem, "rw-------");
        FtpUsers.Saved saved = FtpUsers.read();
        FtpUsers.save(saved);
        Map<String, FtpUsers.Owner> owners = owners();
        TreeSet<String> sites = sites(saved.users(), owners);
        rebuilt(wanted, sites, log);
        written(saved, owners, sites);
        AtomicReplace.text(rcScript, FtpJail.rcScript(RcService.javaPath(), RcService.jarPath()), "rwxr-xr-x");
        started(log);
        if (!Shell.run(Duration.ofSeconds(20), "/usr/sbin/sysrc", FtpJail.NAME + "_enable=YES").success())
            throw stopped("server.ftp.why.boot", Map.of());
        // Written on last: a turning on that stops before it leaves the server off, as it was (stillOff).
        save(wanted.with(true));
        log.line("== the firewall: ports " + FtpJail.PORT + " and " + FtpJail.DATA_FROM + "-" + FtpJail.DATA_TO
                + (FtpUsers.openToEveryone(saved.users()) ? ", every address" : ", the users' addresses"));
        PfPolicy.ensure();
        FtpGuard.ensure(log);
        LOGGER.info("[FtpServer] DONE: on, " + saved.users().size() + " users, " + sites.size() + " sites in its jail");
    }

    /** Turned off: stopped, its ports closed, not at the server's start either. The users stay written, for when it is on again. */
    public static Translated turnOff(PhpJails.Log log) {
        synchronized (TURNING) {
            return turnedOff(log);
        }
    }

    private static synchronized Translated turnedOff(PhpJails.Log log) {
        try {
            // Stopped before anything is written: with the disk full nothing can be, and who asks for this wants it stopped.
            boolean stopped = halted(log);
            save(read().with(false));
            // Its ports closed even if it could not be stopped.
            PfPolicy.ensure();
            FtpGuard.remove(log);
            if (!stopped) return Translated.of("server.ftp.why.notStopped");
            LOGGER.info("[FtpServer] DONE: off");
            return null;
        } catch (IOException | RuntimeException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "[FtpServer] not turned off", e);
            return Translated.of("server.ftp.why.halfway");
        }
    }

    /**
     * The users as saved now put in force: who enters, pf's table, the sites in the jail; then the connections of the sites
     * in {@code ended} closed (a user stopped, removed, moved, or with another password: whoever is in signs in again).
     * With the server off, only what is written. Null when done.
     */
    static synchronized Translated apply(FtpUsers.Saved saved, List<String> ended, PhpJails.Log log) {
        try {
            // Off, but not stopped (turnOff says so): who may enter still counts.
            if (!on() && !jailRuns()) return null;
            Map<String, FtpUsers.Owner> owners = owners();
            TreeSet<String> sites = sites(saved.users(), owners);
            TreeSet<Integer> before = mayEnter();
            written(saved, owners, sites);
            List<Integer> out = ended.stream().filter(owners::containsKey).map(s -> owners.get(s).uid()).toList();
            java.util.Set<String> there = processes().lines().map(l -> l.trim().split("\\s+")).filter(x -> x.length > 1).map(x -> x[1])
                    .collect(java.util.stream.Collectors.toSet());
            for (int uid : out) close(uid, log);
            closeAgain(out, there);
            boolean all = mounts(sites, log);
            if (touchPf && !before.equals(mayEnter())) PfPolicy.ensure();
            String pf = reloadPfTable();
            if (!pf.isEmpty()) log.line(pf);
            return all && pf.isEmpty() ? null : Translated.of("server.ftp.why.notAll");
        } catch (IOException | RuntimeException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "[FtpServer] the users not put in force", e);
            // Who enters is still the list of before: the sites somebody had to go from leave the jail, which writes nothing.
            for (String site : ended) siteOut(site, log);
            return Translated.of("server.ftp.why.notAll");
        }
    }

    /**
     * A site about to be deleted: its folder out of the jail first, its connections closed. A folder still mounted there
     * could not be deleted, or would go on being read. True when nothing of it is in the jail.
     */
    public static synchronized boolean siteOut(String site, PhpJails.Log log) {
        String at = FtpJail.siteMount(site).toString();
        if (!mounts().contains(at)) return true;
        SiteUser.siteUserOf(site).ifPresent(u -> close(u.uid(), log));
        return unmount(at, log);
    }

    /** The names of a site's FTP users; none when the list cannot be read: only to say who goes with a site. */
    public static List<String> namesOf(String site) {
        try {
            return FtpUsers.read().users().stream().filter(u -> u.site().equals(site)).map(FtpUsers.User::name).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /**
     * A site being deleted, its user still there: its folder out of the jail, its FTP users removed. Empty when nothing of
     * it is left, otherwise what to tell who deletes it.
     */
    public static synchronized String forget(String site, PhpJails.Log log) {
        try {
            if (!Files.exists(FtpUsers.state)) return "";
            boolean out = siteOut(site, log);
            FtpUsers.Saved saved = FtpUsers.read();
            List<FtpUsers.User> left = saved.users().stream().filter(u -> !u.site().equals(site)).toList();
            if (left.size() < saved.users().size()) {
                FtpUsers.Saved now = saved.with(left);
                FtpUsers.save(now);
                log.line("its FTP users removed: " + (saved.users().size() - left.size()));
                out &= apply(now, List.of(), log) == null;
            }
            return out ? "" : I18n.tr("server.ftp.siteNotOut");
        } catch (IOException | RuntimeException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "[FtpServer] the FTP users of a deleted site not removed", e);
            return I18n.tr("server.ftp.siteNotOut");
        }
    }

    /**
     * At every start of the panel and once a day: the service as this version writes it, the programs in the jail as the
     * server's own (after an update of pkg or of FreeBSD they are older), the users' files, the sites' folders of now (one
     * replaced by hand, from a copy, is another folder with the same name).
     * Restarted only when something in the jail changed or it does not run.
     */
    public static void ensureAtBoot() { inOrder(line -> LOGGER.fine("[FtpServer] " + line)); }

    /** After an update of the packages: what the jail has of them is the new one, and the server runs with it. */
    public static void afterUpdate(PhpJails.Log log) { inOrder(log); }

    private static synchronized void inOrder(PhpJails.Log log) {
        try {
            State s = read();
            if (!s.on()) {
                if (jailRuns()) LOGGER.info("[FtpServer] " + (halted(log) ? "DONE: off, and what was still running of it stopped" : "off, but its jail does not stop"));
                return;
            }
            if (!pkgThere()) {
                LOGGER.info("[FtpServer] turned on, but its package is not installed: turn it on again from the FTP users page");
                return;
            }
            FtpUsers.Saved saved = FtpUsers.read();
            Map<String, FtpUsers.Owner> owners = owners();
            TreeSet<String> sites = sites(saved.users(), owners);
            String script = FtpJail.rcScript(RcService.javaPath(), RcService.jarPath());
            boolean again = !Files.isRegularFile(rcScript) || !Files.readString(rcScript).equals(script);
            if (again) AtomicReplace.text(rcScript, script, "rwxr-xr-x");
            if (!FtpJail.current(FtpJail.tree(), pemFile(), passive(s), JAIL_UID)) {
                rebuilt(s, sites, log);
                again = true;
            }
            again |= !signInCurrent();
            FtpUsers.save(saved);
            written(saved, owners, sites);
            if (again || !answers()) {
                started(log);
                LOGGER.info("[FtpServer] DONE: started again with the programs and the settings of now");
            } else {
                mounts(sites, log);
            }
            FtpGuard.ensure(log);
        } catch (Stopped e) {
            LOGGER.warning("[FtpServer] not in order: " + e.why.english());
            log.line("FTP: " + e.why.here());
        } catch (IOException | RuntimeException e) {
            LOGGER.log(java.util.logging.Level.WARNING, "[FtpServer] not in order", e);
            log.line("FTP: " + e.getClass().getSimpleName());
        }
    }

    // ---------- what it is made of ----------

    static boolean pkgThere() { return Files.isExecutable(Path.of(FtpJail.SERVER)); }

    private static PackagePlan.Result packages(PhpJails.Log log, String command) {
        Shell.Result r = Shell.runShell(Duration.ofMinutes(15), command);
        if (!r.outputTrim().isEmpty()) log.line(r.outputTrim());
        return new PackagePlan.Result(r.output(), r.exitCode());
    }

    static Path pemFile() { return FtpJail.conf.resolve("ftp.pem"); }

    /** The address passive transfers are told, null when pure-ftpd says the one it was reached at. */
    static String passive(State s) { return s.passive().isEmpty() ? null : s.passive(); }

    private static void folder(Path p, String mode, String group) throws IOException {
        Files.createDirectories(p);
        if (Files.isSymbolicLink(p)) throw new IOException(p + " is a link");
        PosixFileAttributeView v = Files.getFileAttributeView(p, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        var names = p.getFileSystem().getUserPrincipalLookupService();
        v.setOwner(names.lookupPrincipalByName("root"));
        v.setGroup(names.lookupPrincipalByGroupName(group));
        v.setPermissions(PosixFilePermissions.fromString(mode));
    }

    /** The key and the certificate, one file: the one there when it is still good for what is wanted, otherwise a new one. */
    private static String certificate(State wanted, PhpJails.Log log) throws IOException, Stopped {
        FtpCertificate.InUse now = FtpCertificate.inUse(pemFile());
        if (now != null && now.fits(wanted) && now.daysLeft() > RENEW_DAYS) {
            log.line("== the certificate: the one there, valid until " + now.notAfter());
            return Files.readString(pemFile());
        }
        log.line("== the certificate");
        if (wanted.certificate() == Certificate.OWN) return FtpCertificate.own(wanted.name(), wanted.passive(), log);
        SiteAcme.Obtained got = SiteAcme.obtainForNew(wanted.name(), List.of(wanted.name()), log::line);
        if (got.why() != null) throw new Stopped(got.why());
        FtpCertificate.orderDone(wanted.name());
        return FtpCertificate.together(got.keyPem(), got.leaf(), got.issuers());
    }

    /** The jail's files made whole beside the ones in use, then put in their place with the server stopped. */
    private static void rebuilt(State s, TreeSet<String> sites, PhpJails.Log log) throws IOException {
        log.line("== the jail's files: the server's programs of now, and nothing else");
        Files.createDirectories(FtpJail.base);
        Files.setPosixFilePermissions(FtpJail.base, PosixFilePermissions.fromString("rwx------"));
        Files.createDirectories(FtpJail.root());
        Path made = FtpJail.base.resolve("tree.new"), old = FtpJail.base.resolve("tree.old");
        removeTree(made);
        FtpJail.build(made, sites, Files.readString(pemFile()), passive(s), JAIL_UID);
        // On the disk before it takes the place of the one in use: with the power gone in the next seconds its files would be empty.
        Shell.run(Duration.ofMinutes(2), "/bin/sync");
        if (Files.isRegularFile(rcScript)) step(log, Duration.ofMinutes(2), "/usr/sbin/service", FtpJail.NAME, "onestop");
        removeTree(old);
        if (Files.exists(FtpJail.tree(), LinkOption.NOFOLLOW_LINKS)) Files.move(FtpJail.tree(), old, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        Files.move(made, FtpJail.tree(), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        for (Redrawn.File f : FtpJail.files(FtpJail.tree(), passive(s), JAIL_UID))
            try {
                Redrawn.made(f);
            } catch (Exception e) {
                throw new IOException(e.getMessage(), e);
            }
        removeTree(old);
    }

    /** A tree of the jail's files removed; never with something mounted below it, which would be the sites' own files. */
    private static void removeTree(Path tree) throws IOException {
        if (!Files.exists(tree, LinkOption.NOFOLLOW_LINKS)) return;
        for (String at : allMounts()) if (at.equals(tree.toString()) || at.startsWith(tree + "/")) throw new IOException(at + " is mounted: " + tree + " not removed");
        SiteMaking.removeTree(tree);
    }

    /** The files drawn from the users and the sites: who enters, the jail's mounts and its configuration. */
    private static Redrawn.File conf(String id, String name, String wanted) {
        Path f = FtpJail.conf.resolve(name);
        return new Redrawn.File(id, f, () -> wanted, Redrawn.plain(f));
    }

    /** For the page: nothing with the server off, its files go away with it. */
    static List<HandEdits.Place> places() throws IOException {
        State s = read();
        if (!s.on() || !Files.isDirectory(FtpJail.tree(), LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<HandEdits.Place> out = new ArrayList<>(FtpGuard.places());
        out.add(readAgain(conf("ftp-mounts", "fstab", FtpJail.fstab(sites(FtpUsers.read().users(), owners())))));
        out.add(readAgain(conf("ftp-jail", "jail.conf", FtpJail.jailConf())));
        for (Redrawn.File f : FtpJail.files(FtpJail.tree(), passive(s), JAIL_UID)) out.add(readAgain(f));
        return out;
    }

    /** The file as the page's button writes it: the server starts again with it. */
    private static HandEdits.Place readAgain(Redrawn.File f) {
        return Redrawn.place(new Redrawn.File(f.id(), f.where(), f.path(), f.now(), f.wanted(), text -> {
            if (!f.put().to(text)) return false;
            if (jailRuns()) started(line -> LOGGER.info("[FtpServer] " + line));
            return true;
        }, f.older()));
    }

    private static void written(FtpUsers.Saved saved, Map<String, FtpUsers.Owner> owners, TreeSet<String> sites) throws IOException {
        for (String site : sites) {
            Path at = FtpJail.tree().resolve(FtpJail.SITES.substring(1)).resolve(site);
            if (Files.isDirectory(at, LinkOption.NOFOLLOW_LINKS)) continue;
            Files.createDirectory(at);
            Files.setPosixFilePermissions(at, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        Redrawn.tend(conf("ftp-mounts", "fstab", FtpJail.fstab(sites)));
        Redrawn.tend(conf("ftp-jail", "jail.conf", FtpJail.jailConf()));
        AtomicReplace.textIfOther(signInFile(), FtpUsers.signInFile(saved, owners).toString(), "rw-r-----", FtpSignIn.USER);
    }

    // ---------- running ----------

    static boolean jailRuns() {
        return Shell.run(Duration.ofSeconds(10), "/usr/sbin/jls", "-j", FtpJail.NAME, "jid").success();
    }

    /**
     * Whether the program that says who enters runs from the panel and the Java of now: started from a file that an update
     * has replaced, it would read what is not there any more. The rc.d script writes what it started it from.
     */
    private static boolean signInCurrent() {
        try {
            Shell.Result r = Shell.run(Duration.ofSeconds(10), "/usr/bin/stat", "-L", "-f", "%i %z %m", RcService.jarPath(), RcService.javaPath());
            return r.success() && r.outputTrim().equals(Files.readString(FtpJail.run.resolve("sign-in.from")).trim());
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Whether it works now: the jail's server listening and the program that says who enters running. "421" is an answer
     * too: every place is taken, and starting it again would only cut off who is in.
     */
    static boolean answers() {
        if (!jailRuns() || !Shell.run(Duration.ofSeconds(20), "/usr/sbin/service", FtpJail.NAME, "onestatus").success()) return false;
        try (java.net.Socket c = new java.net.Socket()) {
            c.connect(new java.net.InetSocketAddress("127.0.0.1", FtpJail.PORT), 3000);
            c.setSoTimeout(10_000);
            byte[] b = c.getInputStream().readNBytes(4);
            String said = new String(b, java.nio.charset.StandardCharsets.US_ASCII);
            return said.startsWith("220") || said.startsWith("421");
        } catch (IOException e) {
            return false;
        }
    }

    private static void started(PhpJails.Log log) throws Stopped {
        log.line("== started");
        step(log, Duration.ofMinutes(2), "/usr/sbin/service", FtpJail.NAME, "onestop");
        step(log, Duration.ofMinutes(2), "/usr/sbin/service", FtpJail.NAME, "onestart");
        for (int i = 0; i < 20; i++) {
            if (answers()) return;
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw stopped("server.ftp.why.notStarted", Map.of("log", FtpJail.logs.resolve("jail/ftp.log").toString()));
    }

    static boolean step(PhpJails.Log log, Duration t, String... cmd) {
        log.line("$ " + String.join(" ", cmd));
        Shell.Result r = Shell.run(t, cmd);
        if (!r.outputTrim().isEmpty()) log.line(r.outputTrim());
        return r.success();
    }

    /** Every mount point of the server's. */
    private static List<String> allMounts() {
        List<String> out = new ArrayList<>();
        for (String l : Shell.run(Duration.ofSeconds(10), "/sbin/mount", "-p").output().split("\n")) {
            String[] f = l.trim().split("\\s+");
            if (f.length >= 3) out.add(f[1]);
        }
        return out;
    }

    /** The sites' folders mounted in the jail now. */
    private static List<String> mounts() {
        String below = FtpJail.siteMount("").toString() + "/";
        return allMounts().stream().filter(m -> m.startsWith(below)).toList();
    }

    /** A folder and where it is mounted: the same one, by its number on the disk (nullfs shows the folder's own). */
    private static boolean same(Path folder, Path mount) {
        try {
            return Files.getAttribute(folder, "unix:ino", LinkOption.NOFOLLOW_LINKS).equals(Files.getAttribute(mount, "unix:ino", LinkOption.NOFOLLOW_LINKS));
        } catch (IOException e) {
            return false;
        }
    }

    /** The sites that must be in the jail put in, the others taken out, the server going on. True when all is as wanted. */
    private static boolean mounts(TreeSet<String> sites, PhpJails.Log log) {
        if (!jailRuns()) return true;
        boolean ok = true;
        List<String> now = mounts();
        TreeSet<String> wanted = new TreeSet<>();
        for (String s : sites) wanted.add(FtpJail.siteMount(s).toString());
        for (String at : now) if (!wanted.contains(at)) ok &= unmount(at, log);
        for (String s : sites) {
            String at = FtpJail.siteMount(s).toString();
            boolean there = now.contains(at);
            // A public_html replaced by another folder of the same name: the jail still has the one of before.
            if (there && !same(FtpJail.siteFolder(s), Path.of(at))) {
                ok &= unmount(at, log);
                there = false;
            }
            if (!there) ok &= step(log, Duration.ofSeconds(30), "/sbin/mount", "-t", "nullfs", "-o", FtpJail.SITE_OPTIONS, FtpJail.siteFolder(s).toString(), at);
        }
        return ok;
    }

    private static boolean unmount(String at, PhpJails.Log log) {
        return step(log, Duration.ofSeconds(30), "/sbin/umount", at) || step(log, Duration.ofSeconds(30), "/sbin/umount", "-f", at);
    }

    /** The jail's processes that run as a site's user, "uid pid command" from ps -J. Pure. */
    static List<String> processesOf(String ps, int uid) {
        List<String> out = new ArrayList<>();
        for (String l : ps.split("\n")) {
            String[] x = l.trim().split("\\s+");
            if (x.length >= 3 && x[0].equals(String.valueOf(uid)) && x[1].matches("[0-9]{1,10}") && x[2].startsWith("pure-ftpd")) out.add(x[1]);
        }
        return out;
    }

    /** The connections of a site's FTP users closed, each by its number: whoever may still enter signs in again. */
    private static void close(int uid, PhpJails.Log log) {
        for (String pid : processesOf(processes(), uid)) step(log, Duration.ofSeconds(10), "/bin/kill", pid);
    }

    private static String processes() {
        Shell.Result r = Shell.run(Duration.ofSeconds(10), "/bin/ps", "-J", FtpJail.NAME, "-o", "uid=", "-o", "pid=", "-o", "comm=");
        return r.success() ? r.output() : "";
    }

    /**
     * Once more, a few seconds later: a sign-in that had its yes a moment before the change becomes the site's user a
     * moment after it, and the first look does not see it. Only among the processes that were {@code there} at the change:
     * who came later had its yes from the list of now.
     */
    private static void closeAgain(List<Integer> uids, java.util.Set<String> there) {
        if (uids.isEmpty()) return;
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(AGAIN);
            } catch (InterruptedException e) {
                return;
            }
            String now = processes();
            for (int uid : uids)
                for (String pid : processesOf(now, uid))
                    if (there.contains(pid)) step(l -> LOGGER.info("[FtpServer] a sign-in under way at the change closed: " + l), Duration.ofSeconds(10), "/bin/kill", pid);
        });
    }

    static final Duration AGAIN = Duration.ofSeconds(3);

    /** Whether a site's FTP user is connected now. */
    static boolean somebodyIn() {
        String now = processes();
        return owners().values().stream().anyMatch(o -> !processesOf(now, o.uid()).isEmpty());
    }

    /** Whether the certificate is to be asked for now: its time has come, and nobody would be cut off unless it cannot wait. Pure. */
    static boolean renewNow(FtpCertificate.InUse now, State s, java.util.function.BooleanSupplier somebodyIn) {
        if (now == null || !now.fits(s)) return true;
        return now.daysLeft() <= RENEW_DAYS && (now.daysLeft() <= LAST_DAYS || !somebodyIn.getAsBoolean());
    }

    /** False only in the tests: they never touch the kernel's table. */
    static boolean touchPf = true;

    /** pf's table of the clients replaced; "" when done or when pf has no such table (it is off, or somebody else's). */
    private static String reloadPfTable() {
        if (!touchPf || !Shell.run(Duration.ofSeconds(15), "/sbin/pfctl", "-t", FtpUsers.PF_TABLE, "-T", "show").success()) return "";
        Shell.Result r = Shell.run(Duration.ofSeconds(30), "/sbin/pfctl", "-t", FtpUsers.PF_TABLE, "-T", "replace", "-f", FtpUsers.tableFile.toString());
        return r.success() ? "" : "pf's table of the FTP clients NOT replaced: " + r.outputTrim();
    }

    // ---------- for the pages ----------

    /** What the FTP users page shows of it. */
    public static JSONObject status() {
        State s = read();
        JSONObject o = new JSONObject().put("on", s.on()).put("name", s.name()).put("certificate", s.certificate().name()).put("passive", s.passive())
                .put("port", FtpJail.PORT).put("dataFrom", FtpJail.DATA_FROM).put("dataTo", FtpJail.DATA_TO);
        FtpCertificate.InUse c = FtpCertificate.inUse(pemFile());
        if (c != null) o.put("notAfter", c.notAfter().toString()).put("daysLeft", c.daysLeft()).put("fingerprint", c.fingerprint());
        if (s.on()) o.put("answers", answers());
        else if (jailRuns()) o.put("stillRuns", true);
        try {
            FtpUsers.Saved saved = FtpUsers.read();
            o.put("users", saved.users().size()).put("usersOn", saved.users().stream().filter(FtpUsers.User::on).count())
                    .put("everyone", FtpUsers.openToEveryone(saved.users()));
        } catch (IOException e) {
            o.put("usersNotRead", true);
        }
        return o;
    }

    /** With the sites' certificates' round, once a day: everything in order, then the certificate. Never an error of its own. */
    static void everyDay() {
        inOrder(line -> LOGGER.info("[FtpServer] " + line));
        renewIfDue();
    }

    /** The certificate renewed when its time comes, and not while somebody is connected as long as it can wait. */
    private static void renewIfDue() {
        // The lock before the look: turned off in between, a renewal would turn it on again.
        synchronized (TURNING) {
            renewedIfDue();
        }
    }

    private static void renewedIfDue() {
        try {
            State s = read();
            if (!s.on() || !renewNow(FtpCertificate.inUse(pemFile()), s, FtpServer::somebodyIn)) return;
            Path file = JailJobLog.file("ftp-certificate-" + System.currentTimeMillis());
            Translated why = turnOn(s, line -> JailJobLog.toDisk(file, line));
            if (why == null) LOGGER.info("[FtpServer] DONE: its certificate renewed, " + Instant.now());
            else LOGGER.warning("[FtpServer] its certificate not renewed: " + why.english() + " (" + file + ")");
        } catch (Throwable e) {
            LOGGER.log(java.util.logging.Level.WARNING, "[FtpServer] its certificate not renewed", e);
        }
    }
}
