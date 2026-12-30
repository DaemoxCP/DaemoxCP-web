package org.daemoxcp.web.system;

import java.sql.ResultSet;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * What the report says, gathered: above all what there is to do, each measurement that failed as something that
 * could not be checked, the panel's certificate, the dates of the support table, Cloudflare's lists.
 *
 * <p>Split out of {@link PeriodicReport} (CLASS-SPLIT.md, stage 4).
 */
final class ReportData {
    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(ReportData.class.getName());


    private ReportData() {}

    /**
     * After how many hours a package catalog stops being a point of comparison.
     *
     * <p>Seven days: how long a weekly report lasts. The age is that of the publication
     * of the catalog on the pkg server (see {@link SystemStatus#catalog()}), not of the last
     * check. A catalog published more than seven days ago means that pkg update has not
     * run since then, or that nothing new has come out on the server: without going to the network
     * the two cannot be told apart, and this report does not go to the network. That is why it is a hint,
     * not an alarm, until it becomes really old.
     */
    static final long OLD_CATALOG_HOURS = 24 * 7;

    /**
     * After how many hours the vulnerability database is no longer credible.
     *
     * <p>Two days: {@code /etc/periodic/security/410.pkg-audit} updates it every night with
     * {@code pkg audit -F}. Beyond 48 hours it is not that the data is old: it is that that nightly
     * job is not running, and that is the thing to know.
     */
    static final long OLD_VULN_HOURS = 48;

    /**
     * A thing to do, as DaemoxCP Mail writes them (REPORT-LIKE-MAIL.md): a short title that says what to do, the sentence
     * that says what happened, and where in the panel it is done.
     */
    private static void addToDo(JSONArray where, int urgency, String title, String what, String panelPlace) {
        where.put(new JSONObject().put("urgency", urgency).put("title", title).put("what", what).put("where", panelPlace));
    }

    /**
     * Collects everything that ends up in the report, and above all <strong>what there is to
     * do</strong>.
     *
     * <p>Every measurement that fails becomes an entry "I could not check" instead of
     * disappearing: a report that is silent because the check failed is indistinguishable from a
     * report that is silent because everything is fine, and they are two opposite things.
     */
    public static JSONObject reportData() { return reportData(null); }

    /**
     * For a report that is sent: pkg's catalog and the list of the vulnerabilities are asked again first, so that its
     * numbers are of now (until 28/12/2026 only DaemoxCP Mail did it, and here an email could judge on a list of days
     * before). catalogWait: how long the catalog is waited for, at most; null for the preview, which only reads.
     */
    static JSONObject reportData(Integer catalogWait) {
        JSONObject r = new JSONObject();
        JSONArray toDo = new JSONArray();
        boolean automatic = catalogWait != null && catalogWait > CatalogRefresh.PAGE_WAIT_SECONDS;
        if (catalogWait != null) {
            r.put("catalogAsked", CatalogRefresh.refresh(catalogWait).word());
            // A site that does not answer is asked again before saying so: nobody waits for the automatic send.
            VulnerabilityList.Download list = VulnerabilityList.download(automatic ? 3 : 1, java.time.Duration.ofSeconds(60));
            r.put("vulnListAsked", list.done());
            if (!list.done())
                addToDo(toDo, 2, I18n.tr("mail.report.title.vulnDbNotDownloaded"), I18n.tr("server.report.todo.vulnListNotDownloaded", java.util.Map.of("why", list.why())),
                        I18n.tr("server.report.where.updates"));
        }

        // --- system ---
        JSONObject v = SystemStatus.version();
        r.put("system", v);
        if (v.optBoolean("measured")) {
            if (v.optBoolean("restartNeeded"))
                addToDo(toDo, 1, I18n.tr("mail.report.title.restart"), I18n.tr("server.report.todo.reboot", java.util.Map.of("inst", String.valueOf(v.optString("kernelInstalled")), "run", String.valueOf(v.optString("kernelRunning")))), I18n.tr("server.report.reportData.1"));
        } else {
            addToDo(toDo, 3, I18n.tr("mail.report.title.versionUnchecked"), I18n.tr("server.report.todo.noVersion", java.util.Map.of("err", String.valueOf(shorten(v.optString("error"), 300)))), I18n.tr("server.report.reportData.3"));
        }
        JSONObject sup = SystemStatus.supportOf(v.optString("series", ""));
        r.put("support", sup);
        if (sup.optBoolean("known")) {
            long g = sup.optLong("daysToEnd", -1);
            if (sup.optBoolean("lapsed"))
                addToDo(toDo, 0, I18n.tr("mail.report.title.endOfSupportPassed"), I18n.tr("server.report.todo.eol", java.util.Map.of("date", tableDate(sup.optString("endOfSupport")))),
                        I18n.tr("server.report.reportData.2"));
            else if (g >= 0 && g < 120)
                addToDo(toDo, g < 45 ? 1 : 3, I18n.tr("mail.report.title.endOfSupport"), I18n.tr("server.report.todo.eolSoon", java.util.Map.of("g", String.valueOf(g), "date", tableDate(sup.optString("endOfSupport")))),
                        I18n.tr("server.report.reportData.2"));
        }

        // --- base system patches ---
        JSONObject patch = SystemStatus.patchLevel();
        r.put("patchBase", patch);
        // At p0 (the release as it came out) there is something to apply only if patches came out since: a release out a
        // few days ago usually has none yet, and calling it urgent was a false alarm.
        if (patch.optBoolean("measured") && patch.optBoolean("noPatch"))
            addToDo(toDo, releaseOlderThanDays(patch.optString("release"), 30) ? 1 : 3, I18n.tr("mail.report.title.patches"),
                    I18n.tr("server.report.todo.noPatch", java.util.Map.of("l", String.valueOf(patch.optString("level")))), I18n.tr("server.report.reportData.3"));

        // --- packages ---
        JSONObject pk = SystemStatus.packages();
        r.put("packages", pk);
        if (!pk.optBoolean("measured"))
            addToDo(toDo, 3, I18n.tr("mail.report.title.packagesUnchecked"), I18n.tr("server.report.todo.noCount", java.util.Map.of("err", String.valueOf(shorten(pk.optString("error"), 300)))), I18n.tr("server.report.reportData.3"));
        else if (pk.optInt("toUpdate") > 0)
            addToDo(toDo, 2, I18n.trn("mail.report.title.updates", pk.optInt("toUpdate"), java.util.Map.of()), pk.optInt("toUpdate") == 1
                        ? I18n.tr("server.report.todo.newer.one")
                        : I18n.tr("server.report.todo.newer.other", java.util.Map.of("n", String.valueOf(pk.optInt("toUpdate")))),
                    I18n.tr("server.report.where.updates"));

        // The number above describes the LOCAL CATALOG, which this report does not update:
        // going to the network during an automatic send means getting stuck. But then the age
        // of the catalog is part of the number: "0 to update" against a list from three months ago
        // is a zero that means nothing, and repeated every week it looks like a confirmation.
        if (pk.optBoolean("measured")) {
            long hours = pk.optLong("catalogHours", -1);
            JSONObject cat = pk.optJSONObject("catalog");
            if (hours < 0) {
                // Where it looked: an "I don't know" that does not say where it searched wastes time.
                List<String> searched = new ArrayList<>();
                JSONArray el = cat == null ? null : cat.optJSONArray("repository");
                for (int i = 0; el != null && i < el.length(); i++)
                    if (!el.getJSONObject(i).optString("searched").isEmpty())
                        searched.add(el.getJSONObject(i).getString("searched"));
                addToDo(toDo, 3, I18n.tr("mail.report.title.catalogUnknown"), searched.isEmpty()
                        ? I18n.tr("server.report.todo.catalogUnknown")
                        : I18n.tr("server.report.todo.catalogMissing", java.util.Map.of("list", String.valueOf(String.join(", ", searched)))),
                        I18n.tr("server.report.reportData.3"));
            } else if (hours >= OLD_CATALOG_HOURS && pk.optLong("clockBehindHours") == 0)
                addToDo(toDo, hours >= OLD_CATALOG_HOURS * 4 ? 2 : 3, I18n.tr("mail.report.title.catalogOld"),
                        I18n.tr("server.report.todo.catalogOld", java.util.Map.of("ago", String.valueOf(SystemStatus.age(hours)), "date", String.valueOf(pk.optString("catalogDate")))),
                        I18n.tr("server.report.where.updates"));
            JSONArray missing = cat == null ? null : cat.optJSONArray("missing");
            if (hours >= 0 && missing != null && missing.length() > 0)
                addToDo(toDo, 3, I18n.trn("mail.report.title.repoNoCatalog", missing.length(), java.util.Map.of()), missing.length() == 1
                            ? I18n.tr("server.report.todo.repoNoCatalog.one", java.util.Map.of("list", String.valueOf(missing.getString(0))))
                            : I18n.tr("server.report.todo.repoNoCatalog.other", java.util.Map.of("list", String.valueOf(missing.join(", ").replace("\"", "")))), I18n.tr("server.report.where.updates"));
        }

        // --- repository ---
        r.put("repository", SystemStatus.repository());

        // --- vulnerabilities, split between fixable and not ---
        JSONObject vu = SystemStatus.vulnerabilities();
        r.put("vulnerabilities", vu);
        if (!vu.optBoolean("measured")) {
            addToDo(toDo, 3, I18n.tr("mail.report.title.vulnUnchecked"), I18n.tr("server.report.todo.noVuln", java.util.Map.of("err", String.valueOf(shorten(vu.optString("error"), 300)))), I18n.tr("server.report.reportData.3"));
        } else if (vu.optInt("count") > 0) {
            JSONObject details = SystemStatus.vulnerabilityDetails();
            r.put("vulnerabilityDetails", details);
            if (!details.optBoolean("measured")) {
                addToDo(toDo, 2, I18n.tr("mail.report.title.vulnUnchecked"), I18n.tr("server.report.todo.vulnUnsplit", java.util.Map.of("n", String.valueOf(vu.optInt("count")), "err", String.valueOf(shorten(details.optString("error"), 300)))),
                        I18n.tr("server.report.reportData.3"));
            } else if (details.optInt("withRemedy") > 0) {
                StringBuilder names = new StringBuilder();
                JSONArray pp = details.optJSONArray("packages");
                if (pp != null) for (int i = 0; i < pp.length(); i++) {
                    JSONObject p = pp.getJSONObject(i);
                    if ("maybe".equals(p.optString("remedy"))) {
                        if (names.length() > 0) names.append(", ");
                        names.append(p.optString("name"));
                    }
                }
                addToDo(toDo, 1, I18n.trn("mail.report.title.securityFixes", details.optInt("withRemedy"), java.util.Map.of()), details.optInt("withRemedy") == 1
                            ? I18n.tr("server.report.todo.vulnFix.one", java.util.Map.of("names", String.valueOf(names)))
                            : I18n.tr("server.report.todo.vulnFix.other", java.util.Map.of("n", String.valueOf(details.optInt("withRemedy")), "names", String.valueOf(names))),
                        I18n.tr("server.report.where.updates"));
            }
            // Those without a fix do NOT become a thing to do: there is nothing to do.
            // They stay in the body of the report, where they can be read without looking like a task.
        }
        // Even "no vulnerabilities" is only worth as much as the database it comes from. On
        // FreeBSD the periodic script 410.pkg-audit refreshes it every night: if it is old, it is not
        // the report that is behind, it is that script that is not running.
        if (vu.optBoolean("measured") && vu.optLong("clockBehindHours") == 0) {
            long hours = vu.optLong("databaseHours", -1);
            if (hours < 0)
                addToDo(toDo, 3, I18n.tr("mail.report.title.vulnDbUnknown"), I18n.tr("server.report.reportData.4"),
                        I18n.tr("server.report.reportData.3"));
            else if (hours >= OLD_VULN_HOURS)
                addToDo(toDo, 2, I18n.tr("mail.report.title.vulnDbOld"), I18n.tr("server.report.reportData.5", java.util.Map.of("p", String.valueOf(SystemStatus.age(hours)))), I18n.tr("server.report.reportData.3"));
        }
        // A catalog or a vulnerability database dated after this server's clock: the clock is behind, and every
        // age above is worked out from it. One thing to do, first in the list, instead of ages that mean nothing.
        long clockBehind = Math.max(pk.optLong("clockBehindHours"), vu.optLong("clockBehindHours"));
        if (clockBehind > 0)
            addToDo(toDo, 1, I18n.tr("mail.report.title.clock"), I18n.trn("server.report.todo.clockBehind", clockBehind, java.util.Map.of()),
                    I18n.tr("server.report.reportData.3"));

        // --- services ---
        JSONArray services = ReportServices.look(ReportPhp.services(ReportPhp.sitesOnServersPhp()));
        r.put("services", services);
        JSONObject stopped = ReportServices.down(services, java.util.Set.of("nginx", "php_fpm", "php-fpm", "mysql-server"), I18n.tr("server.report.where.services"));
        if (stopped != null) toDo.put(stopped);
        JSONObject notAtStart = ReportServices.notAtStart(services);
        if (notAtStart != null) toDo.put(notAtStart);

        // --- PHP: the jails the sites run in, which the server's pkg does not see ---
        try {
            r.put("php", ReportPhp.collect(toDo, automatic));
        } catch (Exception e) {
            LOGGER.log(java.util.logging.Level.WARNING, "[Report] PHP's jails could not be looked at", e);
            addToDo(toDo, 3, I18n.tr("mail.report.title.phpUnchecked"), I18n.tr("server.report.todo.phpUnchecked"), I18n.tr("server.report.where.php"));
        }

        // --- the panel's name, when the administrators use another one ---
        String nameInUse = PanelName.usedInstead();
        if (!nameInUse.isEmpty())
            addToDo(toDo, 3, I18n.tr("mail.report.title.panelName", java.util.Map.of("name", nameInUse)),
                    I18n.tr("server.report.todo.panelName", java.util.Map.of("name", nameInUse, "old", org.daemoxcp.web.security.PfPolicy.panelName())),
                    I18n.tr("server.report.where.panelName"));

        // --- Kafka's connectors, when Kafka is installed: its services are among the services above ---
        try {
            if (org.daemoxcp.web.Main.dbManager != null && org.daemoxcp.web.Main.dbManager.isServiceInstalled("kafka")) {
                JSONObject k = KafkaConnect.health();
                r.put("kafka", k);
                if (!k.optBoolean("answered"))
                    addToDo(toDo, 1, I18n.tr("mail.report.title.kafkaConnect"), I18n.tr("server.report.todo.kafkaConnect"), I18n.tr("server.report.where.kafka"));
                JSONArray failedC = k.optJSONArray("failed");
                if (failedC != null && failedC.length() > 0) {
                    List<String> names = new ArrayList<>();
                    for (int i = 0; i < failedC.length(); i++) names.add(failedC.getString(i));
                    addToDo(toDo, 1, I18n.trn("mail.report.title.kafkaFailed", names.size(), java.util.Map.of()), I18n.tr("server.report.todo.kafkaFailed", java.util.Map.of("n", String.valueOf(names.size()),
                            "list", String.join(", ", names))), I18n.tr("server.report.where.kafka"));
                }
            }
        } catch (RuntimeException e) {
            // no Kafka line: the rest of the report goes out anyway
        }

        // --- does the panel restart by itself? ---
        JSONObject rc = RcService.status();
        r.put("panel", rc);
        if (!rc.optBoolean("exists") || !rc.optBoolean("on"))
            addToDo(toDo, 2, I18n.tr("mail.report.title.autostart"), I18n.tr("server.report.reportData.7"),
                    I18n.tr("server.report.reportData.8"));

        // --- the sites' certificates (VHOST-OVERHAUL.md stage 4): ending, expired, or Let's Encrypt's last try failed ---
        JSONArray siteCerts = SiteAcme.reportLines(21);
        r.put("siteCertificates", siteCerts);
        for (int i = 0; i < siteCerts.length(); i++) {
            JSONObject c = siteCerts.getJSONObject(i);
            String site = c.optString("site");
            if (c.optBoolean("expired"))
                addToDo(toDo, 0, I18n.tr("mail.report.title.siteExpired", java.util.Map.of("site", site)), I18n.tr("server.report.site.expired", java.util.Map.of("site", site)), I18n.tr("server.report.where.site", java.util.Map.of("site", site)));
            else if (!c.optBoolean("lastOk", true))
                addToDo(toDo, 1, I18n.tr("mail.report.title.siteLeFailed", java.util.Map.of("site", site)), I18n.tr("server.report.site.leFailed", java.util.Map.of("site", site, "why", shorten(c.optString("why"), 200))),
                        I18n.tr("server.report.where.site", java.util.Map.of("site", site)));
            else if (c.has("days"))
                addToDo(toDo, c.optLong("days") <= 7 ? 0 : 1, I18n.trn("mail.report.title.siteEnding", c.optLong("days"), java.util.Map.of("site", site)),
                        I18n.tr(c.optBoolean("letsEncrypt") ? "server.report.site.endingLe" : "server.report.site.ending",
                        java.util.Map.of("site", site, "n", String.valueOf(c.optLong("days")))), I18n.tr("server.report.where.site", java.util.Map.of("site", site)));
        }

        // --- panel certificate ---
        JSONObject cert = certificate();
        r.put("certificate", cert);
        if (cert.optBoolean("measured")) {
            long g = cert.optLong("days", -1);
            if (cert.optBoolean("expired"))
                addToDo(toDo, 0, I18n.tr("mail.report.title.panelCertExpired"), I18n.tr("server.report.reportData.9"), I18n.tr("server.report.where.certificate"));
            else if (g >= 0 && g <= 15)
                addToDo(toDo, g <= 5 ? 0 : 1, g == 0 ? I18n.tr("mail.report.title.panelCertExpiringToday")
                                : I18n.trn("mail.report.title.panelCertExpiring", g, java.util.Map.of()),
                        g == 0 ? I18n.tr("server.report.reportData.10.today")
                                : I18n.tr("server.report.reportData.10", java.util.Map.of("g", String.valueOf(g))),
                        I18n.tr("server.report.where.certificate"));
        } else {
            addToDo(toDo, 3, I18n.tr("mail.report.title.panelCertUnchecked"), I18n.tr("server.report.todo.noCert", java.util.Map.of("err", String.valueOf(shorten(cert.optString("error"), 300)))),
                    I18n.tr("server.report.where.certificate"));
        }

        // --- disk space ---
        String df = SystemStatus.run("df -h / 2>/dev/null | tail -1", 30).output().trim();
        java.util.regex.Matcher mp = java.util.regex.Pattern.compile("([0-9]+)%").matcher(df);
        if (!mp.find()) {
            // Not read is an entry, as this class's rule says (until 18/12/2026 the report had an empty line here, and no
            // word about the disk).
            addToDo(toDo, 3, I18n.tr("mail.report.title.diskUnchecked"), I18n.tr("server.report.todo.noSpace", java.util.Map.of("err", String.valueOf(shorten(df.isEmpty() ? "df -h /: no answer" : df, 300)))),
                    I18n.tr("server.report.where.disk"));
        } else {
            r.put("space", df);
            int used = Integer.parseInt(mp.group(1));
            r.put("usedPercent", used);
            if (used >= 85)
                addToDo(toDo, used >= 92 ? 0 : 2, I18n.tr("mail.report.title.disk", java.util.Map.of("used", String.valueOf(used))), I18n.tr("server.report.reportData.11", java.util.Map.of("used", String.valueOf(used))),
                        I18n.tr("server.report.where.disk"));
        }

        // --- a new version of the panel among the GitHub releases (ReleaseCheck), from the last saved outcome:
        // whoever never opens the panel reads it here. Low urgency: nothing is wrong with the running panel.
        try {
            JSONObject release = ReleaseCheck.available();
            if (release != null)
                addToDo(toDo, 3, I18n.tr("mail.report.title.newRelease", java.util.Map.of("version", release.optString("version"))),
                        I18n.tr("server.report.todo.newRelease", java.util.Map.of("version", release.optString("version"),
                        "current", release.optString("current"), "url", release.optString("url"))), I18n.tr("server.report.where.release"));
        } catch (RuntimeException e) {
            // no release line: the rest of the report goes out anyway
        }

        // --- Cloudflare's addresses: an update refused (a person decides) or no answer for days ---
        try {
            JSONObject cf = CloudflareRanges.problem();
            if (cf != null)
                addToDo(toDo, 2, I18n.tr(cf.has("refused") ? "mail.report.title.cloudflareRefused" : "mail.report.title.cloudflareUnread"), cf.has("refused")
                        ? I18n.tr("server.report.todo.cloudflareRefused", java.util.Map.of("reason", cloudflareReason(cf.optString("refused"))))
                        : I18n.tr("server.report.todo.cloudflareUnread", java.util.Map.of("error", CloudflareRanges.errorWords(cf),
                                "since", sinceText(cf.optString("failingSince", cf.optString("checkedAt"))))),
                        I18n.tr("server.report.where.cloudflare"));
        } catch (RuntimeException e) {
            // no line: the rest of the report goes out anyway
        }

        // --- a package job interrupted halfway and not completed by the panel (InterruptedJobNotice), as DaemoxCP Mail's
        // report says it: whoever never opens the panel reads it here. A job the panel completed and verified is nothing to do.
        try {
            JSONObject notice = InterruptedJobNotice.notice();
            if (!notice.isEmpty() && !InterruptedJobNotice.completed(notice))
                addToDo(toDo, 1, I18n.tr("mail.report.title.interrupted"), InterruptedJobNotice.text(notice),
                        I18n.tr("server.report.where.interrupted"));
        } catch (RuntimeException e) {
            // no line: the rest of the report goes out anyway
        }

        // --- a site's files that others could write, closed in the night (SitePermissionCheck): what opens them opens them again ---
        for (java.util.Map.Entry<String, Integer> e : SitePermissionCheck.openToWrite(SitePermissionCheck.last(), Instant.now()).entrySet())
            addToDo(toDo, 2, I18n.tr("mail.report.title.sitePermissions", java.util.Map.of("site", e.getKey())),
                    I18n.trn("server.report.todo.sitePermissions", e.getValue(), java.util.Map.of("site", e.getKey())),
                    I18n.tr("server.report.where.files", java.util.Map.of("site", e.getKey())));

        // --- ways back ---
        r.put("environments", BootEnvironments.bootEnvironments());

        // Sorted by urgency: "the certificate expires in 3 days" must not end up at the bottom.
        java.util.List<JSONObject> l = new java.util.ArrayList<>();
        for (int i = 0; i < toDo.length(); i++) l.add(toDo.getJSONObject(i));
        l.sort(java.util.Comparator.comparingInt(x -> x.optInt("urgency", 9)));
        JSONArray ordered = new JSONArray();
        for (JSONObject x : l) ordered.put(x);
        return r.put("todo", ordered);
    }

    /** A date of the support table ("2027-09-30") in the report's language. */
    static String tableDate(String d) {
        try {
            return I18n.date(java.time.LocalDate.parse(d));
        } catch (Exception e) {
            return String.valueOf(d);
        }
    }

    /** True if the release date ("2026-12-15") is more than {@code days} days ago; true if unknown. */
    static boolean releaseOlderThanDays(String release, long days) {
        try {
            java.time.LocalDate d = java.time.LocalDate.parse(release);
            return java.time.temporal.ChronoUnit.DAYS.between(d, java.time.LocalDate.now()) > days;
        } catch (Exception e) {
            return true;
        }
    }

    /** An instant saved in UTC, in the report's date format and the server's time zone. */
    static String sinceText(String iso) {
        Instant i = PeriodicReport.instant(iso, ZoneId.systemDefault());
        return i == null ? String.valueOf(iso) : I18n.dateTime(i.atZone(ZoneId.systemDefault()), false);
    }

    /** Why Cloudflare's lists were not taken, in words: the same texts as the Settings page. Every key written in full. */
    static String cloudflareReason(String code) {
        java.util.Map<String, String> v = java.util.Map.of("family", code != null && code.endsWith("v6") ? "IPv6" : "IPv4");
        return switch (code == null ? "" : code.replaceAll("_v[46]$", "")) {
            case "too_few" -> I18n.tr("sysPage.proxyRefused.tooFew", v);
            case "invalid" -> I18n.tr("sysPage.proxyRefused.invalid", v);
            case "too_wide" -> I18n.tr("sysPage.proxyRefused.tooWide", v);
            case "half_gone" -> I18n.tr("sysPage.proxyRefused.halfGone", v);
            default -> String.valueOf(code);
        };
    }

    /**
     * The certificate with which the panel presents itself.
     *
     * <p><strong>The configuration holds the certificate, not the path of a file.</strong>
     * The first version passed that value to {@code openssl x509 -in}, which answered
     * "File name too long" and carried the whole PEM along inside the error message —
     * twice, because it ended up both among the things to do and in the body of the report. The first
     * real report sent by the panel was half a base64 certificate.
     *
     * <p>Now it is read in Java with {@link java.security.cert.CertificateFactory}: no
     * shell, no temporary file, and above all no {@code date -j -f} interpreting the
     * openssl format. The expiry already arrives as a date.
     *
     * <p>The value is accepted in both forms: if it starts with {@code -----BEGIN} it is
     * the certificate, otherwise it is tried as a path. This way it stays correct even
     * if one day the configuration changed its mind.
     */
    static JSONObject certificate() {
        JSONObject r = new JSONObject().put("measured", false);
        String value;
        try (ResultSet rs = Main.dbManager.get_data_config()) {
            if (rs == null || !rs.next())
                return r.put("error", I18n.tr("server.report.certificate.1"));
            value = rs.getString("panel_ssl_cert");
        } catch (Exception e) {
            LOGGER.log(java.util.logging.Level.WARNING, "the panel's configuration not read for its certificate", e);
            return r.put("error", I18n.tr("server.report.certificate.2", java.util.Map.of("kind", e.getClass().getSimpleName())));
        }
        if (value == null || value.isBlank() || "null".equals(value))
            return r.put("error", I18n.tr("server.report.certificate.3"));

        byte[] pem;
        if (value.stripLeading().startsWith("-----BEGIN")) {
            r.put("origin", I18n.tr("server.report.certificate.4"));
            pem = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        } else {
            r.put("origin", I18n.tr("server.report.certificate.5", java.util.Map.of("value", String.valueOf(value))));
            // A path saved in the configuration, read as root: only an absolute path of the form the panel writes, a
            // regular file and not a link, 1 MB at most (SafeNames, stage 3 of the privilege separation).
            try {
                java.nio.file.Path f = java.nio.file.Path.of(value.trim());
                if (!org.daemoxcp.web.security.SafeNames.absolutePath(value.trim())
                        || !java.nio.file.Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        || java.nio.file.Files.size(f) > 1_048_576)
                    throw new java.io.IOException("not a certificate file of the panel's");
                pem = java.nio.file.Files.readAllBytes(f);
            }
            catch (Exception e) {
                LOGGER.log(java.util.logging.Level.WARNING, "the panel's certificate file not read", e);
                return r.put("error", I18n.tr("server.report.certificate.6", java.util.Map.of("kind", e.getClass().getSimpleName())));
            }
        }

        try {
            java.security.cert.CertificateFactory f =
                    java.security.cert.CertificateFactory.getInstance("X.509");
            // A fullchain contains several certificates: the first is the server's, and it is
            // the only one whose expiry matters here.
            java.security.cert.X509Certificate c = (java.security.cert.X509Certificate)
                    f.generateCertificate(new java.io.ByteArrayInputStream(pem));
            java.time.Instant fine = c.getNotAfter().toInstant();
            java.time.Instant now = java.time.Instant.now();
            // Whole days left, and expired as soon as the moment has passed: a certificate expired five hours ago is not
            // "expires in 0 days" (DAYS.between rounds towards zero).
            long days = fine.isBefore(now) ? -1 : java.time.temporal.ChronoUnit.DAYS.between(now, fine);
            return r.put("measured", true)
                    .put("deadline", I18n.dateTime(java.time.ZonedDateTime.ofInstant(fine, java.time.ZoneId.systemDefault()), false))
                    .put("days", days)
                    .put("expiresEpoch", fine.getEpochSecond())
                    .put("expired", fine.isBefore(now))
                    .put("subjectName", String.valueOf(c.getSubjectX500Principal()))
                    .put("issuer", String.valueOf(c.getIssuerX500Principal()));
        } catch (Exception e) {
            LOGGER.log(java.util.logging.Level.WARNING, "the panel's certificate not read as X.509", e);
            return r.put("error", I18n.tr("server.report.certNotX509", java.util.Map.of("kind", e.getClass().getSimpleName())));
        }
    }

    /**
     * Cuts a long text, making it clear that it was cut.
     *
     * <p>It is used in the error messages that send back what they received: a
     * whole certificate inside a report makes it unreadable, and nobody reads it any more.
     * It is never used on a measurement: there a silent cut is a defect, not a convenience.
     */
    static String shorten(String s, int max) {
        if (s == null) return "";
        String oneLine = s.replace('\n', ' ').replace('\r', ' ').trim();
        return oneLine.length() <= max ? oneLine : I18n.tr("server.report.shorten.1", java.util.Map.of("p", String.valueOf(oneLine.substring(0, max)), "p2", String.valueOf((oneLine.length() - max))));
    }
}
