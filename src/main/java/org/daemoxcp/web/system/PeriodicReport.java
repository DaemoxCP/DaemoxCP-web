package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONObject;
import org.daemoxcp.web.Main;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The periodic report that the panel sends to itself.
 *
 * <p><strong>Why it exists:</strong> the panel's tabs say everything, but only to whoever
 * opens them. A server that works is almost never opened, and the things to do — a vulnerability
 * that finally has a fix, a certificate about to expire, a release that goes out of
 * support — arrive without anyone watching.
 *
 * <h2>Three principles</h2>
 * <ol>
 *   <li><strong>At the top goes what there is to do, not the state.</strong> If there is nothing to
 *       do, the message says so in one line: a report that always looks the same stops being
 *       read, and the day it contains something nobody notices.</li>
 *   <li><strong>Sending goes through an SMTP server that you choose.</strong> This is a web
 *       server: it has no mail of its own. The mail panel delivers with {@code sendmail(1)}
 *       because it runs on the mail server; here that path does not exist and the credentials are
 *       provided by whoever installs the panel.</li>
 *   <li><strong>The outcome is verified and logged.</strong> "Accepted by the SMTP server" is not
 *       "delivered", and the panel writes down the difference instead of saying that it worked.</li>
 * </ol>
 *
 * <h2>What was NOT copied from the mail panel</h2>
 * <ul>
 *   <li>There, collecting the vulnerabilities does {@code pkg audit -F | tail -40}: the tail
 *       <strong>cuts silently</strong> when there are many vulnerable packages, and they would be
 *       missing from the report without anything saying so. Here
 *       {@link SystemStatus#vulnerabilityDetails()} is used, which compares its own list with the
 *       totals that {@code pkg audit} prints by itself and refuses to report it if they do not match.</li>
 *   <li>There, a failed send is retried at the next check, that is every quarter of an hour,
 *       forever. Here a failure waits {@link #HOURS_AFTER_FAILURE} hours before
 *       trying again: an SMTP server that rejects the credentials would reject them 96 times a
 *       day, and someone else would notice before you.</li>
 * </ul>
 *
 * <h2>When it goes out (26/11/2026)</h2>
 * At the chosen hour, in the server's time zone: every day, every Monday, or on the 1st of every month. Until then the
 * check was "N hours since the last one, and not before the hour": weekly went out every six days, a day earlier each
 * week, and a test sent at 15:00 moved every later report to 15:00. Now each period has its moment, {@link #slot}, and
 * the report goes out once per moment: if the panel was off, as soon as it is back, once. A send from the page ("Send
 * now") does not touch this schedule nor its last outcome. Two sends never run at once. The instants are saved in UTC;
 * those of earlier versions, local time without a zone, are read as the server's time.
 *
 * <h2>Its parts (CLASS-SPLIT.md, stage 4)</h2>
 * This class keeps the settings, the schedule, the preview and the send, one at a time. What the report says is gathered
 * by {@link ReportData}, and the email is written from it by {@link ReportMail}, as DaemoxCP Mail writes its own.
 */
public final class PeriodicReport {
    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(PeriodicReport.class.getName());


    /** Date and time in the format of the report's language. */
    static DateTimeFormatter data() {
        return DateTimeFormatter.ofPattern(I18n.tr("server.report.dateTime"));
    }
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    /** After a failed send, the next try comes no sooner than this many hours. */
    static final int HOURS_AFTER_FAILURE = 6;

    private final ScheduledExecutorService scheduler;

    public PeriodicReport() {
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "periodic-report");
            t.setDaemon(true);
            return t;
        });
    }

    /** Every quarter of an hour it checks whether it is time. The real work happens rarely. */
    public void start() {
        scheduler.scheduleAtFixedRate(this::tick, 120, 900, TimeUnit.SECONDS);
        LOGGER.info("[Report] Scheduler started (checks every 15 minutes whether it is time)");
    }

    public void stop() {
        scheduler.shutdownNow();
        try { scheduler.awaitTermination(2, TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    // ===================== settings =====================

    static String setting(String key, String fallback) {
        try { return Main.dbManager.setting(key, fallback); }
        catch (Exception e) { return fallback; }
    }

    private static boolean saveSetting(String key, String value) {
        try { return Main.dbManager.saveSetting(key, value); }
        catch (Exception e) { return false; }
    }

    /** The SMTP settings: the password comes from root's secrets file, never from the database. */
    public static SmtpClient.Settings smtpSettings() {
        SmtpClient.Settings i = new SmtpClient.Settings();
        i.host = setting("smtp_host", "");
        try { i.port = Integer.parseInt(setting("smtp_port", "587").trim()); } catch (Exception e) { i.port = 587; }
        i.security = setting("smtp_security", "starttls");
        i.user = setting("smtp_user", "");
        i.password = org.daemoxcp.web.security.PanelSecrets.smtpPassword();
        i.sender = setting("smtp_sender", "");
        i.senderName = setting("smtp_sender_name", "");
        return i;
    }

    /**
     * The state, for the tab.
     *
     * <p>The password <strong>never leaves here</strong>: in its place goes a yes/no. A
     * password that goes back to the browser to fill a field ends up in the history, in the
     * cache and in any extension that reads the page, and it serves no purpose: whoever has to
     * change it types it again.
     */
    public static JSONObject status() {
        JSONObject r = new JSONObject().put("success", true)
                .put("active", "1".equals(setting("report_enabled", "0")))
                .put("host", setting("smtp_host", ""))
                .put("port", setting("smtp_port", "587"))
                .put("security", setting("smtp_security", "starttls"))
                .put("user", setting("smtp_user", ""))
                .put("passwordSet", !org.daemoxcp.web.security.PanelSecrets.smtpPassword().isEmpty())
                .put("sender", setting("smtp_sender", ""))
                .put("senderName", setting("smtp_sender_name", ""))
                // what the message carries when the name is left empty: the panel's, in the language of the report
                .put("senderNameDefault", PanelMail.senderName(I18n.current(), PanelMail.serverName()))
                .put("recipient", setting("report_to", ""))
                .put("frequency", setting("report_freq", "weekly"))
                .put("hour", setting("report_hour", "7"))
                .put("lastSent", setting("report_last", ""))
                .put("lastOutcome", setting("report_last_result", ""))
                .put("lastAttempt", setting("report_last_try", ""));
        r.put("next", describeNext(r));
        return r;
    }

    private static String describeNext(JSONObject s) {
        if (!s.getBoolean("active")) return I18n.tr("server.report.describeNext.1");
        String freq = s.getString("frequency");
        ZoneId zone = ZoneId.systemDefault();
        Instant last = instant(s.getString("lastSent"), zone);
        String every = "daily".equals(freq) ? I18n.tr("server.report.freq.daily")
                    : "monthly".equals(freq) ? I18n.tr("server.report.freq.monthly") : I18n.tr("server.report.freq.weekly");
        String outcome = s.getString("lastOutcome");
        int hour;
        try { hour = Integer.parseInt(s.getString("hour").trim()); } catch (Exception e) { hour = 7; }
        return I18n.tr("server.report.next.when", java.util.Map.of("freq", every, "h", String.format("%02d", hour), "zone", zone.getId()))
                + " " + (last == null ? I18n.tr("server.report.next.never")
                               : I18n.tr("server.report.next.last", java.util.Map.of("t", last.atZone(zone).format(data()))))
                + (outcome.startsWith(FAILED) || outcome.equals(SENDING)
                   ? " " + I18n.tr("server.report.next.failed", java.util.Map.of("res", outcome.equals(SENDING) ? I18n.tr("server.report.next.interrupted")
                           : outcome.substring(FAILED.length()), "h", String.valueOf(HOURS_AFTER_FAILURE)))
                   : outcome.startsWith(REFUSED)
                   ? " " + I18n.tr("server.report.next.refused", java.util.Map.of("res", outcome.substring(REFUSED.length())))
                   : "");
    }

    /**
     * Saves everything, validating each field.
     *
     * <p>The addresses end up in a header of the message: a line break inside an
     * address would allow adding other headers, which is the classic way of turning a
     * mail form into a relay for anyone. The check is in
     * {@link SmtpClient.Settings#validation()} and here the recipient is added.
     *
     * <p>The password is updated <strong>only if a new one arrives</strong>: the tab never
     * reads it back, so an empty field means "leave it as it is", not "delete it". To
     * delete it there is {@code clearPassword}.
     */
    public static JSONObject saveSettings(JSONObject c) {
        JSONObject r = new JSONObject();
        String host = c.optString("host", "").trim();
        // An IPv6 address kept short and without brackets (HostLiteral): the same address, the same text.
        if (org.daemoxcp.web.util.HostLiteral.field(host) != null) host = org.daemoxcp.web.util.HostLiteral.field(host);
        String portText = c.optString("port", "587").trim();
        String security = c.optString("security", "starttls").trim();
        String user = c.optString("user", "").trim();
        String password = c.optString("password", "");
        String sender = c.optString("sender", "").trim();
        String name = c.optString("senderName", "").trim();
        String recipient = c.optString("recipient", "").trim();
        String frequency = c.optString("frequency", "weekly").trim();
        String current = c.optString("hour", "7").trim();
        boolean active = c.optBoolean("active", false);

        int port;
        try { port = Integer.parseInt(portText); }
        catch (Exception e) { return r.put("success", false).put("error", I18n.tr("server.report.saveSettings.1")); }

        SmtpClient.Settings i = new SmtpClient.Settings();
        i.host = host; i.port = port; i.security = security; i.user = user;
        // If no new password arrives, the one already saved counts for the validation:
        // otherwise "user without password" would be reported at every save.
        i.password = password.isEmpty() ? org.daemoxcp.web.security.PanelSecrets.smtpPassword() : password;
        i.sender = sender; i.senderName = name;
        if (!SmtpClient.isValidSenderName(name))
            return r.put("success", false).put("error", I18n.tr("server.report.saveSettings.badName"));
        String error = i.validation();
        if (error != null) return r.put("success", false).put("error", error);

        if (!recipient.isEmpty() && !SmtpClient.isValidEmail(recipient))
            return r.put("success", false).put("error", I18n.tr("server.report.saveSettings.2"));
        if (active && recipient.isEmpty())
            return r.put("success", false).put("error", I18n.tr("server.report.saveSettings.3"));
        if (active && host.isEmpty())
            return r.put("success", false).put("error", I18n.tr("server.report.saveSettings.4"));
        if (!java.util.List.of("daily", "weekly", "monthly").contains(frequency))
            return r.put("success", false).put("error", I18n.tr("server.report.saveSettings.5"));
        int h;
        try { h = Integer.parseInt(current); }
        catch (Exception e) { return r.put("success", false).put("error", I18n.tr("server.report.saveSettings.6")); }
        if (h < 0 || h > 23) return r.put("success", false).put("error", I18n.tr("server.report.saveSettings.7"));

        // In clear text towards a machine that is not this one: it is refused. The login password of
        // an SMTP server would travel readable over a network you do not control.
        if ("none".equals(security) && !user.isEmpty() && !SmtpClient.isLocal(host))
            return r.put("success", false)
                    .put("error", I18n.tr("server.report.saveSettings.8", java.util.Map.of("host", String.valueOf(host))));

        boolean ok = saveSetting("smtp_host", host)
                & saveSetting("smtp_port", String.valueOf(port))
                & saveSetting("smtp_security", security)
                & saveSetting("smtp_user", user)
                & saveSetting("smtp_sender", sender)
                // empty stays empty: the message then carries the panel's name in the language of the report
                & saveSetting("smtp_sender_name", name)
                & saveSetting("report_to", recipient)
                & saveSetting("report_freq", frequency)
                & saveSetting("report_hour", String.valueOf(h))
                & saveSetting("report_enabled", active ? "1" : "0")
                // The automatic report starts without a request: it is written in the language of whoever set it up.
                & saveSetting("report_lang", I18n.current());
        if (!password.isEmpty()) {
            try { org.daemoxcp.web.security.PanelSecrets.setSmtpPassword(password); }
            catch (RuntimeException e) { ok = false; }
        }
        if (!ok) return r.put("success", false)
                .put("error", I18n.tr("server.report.saveSettings.9"));

        return status().put("success", true).put("note", active
                ? I18n.tr("server.report.saveSettings.10", java.util.Map.of("recipient", String.valueOf(recipient)))
                : I18n.tr("server.report.saveSettings.11"));
    }

    /** The saved recipient, for whoever asks to send without giving one. */
    public static String savedRecipient() { return setting("report_to", ""); }

    /** Deletes the saved password. It exists because an empty field means "do not touch it". */
    public static JSONObject clearPassword() {
        boolean ok;
        try { org.daemoxcp.web.security.PanelSecrets.setSmtpPassword(""); ok = true; }
        catch (RuntimeException e) { ok = false; }
        return new JSONObject().put("success", ok)
                .put("note", ok ? I18n.tr("server.report.clearPassword.1") : "")
                .put("error", ok ? "" : I18n.tr("server.report.clearPassword.2"));
    }

    /** The connection and the authentication, without sending anything. */
    public static JSONObject testSmtp() {
        return SmtpClient.probe(smtpSettings());
    }

    // ===================== when to send =====================

    private void tick() {
        try {
            if (!"1".equals(setting("report_enabled", "0"))) return;
            String a = setting("report_to", "");
            if (a.isEmpty()) return;
            if (!isTime()) return;
            // The language of whoever set the report up; settings saved before it was recorded: the panel's language.
            String lang = setting("report_lang", "");
            I18n.setCurrent(lang.isEmpty() ? panelLanguage() : lang);
            JSONObject outcome;
            try { outcome = send(a, true); }
            finally { I18n.clearCurrent(); }
            // The log is in English: the outcome's own words stay in the page, the code says what happened.
            boolean done = outcome.optBoolean("success"), busy = outcome.optBoolean("busy");
            String said = "[Report] automatic send: " + (done ? "done" : busy ? "skipped, another send is running"
                    : "FAILED" + (outcome.optBoolean("permanent") ? " (refused for good, next try at the next scheduled time)" : ""));
            if (done || busy) LOGGER.info(said); else LOGGER.warning(said);
        } catch (Throwable e) {
            // Throwable: an Error escaping here would stop the scheduler for good, silently.
            LOGGER.warning("[Report] periodic check error: " + e.getClass().getSimpleName());
        }
    }

    /** The panel's language (the first administrator's), or English. */
    static String panelLanguage() {
        try {
            String l = Main.dbManager == null ? null : Main.dbManager.getPanelLanguage();
            return l == null || l.isBlank() ? "en" : l;
        } catch (Exception e) {
            return "en";
        }
    }

    /**
     * The start of the period {@code now} is in: today at the hour (daily), Monday at the hour (weekly), the 1st at the
     * hour (monthly), in {@code now}'s time zone. Before that moment, the period before. Pure.
     */
    static ZonedDateTime slot(String frequency, int hour, ZonedDateTime now) {
        ZonedDateTime at;
        switch (frequency == null ? "" : frequency) {
            case "daily" -> {
                at = now.toLocalDate().atTime(hour, 0).atZone(now.getZone());
                if (now.isBefore(at)) at = now.toLocalDate().minusDays(1).atTime(hour, 0).atZone(now.getZone());
            }
            case "monthly" -> {
                at = now.toLocalDate().withDayOfMonth(1).atTime(hour, 0).atZone(now.getZone());
                if (now.isBefore(at)) at = now.toLocalDate().withDayOfMonth(1).minusMonths(1).atTime(hour, 0).atZone(now.getZone());
            }
            default -> {
                java.time.LocalDate monday = now.toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                at = monday.atTime(hour, 0).atZone(now.getZone());
                if (now.isBefore(at)) at = monday.minusWeeks(1).atTime(hour, 0).atZone(now.getZone());
            }
        }
        return at;
    }

    /** A saved instant: UTC ("...Z") from this version, local time without a zone (the server's) from earlier ones. */
    static Instant instant(String text, ZoneId zone) {
        if (text == null || text.isBlank()) return null;
        try {
            return Instant.parse(text.trim());
        } catch (Exception notUtc) {
            try {
                return LocalDateTime.parse(text.trim(), ISO).atZone(zone).toInstant();
            } catch (Exception unreadable) {
                return null;
            }
        }
    }

    /**
     * True if the automatic report is due: it was not sent in the current period, and the last attempt is not waiting.
     * After a failure the next try comes {@link #HOURS_AFTER_FAILURE} hours later; after a refusal for good (a 5xx: the
     * same message would be refused again) at the next period; an attempt that never ended ("sending": the panel stopped
     * halfway) counts as a failure. Pure.
     */
    static boolean isTime(String frequency, String hourText, String lastText, String lastTryText, String lastOutcome,
                          ZonedDateTime now) {
        int hour;
        try { hour = Integer.parseInt(hourText.trim()); } catch (Exception e) { hour = 7; }
        if (hour < 0 || hour > 23) hour = 7;
        Instant start = slot(frequency, hour, now).toInstant();
        Instant last = instant(lastText, now.getZone());
        if (last != null && !last.isBefore(start)) return false;          // already sent in this period
        Instant tried = instant(lastTryText, now.getZone());
        String outcome = lastOutcome == null ? "" : lastOutcome;
        if (tried != null && !tried.isAfter(now.toInstant())) {
            if (outcome.startsWith(REFUSED) && !tried.isBefore(start)) return false;
            if ((outcome.startsWith(FAILED) || outcome.startsWith(REFUSED) || outcome.equals(SENDING))
                    && java.time.Duration.between(tried, now.toInstant()).toHours() < HOURS_AFTER_FAILURE) return false;
        }
        return true;
    }

    // The outcomes saved in report_last_result: codes, put in words by the page (describeNext).
    static final String SUCCEEDED = "succeeded";
    static final String FAILED = "failed: ";
    static final String REFUSED = "refused: ";
    static final String SENDING = "sending";

    private boolean isTime() {
        return isTime(setting("report_freq", "weekly"), setting("report_hour", "7"),
                setting("report_last", ""), setting("report_last_try", ""),
                setting("report_last_result", ""), ZonedDateTime.now());
    }

    // ===================== sending =====================

    /**
     * The email that would be sent, without sending it: who it comes from and its subject as the recipient will see them
     * (they are the first thing they read), and its text version.
     */
    public static JSONObject preview() {
        try {
            JSONObject data = ReportData.reportData();
            String lang = I18n.current(), server = PanelMail.serverName();
            String recipient = setting("report_to", ""), sender = setting("smtp_sender", "");
            String name = setting("smtp_sender_name", "");
            PanelMail.Message m = ReportMail.message(new ReportMail.Context(lang, server,
                    recipient.isEmpty() ? I18n.tr("server.report.preview.2") : recipient, true,
                    setting("report_freq", "weekly"), ZonedDateTime.now()), data);
            return new JSONObject().put("success", true)
                    .put("from", sender.isEmpty() ? I18n.tr("server.report.preview.1")
                            : (name.isEmpty() ? PanelMail.senderName(lang, server) : name) + " <" + sender + ">")
                    .put("subject", m.subject())
                    .put("text", m.text())
                    .put("thingsToDo", data.optJSONArray("todo") == null
                            ? 0 : data.getJSONArray("todo").length());
        } catch (Exception e) {
            LOGGER.log(java.util.logging.Level.WARNING, "the report's preview not composed", e);
            return new JSONObject().put("success", false)
                    .put("error", I18n.tr("server.report.preview.3", java.util.Map.of("kind", e.getClass().getSimpleName())));
        }
    }

    /** One send at a time: the automatic one and the page's never together. */
    private static final java.util.concurrent.locks.ReentrantLock SENDING_NOW = new java.util.concurrent.locks.ReentrantLock();

    /** "Send now" from the page: the same report, without touching the automatic schedule nor its last outcome. */
    public static JSONObject sendNow(String recipient) {
        return send(recipient, false);
    }

    /**
     * Collects the data, composes the report and sends it. {@code automatic}: the scheduled report, which records its
     * attempt BEFORE sending (if the panel stops halfway, it does not start again at once) and its outcome after.
     */
    static JSONObject send(String recipient, boolean automatic) {
        JSONObject r = new JSONObject().put("recipient", recipient);
        if (!SENDING_NOW.tryLock()) return r.put("success", false).put("busy", true).put("error", I18n.tr("server.report.busy"));
        try {
            if (automatic) {
                saveSetting("report_last_try", Instant.now().toString());
                saveSetting("report_last_result", SENDING);
            }
            if (!SmtpClient.isValidEmail(recipient))
                return failed(r, automatic, I18n.tr("server.report.sendNow.1"), true);
            JSONObject data;
            try { data = ReportData.reportData(); }
            catch (Exception e) {
                return failed(r, automatic, I18n.tr("server.report.sendNow.2", java.util.Map.of("message", e.getClass().getSimpleName())), false);
            }
            SmtpClient.Settings i = smtpSettings();
            // The server's name is the panel's (panel_host), as in DaemoxCP Mail: hostname(1) is often a provider's
            // default, which says nothing to whoever reads the subject.
            PanelMail.Message message = ReportMail.message(new ReportMail.Context(I18n.current(), PanelMail.serverName(),
                    recipient, automatic, setting("report_freq", "weekly"), ZonedDateTime.now()), data);

            JSONObject outcome = SmtpClient.send(i, recipient, message);
            r.put("subject", message.subject()).put("body", message.text()).put("sender", i.sender)
             .put("thingsToDo", data.optJSONArray("todo") == null ? 0 : data.getJSONArray("todo").length())
             .put("dialog", outcome.optString("dialog", ""));
            if (outcome.optBoolean("success")) {
                Instant now = Instant.now();
                if (automatic) {
                    saveSetting("report_last", now.toString());
                    saveSetting("report_last_result", SUCCEEDED);
                }
                return r.put("success", true).put("when", now.atZone(ZoneId.systemDefault()).format(data()))
                        .put("note", outcome.optString("note"));
            }
            return failed(r, automatic, outcome.optString("error", I18n.tr("server.report.sendNow.3")), outcome.optBoolean("permanent"));
        } finally {
            SENDING_NOW.unlock();
        }
    }

    /** A failure: in the answer and, for the automatic report, in its last outcome (refused for good, or to retry). */
    private static JSONObject failed(JSONObject r, boolean automatic, String error, boolean permanent) {
        if (automatic) saveSetting("report_last_result", (permanent ? REFUSED : FAILED) + error);
        return r.put("success", false).put("error", error).put("permanent", permanent);
    }
}
