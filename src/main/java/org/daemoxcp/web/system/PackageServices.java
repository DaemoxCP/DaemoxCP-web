package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which services use the packages that an upgrade has changed, and how to restart them without
 * stopping them.
 *
 * Upgrading a package does NOT upgrade the process that is using it: Kafka keeps running
 * on the old jars, nginx on the old binary, php-fpm on the old extensions, until they
 * restart. Until then the fix shows as installed but is not in service: the
 * maintenance of this panel upgraded the packages and restarted nothing.
 *
 * Here it is decided WHO to restart — also for dependencies, because a changed library stays in
 * memory in the programs that use it — and it is done one at a time: first the service is asked whether
 * it accepts its own configuration, then it is restarted, then it is checked that the process is
 * really new and, where needed, that the port is listening again.
 */
public final class PackageServices {

    private PackageServices() {}

    /**
     * Package -> rc.d services that use it directly, in the order in which to restart them.
     * Libraries (openssl, librdkafka, openjdk...) are not here: their users are found by
     * asking pkg who depends on them, so the list does not go stale silently.
     */
    private static final String[][] SERVICES_OF = {
        {"^nginx(-.*)?$",          "nginx"},
        {"^php[0-9]+(-.+)?$",      "php_fpm"},
        {"^kafka$",                "kafka,kafka_connect"},
        {"^mysql[0-9]+-server$",   "mysql-server"},
    };

    /** Configuration test before restarting: if it rejects the configuration, the service stays as it is. */
    private static final String NGINX_TEST = "nginx -t 2>&1";
    private static final String PHP_FPM_TEST = "php-fpm -t 2>&1";
    private static final String MYSQL_TEST =
            "su -m mysql -c \"$(command -v mysqld 2>/dev/null || echo /usr/local/libexec/mysqld) --validate-config\" 2>&1";

    /** Ports that must be listening again after the restart. Kafka takes a few seconds. */
    private static final String[][] PORTS = {
        {"kafka",         "9092"},
        {"kafka_connect", "8083"},
    };

    static List<String> direct(String pkg) {
        List<String> r = new ArrayList<>();
        for (String[] s : SERVICES_OF)
            if (pkg.matches(s[0])) for (String x : s[1].split(",")) r.add(x);
        return r;
    }

    /**
     * The service's configuration checked before its restart, or null when it has no check. Each script written whole
     * in the source (MAIL-PARITY.md stage 5): until 18/12/2026 they were read from a table and given to sh joined to a
     * redirect, which the check of the sources cannot tell from a value.
     */
    static PackagePlan.Result probe(String service) {
        return switch (service) {
            case "nginx" -> PackagePlan.run(NGINX_TEST, 90);
            case "php_fpm" -> PackagePlan.run(PHP_FPM_TEST, 90);
            case "mysql-server" -> PackagePlan.run(MYSQL_TEST, 90);
            default -> null;
        };
    }

    private static int portOf(String service) {
        for (String[] p : PORTS) if (p[0].equals(service)) return Integer.parseInt(p[1]);
        return -1;
    }

    static boolean exists(String service) {
        return PackagePlan.validName(service) && PackagePlan.run(
                "test -f /usr/local/etc/rc.d/\"$1\" -o -f /etc/rc.d/\"$1\"", 10, service).succeeded();
    }

    static boolean isActive(String service) {
        return PackagePlan.run("service \"$1\" status", 20, service).succeeded();
    }

    /** How long a service may take to stop and start: a big MySQL writes its memory out first, and cut there it stays stopped. */
    static final int RESTART_SECONDS = 600;

    /**
     * Is it running, given the time it needs to start? MySQL updates its own data at its first start with a new version,
     * and until it has finished "service mysql-server status" says it is not running (24 seconds on the VM on 23/12/2026,
     * from 8.4.11 to 8.4.13): a single look took it for stopped, and "Update everything" ended there.
     *
     * @param secondsWhenDown how long to wait for one with no sign of starting: some after a restart, 0 to only look
     */
    static boolean cameUp(String service, int secondsWhenDown) {
        return waitUp(() -> isActive(service), () -> starting(service), secondsWhenDown, RESTART_SECONDS, 2000);
    }

    /** True as soon as it is up; false when it is down after secondsWhenDown, or still starting after secondsStarting. */
    static boolean waitUp(java.util.function.BooleanSupplier up, java.util.function.BooleanSupplier starting,
                          int secondsWhenDown, int secondsStarting, long pauseMs) {
        long from = System.currentTimeMillis();
        while (true) {
            if (up.getAsBoolean()) return true;
            long waited = System.currentTimeMillis() - from;
            if (waited >= secondsStarting * 1000L || (waited >= secondsWhenDown * 1000L && !starting.getAsBoolean())) return false;
            try {
                Thread.sleep(pauseMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /** MySQL's own programs, as pgrep -f reads their command lines. */
    private static final String MYSQL_PROGRAMS = "^(/bin/sh )?/usr/local/(bin/mysqld_safe|libexec/mysqld)( |$)";

    /** The processes of a service at work, whatever its status says; only MySQL's are known. */
    private static String processes(String service) {
        if (!"mysql-server".equals(service)) return "";
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(20), "pgrep", "-j", "none", "-d", ",", "-f", MYSQL_PROGRAMS);
        return r.success() ? r.outputTrim() : "";
    }

    /** Its program is at work and its service does not say so: a second start would only disturb it. */
    static boolean atWork(String service) {
        return !processes(service).isEmpty();
    }

    /**
     * MySQL's own programs at work since less than {@link #RESTART_SECONDS} while its service does not say it is running:
     * it is starting. One at work for longer has another reason (a pid file that is no longer its own), and nobody waits
     * for it. False for the other services.
     */
    static boolean starting(String service) {
        String pids = processes(service);
        if (!pids.matches("[0-9]{1,7}(,[0-9]{1,7})*")) return false;
        return young(org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(20), "ps", "-o", "etimes=", "-p", pids).output(), RESTART_SECONDS);
    }

    /** Among the ages ps wrote, in seconds, is one under the limit? Pure. */
    static boolean young(String ages, int limit) {
        return ages != null && ages.lines().map(String::trim).anyMatch(l -> l.matches("[0-9]{1,9}") && Integer.parseInt(l) < limit);
    }

    /** One look, without waiting: it runs, or it is starting. For a page, and for what is noted before a job. */
    public static boolean runsOrStarts(String service) {
        return isActive(service) || starting(service);
    }

    /** The pid of a service, or empty string. Before and after: if it does not change, it did not restart. */
    static String pid(String service) {
        String o = PackagePlan.run("service \"$1\" status 2>/dev/null", 20, service).output().toLowerCase();
        Matcher m = Pattern.compile("pid[s]?[: ]+([0-9]+)").matcher(o);
        return m.find() ? m.group(1) : "";
    }

    /**
     * The services to restart after the plan, in the right order and only those that exist here.
     * For each package that changes: the services that use it directly, and those of the packages
     * that depend on it (so openssl leads to nginx, librdkafka to php-fpm, kafka's JDK to
     * kafka). A removed package has nothing to restart.
     */
    public static List<String> servicesFor(JSONObject plan) {
        LinkedHashSet<String> s = new LinkedHashSet<>();
        JSONArray c = plan.optJSONArray("changes");
        for (int i = 0; c != null && i < c.length(); i++) {
            JSONObject x = c.getJSONObject(i);
            String n = x.optString("name");
            if ("remove".equals(x.optString("type")) || !PackagePlan.validName(n)) continue;
            s.addAll(direct(n));
            for (String line : PackagePlan.run("pkg query %rn \"$1\" 2>/dev/null", 30, n).output().split("\n")) {
                String d = line.trim();
                if (PackagePlan.validName(d)) s.addAll(direct(d));
            }
        }
        List<String> r = new ArrayList<>();
        for (String x : s) if (exists(x)) r.add(x);
        return r;
    }

    private static boolean listens(int port) {
        try (java.net.Socket so = new java.net.Socket()) {
            so.connect(new java.net.InetSocketAddress("127.0.0.1", port), 1500);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Restarts a service without risking stopping it. Returns false if something does not add up,
     * writing the reason to the log.
     *
     * A service that was stopped before stays stopped: starting it is not the job of an upgrade. One
     * whose configuration is rejected is NOT restarted: restarting it would just stop it,
     * while this way it stays in service with the old files and the reason is written.
     */
    public static boolean restart(String service, Consumer<String> log) {
        if (!PackagePlan.validName(service)) return false;
        if (!cameUp(service, 0)) {
            log.accept("    " + I18n.tr("server.svcpkg.wasOff", java.util.Map.of("svc", String.valueOf(service))));
            return true;
        }
        PackagePlan.Result e = probe(service);
        if (e != null) {
            if (!e.succeeded()) {
                log.accept("    " + I18n.tr("server.svcpkg.rejected", java.util.Map.of("svc", String.valueOf(service))));
                for (String l : e.output().split("\n")) if (!l.isBlank()) log.accept("      " + l);
                log.accept("      " + I18n.tr("server.svcpkg.keepsOld"));
                return false;
            }
            log.accept("    " + I18n.tr("server.svcpkg.accepted", java.util.Map.of("svc", String.valueOf(service))));
        }
        String before = pid(service);
        boolean restarted = PackagePlan.run("service \"$1\" restart 2>&1", RESTART_SECONDS, service).succeeded();
        int port = portOf(service);
        boolean portOk = true;
        if (port > 0) {
            portOk = false;
            for (int i = 0; i < 60 && !portOk; i++) {
                portOk = listens(port);
                if (!portOk) try { Thread.sleep(2000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            }
        }
        boolean alive = cameUp(service, 30);
        String after = pid(service);
        boolean fresh = before.isEmpty() || after.isEmpty() || !before.equals(after);
        log.accept("    " + service + ": " + (restarted ? I18n.tr("server.svcpkg.restarted") : I18n.tr("server.svcpkg.restartFailed"))
                + ", " + (alive ? I18n.tr("server.svcpkg.nowRunning") : I18n.tr("server.svcpkg.nowNotRunning"))
                + (before.isEmpty() || after.isEmpty() ? "" : (fresh ? " (pid " + before + " -> " + after + ")"
                                                                  : "  " + I18n.tr("server.svcpkg.samePid", java.util.Map.of("pid", String.valueOf(after)))))
                + (port > 0 ? ", " + (portOk ? I18n.tr("server.svcpkg.portUp", java.util.Map.of("p", String.valueOf(port))) : I18n.tr("server.svcpkg.portDown", java.util.Map.of("p", String.valueOf(port)))) : ""));
        return restarted && alive && fresh && portOk;
    }
}
