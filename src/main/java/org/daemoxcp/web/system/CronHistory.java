package org.daemoxcp.web.system;

import java.time.LocalDateTime;
import java.time.Month;
import java.time.ZonedDateTime;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * What cron ran, read from its log: the lines in both of syslog's formats, a crontab's history.
 *
 * <p>Split out of {@link CronManagement} (CLASS-SPLIT.md, stage 4).
 */
public final class CronHistory {

    private CronHistory() {}


    /** classic syslogd: "Oct  2 18:00:00 host /usr/sbin/cron[123]: (root) CMD (command)". */
    private static final Pattern LINE_BSD = Pattern.compile(
            "^([A-Z][a-z]{2}) +(\\d{1,2}) (\\d{2}):(\\d{2}):(\\d{2}) \\S+ \\S*cron\\[(\\d+)\\]: \\((\\S+)\\) CMD \\((.*)\\)$");
    /** syslogd -O rfc5424: "2026-10-02T18:00:00.123+02:00 host /usr/sbin/cron 123 - - (root) CMD (command)". */
    private static final Pattern LINE_5424 = Pattern.compile(
            "^(?:<\\d+>1 )?(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2})(?:\\.\\d+)?(Z|[+-]\\d{2}:\\d{2}) \\S+ \\S*cron (\\d+) \\S+ (?:-|\\[.*?\\]) \\((\\S+)\\) CMD \\((.*)\\)$");

    // ===================== History, from the cron log =====================

    /** A run written by cron in /var/log/cron. */
    record LogEntry(String when, String user, String command, String pid) {}

    /** The runs in the log, oldest first. Classic dates have no year: the right one is taken. */
    static List<LogEntry> entries(String log, ZonedDateTime now) {
        List<LogEntry> v = new ArrayList<>();
        if (log == null) return v;
        for (String line : log.split("\n")) {
            Matcher m = LINE_BSD.matcher(line);
            if (m.matches()) {
                try {
                    Month month = null;
                    for (Month x : Month.values())
                        if (x.getDisplayName(TextStyle.SHORT, Locale.ENGLISH).equals(m.group(1))) month = x;
                    if (month == null) continue;
                    LocalDateTime t = LocalDateTime.of(now.getYear(), month, Integer.parseInt(m.group(2)),
                            Integer.parseInt(m.group(3)), Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)));
                    if (t.isAfter(now.toLocalDateTime().plusDays(1))) t = t.minusYears(1);
                    v.add(new LogEntry(CronManagement.ISO.format(t.atZone(now.getZone())), m.group(7), m.group(8), m.group(6)));
                } catch (Exception e) { /* impossible date (February 29 in the wrong year): skipped */ }
                continue;
            }
            m = LINE_5424.matcher(line);
            if (m.matches()) {
                try {
                    ZonedDateTime t = ZonedDateTime.parse(m.group(1) + m.group(2), CronManagement.ISO).withZoneSameInstant(now.getZone());
                    v.add(new LogEntry(CronManagement.ISO.format(t), m.group(4), m.group(5), m.group(3)));
                } catch (Exception e) { /* skipped */ }
            }
        }
        return v;
    }

    public static CronManagement.Reply history(String name) {
        synchronized (CronManagement.class) {
            try {
                if (name == null || !CronManagement.USER_PATTERN.matcher(name).matches()) return CronManagement.error(400, I18n.tr("server.cronJobs.badUser"));
                List<LogEntry> all = entries(CronManagement.os.log(), CronManagement.now());
                JSONArray out = new JSONArray();
                for (int k = all.size() - 1; k >= 0 && out.length() < 200; k--) {
                    LogEntry v = all.get(k);
                    if (v.user().equals(name))
                        out.put(new JSONObject().put("when", v.when()).put("command", v.command()).put("pid", v.pid()));
                }
                return CronManagement.ok(new JSONObject().put("user", name).put("entries", out));
            } catch (Exception e) {
                CronManagement.LOGGER.log(java.util.logging.Level.WARNING, "Reading cron's log failed", e);
                return CronManagement.error(500, I18n.tr("server.cronJobs.logFailed", Map.of("error", CronManagement.kind(e))));
            }
        }
    }
}
