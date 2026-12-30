package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;
import org.json.JSONObject;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * The watch over the package jobs that stopped halfway, in the root part while it runs (UPDATES-LIKE-MAIL.md, stage
 * 1b; DaemoxCP Mail's LockRecovery, its finding 165: a job killed halfway left its packages unlocked with the list on
 * disk, and the running panel did not notice until its next start, even days later).
 *
 * <p>Every {@link #watchSeconds}: if the list of a job is on disk and whoever wrote it is gone, the locks are put back
 * (the startup's restore, which takes the turn and leaves the list alone if another process holds it; it fails while
 * pkg still works, and is tried again at the next round); then, with the packages locked and pkg idle, the interrupted
 * job is completed and verified (InterruptedJobRecovery).
 */
public final class PackageJobWatch {

    private PackageJobWatch() {}

    private static final Logger LOGGER = Logger.getLogger(PackageJobWatch.class.getName());

    /** How often the running panel looks: the notice says "every 30 seconds". */
    static int watchSeconds = 30;
    private static Thread watch;

    /** The startup's restore of the locks (SystemApi.restoreLocksAfterCrash), given by whoever starts the watch. */
    private static volatile Supplier<String> relock = () -> "";
    /** What goes on by itself after an interruption or a restart (SystemApi.goOn), given by whoever starts the watch. */
    private static volatile Supplier<String> goOn = () -> "";

    /** Starts the watch once; the restore of the locks is the one the startup runs. */
    public static void start(Supplier<String> restoreLocks, Supplier<String> goesOn) {
        synchronized (PackageJobWatch.class) {
            relock = restoreLocks;
            goOn = goesOn;
            if (watch != null && watch.isAlive()) return;
            watch = new Thread(() -> {
                while (true) {
                    try {
                        Thread.sleep(watchSeconds * 1000L);
                        watchOnce();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (Throwable e) {
                        // An Error too: what leaves this loop ends the watch until the panel's next start.
                        LOGGER.warning("Watching for interrupted package jobs failed: " + e);
                    }
                }
            }, "package-job-watch");
            watch.setDaemon(true);
            watch.start();
        }
    }

    /**
     * One round: the locks put back if whoever wrote the list is gone, then the interrupted job completed, then what was
     * left of it started again; not while a pkg or a freebsd-update that outlived the panel still installs, and not with a
     * restart of the server scheduled, which would cut it halfway once more: after the restart it goes on, once rc has started
     * the services (ServerStart).
     */
    static String watchOnce() {
        String relocked = relockOnce();
        if (RestartLock.ahead() || ServerStart.going.getAsBoolean()) return relocked;
        String completed = InterruptedJobRecovery.completeIfInterrupted(new RealMachine());
        // The update of the panel's Java, which works outside the panel: one that was cut and that nothing put in order.
        JavaUpdate.settle();
        // Asked again: completing may take minutes, and a restart scheduled meanwhile would cut what goes on.
        return relocked + completed + (installing().isEmpty() && !RestartLock.ahead() ? goOn.get() : "");
    }

    /** Did a job die and leave its list of unlocked packages, or its trace? Every other job is refused until they are put in order. */
    static boolean leftHalfway() {
        org.json.JSONObject trace = PackageQueue.runningRecord();
        return PackageQueue.statePresent() && !PackageQueue.listAtWork()
                || !trace.isEmpty() && !PackageQueue.otherWriterAlive(trace) && PackageQueue.holder() == null;
    }

    /**
     * What a job cut halfway left, put in order by who is about to start another one from the terminal menu: on a server
     * whose panel is not on yet no watch would ever do it, and the installation, tried again after a power cut, was
     * refused for ever (28/12/2026, the server killed while fail2ban was being installed). Where the panel runs, its
     * watch may come first: then there is nothing left here.
     *
     * @return what was done, "" for nothing
     */
    public static String putInOrder(Supplier<String> restoreLocks) {
        return putInOrder(restoreLocks, new RealMachine(), 5000);
    }

    static String putInOrder(Supplier<String> restoreLocks, InterruptedJobRecovery.Machine machine, long pauseMillis) {
        StringBuilder did = new StringBuilder();
        for (int i = 0; i < 24 && leftHalfway(); i++) {
            if (PackageQueue.statePresent() && !PackageQueue.listAtWork()) did.append(restoreLocks.get());
            did.append(InterruptedJobRecovery.completeIfInterrupted(machine));
            if (!leftHalfway()) break;
            try {
                Thread.sleep(pauseMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return did.toString();
    }

    private static String relockOnce() {
        if (!PackageQueue.statePresent() || PackageQueue.listAtWork()) return "";
        return relock.get();
    }

    /**
     * What installs on this server, as pgrep -x reads a whole command line: root's pkg, by its name or by its path (a jail's
     * is started so), and freebsd-update (a script of /bin/sh), for this system or for a jail. They outlive a panel that dies: a recovery that started meanwhile would run a second
     * freebsd-update, or put back a jail that the first one still writes. A variable only for the tests.
     */
    static String installers = "((/usr/(local/)?sbin/)?pkg(-static)?|/bin/sh /usr/sbin/freebsd-update) .*";

    /** The pkg or freebsd-update working right now ("pid name arguments"), or "" if none. */
    static String installing() {
        return Shell.runShellWith(Duration.ofSeconds(15), "pgrep -U 0 -lfx \"$1\" 2>/dev/null", installers).outputTrim();
    }

    /** The real system for InterruptedJobRecovery: pkg and the rc.d services. */
    static final class RealMachine implements InterruptedJobRecovery.Machine {
        @Override public long now() { return java.time.Instant.now().getEpochSecond(); }

        @Override public org.json.JSONObject jailPutBack() { return JailUpdates.putBackInterrupted(); }

        @Override public boolean installing() { return !PackageJobWatch.installing().isEmpty(); }

        @Override public Map<String, String> inventory() {
            Map<String, String> out = new LinkedHashMap<>();
            for (Map.Entry<String, String[]> e : PackagePlan.installed().entrySet()) out.put(e.getKey(), e.getValue()[0]);
            return out;
        }

        @Override public Map<String, Long> installTimes(Collection<String> names) {
            Map<String, Long> out = new LinkedHashMap<>();
            for (String n : names) {
                if (!PackagePlan.validName(n)) continue;
                String t = PackagePlan.run("pkg query %t \"$1\" 2>/dev/null", 20, n).output().trim();
                if (t.matches("[0-9]{1,12}")) out.put(n, Long.parseLong(t));
            }
            return out;
        }

        @Override public Map<String, Long> installTimesAll() {
            Map<String, Long> out = new LinkedHashMap<>();
            for (String line : PackagePlan.run("pkg query '%n\t%t' 2>/dev/null", 60).output().split("\n")) {
                String[] c = line.split("\t");
                if (c.length == 2 && PackagePlan.validName(c[0].trim()) && c[1].trim().matches("[0-9]{1,12}"))
                    out.put(c[0].trim(), Long.parseLong(c[1].trim()));
            }
            return out;
        }

        /** The services that use the package directly, and those of the packages that depend on it. */
        @Override public List<String> servicesOf(String pkg) {
            LinkedHashSet<String> s = new LinkedHashSet<>(PackageServices.direct(pkg));
            if (PackagePlan.validName(pkg))
                for (String line : PackagePlan.run("pkg query %rn \"$1\" 2>/dev/null", 30, pkg).output().split("\n")) {
                    String d = line.trim();
                    if (PackagePlan.validName(d)) s.addAll(PackageServices.direct(d));
                }
            List<String> r = new ArrayList<>();
            for (String x : s) if (PackageServices.exists(x)) r.add(x);
            return r;
        }

        @Override public Map<String, Boolean> servicesState() { return JobSnapshot.servicesState(); }

        @Override public String pid(String service) { return PackageServices.pid(service); }

        @Override public long processStart(String pid) {
            if (pid == null || !pid.matches("[0-9]{1,10}")) return -1;
            String e = PackagePlan.run("ps -o etimes= -p \"$1\" 2>/dev/null", 10, pid).output().trim();
            return e.matches("[0-9]{1,12}") ? now() - Long.parseLong(e) : -1;
        }

        @Override public Shell.Result configTest(String service) {
            PackagePlan.Result r = PackageServices.probe(service);
            return r == null ? null : new Shell.Result(r.exitCode(), r.output(), false, List.of());
        }

        @Override public boolean restart(String service) {
            return PackagePlan.validName(service) && PackagePlan.run("service \"$1\" restart 2>&1", PackageServices.RESTART_SECONDS, service).succeeded();
        }

        @Override public boolean start(String service) {
            return PackagePlan.validName(service) && PackagePlan.run("service \"$1\" start 2>&1", PackageServices.RESTART_SECONDS, service).succeeded();
        }

        @Override public boolean running(String service) {
            return PackagePlan.validName(service) && PackageServices.cameUp(service, 0);
        }

        @Override public boolean cameUp(String service) { return PackagePlan.validName(service) && PackageServices.cameUp(service, 30); }

        @Override public boolean starting(String service) { return PackageServices.atWork(service); }

        @Override public List<String> checksumFailures(Collection<String> pkgs) {
            List<String> names = new ArrayList<>();
            for (String p : pkgs) if (PackagePlan.validName(p)) names.add(p);
            if (names.isEmpty()) return List.of();
            LinkedHashSet<String> bad = new LinkedHashSet<>();
            String out = PackagePlan.run("pkg check -s \"$@\" 2>&1", 600, names.toArray(String[]::new)).output();
            for (String line : out.split("\n")) {
                String l = line.trim();
                if (!l.contains("checksum mismatch") && !l.contains("missing file")) continue;
                for (String n : names) if (l.startsWith(n + "-")) bad.add(n);
            }
            return new ArrayList<>(bad);
        }

        /**
         * Reinstalls from the catalogue already downloaded, the same version (pkg install -f -U): a locked package is
         * unlocked for it, written in the list first (as every job does), and locked again whatever happens.
         */
        @Override public void protect(String pkg) {
            if (!PackagePlan.validName(pkg)) return;
            if (!PackagePlan.run("pkg lock -y \"$1\" 2>&1", 60, pkg).succeeded())
                LOGGER.warning("[PackageJobWatch] " + pkg + " was brought back but not protected again (pkg lock)");
        }

        @Override public String reinstall(List<String> pkgs) {
            for (String p : pkgs) if (!PackagePlan.validName(p)) return "invalid package name: " + p;
            List<String> locked = new ArrayList<>();
            for (String p : pkgs) if ("1".equals(PackagePlan.run("pkg query %k \"$1\" 2>/dev/null", 20, p).output().trim())) locked.add(p);
            if (!locked.isEmpty()) {
                String err = PackageQueue.writeState(locked);
                if (err != null) return err;
            }
            try {
                for (String p : locked)
                    if (!PackagePlan.run("pkg unlock -y \"$1\" 2>&1", 60, p).succeeded()) return "pkg unlock " + p + " failed";
                PackagePlan.Result r = PackagePlan.run("pkg install -f -y -U \"$@\" 2>&1", 1800, pkgs.toArray(String[]::new));
                return r.succeeded() ? null : "pkg install -f exit " + r.exitCode();
            } finally {
                boolean all = true;
                for (String p : locked) all &= PackagePlan.run("pkg lock -y \"$1\" 2>&1", 60, p).succeeded();
                if (all && !locked.isEmpty()) PackageQueue.clearState();
            }
        }
    }
}
