package org.daemoxcp.web.handlers.system;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.FileText;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Package protection and system updates.
 *
 * The two things are designed together: the lock is the safety mechanism, and
 * the update RESPECTS it instead of getting around it. pkg refuses to touch a
 * locked package, so an "update everything" cannot take away nginx, mysql
 * or kafka if they are protected. That is how you update without breaking anything.
 */
public class SystemApi implements HttpHandler {
    static final Logger LOGGER = Logger.getLogger(SystemApi.class.getName());
    static final Map<String, KafkaJob> sysJobs = new java.util.concurrent.ConcurrentHashMap<>();
    static { org.daemoxcp.web.system.RunningWork.watch(() -> KafkaJob.firstRunning(sysJobs.values())); }

    /**
     * Leftovers: packages that the panel installed in the past and no longer uses today.
     * This list is the ONLY thing remove_leftover can delete. It is deliberately
     * closed and written in the code: the panel must not have a generic "remove package",
     * because that is exactly the capability that can make a live service disappear.
     */
    static final String[][] LEFTOVERS = {
        // Empty: no known leftover at the moment. To declare one in the future, one line is
        // enough {name, data folders...} — it stays the only thing remove_leftover can delete.
    };

    static boolean isLeftover(String name) {
        for (String[] l : LEFTOVERS) if (l[0].equals(name)) return true;
        return false;
    }

    /** Packages installed by the panel's scripts. The php* extensions are discovered at runtime. */
    static final String[][] PANEL_PACKAGES = {
        {"nginx",          "Web server"},

        {"php84",          "PHP-FPM"},
        {"kafka",          "Event streaming"},
        {"librdkafka",     "server.w.pkgRole.librdkafka"},
        {"sqlite3",        "server.w.pkgRole.sqlite3"},
        {"python3",        "server.w.pkgRole.python3"},
        {"zip",            "server.w.pkgRole.zip"},
        {"pv",             "server.w.pkgRole.pv"},
        {"pure-ftpd",      "server.w.pkgRole.ftp"},
    };

    /**
     * How long a job's command through {@link #run} or {@link #out} may run (an install, MySQL stopping, a copy): long
     * enough for all of them, as the package jobs' hour, and still an end. Until 18/12/2026 they had none, their output
     * was never read (a command that wrote more than the pipe holds stopped for good) and their input was a pipe never
     * closed: a command that asked something waited forever, and the package turn with it. The tests shorten it.
     */
    static volatile java.time.Duration jobCommandLimit = java.time.Duration.ofHours(1);

    /** The limit of this thread's commands: a slow read's (SlowReads), or a job's. */
    static java.time.Duration commandLimit() {
        return SlowReads.timed() ? SlowReads.commandTimeout : jobCommandLimit;
    }

    /**
     * A script through sh, true when it ends with 0 within {@link #commandLimit}. The script is fixed text; the values
     * are its positional parameters, read as "$1", "$2" or "$@" (Shell.runShellWith, MAIL-PARITY.md stage 5).
     */
    static boolean run(String script, String... values) {
        return org.daemoxcp.web.util.Shell.runShellWith(commandLimit(), script, values).success();
    }

    /**
     * What a script through sh wrote, errors included, within {@link #commandLimit} (what it wrote until then, when
     * the time ran out); empty when it could not be started. The values as in {@link #run}.
     */
    static String out(String script, String... values) {
        org.daemoxcp.web.util.Shell.Result r = org.daemoxcp.web.util.Shell.runShellWith(commandLimit(), script, values);
        return r.exitCode() == -2 || r.exitCode() == -3 ? "" : r.outputTrim();
    }

    /**
     * A package is locked only if it appears as a WHOLE LINE in `pkg lock -l`.
     * With a simple contains(), "curl-" matches inside "php84-curl-8.4.19" and the
     * panel would declare protected a package that is not.
     */
    static boolean isLockedIn(String lockList, String name) {
        for (String line : lockList.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (t.equals(name)) return true;
            // One cut, the last hyphen: a version has none. At every hyphen "php84-curl-8.4.19" said that php84 was locked too.
            int d = t.lastIndexOf('-');
            if (d > 0 && t.substring(0, d).equals(name)) return true;
        }
        return false;
    }

    /** A package's name, as pkg prints it, never starting with "-" (SafeNames.packageName): it goes into pkg's commands. */
    static boolean validPkg(String n) {
        return org.daemoxcp.web.security.SafeNames.packageName(n);
    }

    static JSONObject packagesStatus() {
        JSONObject r = new JSONObject();
        String locked = out("pkg lock -l 2>/dev/null");
        JSONArray arr = new JSONArray();
        int installed = 0, lockedInstalled = 0;

        // Name and version of ALL packages in a single query: it serves both to decide what
        // to list and to fill the version column.
        java.util.Map<String, String> versions = new java.util.HashMap<>();
        for (String line : out("pkg query '%n %v' 2>/dev/null").split("\n")) {
            int sp = line.indexOf(' ');
            if (sp > 0) versions.put(line.substring(0, sp).trim(), line.substring(sp + 1).trim());
        }

        java.util.LinkedHashMap<String, String> all = new java.util.LinkedHashMap<>();
        // A PHP on the server that no site of the panel's runs on is somebody's own: not the panel's to lock.
        boolean theirPhp = org.daemoxcp.web.system.SitesToJails.theirPhp();
        for (String[] p : PANEL_PACKAGES) {
            if (theirPhp && p[0].startsWith("php")) continue;
            // Installed, and locked, by the panel until 1.0.6: one that is not locked is somebody's own (30/12/2026).
            if (p[0].equals("python3") && !isLockedIn(locked, p[0])) continue;
            all.put(p[0], p[1]);
        }
        // PHP extensions: installed dynamically by the panel, so they must be discovered.
        for (String e : out("pkg query %n 2>/dev/null").split("\n")) {
            String n = e.trim();
            if (!theirPhp && n.matches("php[0-9].*") && !all.containsKey(n)) all.put(n, "server.w.pkgRole.phpExt");
            // openjdk does not appear in any pkg install of the panel: it comes as a dependency
            // of the kafka port. But Kafka and the panel itself run on it, so it must be protected.
            if (n.matches("openjdk[0-9]*") && !all.containsKey(n)) all.put(n, PackageUpgrade.withKafka() ? "server.w.pkgRole.java" : "server.w.pkgRole.javaNoKafka");
            // MySQL is discovered too: hardwiring "mysql80" would mean redoing this change
            // at every version change, and that is exactly the problem we are solving.
            if (n.matches("mysql[0-9]+-(server|client)") && !all.containsKey(n)) {
                all.put(n, n.endsWith("-server") ? "server.w.pkgRole.dbServer" : "server.w.pkgRole.dbClient");
            }
            // fail2ban carries the Python version in front (py311-fail2ban): the same
            // reason why mysql80 is not hardwired.
            if (n.matches("py[0-9]+-fail2ban") && !all.containsKey(n)) all.put(n, "server.w.pkgRole.fail2ban");
        }

        // Name and version of ALL packages in a single call. Querying them one by one
        // with `pkg info -e` + `pkg query %v` meant ~60 fork+exec for every click, and the
        // function is called several times in a row after a lock.
        // Which JDK the kafka port depends on: a single call, outside the loop.
        String kafkaJdk = out("pkg info -d kafka 2>/dev/null");
        for (Map.Entry<String, String> e : all.entrySet()) {
            String name = e.getKey();
            if (!validPkg(name)) continue;
            boolean inst = versions.containsKey(name);
            boolean lk = isLockedIn(locked, name);
            if (inst) installed++;
            if (inst && lk) lockedInstalled++;
            JSONObject row = new JSONObject().put("name", name).put("role", I18n.tr(e.getValue()))
                    .put("installed", inst).put("locked", lk)
                    .put("leftover", isLeftover(name))
                    .put("version", inst ? versions.get(name) : "");

            // With several JDKs installed it is not obvious which one is really in use: the one
            // the kafka port depends on and the one the panel runs on can be different.
            if (inst && name.startsWith("openjdk")) {
                java.util.List<String> uses = new java.util.ArrayList<>();
                if (kafkaJdk.contains(name)) uses.add(I18n.tr("server.w.useKafkaDep"));
                // The panel's JVM we know without asking anyone.
                String jh = System.getProperty("java.home", "");
                if (jh.contains("/" + name + "/") || jh.endsWith("/" + name)) uses.add(I18n.tr("server.w.usePanel"));
                row.put("inUse", uses.isEmpty() ? I18n.tr("server.w.packagesStatus.1") : String.join(", ", uses));
                row.put("inUseDetected", !uses.isEmpty());
            }
            if (inst && isLeftover(name)) {
                StringBuilder dirs = new StringBuilder();
                for (String[] l : LEFTOVERS) {
                    if (!l[0].equals(name)) continue;
                    for (int d = 1; d < l.length; d++) {
                        String sz = out("du -sh \"$1\" 2>/dev/null | awk '{print $1}'", l[d]);
                        if (!sz.isEmpty()) dirs.append(l[d]).append(" (").append(sz).append(")  ");
                    }
                }
                row.put("dataDirs", dirs.toString().trim());
            }
            arr.put(row);
        }
        r.put("success", true).put("packages", arr)
         .put("installedCount", installed).put("lockedCount", lockedInstalled);
        return r;
    }

    /**
     * The panel's packages stay locked: that is how a pkg upgrade, from here or from
     * SSH, does not replace them without the checks of the guided update. The only
     * exceptions are those an administrator has unlocked with the panel: that choice is
     * remembered (setting pkg.unlocked_by_admin) and respected.
     */
    static final String UNLOCKED_BY_HAND = "pkg.unlocked_by_admin";

    static java.util.Set<String> unlockedByHand() {
        java.util.Set<String> r = new java.util.TreeSet<>();
        if (Main.dbManager == null) return r;
        for (String n : Main.dbManager.setting(UNLOCKED_BY_HAND, "").split(","))
            if (org.daemoxcp.web.security.SafeNames.packageName(n.trim())) r.add(n.trim());
        return r;
    }

    /**
     * At startup: locks every panel package that is installed and not locked, except the
     * leftovers and those unlocked on purpose by an administrator. If there is the state of
     * an interrupted job it does nothing: that must be restored first, and
     * restoreLocksAfterCrash() does it.
     */
    public String applyLockPolicy() {
        if (java.nio.file.Files.exists(java.nio.file.Paths.get(MAINT_STATE))) return "";
        // With the turn, as the restore: another panel process working on the packages is left alone (DaemoxCP Mail's
        // rule, UPDATES-LIKE-MAIL.md stage 1b); the rule is applied again at the next start.
        String turnId = "lock-rule-" + System.currentTimeMillis();
        if (org.daemoxcp.web.system.PackageQueue.takeForLocks(turnId, I18n.tr("server.recovery.turnLockPolicy")) != null) {
            String msg = "Panel packages' lock rule not applied at startup: " + org.daemoxcp.web.system.PackageQueue.holderForLog();
            LOGGER.info(msg);
            return msg;
        }
        try {
            return applyLockPolicyHoldingTurn("at startup");
        } finally {
            org.daemoxcp.web.system.PackageQueue.release(turnId);
        }
    }

    /** The same rule after an installation, by the job that holds the turn (PackageOrder.lockRule). */
    public static void protectInstalled() {
        if (!java.nio.file.Files.exists(java.nio.file.Paths.get(MAINT_STATE))) applyLockPolicyHoldingTurn("after an installation");
    }

    private static String applyLockPolicyHoldingTurn(String when) {
        java.util.Set<String> byHand = unlockedByHand();
        JSONArray st = packagesStatus().optJSONArray("packages");
        java.util.List<String> lockedPackages = new java.util.ArrayList<>(), failed = new java.util.ArrayList<>();
        for (int i = 0; st != null && i < st.length(); i++) {
            JSONObject p = st.getJSONObject(i);
            String n = p.getString("name");
            if (!p.optBoolean("installed") || p.optBoolean("locked") || p.optBoolean("leftover") || byHand.contains(n) || !validPkg(n)) continue;
            if (run("pkg lock -y \"$1\"", n)) lockedPackages.add(n); else failed.add(n);
        }
        if (lockedPackages.isEmpty() && failed.isEmpty()) return "";
        String msg = "Panel packages locked " + when + ": " + (lockedPackages.isEmpty() ? "none" : String.join(", ", lockedPackages))
                + (failed.isEmpty() ? "" : "; could not lock: " + String.join(", ", failed));
        LOGGER.info(msg);
        return msg;
    }

    static final String MYCNF = "/usr/local/etc/mysql/my.cnf";

    /**
     * Options renamed in 8.0.26 and removed entirely in 8.4. The new name already exists
     * on the 8.0 currently running: fixing them before the migration does not
     * break anything today and removes a reason for a failed start tomorrow.
     */
    static final java.util.Map<String, String> RENAMED_84 = java.util.Map.ofEntries(
        java.util.Map.entry("slave_parallel_workers",      "replica_parallel_workers"),
        java.util.Map.entry("slave_parallel_type",         "replica_parallel_type"),
        java.util.Map.entry("slave_preserve_commit_order", "replica_preserve_commit_order"),
        java.util.Map.entry("slave_pending_jobs_size_max", "replica_pending_jobs_size_max"),
        java.util.Map.entry("slave_checkpoint_group",      "replica_checkpoint_group"),
        java.util.Map.entry("slave_checkpoint_period",     "replica_checkpoint_period"),
        java.util.Map.entry("slave_compressed_protocol",   "replica_compressed_protocol"),
        java.util.Map.entry("slave_exec_mode",             "replica_exec_mode"),
        java.util.Map.entry("slave_load_tmpdir",           "replica_load_tmpdir"),
        java.util.Map.entry("slave_max_allowed_packet",    "replica_max_allowed_packet"),
        java.util.Map.entry("slave_net_timeout",           "replica_net_timeout"),
        java.util.Map.entry("slave_skip_errors",           "replica_skip_errors"),
        java.util.Map.entry("slave_sql_verify_checksum",   "replica_sql_verify_checksum"),
        java.util.Map.entry("slave_transaction_retries",   "replica_transaction_retries"),
        java.util.Map.entry("slave_type_conversions",      "replica_type_conversions"),
        java.util.Map.entry("slave_allow_batching",        "replica_allow_batching"),
        java.util.Map.entry("sql_slave_skip_counter",      "sql_replica_skip_counter"),
        java.util.Map.entry("rpl_stop_slave_timeout",      "rpl_stop_replica_timeout"),
        java.util.Map.entry("log_slave_updates",           "log_replica_updates"),
        java.util.Map.entry("master_verify_checksum",      "source_verify_checksum"),
        java.util.Map.entry("skip_slave_start",            "skip_replica_start"),
        java.util.Map.entry("init_slave",                  "init_replica")
    );

    /**
     * Options present in the LIVE my.cnf that MySQL 8.4 has removed. With one of these the
     * server does not start at all, and the upgrade would already have uninstalled 8.0: you
     * end up with the database down and no version to go back to. Fixing the file FIRST is
     * the only safe order. Having fixed the script that generates my.cnf is not enough: the
     * file already written on the server stays as it is until it is touched.
     */
    static JSONArray mycnfRemovedIn84() {
        JSONArray out = new JSONArray();
        // List taken from the official notes "What Is New in MySQL 8.4" (the section on
        // removals), not from memory: here an omission is paid for with a server that does
        // not start.
        String[][] removedIn84 = {
            {"default_authentication_plugin", I18n.tr("server.w.mycnfRemovedIn84.1"), "authentication_policy"},
            {"expire_logs_days",              I18n.tr("server.w.mycnfRemovedIn84.2"), I18n.tr("server.w.mycnfRemovedIn84.3")},
            {"master_info_repository",        I18n.tr("server.w.mycnfRemovedIn84.1"), I18n.tr("server.w.mycnfRemovedIn84.4")},
            {"relay_log_info_repository",     I18n.tr("server.w.mycnfRemovedIn84.1"), I18n.tr("server.w.mycnfRemovedIn84.4")},
            {"master_info_file",              I18n.tr("server.w.mycnfRemovedIn84.1"), I18n.tr("server.w.mycnfRemovedIn84.4")},
            {"relay_log_info_file",           I18n.tr("server.w.mycnfRemovedIn84.1"), I18n.tr("server.w.mycnfRemovedIn84.4")},
            {"slave_rows_search_algorithms",  I18n.tr("server.w.mycnfRemovedIn84.1"), I18n.tr("server.w.mycnfRemovedIn84.4")},
            {"transaction_write_set_extraction", I18n.tr("server.w.mycnfRemovedIn84.1"), I18n.tr("server.w.mycnfRemovedIn84.4")},
            {"binlog_transaction_dependency_tracking", I18n.tr("server.w.mycnfRemovedIn84.1"), I18n.tr("server.w.mycnfRemovedIn84.5")},
            {"log_bin_use_v1_events",         I18n.tr("server.w.mycnfRemovedIn84.1"), I18n.tr("server.w.mycnfRemovedIn84.4")},
            {"skip_host_cache",               I18n.tr("server.w.mycnfRemovedIn84.1"), "host_cache_size = 0"},
            {"character_set_client_handshake", I18n.tr("server.w.mycnfRemovedIn84.1"), I18n.tr("server.w.mycnfRemovedIn84.4")},
            {"old_style_user_limits",         I18n.tr("server.w.mycnfRemovedIn84.1"), I18n.tr("server.w.mycnfRemovedIn84.4")},
            {"avoid_temporal_upgrade",        I18n.tr("server.w.mycnfRemovedIn84.1"), I18n.tr("server.w.mycnfRemovedIn84.6")},
            {"show_old_temporals",            I18n.tr("server.w.mycnfRemovedIn84.1"), I18n.tr("server.w.mycnfRemovedIn84.6")},
            {"language",                      I18n.tr("server.w.mycnfRemovedIn84.1"), "lc_messages_dir"},
            {"keyring_file_data",             I18n.tr("server.w.mycnfRemovedIn84.1"), I18n.tr("server.w.replKeyringFile")},
            {"keyring_encrypted_file_data",   I18n.tr("server.w.mycnfRemovedIn84.1"), I18n.tr("server.w.replKeyring")},
            {"authentication_fido_rp_id",     I18n.tr("server.w.mycnfRemovedIn84.1"), I18n.tr("server.w.replWebauthn")},
            {"group_replication_ip_whitelist", I18n.tr("server.w.mycnfRemovedIn84.1"), "group_replication_ip_allowlist"},
            {"group_replication_recovery_complete_at", I18n.tr("server.w.mycnfRemovedIn84.1"), I18n.tr("server.w.mycnfRemovedIn84.4")},
        };
        for (String[] r : removedIn84) {
            if (directiveActive(r[0])) {
                out.put(new JSONObject().put("option", r[0]).put("state", r[1]).put("replacement", r[2]));
            }
        }
        // The renamed slave_* are also removed in 8.4: they must be reported here, not
        // only fixed by the transformation, otherwise the preflight would let them through.
        for (java.util.Map.Entry<String, String> e : RENAMED_84.entrySet()) {
            if (directiveActive(e.getKey())) {
                out.put(new JSONObject().put("option", e.getKey())
                        .put("state", I18n.tr("server.w.mycnfRemovedIn84.1")).put("replacement", e.getValue()));
            }
        }
        return out;
    }

    /**
     * True if the directive is ACTIVE in my.cnf. Two details that a naive grep gets wrong:
     * in my.cnf '_' and '-' are equivalent, and some options are written as a switch
     * without '=' (skip_host_cache), so searching only for "name =" would miss both.
     */
    private static boolean directiveActive(String name) {
        return directiveActive(name, MYCNF);
    }

    /**
     * {@link #directiveActive(String)} in a given file. Decided by the number of lines grep prints, not by its exit code
     * alone (UPDATES-LIKE-MAIL.md stage 5): on 21/12/2026, on a clone right after a restart, the Updates page once said
     * that my.cnf had old_style_user_limits, which it never had, and the next read did not; a count of 0, an error or
     * nothing printed is "not there".
     */
    static boolean directiveActive(String name, String file) {
        String v = name.replaceAll("[_-]", "[_-]");
        // The expression built here and given whole, as one value (grep -cE "$1").
        String count = out("grep -cE \"$1\" \"$2\" 2>/dev/null", "^[[:space:]]*" + v + "[[:space:]]*(=|$)", file);
        return count.matches("[1-9][0-9]{0,8}");
    }

    static void addCheck(JSONArray a, String id, String label, String level, String detail) {
        a.put(new JSONObject().put("id", id).put("label", label)
                .put("level", level).put("detail", detail));
    }

    /**
     * Package job state on disk (the full maintenance's, until UPDATES-LIKE-MAIL.md stage 5c). A job's finally is not
     * executed if the process dies (panel restart, kill, JVM crash): in that case the
     * packages would stay unlocked and nobody would notice until a later upgrade
     * takes away a service. This file is the only thing that survives.
     * It is written with PackageQueue.writeState, which says whether it succeeded: if not,
     * nothing is unlocked.
     */
    static final String MAINT_STATE = org.daemoxcp.web.system.PackageQueue.STATE_FILE;

    static void clearMaintState() {
        org.daemoxcp.web.system.PackageQueue.clearState();
    }

    private static boolean shell(String script, String... values) {
        return run(script, values);
    }

    /**
     * Restore at panel startup. If the state file exists, a maintenance was
     * interrupted: the listed packages must be re-locked right away. Re-locking something
     * already locked has no effect, so the operation is safe even if the maintenance
     * had actually reached the end.
     *
     * The file is removed only if ALL have been re-protected: if any fails,
     * it stays there and is retried at the next startup.
     */
    public static String restoreLocksAfterCrash() {
        return restoreLocksAfterCrash(true);
    }

    /**
     * The same restore, said as who does it: the startup, or the running panel's watch (PackageJobWatch), which finds
     * the list of a process that died while the panel ran.
     */
    public static String restoreLocksAfterCrash(boolean atStartup) {
        java.nio.file.Path f = java.nio.file.Paths.get(MAINT_STATE);
        if (!java.nio.file.Files.exists(f)) return "";
        // The package turn first, across processes (UPDATES-LIKE-MAIL.md, stage 1): another panel process that holds
        // it is working on these very packages, and locking them again now would break its job (DaemoxCP Mail,
        // measured on its VM on 2026-11-06: a second process locked again the packages of a running job and deleted
        // their list). Its own end locks them again.
        String turnId = "relock-" + System.currentTimeMillis();
        String busy = org.daemoxcp.web.system.PackageQueue.takeForLocks(turnId, I18n.tr(atStartup ? "server.recovery.turnAtStartup" : "server.recovery.turnWatch"));
        if (busy != null) {
            String msg = "Interrupted maintenance list found " + (atStartup ? "at startup" : "while running") + ", left alone: " + org.daemoxcp.web.system.PackageQueue.holderForLog();
            LOGGER.info(msg);
            return msg;
        }
        try {
            return restoreLocksHoldingTurn(f, atStartup);
        } finally {
            org.daemoxcp.web.system.PackageQueue.release(turnId);
        }
    }

    /** The same, by a job that already holds the turn (the terminal menu's installation). */
    public static void restoreLocksHoldingTurn() {
        java.nio.file.Path f = java.nio.file.Paths.get(MAINT_STATE);
        if (java.nio.file.Files.exists(f)) restoreLocksHoldingTurn(f, false);
    }

    /**
     * What goes on by itself, at each round of the running panel's watch: the rest of an "Update everything" that was
     * interrupted (JobResume), and a jump to a new FreeBSD that waited for its restart, or was interrupted.
     */
    public static String goOn() {
        return org.daemoxcp.web.system.JobResume.once(UpdateEverything::resume) + SystemFreebsd.continueJump();
    }

    private static String restoreLocksHoldingTurn(java.nio.file.Path f, boolean atStartup) {
        // The notice for the page, once per interrupted job: which job, which packages (InterruptedJobNotice)
        org.daemoxcp.web.system.InterruptedJobNotice.recordOnce(org.daemoxcp.web.system.PackageQueue.jobRecord(),
                org.daemoxcp.web.system.InterruptedJobNotice.statePackages());
        StringBuilder log = new StringBuilder();
        int ok = 0, total = 0, skipped = 0;
        try {
            for (String line : FileText.read(f).split("\n")) {
                String n = line.trim();
                if (n.isEmpty()) continue;
                if (!org.daemoxcp.web.security.SafeNames.packageName(n)) { log.append("  name ignored: ").append(n).append("\n"); continue; }
                total++;
                if (!shell("pkg info -e \"$1\"", n)) { skipped++; log.append("  ").append(n).append(": not installed, skipped\n"); continue; }
                if (shell("pkg lock -y \"$1\"", n)) { ok++; log.append("  ").append(n).append(": locked again\n"); }
                else log.append("  ").append(n).append(": LOCKING AGAIN FAILED\n");
            }
            if (ok + skipped == total) {
                clearMaintState();
                org.daemoxcp.web.system.InterruptedJobNotice.markRelocked();
                log.append("State cleared.\n");
            }
            else log.append("Some were not locked again: the state stays, it is retried within a minute and at the next start.\n");
        } catch (Exception e) {
            log.append("Restore ERROR: ").append(e.getMessage()).append("\n");
        }
        String msg = "Interrupted maintenance detected " + (atStartup ? "at startup" : "while running") + ": " + ok + "/" + total
                + " packages locked again.\n" + log;
        LOGGER.warning(msg);
        shell("echo \"$(date '+%Y-%m-%d %H:%M:%S') lock restore ($3): $1/$2\" >> /var/log/panel-kafka-health.log 2>/dev/null",
                String.valueOf(ok), String.valueOf(total), atStartup ? "at startup" : "running panel");
        return msg;
    }

    static final String[] SERVICES = {"nginx", "mysql-server", "php_fpm", "kafka", "kafka_connect"};

    /**
     * Each action of handle and the method that answers it, in its group (CLASS-SPLIT.md, stage 3);
     * an action that is not here gets the default's answer.
     */
    static final Map<String, SystemAction> ACTIONS = Map.ofEntries(
            Map.entry("packages_status", SystemPackages::actionPackagesStatus),
            Map.entry("packages_overview", SystemPackages::actionPackagesOverview),
            Map.entry("packages_lock", SystemPackages::actionPackagesLock),
            Map.entry("remove_leftover", SystemPackages::actionRemoveLeftover),
            Map.entry("updates_status", PackageUpdates::actionUpdatesStatus),
            Map.entry("mycnf_validate", Mysql84Config::actionMycnfValidate),
            Map.entry("mycnf_fix_84", Mysql84Config::actionMycnfFix84),
            Map.entry("mysql84_preflight", Mysql84Preflight::actionMysql84Preflight),
            Map.entry("mysql84_backups", Mysql84Backups::actionMysql84Backups),
            Map.entry("mysql84_upgrade", Mysql84Upgrade::actionMysql84Upgrade),
            Map.entry("mysql84_rollback", Mysql84Backups::actionMysql84Rollback),
            Map.entry("mysql84_backup_delete", Mysql84Backups::actionMysql84BackupDelete),
            Map.entry("package_preflight", PackageUpgrade::actionPackagePreflight),
            Map.entry("update_job_status", PackageUpdates::actionUpdateJobStatus),
            // "Update everything" and what the updates page reads around it (UPDATES-LIKE-MAIL.md, stage 4).
            Map.entry("update_everything", UpdateEverything::actionUpdateEverything),
            Map.entry("package_turn", UpdateEverything::actionPackageTurn),
            Map.entry("reboot_state", UpdateEverything::actionRebootState),
            Map.entry("interruption_status", UpdateEverything::actionInterruptionStatus),
            Map.entry("interruption_dismiss", UpdateEverything::actionInterruptionDismiss),
            Map.entry("updates_search", UpdateEverything::actionUpdatesSearch),
            Map.entry("os_patch_status", UpdateEverything::actionOsPatchStatus),
            Map.entry("versions", SystemVersions::actionVersions),
            Map.entry("branch_status", SystemBranch::actionBranchStatus),
            Map.entry("branch_preview", SystemBranch::actionBranchPreview),
            Map.entry("branch_change", SystemBranch::actionBranchChange),
            Map.entry("panel_release", SystemRelease::actionPanelRelease),
            Map.entry("panel_release_check", SystemRelease::actionPanelReleaseCheck),
            Map.entry("panel_release_auto", SystemRelease::actionPanelReleaseAuto),
            Map.entry("panel_update_status", SystemRelease::actionPanelUpdateStatus),
            Map.entry("panel_update_start", SystemRelease::actionPanelUpdateStart),
            Map.entry("report_status", SystemReport::actionReportStatus),
            Map.entry("report_save", SystemReport::actionReportSave),
            Map.entry("report_password_clear", SystemReport::actionReportPasswordClear),
            Map.entry("report_test", SystemReport::actionReportTest),
            Map.entry("report_preview", SystemReport::actionReportPreview),
            Map.entry("report_send", SystemReport::actionReportSend),
            Map.entry("os_versions", SystemFreebsd::actionOsVersions),
            Map.entry("os_instructions", SystemFreebsd::actionOsInstructions),
            Map.entry("os_verify", SystemFreebsd::actionOsVerify),
            Map.entry("be_list", SystemFreebsd::actionBeList),
            Map.entry("be_delete", SystemFreebsd::actionBeDelete),
            Map.entry("jump_status", SystemFreebsd::actionJumpStatus),
            Map.entry("jump_libraries", SystemFreebsd::actionJumpLibraries),
            Map.entry("jump_continue", SystemFreebsd::actionJumpContinue),
            Map.entry("reboot_preview", SystemServer::actionRebootPreview),
            Map.entry("reboot_now", SystemServer::actionRebootNow),
            Map.entry("reboot_cancel", SystemServer::actionRebootCancel),
            Map.entry("site_limits_status", call -> org.daemoxcp.web.system.SiteLimits.status()),
            Map.entry("os_preflight", SystemFreebsd::actionOsPreflight),
            Map.entry("os_prepare", SystemFreebsd::actionOsPrepare),
            // The PHP jails' updates (PHP-JAILS.md stage 6).
            Map.entry("jails_updates_status", SystemJails::actionJailsUpdatesStatus),
            Map.entry("jail_rollback", SystemJails::actionJailRollback),
            Map.entry("jail_release_upgrade", SystemJails::actionJailReleaseUpgrade),
            Map.entry("install_check", SystemInstall::actionInstallCheck),
            Map.entry("panel_door_status", SystemInstall::actionPanelDoorStatus),
            Map.entry("panel_door_check", SystemInstall::actionPanelDoorCheck),
            Map.entry("proxy_status", SystemNetwork::actionProxyStatus),
            Map.entry("proxy_check", SystemNetwork::actionProxyCheck),
            Map.entry("proxy_accept", SystemNetwork::actionProxyAccept),
            Map.entry("panel_port_from", SystemNetwork::actionPanelPortFrom),
            Map.entry("http_redirect_status", SystemNetwork::actionHttpRedirectStatus),
            Map.entry("http_redirect", SystemNetwork::actionHttpRedirect),
            Map.entry("addresses_status", SystemNetwork::actionAddressesStatus),
            Map.entry("addresses_step", SystemNetwork::actionAddressesStep),
            Map.entry("ip_family", SystemNetwork::actionIpFamily),
            Map.entry("time_status", SystemServer::actionTimeStatus),
            Map.entry("time_zone", SystemServer::actionTimeZone),
            Map.entry("time_clock", SystemServer::actionTimeClock),
            Map.entry("dns_status", SystemServer::actionDnsStatus),
            Map.entry("dns_change", SystemServer::actionDnsChange),
            Map.entry("dns_check", SystemServer::actionDnsCheck),
            Map.entry("hand_status", SystemServer::actionHandStatus),
            Map.entry("hand_choose", SystemServer::actionHandChoose),
            Map.entry("panel_name_status", SystemServer::actionPanelNameStatus),
            Map.entry("panel_name", SystemServer::actionPanelName),
            Map.entry("rc_status", SystemServer::actionRcStatus),
            Map.entry("rc_preview", SystemServer::actionRcPreview),
            Map.entry("rc_install", SystemServer::actionRcInstall),
            Map.entry("rc_remove_preview", SystemServer::actionRcRemovePreview),
            Map.entry("rc_remove", SystemServer::actionRcRemove),
            Map.entry("f2b_status", SystemGuard::actionF2bStatus),
            Map.entry("f2b_preview", SystemGuard::actionF2bPreview),
            Map.entry("f2b_install", SystemGuard::actionF2bInstall),
            // The Fail2ban page (28/12/2026).
            Map.entry("bans_status", SystemGuard::actionBansStatus),
            Map.entry("ban_add", SystemGuard::actionBanAdd),
            Map.entry("ban_remove", SystemGuard::actionBanRemove),
            Map.entry("guard_numbers", SystemGuard::actionGuardNumbers),
            Map.entry("guard_ssh", SystemGuard::actionGuardSsh),
            Map.entry("guard_sites", SystemGuard::actionGuardSites),
            Map.entry("never_add", SystemGuard::actionNeverAdd),
            Map.entry("never_remove", SystemGuard::actionNeverRemove));

    /**
     * The longest body: an action and its values (a package's name, a signature, the report's settings, the steps of
     * "Update everything" with the changes its confirmation showed, a line each, at most UpdateEverything.MAX_APPROVED).
     * Beyond it 413, never read further. 20,000 until 21/12/2026: a confirmation that showed a few hundred packages
     * would not have fitted; 200,000 is CronApi's bound, read only after the session and the CSRF token.
     */
    static final int MAX_BODY = 200_000;

    /**
     * In the pages' shape (PAGES-SHAPE.md): another method 405 with Allow in the panel's language, the token in the
     * X-CSRF-Token header only, the body read up to its bound, an action that is not a text or not in ACTIONS refused
     * with 400, an exception no action answered 500 without its text. Until 06/12/2026 another method was refused in
     * English, the body was read whole and measured after, the token came in the body, an unknown action was a 200.
     */
    @Override
    public void handle(HttpExchange exchange) throws IOException {
        ExchangeHelpers.serve(exchange, LOGGER, sessionId -> {
            if (!ExchangeHelpers.csrf(exchange, sessionId)) return;
            JSONObject req = ExchangeHelpers.request(exchange, MAX_BODY);
            if (req == null) return;
            SystemAction handler = req.opt("action") instanceof String a ? ACTIONS.get(a) : null;
            if (handler == null) {
                ExchangeHelpers.fail(exchange, 400, "server.w.System_API.23");
                return;
            }
            String action = req.getString("action");
            // The slow reads without the handlers' lock, one each and a few at once (SlowReads, F58).
            SystemCall call = new SystemCall(exchange, sessionId, req);
            ExchangeHelpers.json(exchange, 200, SlowReads.ACTIONS.contains(action) ? SlowReads.read(action, call, handler) : handler.run(call));
        }, "POST");
    }
}
