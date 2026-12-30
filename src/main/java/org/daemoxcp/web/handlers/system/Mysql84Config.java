package org.daemoxcp.web.handlers.system;

import java.util.logging.Level;
import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.util.FileText;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * my.cnf for MySQL 8.4: checked, the directives 8.4 refuses taken out or replaced, and healed for a new mysqld.
 *
 * <p>Split out of {@link SystemMysql84} (CLASS-SPLIT.md, stage 4).
 */
final class Mysql84Config {

    private Mysql84Config() {}



    /** Removed in 8.4 with no equivalent at all: the only thing to do is remove them. */
    private static final java.util.Set<String> NO_REPLACEMENT_84 = java.util.Set.of(
        "master_info_repository", "relay_log_info_repository",
        "master_info_file", "relay_log_info_file",
        "slave_rows_search_algorithms", "transaction_write_set_extraction",
        "binlog_transaction_dependency_tracking", "log_bin_use_v1_events",
        "character_set_client_handshake", "old_style_user_limits",
        "avoid_temporal_upgrade", "show_old_temporals",
        "keyring_file_data", "keyring_encrypted_file_data",
        "authentication_fido_rp_id", "group_replication_recovery_complete_at"
    );

    /** The action "mycnf_validate". */
    static JSONObject actionMycnfValidate(SystemCall call) throws Exception {
        JSONObject resp;
        resp = checkMycnf(); return resp;
    }

    /** The action "mycnf_fix_84". */
    static JSONObject actionMycnfFix84(SystemCall call) throws Exception {
        JSONObject req = call.req();
        JSONObject resp;
        if (!"FIX".equals(req.optString("confirm", ""))) {
            resp = new JSONObject().put("success", false).put("error", I18n.tr("server.common.confirmMissing"));
        } else {
            resp = fixMycnfFor84();
        }
        return resp;
    }

    /**
     * Pure transformation: input lines -> corrected lines, without touching the filesystem.
     * Kept apart from the I/O on purpose, so the logic can be verified without an installed MySQL.
     * public because it is the only way to test it from outside.
     */
    public static JSONObject transformMycnf(java.util.List<String> lines) {
        java.util.List<String> newLines = new java.util.ArrayList<>();
        StringBuilder log = new StringBuilder();
        int changes = 0;
        for (String line : lines) {
            String t = line.trim();
            // Lines already commented out do not prevent startup: they are left alone.
            if (t.startsWith("#") || t.startsWith(";") || t.isEmpty() || t.startsWith("[")) { newLines.add(line); continue; }

            // Some options are SWITCHES and are written without '=' (skip_host_cache).
            // Skipping the lines without '=' would make them invisible to the fixer while
            // the detector keeps reporting them: the panel would stay stuck on a
            // line that it claims it can fix and never fixes.
            boolean isFlag = !t.contains("=");
            String key = isFlag ? t : t.substring(0, t.indexOf('=')).trim();
            String value = isFlag ? "" : t.substring(t.indexOf('=') + 1).trim();
            // In my.cnf '-' and '_' are equivalent: a single form is compared.
            key = key.replace('-', '_');

            if (value.isEmpty() && !key.equals("skip_host_cache")
                    && (SystemApi.RENAMED_84.containsKey(key) || key.equals("default_authentication_plugin")
                        || key.equals("expire_logs_days") || key.equals("language")
                        || key.equals("group_replication_ip_whitelist"))) {
                // Removed in 8.4 but without a value to carry over: the only correct thing
                // is to remove it, not to invent an empty substitute that would not start anyway.
                newLines.add("# disabled by the panel: " + key + " is removed in MySQL 8.4 and had no value");
                newLines.add("# " + line.trim());
                log.append("  ").append(key).append(" -> ").append(I18n.tr("server.w.mycnfCommentedNoValue")).append("\n");
                changes++;
            } else if (key.equals("default_authentication_plugin")) {
                newLines.add("# fixed by the panel: default_authentication_plugin is removed in MySQL 8.4");
                newLines.add("authentication_policy = " + value);
                log.append("  default_authentication_plugin -> authentication_policy = ").append(value).append("\n");
                changes++;
            } else if (key.equals("expire_logs_days")) {
                long days;
                try { days = Long.parseLong(value.replaceAll("[^0-9]", "")); } catch (Exception e) { days = 7; }
                if (days <= 0) days = 7;
                long sec = days * 86400L;
                newLines.add("# fixed by the panel: expire_logs_days is removed in MySQL 8.2 ("
                        + days + " days = " + sec + " seconds)");
                newLines.add("binlog_expire_logs_seconds = " + sec);
                log.append("  expire_logs_days = ").append(days)
                   .append(" -> binlog_expire_logs_seconds = ").append(sec).append("\n");
                changes++;
            } else if (key.equals("skip_host_cache")) {
                newLines.add("# fixed by the panel: skip_host_cache is removed in MySQL 8.4");
                newLines.add("host_cache_size = 0");
                log.append("  skip_host_cache -> host_cache_size = 0\n");
                changes++;
            } else if (key.equals("language")) {
                newLines.add("# fixed by the panel: language is removed in MySQL 8.4");
                newLines.add("lc_messages_dir = " + value);
                log.append("  language -> lc_messages_dir = ").append(value).append("\n");
                changes++;
            } else if (key.equals("group_replication_ip_whitelist")) {
                newLines.add("# fixed by the panel: group_replication_ip_whitelist is removed in MySQL 8.4");
                newLines.add("group_replication_ip_allowlist = " + value);
                log.append("  group_replication_ip_whitelist -> group_replication_ip_allowlist\n");
                changes++;
            } else if (SystemApi.RENAMED_84.containsKey(key)) {
                // Renamed in 8.0.26 and REMOVED in 8.4: the new name already works
                // on the running 8.0, so it can be fixed now without waiting.
                String newName = SystemApi.RENAMED_84.get(key);
                newLines.add("# fixed by the panel: " + key + " is removed in MySQL 8.4, the current name is " + newName);
                newLines.add(newName + " = " + value);
                log.append("  ").append(key).append(" -> ").append(newName).append("\n");
                changes++;
            } else if (NO_REPLACEMENT_84.contains(key)) {
                newLines.add("# disabled by the panel: " + key + " is removed in MySQL 8.4 and has no replacement");
                newLines.add("# " + line.trim());
                log.append("  ").append(key).append(" -> ").append(I18n.tr("server.w.mycnfCommentedNoRepl")).append("\n");
                changes++;
            } else {
                newLines.add(line);
            }
        }
        return new JSONObject().put("lines", new JSONArray(newLines)).put("changes", changes).put("log", log.toString());
    }



    /**
     * Validates my.cnf WITHOUT starting the server. `mysqld --validate-config` (since 8.0.16)
     * reads the configuration, reports unknown options and exits.
     *
     * It is needed because a my.cnf that is correct "on paper" stays untested until MySQL
     * restarts: without this check an error would be discovered at an unplanned
     * restart, that is at the worst moment.
     */
    private static JSONObject checkMycnf() {
        JSONObject r = new JSONObject();
        String bin = SystemApi.out("which mysqld 2>/dev/null");
        if (bin.isEmpty()) bin = "/usr/local/libexec/mysqld";
        if (!SystemApi.run("test -x \"$1\"", bin)) {
            return r.put("success", false).put("error", I18n.tr("server.w.checkMycnf.1"));
        }
        // su gives the words after the script to mysql's shell as $0, $1...: the program is a value there too.
        String o = SystemApi.out("su -m mysql -c '\"$1\" --validate-config' sh \"$1\" 2>&1", bin);
        // No output = configuration accepted. With a problem, mysqld names it.
        boolean ok = o.isEmpty() || !o.toLowerCase().matches("(?s).*(error|unknown variable|aborting).*");
        r.put("success", ok);
        r.put("output", o.isEmpty() ? I18n.tr("server.w.checkMycnf.3") : o);
        if (!ok) r.put("error", I18n.tr("server.w.checkMycnf.4"));
        return r;
    }

    /**
     * Fixes my.cnf by replacing the options removed in MySQL 8.4 with their equivalents.
     * All the substitutes already exist in 8.0, so the file stays valid right away: the
     * future is not prepared by breaking the present.
     *
     * The file is rewritten in Java line by line, not with sed: this way what changes is
     * under control, a backup copy is kept and the result can be verified.
     */
    private static JSONObject fixMycnfFor84() {
        JSONObject r = new JSONObject();
        java.nio.file.Path f = java.nio.file.Paths.get(SystemApi.MYCNF);
        if (!java.nio.file.Files.exists(f)) {
            return r.put("success", false).put("error", I18n.tr("server.w.fixMycnfFor84.1", java.util.Map.of("mycnf", String.valueOf(SystemApi.MYCNF))));
        }
        StringBuilder log = new StringBuilder();
        java.util.List<String> newLines = new java.util.ArrayList<>();
        int changes = 0;
        try {
            String backup = SystemApi.MYCNF + "." + java.time.LocalDateTime.now()
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".bak";
            if (!SystemApi.run("cp -p \"$1\" \"$2\" && fsync \"$2\"", SystemApi.MYCNF, backup)) {
                return r.put("success", false).put("error", I18n.tr("server.w.fixMycnfFor84.2"));
            }
            log.append(I18n.tr("server.w.mycnfBackup", java.util.Map.of("f", String.valueOf(backup)))).append("\n\n");

            JSONObject t = transformMycnf(FileText.lines(f));
            for (Object o : t.getJSONArray("lines")) newLines.add((String) o);
            changes = t.getInt("changes");
            log.append(t.getString("log"));

            if (changes == 0) {
                SystemApi.run("rm -f \"$1\"", backup);
                return r.put("success", true).put("changes", 0)
                        .put("output", I18n.tr("server.w.fixMycnfFor84.3"));
            }

            // Atomic write: first to a temporary file next to it, then moved into place (replaceMycnf).
            if (!replaceMycnf(java.nio.file.Paths.get(SystemApi.MYCNF), newLines)) {
                return r.put("success", false).put("error", I18n.tr("server.w.fixMycnfFor84.4", java.util.Map.of("backup", String.valueOf(backup))));
            }

            // Check: the fixed file must no longer contain removed options.
            JSONArray remaining = SystemApi.mycnfRemovedIn84();
            log.append("\n").append(I18n.tr("server.w.mycnfFixed", java.util.Map.of("n", String.valueOf(changes)))).append("\n");
            if (remaining.length() == 0) {
                log.append(I18n.tr("server.w.mycnfCheck1")).append("\n");
                // Real test: mysqld reads the file and says whether it accepts it,
                // without starting.
                JSONObject val = checkMycnf();
                log.append(I18n.tr("server.w.mycnfCheck2", java.util.Map.of("res", String.valueOf(val.optBoolean("success", false) ? I18n.tr("server.w.passedUpper") : I18n.tr("server.w.failedFem"))))).append("\n");
                log.append("  ").append(val.optString("output", "")).append("\n");
                if (!val.optBoolean("success", false)) {
                    log.append("\n").append(I18n.tr("server.w.mycnfRejected")).append("\n");
                    log.append("  cp ").append(backup).append(" ").append(SystemApi.MYCNF).append("\n");
                    r.put("success", false).put("changes", changes).put("backup", backup).put("output", log.toString());
                    return r;
                }
                log.append(I18n.tr("server.w.mycnfApplies")).append("\n");
            } else {
                log.append(I18n.tr("server.w.mycnfRemaining", java.util.Map.of("n", String.valueOf(remaining.length())))).append("\n");
            }
            r.put("success", remaining.length() == 0).put("changes", changes)
             .put("backup", backup).put("output", log.toString());
        } catch (Exception e) {
            // Said by its kind, its text (a path, mysqld's words) in the log only (rule r19, PAGES-SHAPE.md).
            SystemApi.LOGGER.log(Level.SEVERE, "Error fixing my.cnf", e);
            r.put("success", false).put("error", org.daemoxcp.web.webserver.ExchangeHelpers.failure(e)).put("output", log.toString());
        }
        return r;
    }

    /**
     * Comments out a directive in my.cnf, leaving a note of why. It is needed by the
     * validation loop: if the new mysqld declares an option unknown, the alternative to
     * removing it is a server that does not start.
     */
    private static boolean commentOutDirective(String name) {
        if (!name.matches("[A-Za-z0-9_-]{1,64}")) return false;
        try {
            java.nio.file.Path f = java.nio.file.Paths.get(SystemApi.MYCNF);
            java.util.List<String> lines = FileText.lines(f);
            java.util.List<String> newLines = new java.util.ArrayList<>();
            boolean touched = false;
            // In my.cnf the separators _ and - are equivalent: both forms must be recognized.
            // A single pass: two replaces in a row would eat each other, because the
            // second would find again the hyphen just inserted by "[_-]".
            String pattern = "^[\\s]*" + name.replaceAll("[_-]", "[_-]") + "[\\s]*([=\\s].*)?$";
            for (String line : lines) {
                if (!line.trim().startsWith("#") && line.matches(pattern)) {
                    newLines.add("# disabled by the panel during the move to 8.4: mysqld no longer recognizes it");
                    newLines.add("# " + line.trim());
                    touched = true;
                } else newLines.add(line);
            }
            if (!touched) return false;
            return replaceMycnf(java.nio.file.Paths.get(SystemApi.MYCNF), newLines);
        } catch (Exception e) {
            SystemApi.LOGGER.log(Level.WARNING, "Cannot comment out " + name + " in my.cnf", e);
            return false;
        }
    }

    /**
     * my.cnf replaced by these lines, 0644, in one step next to it (AtomicReplace). Until 28/11/2026 the three rewrites
     * went through fixed names in /tmp (my.cnf.panel-84, -84fix, -84add): measured on the VM, a file made there first
     * by user nobody became my.cnf, owned by nobody, who could then write MySQL's configuration.
     */
    static boolean replaceMycnf(java.nio.file.Path target, java.util.List<String> lines) {
        try {
            org.daemoxcp.web.system.AtomicReplace.textKeepingRights(target, String.join("\n", lines) + "\n", "rw-r--r--");
            return true;
        } catch (Exception e) {
            SystemApi.LOGGER.log(Level.WARNING, "my.cnf not replaced: " + e.getMessage());
            return false;
        }
    }

    /** Inserts a directive right after [mysqld], if it is not there yet. */
    static boolean addMysqldDirective(String line, String comment) {
        try {
            java.nio.file.Path f = java.nio.file.Paths.get(SystemApi.MYCNF);
            java.util.List<String> lines = FileText.lines(f);
            String key = line.split("=")[0].trim();
            for (String r : lines) {
                if (!r.trim().startsWith("#") && r.trim().startsWith(key)) return true; // already present
            }
            java.util.List<String> newLines = new java.util.ArrayList<>();
            boolean added = false;
            for (String r : lines) {
                newLines.add(r);
                if (!added && r.trim().equalsIgnoreCase("[mysqld]")) {
                    newLines.add("# " + comment);
                    newLines.add(line);
                    added = true;
                }
            }
            if (!added) return false;
            return replaceMycnf(java.nio.file.Paths.get(SystemApi.MYCNF), newLines);
        } catch (Exception e) {
            SystemApi.LOGGER.log(Level.WARNING, "Cannot add " + line + " to my.cnf", e);
            return false;
        }
    }

    /**
     * Makes the NEW mysqld accept my.cnf. Every option it declares unknown
     * is commented out and it tries again. The loop is limited: if after ten rounds it
     * still does not accept it, the problem is not a list of options and must be looked
     * at by hand.
     */
    static boolean healConfigForNewMysqld(KafkaJob job) {
        for (int attempt = 1; attempt <= 10; attempt++) {
            JSONObject v = checkMycnf();
            if (v.optBoolean("success", false)) {
                job.appendLog("    " + (attempt > 1 ? I18n.tr("server.w.my84.acceptedAfter", java.util.Map.of("n", String.valueOf(attempt - 1))) : I18n.tr("server.w.my84.accepted")));
                return true;
            }
            String o = v.optString("output", "");
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("unknown (?:variable|option) '?-{0,2}([A-Za-z0-9_-]+)").matcher(o);
            if (!m.find()) {
                job.appendLog(I18n.tr("server.w.healConfigForNewMysqld.1"));
                for (String l : o.split("\n")) if (!l.trim().isEmpty()) job.appendLog("      " + l);
                return false;
            }
            String name = m.group(1);
            job.appendLog(I18n.tr("server.w.healConfigForNewMysqld.2", java.util.Map.of("name", String.valueOf(name))));
            if (!commentOutDirective(name)) {
                job.appendLog(I18n.tr("server.w.healConfigForNewMysqld.3"));
                return false;
            }
        }
        job.appendLog(I18n.tr("server.w.healConfigForNewMysqld.4"));
        return false;
    }
}
