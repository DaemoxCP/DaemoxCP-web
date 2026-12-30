package org.daemoxcp.web.system;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.security.AuthStore;
import org.daemoxcp.web.security.PemTls;
import org.daemoxcp.web.security.PfPolicy;
import org.daemoxcp.web.util.FileText;
import org.daemoxcp.web.util.Shell;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The installation looked at from its beginning to its end, in the order of the README: the server, the panel's name and
 * certificate, Cloudflare, the port, the services, the sign-in, the start at boot. For everything that is not as it
 * should be it says what was found and what to do, in plain words. It changes nothing.
 *
 * <p>Asked for by the owner (23/12/2026): the installation must help to repair what went wrong, while it is being done
 * and afterwards. It runs from the terminal ({@code java -jar daemoxcp-web.jar --check}, and the menu), where it is
 * needed when the panel does not open, and from the Server page (install-check.js).
 *
 * <p>{@link #judge} is pure: the facts are read by {@link #read}, so that every mistake can be tested without making it.
 */
public final class InstallCheck {

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(InstallCheck.class.getName());

    /** The command's flag. */
    public static final String FLAG = "--check";

    /** The free space under which an installation is not started, and the one under which it is said. In MB. */
    static final long SPACE_NEEDED = 3 * 1024, SPACE_LOW = 6 * 1024;
    /** The memory under which it is said (nginx, PHP, MySQL and the panel's processes together). In MB. */
    static final long MEMORY_LOW = 1900;
    /** The oldest FreeBSD the panel is for (README, Requirements). */
    static final int MAJOR = 15, MINOR = 1;

    private InstallCheck() {}

    /** One thing looked at: what it is, how it is, what was found, what to do (empty when there is nothing to do). */
    public record Item(String id, OutsideCheck.State state, String title, String text, String fix) {
        public JSONObject json() {
            return new JSONObject().put("id", id).put("state", state.name().toLowerCase(Locale.ROOT)).put("title", title)
                    .put("text", text).put("fix", fix);
        }
    }

    /** What was read. A Boolean that is null was not known. */
    static final class Facts {
        String release = "", machine = "";
        boolean root = true;
        /** The base system installed as packages (pkgbase): freebsd-update, and the panel with it, does not update it. */
        boolean packagedBase;
        Boolean zfs = true, proc = true, procAtBoot = true, clock = true, dns = true;
        /** The ports it needs that somebody else's program holds: "443 (httpd)". */
        List<String> portsTaken = List.of();
        /** The links the panel does not write through (LinkKept). */
        List<String> links = List.of();
        /** In MB; below zero when not known. */
        long freeMb = -1, memoryMb = -1;
        /** The panel's folder, when only root can enter it; and what to say when it is not the jar's. */
        String folder = "", otherFolder = "";
        String host = "";
        /** The name its administrators open it with, when no passkey is for the one it has (PanelName); or "". */
        String nameInUse = "";
        int port = 2096;
        boolean certificate;
        List<String> certificateErrors = List.of();
        boolean selfSigned, onlyForTheProxy;
        Boolean throughCloudflare;
        /** The names of the sites on this server: the panel's must be none of them. */
        List<String> sites = List.of();
        /** Who listens on the panel's port: the user, or empty; and whether it is the panel. */
        String listener = "";
        boolean panelListens;
        OutsideCheck.Result outside;
        boolean pf;
        boolean onlyFromCloudflare, everyoneByChoice;
        /** pf's rules are somebody's own, which the panel leaves alone. */
        boolean pfYours;
        /** The file pf reads: /etc/pf.conf, unless rc.conf names another one. */
        String pfFile = "/etc/pf.conf";
        /** The server's firewall is ipfw, FreeBSD's other one: pf is not turned on beside it. */
        boolean ipfw;
        /** Why pf refuses /etc/pf.conf as it is now, or "": it would start without a rule with the server. */
        String pfRefused = "";
        /** Why pf refuses the administrator's own rules, which are then left out, or "". */
        String ownRulesRefused = "";
        boolean nginx, nginxRuns, php, phpRuns, mysql, mysqlRuns;
        /** Which PHP the sites run on: the jails' (as every installation makes it), the server's own, or both. */
        boolean phpInJails = true, phpOnServer, phpOnServerRuns;
        /** PHP is missing because its jail starts from patches this server does not have. */
        boolean patchesFirst;
        /** MySQL not installed (its installation did not finish) and one set aside: what to write to put it back; or empty. */
        String mysqlAside = "";
        Boolean guarded;
        /** fail2ban at work, in a pf.conf that is not the panel's and without its line: the panel refuses the banned ones itself. */
        boolean guardedByItself;
        /** The sites' FTP server turned on from the panel, and whether it lets somebody in. */
        boolean ftp, ftpAnswers;
        /** Running now, but not at the next start of the server: the name people know, what to write after sysrc. */
        Map<String, String> notAtBoot = new java.util.LinkedHashMap<>();
        /** Off, and not enabled either: "service x start" would do nothing. The item's id, what to write after sysrc. */
        Map<String, String> offAndNotEnabled = new java.util.HashMap<>();
        /** An administrator with a passkey; one with an email; whether the panel has a mail server to send the codes with. */
        boolean passkey, email, mailServer;
        boolean serviceWritten, serviceOn;
        String workPart = "";
    }

    // ===================== The judgement =====================

    /** Everything looked at, in the order of the installation. Pure (the texts are in the language of the thread). */
    static List<Item> judge(Facts f) {
        List<Item> out = new ArrayList<>();
        server(f, out);
        name(f, out);
        certificate(f, out);
        reached(f, out);
        services(f, out);
        access(f, out);
        return out;
    }

    private static void server(Facts f, List<Item> out) {
        if (!f.root) out.add(wrong("root", Map.of()));
        Map<String, String> system = Map.of("release", f.release.isEmpty() ? "?" : f.release, "machine", f.machine.isEmpty() ? "?" : f.machine,
                "needed", MAJOR + "." + MINOR);
        Boolean good = supported(f.release);
        out.add(good == null ? unknown("system", system) : good ? ok("system", system) : wrong("system", system));
        if (f.packagedBase) out.add(look("packagedBase", Map.of()));
        if (f.zfs != null && !f.zfs) out.add(wrong("zfs", Map.of()));
        if (!f.folder.isEmpty()) out.add(wrong("folder", Map.of("folder", f.folder)));
        else if (!f.otherFolder.isEmpty())
            out.add(new Item("folderOther", OutsideCheck.State.LOOK, I18n.tr("server.installCheck.folder"), f.otherFolder, ""));
        if (f.proc != null && !f.proc) out.add(wrong("proc", Map.of()));
        else if (f.procAtBoot != null && !f.procAtBoot) out.add(look("procAtBoot", Map.of()));
        if (f.clock != null && !f.clock) out.add(look("clock", Map.of()));
        if (f.dns != null && !f.dns) out.add(wrong("dns", Map.of()));
        if (!f.links.isEmpty()) out.add(wrong("link", Map.of("list", String.join(", ", f.links))));
        if (!f.portsTaken.isEmpty()) out.add(wrong("portsTaken", Map.of("list", String.join(", ", f.portsTaken))));
        if (f.freeMb >= 0) {
            Map<String, String> v = Map.of("free", gigabytes(f.freeMb), "needed", gigabytes(SPACE_NEEDED));
            out.add(f.freeMb < SPACE_NEEDED ? wrong("space", v) : f.freeMb < SPACE_LOW ? look("space", v) : ok("space", v));
        }
        if (f.memoryMb >= 0 && f.memoryMb < MEMORY_LOW) out.add(look("memory", Map.of("memory", gigabytes(f.memoryMb))));
    }

    private static void name(Facts f, List<Item> out) {
        Map<String, String> v = Map.of("name", f.host.isEmpty() ? "-" : f.host);
        if (!PemTls.dnsName(f.host)) out.add(wrong("name", v));
        else if (f.sites.contains(f.host.toLowerCase(Locale.ROOT))) out.add(wrong("nameOfASite", v));
        else if (!f.nameInUse.isEmpty()) out.add(look("nameInUse", Map.of("name", f.host, "other", f.nameInUse)));
        else out.add(ok("name", v));
    }

    /** A certificate is made for a name: without one, what to do is the name first. */
    private static Item named(Facts f, Item i) {
        return PemTls.dnsName(f.host) ? i : new Item(i.id(), i.state(), i.title(), i.text(), I18n.tr("server.installCheck.certificate.nameFirst"));
    }

    private static void certificate(Facts f, List<Item> out) {
        Map<String, String> v = Map.of("name", f.host.isEmpty() ? "-" : f.host);
        if (!f.certificate) out.add(named(f, look("certificateNone", v)));
        else if (!f.certificateErrors.isEmpty())
            out.add(new Item("certificate", OutsideCheck.State.WRONG, I18n.tr("server.installCheck.certificate"),
                    String.join(" ", f.certificateErrors), I18n.tr("server.installCheck.certificate.fix", v)));
        else if (f.selfSigned) out.add(named(f, look("certificateOwn", v)));
        else out.add(f.onlyForTheProxy && Boolean.FALSE.equals(f.throughCloudflare) ? look("certificateProxy", v) : ok("certificate", v));
    }

    /** The port on the server, then the panel as a stranger finds it, then pf. */
    private static void reached(Facts f, List<Item> out) {
        Map<String, String> v = Map.of("port", String.valueOf(f.port), "who", f.listener, "service", Product.ID, "log", RcService.LOG, "file", f.pfFile);
        if (f.panelListens) out.add(ok("port", v));
        else if (f.listener.isEmpty()) out.add(look("portOff", v));
        else out.add(wrong("portTaken", v));
        // Asked only when there is something to answer: with the panel off, Cloudflare's error would say the same thing twice.
        if (f.outside != null)
            out.add(new Item("outside", f.outside.state(), I18n.tr("server.installCheck.outside"), f.outside.text(), f.outside.fix()));
        if (!f.pfRefused.isEmpty()) out.add(wrong("pfRefused", Map.of("why", f.pfRefused)));
        if (!f.ownRulesRefused.isEmpty()) out.add(look("pfOwnRules", Map.of("why", f.ownRulesRefused, "service", Product.ID)));
        if (!f.pf) out.add(look(f.ipfw ? "ipfw" : "pfOff", v));
        else if (f.pfYours) out.add(look("pfYours", v));
        else if (f.onlyFromCloudflare) out.add(ok("pf", v));
        else if (f.everyoneByChoice) out.add(look("pfEveryone", v));
        // Without the proxy the rule does not apply: "outside" (or the name) has said it already.
        // With the panel off nothing answers there, and "port" has said how to start it: the start closes the port.
        else if (f.panelListens && Boolean.TRUE.equals(f.throughCloudflare)) out.add(look("pfNotYet", v));
    }

    private static void services(Facts f, List<Item> out) {
        out.add(service(f, "nginx", f.nginx, f.nginxRuns));
        if (f.nginx && !f.php && f.patchesFirst) out.add(look("phpPatches", Map.of()));
        else if (f.nginx && (f.phpInJails || !f.php)) out.add(service(f, "php", f.php, f.phpRuns));
        if (f.nginx && f.php && f.phpOnServer) out.add(service(f, "phpOnServer", true, f.phpOnServerRuns));
        if (!f.mysql && !f.mysqlAside.isEmpty()) out.add(look("mysqlAside", Map.of("command", f.mysqlAside)));
        else out.add(service(f, "mysql", f.mysql, f.mysqlRuns));
        if (f.nginx && f.guarded != null) out.add(f.guarded ? ok("fail2ban", Map.of()) : f.guardedByItself ? ok("fail2banOwnPf", Map.of()) : look("fail2ban", Map.of()));
        // Off is how it is until somebody wants it: nothing to say.
        if (f.ftp) out.add(service(f, "ftp", true, f.ftpAnswers));
    }

    private static Item service(Facts f, String id, boolean installed, boolean runs) {
        if (!installed) return look(id + "None", Map.of());
        return runs ? ok(id, Map.of()) : wrong(id, Map.of("enable", AtBoot.first(f.offAndNotEnabled.get(id))));
    }

    private static void access(Facts f, List<Item> out) {
        Map<String, String> v = Map.of("service", Product.ID);
        out.add(f.passkey ? ok("signIn", v) : !f.email ? look("signInNone", v) : f.mailServer ? look("signInEmail", v) : look("signInCode", v));
        out.add(!f.serviceWritten ? look("bootNone", v) : f.serviceOn ? ok("boot", v) : look("bootOff", v));
        if (!f.notAtBoot.isEmpty()) out.add(look("bootOthers", Map.of("names", String.join(", ", f.notAtBoot.keySet()), "values", String.join(" ", f.notAtBoot.values()))));
        if (!f.workPart.isEmpty()) out.add(wrong("workPart", Map.of("reason", f.workPart)));
    }

    /** FreeBSD 15.1 or later: true, false, or null when the release is not read. Pure. */
    static Boolean supported(String release) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d{1,3})\\.(\\d{1,3})-.*").matcher(release == null ? "" : release);
        if (!m.matches()) return null;
        int major = Integer.parseInt(m.group(1)), minor = Integer.parseInt(m.group(2));
        return major > MAJOR || major == MAJOR && minor >= MINOR;
    }

    /** One decimal below ten, none above, in the language's own digits. Pure. */
    static String gigabytes(long mb) {
        double gb = mb / 1024.0;
        return String.format(Locale.forLanguageTag(I18n.current()), gb < 10 ? "%.1f GB" : "%.0f GB", gb);
    }

    private static Item ok(String id, Map<String, String> v) { return item(id, OutsideCheck.State.OK, v); }
    private static Item look(String id, Map<String, String> v) { return item(id, OutsideCheck.State.LOOK, v); }
    private static Item wrong(String id, Map<String, String> v) { return item(id, OutsideCheck.State.WRONG, v); }
    private static Item unknown(String id, Map<String, String> v) { return item(id, OutsideCheck.State.UNKNOWN, v); }

    /** What the same thing is called in each of its cases: its title is one. */
    private static final Map<String, String> TITLES = Map.ofEntries(Map.entry("nameOfASite", "name"), Map.entry("nameInUse", "name"),
            Map.entry("certificateNone", "certificate"), Map.entry("certificateOwn", "certificate"), Map.entry("certificateProxy", "certificate"),
            Map.entry("portOff", "port"), Map.entry("portTaken", "port"), Map.entry("procAtBoot", "proc"),
            Map.entry("pfOff", "pf"), Map.entry("ipfw", "pf"), Map.entry("pfRefused", "pf"), Map.entry("pfOwnRules", "pf"), Map.entry("pfYours", "pf"), Map.entry("pfEveryone", "pf"), Map.entry("pfNotYet", "pf"),
            Map.entry("nginxNone", "nginx"), Map.entry("phpNone", "php"), Map.entry("phpPatches", "php"), Map.entry("phpOnServer", "php"), Map.entry("mysqlNone", "mysql"), Map.entry("mysqlAside", "mysql"),
            Map.entry("signInEmail", "signIn"), Map.entry("signInCode", "signIn"), Map.entry("fail2banOwnPf", "fail2ban"), Map.entry("signInNone", "signIn"),
            Map.entry("bootNone", "boot"), Map.entry("bootOff", "boot"), Map.entry("bootOthers", "boot"));

    /** The texts: the title "server.installCheck.<title>", then "<id>.ok", or "<id>.text" and "<id>.fix". */
    private static Item item(String id, OutsideCheck.State state, Map<String, String> v) {
        String k = "server.installCheck." + id;
        boolean good = state == OutsideCheck.State.OK;
        return new Item(id, state, I18n.tr("server.installCheck." + TITLES.getOrDefault(id, id)),
                I18n.tr(k + (good ? ".ok" : ".text"), v), good ? "" : I18n.tr(k + ".fix", v));
    }

    // ===================== Before an installation =====================

    /**
     * What stops an installation from the menu before it touches anything, one line each; empty when it can start. Until
     * 23/12/2026 without network or space it stopped halfway, with pkg's own words.
     */
    public static List<String> beforeInstalling(boolean jail) {
        Facts f = new Facts();
        readServer(f);
        return stops(f, jail);
    }

    /** FreeBSD has patches this server does not: PHP's jail, which starts from them, may not be made. Not known counts as no. */
    public static boolean behindPatches() {
        String host = run(10, "/bin/freebsd-version", "-u").outputTrim();
        return PhpJails.serverBehind() || PhpJails.newerThanHost(host, PatchLook.newest(host));
    }

    /** After an installation from the menu: what of the server's services is not as it must be, a line each. */
    public static List<String> afterInstalling() {
        Facts f = new Facts();
        readPanel(f);
        readServices(f);
        List<Item> items = new ArrayList<>();
        services(f, items);
        List<String> out = new ArrayList<>();
        for (Item i : items)
            if (i.state() == OutsideCheck.State.WRONG || i.state() == OutsideCheck.State.LOOK && !i.id().equals("mysqlNone")) out.add(i.text() + " " + i.fix());
        return out;
    }

    /** The items of the server that stop an installation: what was found, and what to do. Pure. */
    static List<String> stops(Facts f, boolean jail) {
        List<Item> server = new ArrayList<>();
        server(f, server);
        List<String> out = new ArrayList<>();
        for (Item i : server) {
            // ZFS is needed by PHP's jail only.
            if (i.state() != OutsideCheck.State.WRONG || i.id().equals("zfs") && !jail) continue;
            out.add(i.text() + " " + i.fix());
        }
        return out;
    }

    // ===================== The facts =====================

    static Facts read() {
        Facts f = new Facts();
        readServer(f);
        readPanel(f);
        readServices(f);
        return f;
    }

    private static Shell.Result run(int seconds, String... cmd) {
        return Shell.run(Duration.ofSeconds(seconds), cmd);
    }

    private static void readServer(Facts f) {
        f.root = "root".equals(System.getProperty("user.name"));
        f.release = run(10, "/bin/freebsd-version", "-u").outputTrim();
        f.machine = run(10, "/usr/bin/uname", "-p").outputTrim();
        f.packagedBase = packagedBase();
        f.zfs = run(15, "/sbin/zfs", "list", "-H", "-o", "name", "/").success();
        // The web part and the work part run with users of their own: any user must be able to enter the folder (README, step 2).
        String jar = PanelSeparation.jarPath();
        if (f.root && jar != null) {
            List<String> enter = new ArrayList<>(RunAs.prefix("nobody", "nobody", "nobody"));
            enter.addAll(List.of("/bin/test", "-x", String.valueOf(Path.of(jar).getParent())));
            if (!run(15, enter.toArray(new String[0])).success()) f.folder = String.valueOf(Path.of(jar).getParent());
        }
        f.otherFolder = RcService.folderWarning();
        Shell.Result mounts = run(10, "/sbin/mount", "-p");
        if (mounts.success()) f.proc = mounts.output().lines().anyMatch(l -> l.matches("\\S+\\s+/proc\\s.*"));
        try {
            f.procAtBoot = FileText.read(Path.of("/etc/fstab")).lines().anyMatch(l -> l.matches("\\s*[^#\\s]\\S*\\s+/proc\\s.*"));
        } catch (Exception e) {
            f.procAtBoot = null;
        }
        f.clock = run(15, "/usr/sbin/service", "ntpd", "onestatus").success();
        f.dns = resolves("pkg.freebsd.org") || resolves("www.freebsd.org");
        f.links = org.daemoxcp.web.util.LinkKept.refused();
        f.portsTaken = InTheWay.ports(List.of(new InTheWay.Need(java.util.Set.of(443), java.util.Set.of("nginx"))));
        try {
            f.freeMb = Files.getFileStore(Path.of("/")).getUsableSpace() >> 20;
        } catch (Exception e) {
            f.freeMb = -1;
        }
        try {
            f.memoryMb = Long.parseLong(run(10, "/sbin/sysctl", "-n", "hw.physmem").outputTrim()) >> 20;
        } catch (NumberFormatException e) {
            f.memoryMb = -1;
        }
    }

    /** What to say before an installation starts on a base system made of packages; null on the others. */
    public static String packagedBaseWarning() {
        return packagedBase() ? I18n.tr("server.installCheck.packagedBase.text") + "\n\n" + I18n.tr("server.installCheck.packagedBase.fix") : null;
    }

    /** The base system installed as packages: what FreeBSD 15.2's installer calls "Packages" (25/12/2026). */
    static boolean packagedBase() {
        // Without a package installed yet there is no pkg either: /usr/sbin/pkg would ask to install itself.
        if (!Files.isExecutable(Path.of("/usr/local/sbin/pkg"))) return false;
        Shell.Result r = run(60, "/usr/local/sbin/pkg", "query", "%n");
        return r.success() && r.output().lines().anyMatch(l -> l.startsWith("FreeBSD-"));
    }

    private static boolean resolves(String name) {
        try {
            return java.net.InetAddress.getAllByName(name).length > 0;
        } catch (java.net.UnknownHostException e) {
            return false;
        }
    }

    private static void readPanel(Facts f) {
        String certificate = "", chain = "";
        try (ResultSet r = Main.dbManager.get_data_config()) {
            if (r.next()) {
                f.host = text(r.getString("panel_ip"));
                certificate = text(r.getString("panel_ssl_cert"));
                chain = text(r.getString("panel_ssl_origin_cert"));
                f.nginx = r.getInt("nginx_installed") == 1;
                f.php = r.getInt("php_installed") == 1;
                f.mysql = r.getInt("mysql_installed") == 1;
                f.port = Integer.parseInt(text(r.getString("panel_port")));
            }
        } catch (Exception e) {
            LOGGER.log(java.util.logging.Level.WARNING, "The panel's configuration could not be read", e);
        }
        f.nameInUse = PanelName.usedInstead(f.host, org.daemoxcp.web.security.AuthStore.passkeyNames());
        String key = text(Main.dbManager.panelTlsKey());
        f.certificate = !certificate.isEmpty() && !key.isEmpty();
        if (f.certificate) {
            PemTls.Check c = PemTls.check(f.host, certificate, key, chain, Instant.now());
            f.certificateErrors = c.errors();
            PemTls.Issuer by = PemTls.issuer(certificate);
            f.selfSigned = by == PemTls.Issuer.ITSELF;
            f.onlyForTheProxy = by == PemTls.Issuer.CLOUDFLARE_PROXY;
        }
        List<String> sites = VirtualHost.inventoryRead();
        if (sites != null) f.sites = sites;
        if (PemTls.dnsName(f.host)) f.throughCloudflare = ZoneDns.throughCloudflare(f.host);
        String who = PanelSeparation.listener(f.port);
        f.listener = who == null ? "" : who;
        // The panel: its web part's user, or root when the menu runs it as one process (then a TLS server answers).
        f.panelListens = who != null && (who.equals(PanelSeparation.USER) || who.equals("root")) && PanelSeparation.answers(f.port);
        f.pf = PfPolicy.pfRunning();
        f.pfYours = PfPolicy.whose() == PfPolicy.Whose.OTHERS;
        f.ipfw = InTheWay.ipfw();
        f.pfFile = InTheWay.rulesFile();
        f.pfRefused = PfPolicy.refusedNow();
        f.ownRulesRefused = f.pfYours ? "" : PfPolicy.ownRulesRefused();
        JSONObject port = PfPolicy.panelPortStatus();
        f.onlyFromCloudflare = port.optBoolean("cloudflareOnly");
        f.everyoneByChoice = PfPolicy.FROM_EVERYONE.equals(port.optString("from"));
        if (f.panelListens || !PemTls.dnsName(f.host) || !Boolean.TRUE.equals(f.throughCloudflare)) f.outside = outside(f);
        for (AuthStore.Admin a : AuthStore.admins()) {
            if (a.hasEmail()) f.email = true;
            if (!AuthStore.passkeysOf(a.id()).isEmpty()) f.passkey = true;
        }
        f.mailServer = !org.daemoxcp.web.webserver.WebConfig.smtp().host.isEmpty();
        JSONObject service = RcService.status();
        f.serviceWritten = service.optBoolean("exists");
        f.serviceOn = service.optBoolean("on");
        String work = WorkPart.menuReason();
        f.workPart = work == null ? "" : work;
    }

    /** A name that is missing is said once, by the name's own item. */
    private static OutsideCheck.Result outside(Facts f) {
        return PemTls.dnsName(f.host) ? OutsideCheck.check(f.host, f.port) : null;
    }

    private static void readServices(Facts f) {
        if (f.nginx) f.nginxRuns = run(20, "/usr/sbin/service", "nginx", "onestatus").success();
        if (f.php) {
            List<String> versions = PhpJails.present();
            f.phpOnServer = phpOnServer(!PhpJails.hostVersion().isEmpty(), SitesToJails.moved(), versions.isEmpty(), SitesToJails.onHost());
            f.phpInJails = !versions.isEmpty() || !f.phpOnServer;
            if (f.phpOnServer) f.phpOnServerRuns = run(20, "/usr/sbin/service", "php_fpm", "onestatus").success();
            f.phpRuns = !versions.isEmpty() && versions.stream().allMatch(v -> PhpJails.running(v) && !PhpJails.withoutPhp(v));
        } else f.patchesFirst = f.nginx && PhpJails.serverBehind();
        if (f.mysql) f.mysqlRuns = run(20, "/usr/sbin/service", "mysql-server", "onestatus").success();
        else try {
            List<MysqlReinstall.Aside> aside = MysqlReinstall.available().stream().filter(a -> !a.databases().isEmpty()).toList();
            if (!aside.isEmpty()) f.mysqlAside = MysqlReinstall.command(aside.get(0).suffix());
        } catch (java.io.IOException e) {
            LOGGER.fine("[InstallCheck] the MySQL set aside not looked at: " + e.getMessage());
        }
        if (f.nginx) {
            JSONObject guard = Fail2ban.status();
            f.guarded = guard.optBoolean("success") ? guard.optBoolean("protected") : null;
            f.guardedByItself = guard.optBoolean("signInGuarded") && PfPolicy.whose() == PfPolicy.Whose.OTHERS;
        }
        f.ftp = FtpServer.on();
        if (f.ftp) f.ftpAnswers = FtpServer.answers();
        if (f.ftp) atBoot(f, "ftp", "FTP", f.ftpAnswers, AtBoot.missing(FtpJail.NAME));
        if (f.nginx) atBoot(f, "nginx", "nginx", f.nginxRuns, AtBoot.missing("nginx"));
        if (f.php && f.phpInJails) atBoot(f, "php", "PHP", f.phpRuns, PhpJails.missingAtBoot());
        if (f.php && f.phpOnServer) atBoot(f, "phpOnServer", "PHP-FPM", f.phpOnServerRuns, AtBoot.missing("php_fpm"));
        if (f.mysql) atBoot(f, "mysql", "MySQL", f.mysqlRuns, AtBoot.missing("mysql-server"));
        if (f.pf) atBoot(f, "pf", "pf", true, AtBoot.missing("pf"));
        if (Boolean.TRUE.equals(f.guarded) || f.guardedByItself) atBoot(f, "fail2ban", "fail2ban", true, AtBoot.missing("fail2ban"));
    }

    /**
     * Whether the sites run on the server's own PHP: a server that comes from FreeBSD Web Panel, until its sites are moved
     * into the jails. Until 24/12/2026 the check knew the jails only, and said of such a server, with every site
     * answering, that PHP was not running. {@code sitesOnIt} is null when the sites' folder could not be read: then it is
     * looked at, never taken for "none". Pure.
     */
    static boolean phpOnServer(boolean installed, boolean moved, boolean noJails, List<String> sitesOnIt) {
        return installed && !moved && (noJails || sitesOnIt == null || !sitesOnIt.isEmpty());
    }

    private static void atBoot(Facts f, String id, String name, boolean runs, String missing) {
        if (missing == null || missing.isEmpty()) return;
        if (runs) f.notAtBoot.put(name, missing);
        else f.offAndNotEnabled.put(id, missing);
    }

    private static String text(String s) {
        return s == null ? "" : s.trim();
    }

    // ===================== The answers =====================

    /** For the Server page. */
    public static JSONObject report() {
        List<Item> items = judge(read());
        JSONArray a = new JSONArray();
        for (Item i : items) a.put(i.json());
        return new JSONObject().put("success", true).put("items", a).put("wrong", count(items, OutsideCheck.State.WRONG))
                .put("look", count(items, OutsideCheck.State.LOOK)).put("summary", summary(items));
    }

    static int count(List<Item> items, OutsideCheck.State state) {
        return (int) items.stream().filter(i -> i.state() == state).count();
    }

    /** For the terminal menu's page. */
    public static List<Item> all() { return judge(read()); }

    /** One sentence for all of it. Pure. */
    public static String summary(List<Item> items) {
        int wrong = count(items, OutsideCheck.State.WRONG), look = count(items, OutsideCheck.State.LOOK);
        if (wrong == 0 && look == 0) return I18n.tr("server.installCheck.allGood");
        if (wrong == 0) return I18n.trn("server.installCheck.toLook", look, Map.of("n", String.valueOf(look)));
        return I18n.trn("server.installCheck.toFix", wrong, Map.of("n", String.valueOf(wrong)));
    }

    /** The terminal's text: one line for each thing, and under what is not right what to do. Pure. */
    static String print(List<Item> items, int width) {
        StringBuilder b = new StringBuilder();
        int marks = 0;
        for (OutsideCheck.State s : OutsideCheck.State.values()) marks = Math.max(marks, mark(s).length());
        String gap = " ".repeat(marks + 5);
        for (Item i : items) {
            String m = mark(i.state());
            b.append(" [").append(m).append(' ').append(" ".repeat(marks - m.length())).append("] ");
            b.append(indented(i.title() + ": " + i.text(), gap, width)).append('\n');
            if (!i.fix().isEmpty()) b.append(gap).append(indented("-> " + i.fix(), gap + "   ", width)).append('\n');
        }
        return b.append('\n').append(' ').append(summary(items)).append('\n').toString();
    }

    private static String mark(OutsideCheck.State s) {
        return I18n.tr("server.installCheck.state." + s.name().toLowerCase(Locale.ROOT));
    }

    /** The text wrapped to the width, every line after the first with the margin in front. */
    private static String indented(String text, String margin, int width) {
        return org.daemoxcp.web.gui.Welcome.wrap(text, Math.max(30, width - margin.length())).replace("\n", "\n" + margin);
    }

    /** The command: everything printed; 0 when nothing is wrong, 1 when something is. */
    public static int console(java.io.PrintStream out, int width) {
        out.println(I18n.tr("console.check.reading"));
        List<Item> items = judge(read());
        out.println();
        out.print(print(items, width));
        out.flush();
        return count(items, OutsideCheck.State.WRONG) == 0 ? 0 : 1;
    }
}
