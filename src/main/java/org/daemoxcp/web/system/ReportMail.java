package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The periodic report as an email: subject, text and HTML, from the data already gathered ({@link ReportData}). Made
 * like DaemoxCP Mail's report (REPORT-LIKE-MAIL.md), so that whoever receives both reads them the same way.
 *
 * <p>Pure function: it receives the data and returns the message, without touching the system. The two forms, text and
 * HTML, come from the same sections: they cannot say different things.
 *
 * <p>How it is made, so that whoever receives it understands it in ten seconds:
 * <ul>
 *   <li>the SUBJECT names the server and the most important thing to do ("[panel.example.org] Urgent: Apply 2 security
 *       fixes, and 1 more thing to do - report of 21 December 2026"), not "3 things to do";</li>
 *   <li>at the top, a status line and the things to do, most urgent first, each with its urgency WRITTEN (not only a
 *       colour), what happened and where in the panel it is done;</li>
 *   <li>below, the full state for whoever wants to check;</li>
 *   <li>at the bottom, why it arrives and how to change or stop it.</li>
 * </ul>
 * Until 21/12/2026 the web report was a text of fixed-width lines under "WEB SERVER REPORT" ({@code ReportText}).
 */
public final class ReportMail {

    private ReportMail() {}

    /** At most this many packages in the list: the rest is said, never cut in silence. */
    static final int PACKAGES_LISTED = 30;

    /**
     * Who receives it, in which language, and whether the report goes out on its own or someone asked for it from the
     * panel.
     */
    public record Context(String lang, String server, String recipient, boolean automatic,
                          String frequency, ZonedDateTime when) {}

    // ===================== the subject =====================

    /** Urgent means "act now" or "urgent": the items with urgency 0 and 1. */
    static boolean urgent(JSONObject item) { return item.optInt("urgency", 9) <= 1; }

    /** The short title of an entry; for an entry without one, the whole text. */
    static String title(JSONObject item) {
        String t = item.optString("title", "");
        return t.isEmpty() ? item.optString("what", "") : t;
    }

    static String subject(Context c, JSONArray toDo) {
        String lang = c.lang();
        String server = PanelMail.serverOrUnnamed(lang, c.server());
        String date = I18n.t(lang, "mail.report.subject.date", Map.of("date", PanelMail.longDate(lang, c.when())));
        int n = toDo == null ? 0 : toDo.length();
        if (n == 0)
            return I18n.t(lang, "mail.report.subject.none", Map.of("server", server, "date", date));
        JSONObject first = toDo.getJSONObject(0);
        String more = n == 1 ? "" : plural(lang, "mail.report.subject.more", n - 1, Map.of());
        return I18n.t(lang, urgent(first) ? "mail.report.subject.urgent" : "mail.report.subject.todo",
                Map.of("server", server, "title", title(first), "more", more, "date", date));
    }

    /** key.one or key.other depending on the number, which goes in as {n}. */
    static String plural(String lang, String key, long n, Map<String, ?> params) {
        Map<String, Object> values = new java.util.HashMap<>(params);
        values.put("n", n);
        return I18n.t(lang, key + (n == 1 ? ".one" : ".other"), values);
    }

    // ===================== the sections =====================

    /** A piece of a section: name/value rows, a sentence, or a list with its label. */
    sealed interface Block permits Facts, Note, Bullets {}
    record Facts(List<String[]> rows) implements Block {}
    record Note(String text) implements Block {}
    record Bullets(String label, List<String> lines) implements Block {}
    record Section(String title, List<Block> blocks) {}

    /** "at work, 3 sites, FreeBSD 15.1-RELEASE-p8, 2 packages to update, none vulnerable". Pure. */
    static String jailLine(String lang, JSONObject j) {
        List<String> parts = new ArrayList<>();
        parts.add(I18n.t(lang, j.optBoolean("running") ? "mail.report.php.running" : "mail.report.php.stopped"));
        parts.add(plural(lang, "mail.report.php.sites", j.optInt("sites"), Map.of()));
        if (j.optBoolean("running")) {
            if (!j.optString("freebsd").isEmpty()) parts.add("FreeBSD " + j.optString("freebsd"));
            JSONArray packages = j.optJSONArray("packages"), vulnerable = j.optJSONArray("vulnerable");
            parts.add(packages == null ? I18n.t(lang, "mail.report.php.packagesNotRead") : plural(lang, "mail.report.php.packages", packages.length(), Map.of()));
            List<String> names = new ArrayList<>();
            for (int i = 0; vulnerable != null && i < vulnerable.length(); i++) names.add(vulnerable.optString(i));
            parts.add(vulnerable == null ? I18n.t(lang, "mail.report.php.vulnerableNotRead")
                    : names.isEmpty() ? I18n.t(lang, "mail.report.php.vulnerableNone") : I18n.t(lang, "mail.report.php.vulnerable", Map.of("names", String.join(", ", names))));
        }
        return String.join("; ", parts);
    }

    /**
     * A line of the list of packages to update: "curl-8.21.0 -> 8.22.0". The JSON object printed as it was, with braces
     * and quotes, is not for an email meant to be read.
     */
    static String packageLine(JSONObject o) {
        if (o == null) return "?";
        String p = o.optString("package"), d = o.optString("detail");
        // pkg version: "needs updating (remote has 8.22.0)", or "(index has ...)" with -I
        Matcher m = Pattern.compile("\\((?:remote|index) has ([^)\\s]+)\\)").matcher(d);
        if (m.find()) return p + " -> " + m.group(1);
        return d.isEmpty() ? p : p + ": " + d;
    }

    /** A date of the support table ("2027-09-30") as a long date in the report's language. */
    static String tableDate(String lang, String d) {
        try {
            return PanelMail.longDate(lang, java.time.LocalDate.parse(d)
                    .atStartOfDay(ZoneId.systemDefault()));
        } catch (Exception e) {
            return String.valueOf(d);
        }
    }

    /** "a value that could not be measured: why", for a row whose measurement failed. */
    private static String notMeasured(String lang, JSONObject o) {
        String why = o == null ? "" : o.optString("error", "");
        return why.isEmpty() ? I18n.t(lang, "mail.report.fact.notMeasured")
                : I18n.t(lang, "mail.report.fact.notMeasuredWhy", Map.of("why", ReportData.shorten(why, 400)));
    }

    /** The full state, section by section: the same ones for the text and for the HTML. */
    static List<Section> sections(String lang, JSONObject d) {
        List<Section> out = new ArrayList<>();

        // --- system ---
        {
            List<String[]> rows = new ArrayList<>();
            JSONObject os = d.optJSONObject("system");
            if (os != null && os.optBoolean("measured")) {
                rows.add(new String[]{I18n.t(lang, "mail.report.fact.installed"), os.optString("kernelInstalled", "?")});
                rows.add(new String[]{I18n.t(lang, "mail.report.fact.running"), os.optString("kernelRunning", "?")});
                rows.add(new String[]{I18n.t(lang, "mail.report.fact.userland"), os.optString("userland", "?")});
                rows.add(new String[]{I18n.t(lang, "mail.report.fact.architecture"), os.optString("arch", "?")});
            } else {
                rows.add(new String[]{"FreeBSD", notMeasured(lang, os)});
            }
            JSONObject sup = d.optJSONObject("support");
            if (sup != null && sup.optBoolean("known")) {
                long days = sup.optLong("daysToEnd", -1);
                rows.add(new String[]{I18n.t(lang, "mail.report.fact.endOfSupport"), tableDate(lang, sup.optString("endOfSupport", "?"))
                        + (sup.optBoolean("lapsed") ? " " + I18n.t(lang, "mail.report.fact.lapsed")
                           : days == 0 ? " " + I18n.t(lang, "mail.report.fact.today")
                           : days > 0 ? " " + plural(lang, "mail.report.fact.inDays", days, Map.of()) : "")});
            }
            JSONObject pb = d.optJSONObject("patchBase");
            if (pb != null && pb.optBoolean("measured"))
                rows.add(new String[]{I18n.t(lang, "mail.report.fact.patchLevel"), pb.optString("level", "?")});
            JSONObject rep = d.optJSONObject("repository");
            if (rep != null && rep.optBoolean("measured"))
                rows.add(new String[]{I18n.t(lang, "mail.report.fact.branch"), rep.optString("branch", "?")});
            out.add(new Section(I18n.t(lang, "mail.report.section.system"), List.of(new Facts(rows))));
        }

        // --- packages ---
        {
            List<Block> b = new ArrayList<>();
            JSONObject pk = d.optJSONObject("packages");
            if (pk != null && pk.optBoolean("measured")) {
                List<String[]> rows = new ArrayList<>();
                rows.add(new String[]{I18n.t(lang, "mail.report.fact.packagesUpdatable"), String.valueOf(pk.optInt("toUpdate"))});
                // The number without the catalog's date is not a measurement: it is just a number.
                rows.add(new String[]{I18n.t(lang, "mail.report.fact.catalog"), catalogValue(lang, pk.optJSONObject("catalog"))
                        + ("refreshed".equals(d.optString("catalogAsked")) ? ", " + I18n.t(lang, "mail.report.fact.checkedNow") : "")});
                b.add(new Facts(rows));
                JSONObject cat = pk.optJSONObject("catalog");
                List<String> repos = catalogRepositories(lang, cat);
                if (!repos.isEmpty()) b.add(new Bullets(I18n.t(lang, "mail.report.list.repositories"), repos));
                if (cat != null && !cat.optBoolean("dated") && !cat.optString("note").isEmpty()) b.add(new Note(cat.optString("note")));
                String asked = d.optString("catalogAsked");
                if (asked.isEmpty()) b.add(new Note(I18n.t(lang, "mail.report.catalogNotDownloaded")));
                else if (!asked.equals("refreshed")) b.add(new Note(I18n.t(lang, "mail.report.catalogAsked." + asked)));
                JSONArray el = pk.optJSONArray("list");
                List<String> lines = new ArrayList<>();
                for (int i = 0; el != null && i < el.length() && i < PACKAGES_LISTED; i++) lines.add(packageLine(el.optJSONObject(i)));
                // The cut is said, not silent.
                if (el != null && el.length() > PACKAGES_LISTED)
                    lines.add(plural(lang, "mail.report.list.more", el.length() - PACKAGES_LISTED, Map.of()));
                if (!lines.isEmpty()) b.add(new Bullets(I18n.t(lang, "mail.report.list.toUpdate"), lines));
            } else {
                b.add(new Note(notMeasured(lang, pk)));
            }
            out.add(new Section(I18n.t(lang, "mail.report.section.packages"), b));
        }

        // --- vulnerabilities ---
        // First the age of the database: the count is worth as much as the database it comes from.
        {
            List<Block> b = new ArrayList<>();
            JSONObject vu = d.optJSONObject("vulnerabilities");
            JSONObject vd = d.optJSONObject("vulnerabilityDetails");
            if (vu == null || !vu.optBoolean("measured")) {
                b.add(new Note(notMeasured(lang, vu)));
            } else {
                b.add(new Facts(List.<String[]>of(new String[]{I18n.t(lang, "mail.report.fact.vulnDb"),
                        (vu.optString("databaseAge", "").isEmpty() ? I18n.t(lang, "mail.report.fact.ageUnknown") : vu.optString("databaseAge"))
                        + (d.optBoolean("vulnListAsked") ? ", " + I18n.t(lang, "mail.report.fact.checkedNow") : "")})));
                if (vu.optInt("count") == 0) {
                    b.add(new Note(I18n.t(lang, "mail.report.vulnNone")));
                } else if (vd != null && vd.optBoolean("measured")) {
                    List<String> withFix = new ArrayList<>(), withoutFix = new ArrayList<>();
                    JSONArray pp = vd.optJSONArray("packages");
                    for (int i = 0; pp != null && i < pp.length(); i++) {
                        JSONObject p = pp.getJSONObject(i);
                        List<String> cves = new ArrayList<>();
                        JSONArray issues = p.optJSONArray("issues");
                        for (int q = 0; issues != null && q < issues.length(); q++) cves.add(issues.getJSONObject(q).optString("cve", "?"));
                        String line = p.optString("name") + "-" + p.optString("version") + (cves.isEmpty() ? "" : "  " + String.join(", ", cves));
                        if ("maybe".equals(p.optString("remedy"))) withFix.add(line); else withoutFix.add(line);
                    }
                    if (!withFix.isEmpty()) b.add(new Bullets(I18n.t(lang, "mail.report.list.withFix"), withFix));
                    if (!withoutFix.isEmpty()) b.add(new Bullets(I18n.t(lang, "mail.report.list.withoutFix"), withoutFix));
                    b.add(new Note(I18n.t(lang, "mail.report.vulnLinks")));
                } else {
                    // The count without the split: said before anything else, a partial list read as complete is worse.
                    b.add(new Note(I18n.t(lang, "mail.report.warning", Map.of("text", plural(lang, "mail.report.vulnUnsplit",
                            vu.optInt("count"), Map.of("why", vd == null ? "?" : ReportData.shorten(vd.optString("error"), 400)))))));
                }
            }
            out.add(new Section(I18n.t(lang, "mail.report.section.vulns"), b));
        }

        // --- the panel's certificate ---
        {
            List<Block> b = new ArrayList<>();
            JSONObject ce = d.optJSONObject("certificate");
            if (ce != null && ce.optBoolean("measured")) {
                String on = ce.has("expiresEpoch")
                        ? PanelMail.longDate(lang, Instant.ofEpochSecond(ce.optLong("expiresEpoch")).atZone(ZoneId.systemDefault()))
                        : ce.optString("deadline", "?");
                long days = ce.optLong("days", -1);
                String expiry = ce.optBoolean("expired") ? I18n.t(lang, "mail.report.fact.certExpired", Map.of("date", on))
                        : days == 0 ? I18n.t(lang, "mail.report.fact.certExpiresToday", Map.of("date", on))
                        : plural(lang, "mail.report.fact.certExpiresIn", days, Map.of("date", on));
                List<String[]> rows = new ArrayList<>();
                rows.add(new String[]{I18n.t(lang, "mail.report.fact.certName"), ce.optString("subjectName", "-")});
                rows.add(new String[]{I18n.t(lang, "mail.report.fact.certIssuer"), ce.optString("issuer", "-")});
                rows.add(new String[]{I18n.t(lang, "mail.report.fact.certExpiry"), expiry});
                if (!ce.optString("origin").isEmpty())
                    rows.add(new String[]{I18n.t(lang, "mail.report.fact.certReadFrom"), ce.optString("origin")});
                b.add(new Facts(rows));
            } else {
                b.add(new Note(notMeasured(lang, ce)));
            }
            out.add(new Section(I18n.t(lang, "mail.report.section.panelCert"), b));
        }

        // --- the sites' certificates: only those to look at (SiteAcme.reportLines) ---
        JSONArray sc = d.optJSONArray("siteCertificates");
        if (sc != null && sc.length() > 0) {
            List<String[]> rows = new ArrayList<>();
            for (int i = 0; i < sc.length(); i++) {
                JSONObject c = sc.getJSONObject(i);
                rows.add(new String[]{c.optString("site"), c.optString("text")});
            }
            out.add(new Section(I18n.t(lang, "mail.report.section.siteCerts"), List.of(new Facts(rows))));
        }

        // --- services ---
        {
            JSONArray sv = d.optJSONArray("services") == null ? new JSONArray() : d.optJSONArray("services");
            List<String> running = ReportServices.running(sv), down = ReportServices.named(sv, false), off = ReportServices.named(sv, true);
            List<Block> b = new ArrayList<>();
            b.add(new Facts(List.<String[]>of(new String[]{I18n.t(lang, "mail.report.fact.servicesRunning"),
                    I18n.t(lang, "mail.report.fact.nOfTotal", Map.of("n", running.size(), "total", running.size() + down.size()))
                            + (running.isEmpty() ? "" : ": " + String.join(", ", running))})));
            if (!down.isEmpty()) b.add(new Bullets(I18n.t(lang, "mail.report.list.notRunning"), down));
            if (!off.isEmpty()) b.add(new Bullets(I18n.t(lang, "mail.report.list.turnedOff"), off));
            out.add(new Section(I18n.t(lang, "mail.report.section.services"), b));
        }

        // --- PHP's jails ---
        JSONArray jails = d.optJSONObject("php") == null ? null : d.getJSONObject("php").optJSONArray("jails");
        if (jails != null && jails.length() > 0) {
            List<String[]> rows = new ArrayList<>();
            for (int i = 0; i < jails.length(); i++) rows.add(new String[]{"PHP " + jails.getJSONObject(i).optString("version"), jailLine(lang, jails.getJSONObject(i))});
            out.add(new Section(I18n.t(lang, "mail.report.section.php"), List.of(new Facts(rows))));
        }

        // --- Kafka's connectors, when Kafka is installed ---
        JSONObject ka = d.optJSONObject("kafka");
        if (ka != null) {
            List<Block> b = new ArrayList<>();
            if (!ka.optBoolean("answered")) {
                b.add(new Note(I18n.t(lang, "mail.report.kafkaNoAnswer")));
            } else {
                JSONArray fl = ka.optJSONArray("failed");
                List<String[]> rows = new ArrayList<>();
                rows.add(new String[]{I18n.t(lang, "mail.report.fact.connectors"), String.valueOf(ka.optInt("total"))});
                rows.add(new String[]{I18n.t(lang, "mail.report.fact.connectorsRunning"), String.valueOf(ka.optInt("running"))});
                rows.add(new String[]{I18n.t(lang, "mail.report.fact.connectorsPaused"), String.valueOf(ka.optInt("paused"))});
                rows.add(new String[]{I18n.t(lang, "mail.report.fact.connectorsFailed"), String.valueOf(fl == null ? 0 : fl.length())});
                b.add(new Facts(rows));
                List<String> names = new ArrayList<>();
                for (int i = 0; fl != null && i < fl.length(); i++) names.add(fl.getString(i));
                if (!names.isEmpty()) b.add(new Bullets(I18n.t(lang, "mail.report.list.connectorsFailed"), names));
                // A connector whose state was not read, or is none of the three, is said: until 18/12/2026 it was left
                // out, and "3 connectors, 0 running, 0 paused, 0 failed" read as nothing wrong.
                if (ka.optInt("other") > 0) b.add(new Note(plural(lang, "mail.report.connectorsOther", ka.optInt("other"), Map.of())));
            }
            out.add(new Section(I18n.t(lang, "mail.report.section.kafka"), b));
        }

        // --- space ---
        {
            String df = d.optString("space", "").trim();
            // "zroot/ROOT/default  29G  5.1G  24G  18%  /": the df(1) line put into words.
            String[] f = df.split("\\s+");
            Block b = f.length == 6 && f[4].endsWith("%")
                    ? new Facts(List.<String[]>of(new String[]{I18n.t(lang, "mail.report.fact.disk", Map.of("mount", f[5])),
                        I18n.t(lang, "mail.report.fact.diskUse", Map.of("used", f[4], "free", f[3], "size", f[1]))}))
                    : new Note(df.isEmpty() ? I18n.t(lang, "mail.report.fact.notMeasured") : df);
            out.add(new Section(I18n.t(lang, "mail.report.section.space"), List.of(b)));
        }

        // --- boot environments ---
        {
            JSONObject be = d.optJSONObject("environments");
            List<Block> b = new ArrayList<>();
            if (be != null && be.optBoolean("success")) {
                List<String[]> rows = new ArrayList<>();
                JSONArray el = be.optJSONArray("environments");
                for (int i = 0; el != null && i < el.length(); i++) {
                    JSONObject x = el.getJSONObject(i);
                    rows.add(new String[]{x.optString("name"), x.optString("state") + " (" + x.optString("space") + ")"});
                }
                b.add(new Note(I18n.t(lang, "mail.report.waysBackNote")));
                if (!rows.isEmpty()) b.add(new Facts(rows));
            } else {
                b.add(new Note(notMeasured(lang, be)));
            }
            out.add(new Section(I18n.t(lang, "mail.report.section.waysBack"), b));
        }
        return out;
    }

    /** The package catalog's date in a row: when it was published, or why it is not known. */
    static String catalogValue(String lang, JSONObject cat) {
        if (cat == null || !cat.optBoolean("dated")) return I18n.t(lang, "mail.report.fact.catalogUnknown");
        List<JSONObject> found = found(cat);
        if (found.size() == 1)
            return I18n.t(lang, "mail.report.fact.published", Map.of("howMuch", found.get(0).optString("age"), "date", found.get(0).optString("date")));
        return I18n.t(lang, "mail.report.fact.oldestPublished", Map.of("howMuch", cat.optString("age"), "date", cat.optString("date")));
    }

    /** With more than one repository, each with its date; and those enabled without a downloaded catalog. */
    static List<String> catalogRepositories(String lang, JSONObject cat) {
        List<String> l = new ArrayList<>();
        if (cat == null) return l;
        List<JSONObject> found = found(cat);
        if (found.size() > 1)
            for (JSONObject o : found)
                l.add(I18n.t(lang, "mail.report.repositoryPublished", Map.of("name", o.optString("name"), "date", o.optString("date"))));
        JSONArray missing = cat.optJSONArray("missing");
        for (int i = 0; missing != null && i < missing.length(); i++)
            l.add(I18n.t(lang, "mail.report.repositoryNoCatalog", Map.of("name", missing.getString(i))));
        return l;
    }

    private static List<JSONObject> found(JSONObject cat) {
        List<JSONObject> found = new ArrayList<>();
        JSONArray el = cat.optJSONArray("repository");
        for (int i = 0; el != null && i < el.length(); i++)
            if (el.getJSONObject(i).optBoolean("found")) found.add(el.getJSONObject(i));
        return found;
    }

    // ===================== the message =====================

    public static PanelMail.Message message(Context c, JSONObject d) {
        String lang = I18n.normalize(c.lang());
        JSONArray toDo = d.optJSONArray("todo");
        if (toDo == null) toDo = new JSONArray();
        String subject = subject(new Context(lang, c.server(), c.recipient(), c.automatic(), c.frequency(), c.when()), toDo);
        List<Section> sections = sections(lang, d);

        int n = toDo.length(), urgentCount = 0;
        for (int i = 0; i < n; i++) if (urgent(toDo.getJSONObject(i))) urgentCount++;
        String statusTitle = n == 0 ? I18n.t(lang, "mail.report.status.none")
                : plural(lang, "mail.report.status.count", n, Map.of());
        String statusDetail = n == 0 ? I18n.t(lang, "mail.report.status.noneDetail")
                : urgentCount == 0 ? I18n.t(lang, "mail.report.status.noUrgent")
                : plural(lang, "mail.report.status.urgent", urgentCount, Map.of());
        String kind = !c.automatic() ? I18n.t(lang, "mail.report.kind.onRequest")
                : I18n.t(lang, "mail.report.kind." + switch (c.frequency() == null ? "" : c.frequency()) {
                      case "daily" -> "daily"; case "monthly" -> "monthly"; default -> "weekly"; });
        String when = I18n.t(lang, "mail.report.sentAt", Map.of("kind", kind, "when", PanelMail.longDateTime(lang, c.when())));
        String server = PanelMail.serverOrUnnamed(lang, c.server());
        String footerWhy = I18n.t(lang, c.automatic() ? "mail.report.footer.automatic" : "mail.report.footer.onRequest",
                Map.of("server", server, "recipient", c.recipient()));
        String footerHow = I18n.t(lang, "mail.report.footer.how");
        String whereLabel = I18n.t(lang, "mail.report.where");

        // --- text ---
        StringBuilder t = new StringBuilder();
        t.append(I18n.t(lang, "mail.common.product")).append(" - ").append(server).append('\n')
         .append(I18n.t(lang, "mail.report.title")).append('\n')
         .append(when).append("\n\n")
         .append(statusTitle.toUpperCase(PanelMail.localeOf(lang))).append('\n')
         .append(PanelMail.wrap(statusDetail, 72, "")).append('\n');
        if (n > 0) {
            t.append(PanelMail.textHeading(I18n.t(lang, "mail.report.todoHeading")));
            for (int i = 0; i < n; i++) {
                JSONObject x = toDo.getJSONObject(i);
                String label = I18n.t(lang, "mail.report.urgency." + Math.min(3, Math.max(0, x.optInt("urgency", 3))));
                // A long title goes on under itself, not at column 0.
                t.append(PanelMail.wrap((i + 1) + ". [" + label + "] " + title(x), 72, "", "   ").stripTrailing()).append('\n');
                String what = x.optString("what", "");
                if (!what.isEmpty() && !what.equals(title(x))) t.append(PanelMail.wrap(what, 72, "   "));
                if (!x.optString("where").isEmpty())
                    t.append(PanelMail.wrap(whereLabel + " " + x.optString("where"), 72, "   "));
                t.append('\n');
            }
        }
        t.append(PanelMail.textHeading(I18n.t(lang, "mail.report.stateHeading"))).append('\n');
        for (Section s : sections) {
            t.append(s.title().toUpperCase(PanelMail.localeOf(lang))).append('\n');
            for (Block b : s.blocks()) t.append(text(b));
            t.append('\n');
        }
        t.append("-- \n").append(PanelMail.wrap(footerWhy, 72, "")).append(PanelMail.wrap(footerHow, 72, "")).append(PanelInfo.named()).append('\n');

        // --- HTML ---
        StringBuilder h = new StringBuilder();
        h.append(PanelMail.h1(I18n.t(lang, "mail.report.title")))
         .append(PanelMail.muted(when))
         .append(PanelMail.banner(n == 0 ? PanelMail.Tone.GOOD : PanelMail.Tone.of(toDo.getJSONObject(0).optInt("urgency", 3)),
                 statusTitle, statusDetail));
        if (n > 0) {
            h.append(PanelMail.h2(I18n.t(lang, "mail.report.todoHeading")));
            for (int i = 0; i < n; i++) {
                JSONObject x = toDo.getJSONObject(i);
                int u = Math.min(3, Math.max(0, x.optInt("urgency", 3)));
                h.append(PanelMail.item(PanelMail.Tone.of(u), I18n.t(lang, "mail.report.urgency." + u), title(x),
                        x.optString("what", ""), whereLabel, x.optString("where", "").replace(" -> ", " → ")));
            }
        }
        h.append(PanelMail.h2(I18n.t(lang, "mail.report.stateHeading")));
        for (Section s : sections) {
            h.append(PanelMail.h3(s.title()));
            for (Block b : s.blocks()) h.append(html(b, s.title()));
        }
        String footer = PanelMail.footerLine(footerWhy) + PanelMail.footerLine(footerHow) + PanelMail.footerLine(PanelInfo.named());

        String preheader = n == 0 ? I18n.t(lang, "mail.report.preheader.none", Map.of("server", server))
                : statusTitle + ": " + titles(toDo, 3, lang);
        String html = PanelMail.page(lang, subject, preheader, c.server(), h.toString(), footer);
        return new PanelMail.Message(subject, t.toString(), html, lang);
    }

    /** The first titles, separated by semicolons, for the preview line of the list. */
    private static String titles(JSONArray toDo, int max, String lang) {
        List<String> l = new ArrayList<>();
        for (int i = 0; i < toDo.length() && i < max; i++) l.add(title(toDo.getJSONObject(i)));
        String s = String.join("; ", l);
        if (toDo.length() > max) s += plural(lang, "mail.report.subject.more", toDo.length() - max, Map.of());
        return s;
    }

    private static String text(Block b) {
        StringBuilder t = new StringBuilder();
        switch (b) {
            case Facts f -> {
                int w = 0;
                for (String[] r : f.rows()) w = Math.max(w, r[0].length());
                for (String[] r : f.rows()) {
                    String head = "  " + r[0] + ":" + " ".repeat(Math.max(1, w - r[0].length() + 2));
                    String value = r[1] == null || r[1].isBlank() ? "-" : r[1];
                    t.append(PanelMail.wrap(value, 72, head, " ".repeat(head.length())));
                }
            }
            case Note n -> t.append(PanelMail.wrap(n.text(), 72, "  "));
            case Bullets l -> {
                t.append(PanelMail.wrap(l.label(), 72, "  "));
                for (String x : l.lines()) t.append(PanelMail.wrap("- " + x, 72, "    ", "      "));
            }
        }
        return t.toString();
    }

    private static String html(Block b, String sectionTitle) {
        return switch (b) {
            case Facts f -> PanelMail.facts(sectionTitle, f.rows());
            case Note n -> PanelMail.muted(n.text());
            case Bullets l -> "<p style=\"margin:8px 0 2px;font-size:14px;line-height:20px;\">" + PanelMail.esc(l.label()) + "</p>\n"
                              + PanelMail.list(l.lines());
        };
    }
}
