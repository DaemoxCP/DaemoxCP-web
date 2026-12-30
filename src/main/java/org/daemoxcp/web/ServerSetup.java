package org.daemoxcp.web;

import org.daemoxcp.web.handlers.system.SystemApi;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.scripts.WholePackages;
import org.daemoxcp.web.system.Fail2ban;
import org.daemoxcp.web.system.HandPlaces;
import org.daemoxcp.web.system.InstallCheck;
import org.daemoxcp.web.system.KafkaAuth;
import org.daemoxcp.web.system.MysqlReinstall;
import org.daemoxcp.web.system.MysqlTlsConf;
import org.daemoxcp.web.system.PackageOrder;
import org.daemoxcp.web.system.PackagePlan;
import org.daemoxcp.web.system.PackageQueue;
import org.daemoxcp.web.system.PhpIsolation;
import org.daemoxcp.web.system.PhpJails;
import org.daemoxcp.web.system.RcService;
import org.daemoxcp.web.system.ServiceLogs;
import org.daemoxcp.web.system.SetupState;
import org.daemoxcp.web.system.SitePhp;
import org.daemoxcp.web.system.SitesToJails;
import org.daemoxcp.web.security.PanelSecrets;
import org.daemoxcp.web.util.LastLine;
import org.daemoxcp.web.util.Shell;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * What the terminal menu installs on the server, all in one step (28/12/2026): FreeBSD's patches looked at, nginx, PHP in
 * its jail, MySQL, fail2ban, and the whole looked at in the end; Kafka and Debezium apart, for who wants them. Until then
 * they were three entries of the menu, each to be found, asked for and waited for.
 *
 * <p>The installation is a process of its own, started with daemon(8), as DaemoxCP Mail's: a connection that drops, or the
 * menu closed, do not stop it. Its lines go to {@link #LOG}, how far it is to {@link SetupState}; the menu reads both. The
 * first part that does not work stops it, with the reason; tried again, it goes on from there.
 */
final class ServerSetup {

    /** Main --install part part ...: the job. Not for a person: the menu starts it. */
    static final String FLAG = "--install";
    static final Path FOLDER = Path.of("/var/log/daemoxcp-web");
    static final Path LOG = FOLDER.resolve("install.log");
    /** Past this size the log becomes install.log.1, the one before it gone. */
    private static final long LOG_LIMIT = 2 * 1024 * 1024;

    static final String BASE = "base", LOOK = "look", NGINX = "nginx", PHP = "php", MYSQL = "mysql", MYSQL_AGAIN = "mysqlAgain", FAIL2BAN = "fail2ban",
            KAFKA = "kafka", CHECK = "check";
    /** How many minutes a part usually takes, for who waits; the ones that take a minute or less are not here. */
    static final Map<String, Integer> MINUTES = Map.of(PHP, 7, MYSQL_AGAIN, 2, KAFKA, 5);

    private ServerSetup() {}

    // ===================== From the menu =====================

    /** The parts started as a process of its own; null when it is at work, otherwise why it did not start. */
    static String start(List<String> parts) {
        try {
            if (SetupState.running()) return null;
            Files.createDirectories(FOLDER);
            Files.setPosixFilePermissions(FOLDER, PosixFilePermissions.fromString("rwxr-xr-x"));
            if (Files.exists(LOG) && Files.size(LOG) > LOG_LIMIT)
                Files.move(LOG, FOLDER.resolve("install.log.1"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            if (!Files.exists(LOG)) Files.createFile(LOG, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            SetupState.begin(parts);
            // A process of the panel: its own files private, however the menu's children are started (Shell.CHILD_UMASK).
            List<String> cmd = new ArrayList<>(List.of("/bin/sh", "-c", "umask 077; exec \"$@\"", "sh", "/usr/sbin/daemon", "-f", "-o", LOG.toString(), "-t", "daemoxcp-web-install",
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-jar", RcService.jarPath(), FLAG));
            cmd.addAll(parts);
            cmd.addAll(List.of("--lang", I18n.current()));
            Shell.Result r = Shell.run(Duration.ofSeconds(60), cmd.toArray(new String[0]));
            if (!r.success()) return "daemon(8): " + r.outputTrim();
            // At work once it holds the lock. A part it has already ended counts too.
            for (int i = 0; i < 300; i++) {
                if (SetupState.takenUp()) return null;
                Thread.sleep(100);
            }
            return I18n.tr("console.setup.notStarted", Map.of("log", LOG));
        } catch (IOException e) {
            return String.valueOf(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return String.valueOf(e);
        }
    }

    /** Where the installation's scripts are; the tests have their own. */
    static Path scripts = Path.of("install_scripts");

    // ===================== The job =====================

    /** Main --install nginx php ...: the exit of the process. */
    static int job(String[] args) {
        ConsoleCommands.openDatabase();
        ConsoleCommands.chooseConsoleLanguage(args);
        // What each part installs is protected at its end, whichever part it starts from.
        PackageOrder.lockRule = SystemApi::protectInstalled;
        List<String> known = List.of(BASE, LOOK, NGINX, PHP, MYSQL, MYSQL_AGAIN, FAIL2BAN, KAFKA, CHECK);
        try {
            if (!SetupState.take()) {
                System.err.println(I18n.tr("console.setup.already"));
                return 75;
            }
            SetupState.Run r = SetupState.read();
            if (r == null || r.parts().isEmpty() || !r.parts().stream().allMatch(p -> known.contains(p.id()))) return 64;
            System.out.println("\n=== " + now() + " " + String.join(", ", r.left()) + " ===");
            boolean ok = SetupState.go(r, ServerSetup::part);
            System.out.println("=== " + (ok ? "DONE" : "NOT FINISHED") + " " + now() + " ===");
            return ok ? 0 : 1;
        } catch (IOException e) {
            System.err.println(e);
            return 2;
        }
    }

    /** The time of the log's headings: UTC, as in the panel's other logs. */
    private static java.time.Instant now() { return java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS); }

    /** One part: null when it is done, otherwise what happened and what to do. */
    private static String[] part(String id) {
        System.out.println("\n--- " + id + " " + now() + " ---");
        String did = org.daemoxcp.web.system.PackageJobWatch.putInOrder(() -> SystemApi.restoreLocksAfterCrash(false));
        if (!did.isEmpty()) System.out.println("A job cut halfway, put in order: " + did.strip());
        String[] not = switch (id) {
            case BASE -> base();
            case LOOK -> look();
            case NGINX -> onTurn(id, () -> withPackages(List.of("nginx", "sqlite3", "zip"), ServerSetup::nginx));
            case PHP -> onTurn(id, ServerSetup::php);
            case MYSQL -> onTurn(id, () -> withPackages(mysqlPackages(PackagePlan.installed().keySet()), () -> mysql(false)));
            case MYSQL_AGAIN -> onTurn(id, () -> withPackages(mysqlPackages(PackagePlan.installed().keySet()), () -> mysql(true)));
            case FAIL2BAN -> fail2ban();
            case KAFKA -> onTurn(id, () -> withPackages(List.of("kafka", "librdkafka"), ServerSetup::kafka));
            default -> check();
        };
        if (not != null) System.out.println("NOT DONE: " + not[0] + "\n" + not[1]);
        // Done once it is on the disk: with the power gone in the next seconds, nobody would do it again.
        else Shell.run(Duration.ofMinutes(2), "/bin/sync");
        return not;
    }

    private static String[] not(String why, String fix) { return new String[]{why, fix}; }

    private static String again() { return I18n.tr("console.setup.fix.again", Map.of("log", LOG)); }

    /**
     * A part that changes the packages, with the turn of the packages (PackageQueue): the running panel may be looking for
     * updates, which lasts a minute, or installing them.
     */
    private static String[] onTurn(String id, Supplier<String[]> work) {
        String busy = null;
        for (int i = 0; i < 60; i++) {
            busy = PackageQueue.takeForLocks("setup-" + id, I18n.tr("console.setup.turn"));
            if (busy == null) break;
            System.out.println(busy);
            try {
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (busy != null) return not(busy, I18n.tr("console.setup.fix.busy"));
        try {
            return work.get();
        } finally {
            PackageQueue.release("setup-" + id);
        }
    }

    /** MySQL's packages: the version that is here, otherwise the panel's (the same choice as in its script). Pure. */
    static List<String> mysqlPackages(java.util.Collection<String> installed) {
        String server = installed.stream().filter(n -> n.matches("mysql[0-9]+-server")).sorted().findFirst().orElse("mysql84-server");
        return List.of(server, server.replace("-server", "-client"), "sqlite3", "pv");
    }

    /**
     * A part whose script installs what is missing of {@code packages}: the protected ones that those need are unlocked
     * meanwhile (a Kafka added months later needs the panel's Java), and what was installed is protected at the end.
     */
    private static String[] withPackages(List<String> packages, Supplier<String[]> work) {
        // The list of a job that did not close: its packages protected again before this one unlocks others.
        if (PackageQueue.statePresent()) SystemApi.restoreLocksHoldingTurn();
        java.util.Set<String> here = PackagePlan.installed().keySet();
        String[][] did = {null};
        List<String> missing = packages.stream().filter(p -> !here.contains(p)).toList();
        // Those of an attempt that was cut are installed again: what they need is unlocked for them too.
        List<String> again = new java.util.ArrayList<>(missing);
        for (String p : Shell.runShell(Duration.ofMinutes(1), WholePackages.SHELL + "packages_cut").output().split("\\s+")) if (!p.isEmpty() && !again.contains(p)) again.add(p);
        String why = PackageOrder.installing(again, p -> false, null, line -> System.out.println("  | " + line), () -> {
            // Asked now, with the packages they use unlocked: before, pkg would answer about those.
            System.out.println("  | Downloading " + String.join(" ", missing) + ", to see whether a package that is on this server already would be removed for them");
            List<String> gone = org.daemoxcp.web.system.InTheWay.removed(missing, p -> false);
            did[0] = gone.isEmpty() ? whole(work) : not(I18n.tr("console.setup.removes", Map.of("list", String.join(" ", gone))),
                    I18n.tr("console.setup.removes.fix", Map.of("list", String.join(" ", gone))));
        });
        return why == null ? did[0] : not(why, again());
    }

    /** The part's work, with what the attempt before it put in halfway installed again first (WholePackages). */
    private static String[] whole(Supplier<String[]> work) {
        if (!inTheLog(Shell.runShell(Duration.ofMinutes(30), WholePackages.SHELL + "packages_begin 2>&1")))
            return not(I18n.tr("console.setup.cutPackages"), again());
        try {
            return work.get();
        } finally {
            inTheLog(Shell.runShell(Duration.ofMinutes(5), WholePackages.SHELL + "packages_end 2>&1"));
        }
    }

    private static boolean inTheLog(Shell.Result r) {
        if (!r.outputTrim().isEmpty()) System.out.println(r.outputTrim());
        return r.success();
    }

    /** What stops the rest from working, before anything is touched; and FreeBSD behind its patches, from which PHP's jail starts. */
    private static String[] base() {
        List<String> stops = InstallCheck.beforeInstalling(true);
        if (!stops.isEmpty()) return not(String.join("\n", stops), again());
        return InstallCheck.behindPatches() ? not(I18n.tr("console.setup.patches"), I18n.tr("console.setup.patches.fix")) : null;
    }

    /** The same without PHP's jail among what is installed: neither ZFS nor FreeBSD's newest patches are needed. */
    private static String[] look() {
        List<String> stops = InstallCheck.beforeInstalling(false);
        return stops.isEmpty() ? null : not(String.join("\n", stops), again());
    }

    /** nginx's folder; the tests have their own. */
    static Path nginxFolder = Path.of("/usr/local/etc/nginx");

    /** An nginx.conf that neither its package nor this panel wrote: the sites written in it stop answering with the panel's. */
    static boolean nginxOfOthers() {
        try {
            Path conf = nginxFolder.resolve("nginx.conf"), dist = nginxFolder.resolve("nginx.conf-dist");
            if (!Files.isRegularFile(conf) || Files.isRegularFile(dist) && Files.mismatch(conf, dist) < 0) return false;
            return !Files.readString(conf, java.nio.charset.StandardCharsets.ISO_8859_1).contains("/home/panel/");
        } catch (IOException e) {
            return true;
        }
    }

    /** MySQL's folder; the tests have their own. */
    static Path mysqlFolder = Path.of("/usr/local/etc/mysql");

    /** A my.cnf that neither its package nor this panel wrote, before the panel's takes its place (MysqlScript keeps a copy). */
    static boolean mysqlOfOthers() {
        try {
            Path conf = mysqlFolder.resolve("my.cnf"), sample = mysqlFolder.resolve("my.cnf.sample");
            if (!Files.isRegularFile(conf) || Files.size(conf) == 0 || Files.isRegularFile(sample) && Files.mismatch(conf, sample) < 0) return false;
            return !Files.readString(conf, java.nio.charset.StandardCharsets.ISO_8859_1).contains("/home/panel/");
        } catch (IOException e) {
            return true;
        }
    }

    private static String[] nginx() {
        // Until it ends well nginx is not installed: one cut halfway is said so by the check.
        Main.dbManager.setServiceInstalled("nginx", false);
        String[] not = script("install_nginx_php.sh", Map.of());
        if (not != null) return not;
        Main.dbManager.setServiceInstalled("nginx", true);
        HandPlaces.installed("nginx");
        ServiceLogs.ensureAtBoot();
        return null;
    }

    /** PHP in the default version's jail, never on the server (PHP-JAILS.md stage 7). */
    private static String[] php() {
        String own = PhpJails.hostVersion();
        // A server that comes from FreeBSD Web Panel: its sites run on its own PHP, and move to the jails from the PHP page.
        if (!own.isEmpty() && Main.dbManager.isServiceInstalled("php") && !SitesToJails.moved()) {
            System.out.println("PHP " + own + " is on the server itself, with the sites: left as it is");
            return null;
        }
        if (!own.isEmpty()) System.out.println("PHP " + own + " is on the server itself, and stays as it is: the sites run in a jail of their own");
        String why = SitesToJails.fresh(line -> System.out.println("  | " + line));
        if (why != null) return PhpJails.serverBehind() ? not(I18n.tr("console.setup.patches"), I18n.tr("console.setup.patches.fix")) : not(why, again());
        Main.dbManager.setServiceInstalled("php", true);
        // The sites apart from the first moment: the shared OPcache closed.
        PhpIsolation.ensureAtBoot();
        return null;
    }

    /**
     * MySQL. With databases already there only when it was asked for by name ({@code again}, the menu's maintenance): they
     * are set aside, never deleted (MysqlReinstall).
     */
    private static String[] mysql(boolean again) {
        try {
            int n = MysqlReinstall.databases().size();
            if (n > 0 && !again) return not(I18n.trn("console.setup.mysql.databases", n, Map.of("n", n)), I18n.tr("console.setup.mysql.databases.fix"));
            String password = PanelSecrets.ensureMysqlRootPassword();
            if (password.isEmpty()) return not(I18n.tr("console.mysql.secretNotSaved"), again());
            List<String> said = new ArrayList<>();
            if (!MysqlReinstall.prepare(line -> { System.out.println(line); said.add(line); }))
                return not(said.isEmpty() ? I18n.tr("console.mysql.asideNot") : said.get(said.size() - 1), again());
            Main.dbManager.setServiceInstalled("mysql", false);
            String[] not = script("install_mysql.sh", Map.of(org.daemoxcp.web.scripts.MysqlScript.ROOT_PASSWORD_VARIABLE, password));
            if (not != null) return not;
            Main.dbManager.setServiceInstalled("mysql", true);
            // Its TLS settings in the panel's own file, with the list of revoked certificates (MysqlTlsConf), and its socket
            // where the sites in the PHP jails reach it.
            String[] jails = {null};
            HandPlaces.installed("mysql");
            MysqlTlsConf.afterInstallation(() -> jails[0] = SitePhp.mysqlToJails(line -> System.out.println("  | " + line)));
            return jails[0] == null ? null : not(I18n.tr("console.mysql.jailsNot", Map.of("why", jails[0])), again());
        } catch (IOException e) {
            return not(String.valueOf(e), again());
        }
    }

    /** The guard of the panel's sign-in: a public port with nothing that stops who tries codes in bursts is not a finished installation. */
    private static String[] fail2ban() {
        boolean on = org.daemoxcp.web.security.PfPolicy.pfRunning();
        JSONObject r = Fail2ban.install(true, false);
        if (!on && org.daemoxcp.web.security.PfPolicy.pfRunning()) org.daemoxcp.web.security.PfPolicy.closeWhatWasOpen();
        JSONArray steps = r.optJSONArray("steps");
        for (int i = 0; steps != null && i < steps.length(); i++) {
            JSONObject did = steps.optJSONObject(i);
            System.out.println("  | " + (did == null ? steps.get(i) : did.optString("step") + ": " + did.optString("detail")));
        }
        return r.optBoolean("success") ? null : not(r.optString("error"), again());
    }

    private static String[] kafka() {
        Main.dbManager.setServiceInstalled("kafka", false);
        String[] not = script("install_kafka.sh", Map.of());
        if (not != null) return not;
        Main.dbManager.setServiceInstalled("kafka", true);
        // Only the panel and Kafka Connect get into Kafka (KafkaAuth), from the first minute.
        try {
            HandPlaces.installed("kafka");
            return KafkaAuth.ensure() ? null : not(I18n.tr("server.kafka.auth.notOn"), again());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return not(String.valueOf(e), again());
        }
    }

    private static String[] check() {
        List<String> wrong = InstallCheck.afterInstalling();
        wrong.forEach(System.out::println);
        return wrong.isEmpty() ? null : not(String.join("\n", wrong), again());
    }

    /**
     * A script of install_scripts, its lines in the log as they come; null when it ended well. Otherwise what a look at the
     * server says (no network, no space), or the script's own last words. {@code secrets} go in its environment, never
     * among its arguments, which ps shows to everybody.
     */
    static String[] script(String name, Map<String, String> secrets) {
        Deque<String> last = new ArrayDeque<>();
        int exit;
        org.daemoxcp.web.util.LinkKept links = null;
        String lost = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", scripts.resolve(name).toString()).redirectErrorStream(true);
            pb.environment().putAll(secrets);
            // Nobody answers a question here: whoever reads gets the end of the file, and goes on or stops by itself.
            pb.redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")));
            links = org.daemoxcp.web.util.LinkKept.before(pb.command());
            Process p = Shell.start(pb);
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = r.readLine()) != null; ) {
                    System.out.println(line);
                    String words = LastLine.in(line, 400);
                    if (words.isEmpty()) continue;
                    last.addLast(words);
                    if (last.size() > 3) last.removeFirst();
                }
            }
            exit = p.waitFor();
        } catch (IOException e) {
            return not(String.valueOf(e), again());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return not(String.valueOf(e), again());
        } finally {
            if (links != null) lost = links.after();
        }
        if (lost != null) return not(lost, again());
        if (exit == 0) return null;
        List<String> stops = InstallCheck.beforeInstalling(false);
        return stops.isEmpty() ? not(I18n.tr("console.setup.script", Map.of("name", name, "exit", exit, "last", String.join("\n", last))), again())
                : not(String.join("\n", stops), I18n.tr("console.setup.fix.server"));
    }
}
