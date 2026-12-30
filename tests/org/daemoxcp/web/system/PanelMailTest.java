package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The panel's emails made like DaemoxCP Mail's (REPORT-LIKE-MAIL.md): the report and the codes.
 *
 * Until 21/12/2026 the web report was text only, under "WEB SERVER REPORT", with the subject
 * "[freebsd] 3 things to do - 2026-12-21": the server was hostname(1) (on a server installed from an
 * image it is "freebsd"), and the subject said how many things there were, not which.
 *
 * Tested here, without touching the system:
 *  - the server's name: the panel's (panel_host), never a loopback, the wildcard address or a value
 *    that does not fit in a header;
 *  - the report: the subject says the server and the most important thing to do, every item has
 *    its urgency in words, title, explanation and place in the panel, in text and in HTML, in both
 *    languages, the state section by section, without bare language keys, without literal "\n",
 *    with HTML that lets no markup through from the data;
 *  - the codes: the code in the body but not in the subject nor in the preview line, the IP of who
 *    asked for it only in the messages that go to the administrator, never in the email change.
 *
 * It runs on the VM like the others:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PanelMailTest
 * With -Dpanelmail.dump=<folder> it also writes the composed messages (.html and .eml), to look at
 * them in a browser and in a mail program.
 */
public class PanelMailTest {

    private static int failed = 0, passed = 0;

    private static final ZonedDateTime WHEN = ZonedDateTime.of(2026, 11, 5, 20, 15, 0, 0, ZoneId.of("UTC"));
    private static final String SERVER = "web.example.org";
    // The Italian texts are read from it.json, never written here; the Italian date is formatted
    // here with the Italian locale, apart from the panel's patterns.
    private static final String IT_PRODUCT = I18n.t("it", "mail.common.product");
    private static final String IT_DATE = WHEN.format(DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ITALIAN));
    private static final String IT_WHEN = WHEN.format(DateTimeFormatter.ofPattern(I18n.t("it", "mail.common.dateTimePattern"), Locale.ITALIAN));

    public static void main(String[] args) throws Exception {
        serverName();
        report();
        sections();
        codes();
        texts();
        dump();
        System.out.println("\n" + passed + " passed, " + failed + " failed");
        System.out.println(failed == 0 ? "ALL OK" : failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    // ===================== the server's name =====================

    static void serverName() {
        System.out.println("== the server's name ==");
        check("the panel's name, in lower case", PanelMail.serverName(" Panel.Example.ORG ").equals("panel.example.org"));
        check("  an IPv4 address goes in as it is", PanelMail.serverName("203.0.113.5").equals("203.0.113.5"));
        check("  none, the wildcard address, localhost, a loopback: no name",
                PanelMail.serverName("").isEmpty() && PanelMail.serverName(null).isEmpty() && PanelMail.serverName("0.0.0.0").isEmpty()
                        && PanelMail.serverName("localhost").isEmpty() && PanelMail.serverName("127.0.0.1").isEmpty());
        check("  a value that does not fit in a header (spaces, brackets, a colon, a newline): no name",
                PanelMail.serverName("bad host").isEmpty() && PanelMail.serverName("[2001:db8::1]").isEmpty()
                        && PanelMail.serverName("2001:db8::1").isEmpty() && PanelMail.serverName("a.example.org\r\nBcc: x").isEmpty());
        check("sender: \"Web control panel (web.example.org)\"", PanelMail.senderName("en", SERVER).equals("Web control panel (web.example.org)"));
        check("sender without a server: the panel's name only", PanelMail.senderName("en", "").equals("Web control panel"));
        check("sender in Italian: the product name from it.json, with the server", PanelMail.senderName("it", SERVER).equals(IT_PRODUCT + " (web.example.org)"));
    }

    // ===================== the report =====================

    /** Data shaped as ReportData.reportData() gathers them. */
    static JSONObject data(JSONArray toDo) {
        return new JSONObject()
                .put("todo", toDo)
                .put("system", new JSONObject().put("measured", true).put("kernelInstalled", "15.1-RELEASE-p3").put("kernelRunning", "15.1-RELEASE-p2")
                        .put("userland", "15.1-RELEASE-p3").put("arch", "arm64"))
                .put("support", new JSONObject().put("known", true).put("endOfSupport", "2026-12-31").put("daysToEnd", 56).put("lapsed", false))
                .put("patchBase", new JSONObject().put("measured", true).put("level", "p3"))
                .put("repository", new JSONObject().put("measured", true).put("branch", "quarterly"))
                .put("packages", new JSONObject().put("measured", true).put("toUpdate", 2)
                        .put("list", new JSONArray()
                                .put(new JSONObject().put("package", "nginx-1.30.5,3").put("detail", "needs updating (remote has 1.30.6,3)"))
                                .put(new JSONObject().put("package", "<script>alert(1)</script>").put("detail", "needs updating (remote has 2)")))
                        .put("catalog", new JSONObject().put("dated", true).put("age", "2 days ago").put("date", "03/11/2026")
                                .put("repository", new JSONArray().put(new JSONObject().put("name", "FreeBSD-ports").put("found", true)
                                        .put("date", "03/11/2026").put("age", "2 days ago")))))
                .put("vulnerabilities", new JSONObject().put("measured", true).put("count", 2).put("databaseAge", "3 hours ago"))
                .put("vulnerabilityDetails", new JSONObject().put("measured", true).put("withRemedy", 1).put("packages", new JSONArray()
                        .put(new JSONObject().put("name", "nginx").put("version", "1.30.5,3").put("remedy", "maybe")
                                .put("issues", new JSONArray().put(new JSONObject().put("cve", "CVE-2026-0001"))))
                        .put(new JSONObject().put("name", "libfoo").put("version", "1.0").put("remedy", "none")
                                .put("issues", new JSONArray().put(new JSONObject().put("cve", "CVE-2026-0002"))))))
                .put("certificate", new JSONObject().put("measured", true).put("subjectName", "CN=web.example.org").put("issuer", "CN=R11, O=Let's Encrypt")
                        .put("expired", false).put("days", 10).put("expiresEpoch", WHEN.plusDays(10).toEpochSecond())
                        .put("origin", "the file /usr/local/etc/daemoxcp-web/tls/fullchain.pem"))
                .put("siteCertificates", new JSONArray().put(new JSONObject().put("site", "shop.example.org")
                        .put("text", "Let's Encrypt, ends on 9 November 2026 (in 4 days)")))
                .put("services", new JSONArray().put(new JSONObject().put("name", "nginx").put("what", "web server").put("active", true))
                        .put(new JSONObject().put("name", "mysql-server").put("what", "database").put("active", false)))
                .put("servicesInactive", new JSONArray().put("mysql-server"))
                .put("space", "zroot/ROOT/default   29G   5.1G   24G    18%    /")
                .put("environments", new JSONObject().put("success", true).put("environments", new JSONArray()
                        .put(new JSONObject().put("name", "default").put("space", "4.3G").put("state", "in use now and at the next restart"))));
    }

    static JSONObject item(int urgency, String title, String what, String where) {
        JSONObject o = new JSONObject().put("urgency", urgency).put("what", what).put("where", where);
        if (title != null) o.put("title", title);
        return o;
    }

    static JSONArray four() {
        return new JSONArray()
                .put(item(0, "Restart the stopped services: mysql-server", "Services NOT running: mysql-server", "Home (Services)"))
                .put(item(1, "Apply 1 security fix", "1 vulnerable package has a newer version in the catalog, which might fix it: nginx", "Updates (Update the server)"))
                .put(item(1, "Renew the panel's TLS certificate (it expires in 10 days)", "The panel's TLS certificate expires in 10 days.", "Server -> Panel autostart"))
                .put(item(2, null, "An item without a title.", "Updates (Update the server)"));
    }

    static void report() {
        System.out.println("\n== the report ==");
        JSONArray four = four();
        ReportMail.Context en = new ReportMail.Context("en", SERVER, "admin@example.org", true, "weekly", WHEN);
        PanelMail.Message m = ReportMail.message(en, data(four));
        System.out.println("  subject: " + m.subject());
        check("subject: server, urgency, the most urgent thing, how many others, date",
                m.subject().equals("[web.example.org] Urgent: Restart the stopped services: mysql-server, and 3 more things to do - report of 5 November 2026"));
        check("subject: no more \"N things to do\" alone nor the numeric date", !m.subject().matches(".*\\] \\d+ things? to do.*") && !m.subject().contains("2026-11-05"));
        for (int i = 0; i < four.length(); i++) {
            JSONObject x = four.getJSONObject(i);
            String title = ReportMail.title(x);
            check("text: the item \"" + title + "\" is there, with the place in the panel",
                    flat(m.text()).contains(title) && flat(m.text()).contains(x.getString("where")));
            check("HTML: the item \"" + title + "\" is there, with the place in the panel",
                    m.html().contains(PanelMail.esc(title)) && m.html().contains(PanelMail.esc(x.getString("where").replace(" -> ", " → "))));
        }
        check("text: the urgencies in words, not only colours", m.text().contains("[Act now]") && m.text().contains("[Urgent]") && m.text().contains("[To do]"));
        check("HTML: the urgencies in words", m.html().contains(">Act now<") && m.html().contains(">Urgent<") && m.html().contains(">To do<"));
        check("an item without a title uses its text", flat(m.text()).contains("An item without a title."));
        check("status at the top: how many, and how many urgent", m.text().contains("4 THINGS TO DO") && flat(m.text()).contains("3 are urgent and come first."));
        check("at the end, which version of the panel wrote it: " + PanelInfo.named(), !PanelInfo.build().version().isEmpty()
                && m.text().stripTrailing().endsWith("\n" + PanelInfo.named()) && m.html().contains(">" + PanelInfo.named() + "<"));
        check("kind of report and time with the zone", m.text().contains("Weekly report, 5 November 2026 at 20:15 UTC"));
        check("the panel's name and the server at the top of the text", m.text().startsWith("Web control panel - web.example.org\n"));
        check("footer: why it arrives and how to stop it", flat(m.text()).contains("sent automatically by the web control panel of web.example.org to admin@example.org")
                && flat(m.text()).contains("Settings, Periodic email report"));
        check("no \\n written out literally", !m.text().contains("\\n") && !m.html().contains("\\n"));
        check("text: no line over 72 columns, except words that do not break",
                m.text().lines().allMatch(l -> l.length() <= 72 || !l.trim().contains(" ")));
        check("HTML: the data carry no markup (<script> from a package name)",
                !m.html().contains("<script>") && m.html().contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
        check("HTML: language declared and a single h1", m.html().contains("<html lang=\"en\">") && count(m.html(), "<h1") == 1);
        check("HTML: layout tables declared as such, data tables with th scope",
                m.html().contains("role=\"presentation\"") && m.html().contains("<th scope=\"row\""));
        // Every table is a layout table or a data table with a name: the section's title, which the heading above shows
        java.util.List<String> unnamed = new java.util.ArrayList<>();
        java.util.regex.Matcher tag = java.util.regex.Pattern.compile("<table\\b[^>]*>").matcher(m.html());
        while (tag.find()) if (!tag.group().contains("role=\"presentation\"") && !tag.group().matches("(?s).*aria-label=\"[^\"]+\".*")) unnamed.add(tag.group());
        check("HTML: every data table named for a screen reader, by its section's title" + (unnamed.isEmpty() ? "" : ": " + unnamed),
                unnamed.isEmpty() && m.html().contains("<table aria-label=\"" + I18n.t("en", "mail.report.section.system") + "\""));
        check("HTML: no external resource, no link", !m.html().contains("http://") && !m.html().contains("https://")
                && !m.html().contains("<a ") && !m.html().contains("<img") && !m.html().contains("<link"));
        check("HTML: hidden preview line with the first things to do",
                m.html().contains("display:none") && m.html().contains("4 things to do: Restart the stopped services: mysql-server; Apply 1 security fix;"));

        JSONArray one = new JSONArray().put(item(2, "Update 3 packages", "3 packages have a newer version in the catalog.", "Updates (Update the server)"));
        check("subject with one non-urgent item", ReportMail.message(en, data(one)).subject()
                .equals("[web.example.org] To do: Update 3 packages - report of 5 November 2026"));
        PanelMail.Message none = ReportMail.message(en, data(new JSONArray()));
        check("subject with nothing to do", none.subject().equals("[web.example.org] All good, nothing to do - report of 5 November 2026"));
        check("with nothing to do it says so in one line", none.text().contains("ALL GOOD: NOTHING TO DO") && !none.text().contains("WHAT TO DO"));
        check("  and in green, not in an urgency's colour", none.html().contains(PanelMail.Tone.GOOD.border));

        ReportMail.Context onRequest = new ReportMail.Context("en", SERVER, "admin@example.org", false, "weekly", WHEN);
        PanelMail.Message manual = ReportMail.message(onRequest, data(one));
        check("sent from the button: it says so, and does not pass itself off as weekly",
                manual.text().contains("Report sent on request from the panel") && !manual.text().contains("Weekly report")
                        && flat(manual.text()).contains("sent on request from the web control panel"));

        ReportMail.Context it = new ReportMail.Context("it", "web.example.it", "admin@example.it", true, "monthly", WHEN);
        PanelMail.Message mi = ReportMail.message(it, data(new JSONArray().put(item(1, "Apply 2 security fixes", "x", "Updates")).put(item(3, "Refresh the package catalog", "y", "Updates"))));
        System.out.println("  subject: " + mi.subject());
        check("Italian: subject, from it.json's templates", mi.subject().equals(I18n.t("it", "mail.report.subject.urgent", Map.of("server", "web.example.it",
                "title", "Apply 2 security fixes", "more", I18n.t("it", "mail.report.subject.more.one"),
                "date", I18n.t("it", "mail.report.subject.date", Map.of("date", IT_DATE))))));
        check("Italian: the month in Italian, not in English (" + IT_DATE + ")", mi.subject().contains(IT_DATE) && !mi.subject().contains("November"));
        check("Italian: monthly report, date with the month in full", mi.text().contains(I18n.t("it", "mail.report.kind.monthly") + ", " + IT_WHEN));
        check("Italian: html lang=it, and the sections' titles in Italian", mi.html().contains("<html lang=\"it\">")
                && mi.text().contains(I18n.t("it", "mail.report.section.vulns").toUpperCase(Locale.ITALIAN)));

        ReportMail.Context noName = new ReportMail.Context("en", "", "admin@example.org", true, "weekly", WHEN);
        check("without the server's name: 'web server', not empty brackets", ReportMail.message(noName, data(one)).subject().startsWith("[web server] "));
        check("an urgency out of range is shown as the nearest one, never a bare key",
                ReportMail.message(en, data(new JSONArray().put(item(7, "x", "y", "z")))).text().contains("[When you can] x"));
    }

    /** The state, section by section, from the data as ReportData gathers them. */
    static void sections() {
        System.out.println("\n== the state of the server ==");
        ReportMail.Context en = new ReportMail.Context("en", SERVER, "admin@example.org", true, "weekly", WHEN);
        PanelMail.Message m = ReportMail.message(en, data(four()));
        String t = flat(m.text());
        check("the sections, in text and in HTML", List.of("System", "Packages", "Known vulnerabilities", "The panel's TLS certificate",
                        "The sites' certificates", "Services", "Disk space", "Ways back (boot environments)").stream()
                .allMatch(s -> m.text().contains(s.toUpperCase(Locale.ROOT)) && m.html().contains(">" + PanelMail.esc(s) + "<")));
        check("system: installed, running, userland, architecture, end of support in words, patch, branch",
                t.contains("FreeBSD installed: 15.1-RELEASE-p3") && t.contains("Running kernel: 15.1-RELEASE-p2") && t.contains("Architecture: arm64")
                        && t.contains("End of support: 31 December 2026 (in 56 days)") && t.contains("Base system patch: p3") && t.contains("Package branch: quarterly"));
        check("packages: how many, the catalog's date, each package with its new version",
                t.contains("With an update available: 2") && t.contains("Package catalog: published 2 days ago (03/11/2026)")
                        && t.contains("- nginx-1.30.5,3 -> 1.30.6,3"));
        check("  and that the report does not download the catalog again", t.contains(flat(I18n.t("en", "mail.report.catalogNotDownloaded"))));
        check("vulnerabilities: the database's age, then those with a fix and those without",
                t.contains("Vulnerability database: 3 hours ago") && t.contains("With a fix available (you can act): - nginx-1.30.5,3 CVE-2026-0001")
                        && t.contains("(nothing to do for now): - libfoo-1.0 CVE-2026-0002"));
        check("the panel's certificate: name, issuer, expiry in words, where it was read",
                t.contains("Name: CN=web.example.org") && t.contains("Issuer: CN=R11, O=Let's Encrypt")
                        && t.contains("Expiry: in 10 days, on 15 November 2026") && t.contains("Read from: the file /usr/local/etc/daemoxcp-web/tls/fullchain.pem"));
        check("the sites' certificates: each site with its line", t.contains("shop.example.org: Let's Encrypt, ends on 9 November 2026 (in 4 days)"));
        check("services: how many run, and those that do not, with what they are", t.contains("Running: 1 of 2") && t.contains("Not running: - mysql-server (database)"));
        check("space: the df line said in words", t.contains("File system /: 18% used, 24G free of 29G"));
        check("ways back: each one with its state and space", t.contains("default: in use now and at the next restart (4.3G)"));
        check("no Kafka installed: no Kafka section", !m.text().contains(I18n.t("en", "mail.report.section.kafka").toUpperCase(Locale.ROOT)));

        // What could not be measured is said, never left out: a silent report reads as "all fine".
        JSONObject broken = new JSONObject().put("todo", new JSONArray())
                .put("system", new JSONObject().put("measured", false).put("error", "freebsd-version did not answer"))
                .put("packages", new JSONObject().put("measured", false).put("error", "pkg version exited with 3"))
                .put("vulnerabilities", new JSONObject().put("measured", true).put("count", 4).put("databaseAge", ""))
                .put("vulnerabilityDetails", new JSONObject().put("measured", false).put("error", "pkg audit -R stopped"))
                .put("certificate", new JSONObject().put("measured", false).put("error", "there is no certificate in the configuration"))
                .put("support", new JSONObject().put("known", true).put("endOfSupport", "2026-06-30").put("daysToEnd", -10).put("lapsed", true))
                .put("environments", new JSONObject().put("success", false).put("error", "bectl list failed"));
        String b = flat(ReportMail.message(en, broken).text());
        check("not measured: the system, with why", b.contains("FreeBSD: could not be measured: freebsd-version did not answer"));
        check("  the packages, with why", b.contains("could not be measured: pkg version exited with 3"));
        check("  vulnerabilities not split: the count and why, as a warning", b.contains("Warning: 4 vulnerable packages, but the panel could not tell apart those with a fix available: pkg audit -R stopped")
                && b.contains("Vulnerability database: age unknown"));
        check("  the certificate, with why", b.contains("could not be measured: there is no certificate in the configuration"));
        check("  the ways back, with why", b.contains("could not be measured: bectl list failed"));
        check("  the disk space: said, never an empty line", b.contains("DISK SPACE could not be measured"));
        check("support ended: said beside the date", b.contains("End of support: 30 June 2026 (support has ended)"));
        check("no services listed: 0 of 0, not an error", b.contains("Running: 0 of 0"));
        check("nothing to do: no vulnerability with a fix invented", !b.contains("With a fix available"));

        JSONObject many = data(new JSONArray());
        JSONArray list = new JSONArray();
        for (int i = 0; i < ReportMail.PACKAGES_LISTED + 5; i++)
            list.put(new JSONObject().put("package", "p" + i + "-1").put("detail", "needs updating (remote has 2)"));
        many.getJSONObject("packages").put("list", list).put("toUpdate", list.length());
        String mt = flat(ReportMail.message(en, many).text());
        check("more than " + ReportMail.PACKAGES_LISTED + " packages: the rest is said, never cut in silence",
                mt.contains("- p" + (ReportMail.PACKAGES_LISTED - 1) + "-1 -> 2") && !mt.contains("- p" + ReportMail.PACKAGES_LISTED + "-1 -> 2")
                        && mt.contains("- and 5 more packages"));

        JSONObject withKafka = data(new JSONArray()).put("kafka", new JSONObject().put("answered", true).put("total", 2).put("running", 1)
                .put("paused", 0).put("failed", new JSONArray().put("shop-connector")).put("other", 0));
        String k = flat(ReportMail.message(en, withKafka).text());
        check("Kafka installed: its connectors, and the failed one by name",
                k.contains(I18n.t("en", "mail.report.section.kafka").toUpperCase(Locale.ROOT)) && k.contains("Connectors: 2") && k.contains("Failed: - shop-connector"));
    }

    // ===================== the codes =====================

    static void codes() {
        System.out.println("\n== the codes ==");
        for (CodeMail.Kind k : CodeMail.Kind.values()) {
            for (String lang : List.of("en", "it")) {
                PanelMail.Message m = CodeMail.message(k, lang, SERVER, "482913", 10, "203.0.113.7", WHEN);
                String name = k + "/" + lang;
                check(name + ": the code in the text and in the HTML", m.text().contains("482913") && m.html().contains(">482913<"));
                Matcher d = Pattern.compile("\\b(\\d{6})\\b").matcher(m.text());
                check(name + ": the first six-digit number in the text is the code (the tests look for it that way)", d.find() && d.group(1).equals("482913"));
                check(name + ": the code NOT in the subject", !m.subject().contains("482913"));
                String pre = m.html().substring(m.html().indexOf("display:none"), m.html().indexOf("</div>", m.html().indexOf("display:none")));
                check(name + ": the code NOT in the preview line", !pre.contains("482913"));
                check(name + ": the subject says the server", m.subject().startsWith("[" + SERVER + "] "));
                check(name + ": the IP of who asked for it " + (k == CodeMail.Kind.EMAIL_CHANGE ? "is NOT there (it goes to a new address)" : "is there"),
                        (k == CodeMail.Kind.EMAIL_CHANGE) != (m.text().contains("203.0.113.7") && m.html().contains("203.0.113.7")));
                check(name + ": when it was asked for", flat(m.text()).contains(lang.equals("en") ? "5 November 2026 at 20:15 UTC" : IT_WHEN));
                check(name + ": validity in minutes", m.text().contains("10"));
                check(name + ": no link", !m.html().contains("<a ") && !m.html().contains("http"));
            }
        }
        PanelMail.Message en = CodeMail.message(CodeMail.Kind.LOGIN, "en", SERVER, "482913", 10, "203.0.113.7", WHEN);
        check("sign-in: subject", en.subject().equals("[web.example.org] Your sign-in code for the web control panel"));
        PanelMail.Message ip6 = CodeMail.message(CodeMail.Kind.LOGIN, "en", SERVER, "482913", 10, "2001:db8:123:456::1", WHEN);
        Matcher d = Pattern.compile("\\b(\\d{6})\\b").matcher(ip6.text());
        check("sign-in from IPv6: the first six-digit number is still the code", d.find() && d.group(1).equals("482913"));
        check("sign-in without a server's name: 'web server'", CodeMail.message(CodeMail.Kind.LOGIN, "en", "", "482913", 10, "203.0.113.7", WHEN)
                .subject().startsWith("[web server] "));
    }

    // ===================== the texts =====================

    /**
     * No bare language key (I18n.t returns the key when the text is missing): every form is composed in both languages
     * and "mail.report." / "mail.code." / "mail.common." is looked for in the result.
     */
    static void texts() {
        System.out.println("\n== the texts ==");
        Pattern rawKey = Pattern.compile("\\b(?:mail\\.(?:report|code|common)|server\\.report)\\.[A-Za-z]");
        List<String> outputs = new ArrayList<>();
        for (String lang : List.of("en", "it")) {
            for (boolean auto : List.of(true, false))
                for (String f : List.of("daily", "weekly", "monthly"))
                    for (JSONArray todo : List.of(new JSONArray(), new JSONArray().put(item(3, "x", "y", "z")),
                            new JSONArray().put(item(0, "a", "b", "c")).put(item(2, "d", "e", "f")))) {
                        PanelMail.Message m = ReportMail.message(new ReportMail.Context(lang, SERVER, "a@example.org", auto, f, WHEN), data(todo));
                        outputs.add(m.subject()); outputs.add(m.text()); outputs.add(m.html());
                    }
            JSONObject d = data(new JSONArray());
            d.put("certificate", new JSONObject().put("measured", true).put("subjectName", "x").put("issuer", "y").put("expired", true)
                    .put("days", -1).put("expiresEpoch", WHEN.minusDays(3).toEpochSecond()));
            d.put("vulnerabilityDetails", new JSONObject().put("measured", false).put("error", "z")).put("space", "strange")
                    .put("kafka", new JSONObject().put("answered", true).put("total", 1).put("running", 0).put("paused", 0)
                            .put("failed", new JSONArray()).put("other", 1));
            d.getJSONObject("packages").put("catalog", new JSONObject().put("dated", false).put("note", "n")
                    .put("missing", new JSONArray().put("FreeBSD-ports-kmods")));
            PanelMail.Message m = ReportMail.message(new ReportMail.Context(lang, "", "a@example.org", true, "weekly", WHEN), d);
            outputs.add(m.subject()); outputs.add(m.text()); outputs.add(m.html());
            for (CodeMail.Kind k : CodeMail.Kind.values()) {
                PanelMail.Message c = CodeMail.message(k, lang, "", "123456", 15, "", WHEN);
                outputs.add(c.subject()); outputs.add(c.text()); outputs.add(c.html());
            }
        }
        List<String> leaks = new ArrayList<>();
        for (String o : outputs) { Matcher x = rawKey.matcher(o); while (x.find()) leaks.add(o.substring(x.start(), Math.min(o.length(), x.start() + 50))); }
        check(outputs.size() + " composed forms: no bare language key" + (leaks.isEmpty() ? "" : ": " + leaks.subList(0, Math.min(5, leaks.size()))), leaks.isEmpty());
        // The product's name in each language names the web panel ("web" is the same word in both), never the mail one
        check("no form says the mail panel's name", outputs.stream().noneMatch(o -> o.contains("Mail control panel") || o.contains("mail control panel"))
                && I18n.t("en", "mail.common.product").toLowerCase(java.util.Locale.ROOT).contains("web") && I18n.t("it", "mail.common.product").toLowerCase(java.util.Locale.ROOT).contains("web"));
        check("no form has a brace left from a placeholder", outputs.stream().noneMatch(o -> o.matches("(?s).*\\{[A-Za-z]+\\}.*")));

        // Every title the report gives a thing to do exists in both languages, plural forms included (ReportData).
        List<String> missing = new ArrayList<>();
        for (String k : List.of("restart", "versionUnchecked", "endOfSupportPassed", "endOfSupport", "patches", "packagesUnchecked",
                "catalogUnknown", "catalogOld", "vulnUnchecked", "vulnDbUnknown", "vulnDbOld", "clock", "kafkaConnect", "autostart",
                "siteExpired", "siteLeFailed", "panelCertExpired", "panelCertExpiringToday", "panelCertUnchecked", "diskUnchecked",
                "disk", "newRelease", "cloudflareRefused", "cloudflareUnread", "interrupted", "servicesDown",
                "updates.one", "updates.other", "repoNoCatalog.one", "repoNoCatalog.other", "securityFixes.one", "securityFixes.other",
                "kafkaFailed.one", "kafkaFailed.other", "siteEnding.one", "siteEnding.other", "panelCertExpiring.one", "panelCertExpiring.other"))
            for (String lang : List.of("en", "it"))
                if (I18n.t(lang, "mail.report.title." + k).startsWith("mail.report.")) missing.add(lang + ":" + k);
        check("every title of a thing to do, in both languages" + (missing.isEmpty() ? "" : ": missing " + missing), missing.isEmpty());
        check("the new release's title names this panel", I18n.t("en", "mail.report.title.newRelease", Map.of("version", "1.0.1")).contains("DaemoxCP Web 1.0.1"));
    }

    /** With -Dpanelmail.dump=<folder>: the composed messages, to open in a browser (.html) and in a mail program (.eml). */
    static void dump() throws Exception {
        String dir = System.getProperty("panelmail.dump");
        if (dir == null) return;
        java.nio.file.Path d = java.nio.file.Path.of(dir);
        java.nio.file.Files.createDirectories(d);
        JSONObject withKafka = data(four()).put("kafka", new JSONObject().put("answered", true).put("total", 2).put("running", 1)
                .put("paused", 0).put("failed", new JSONArray().put("shop-connector")).put("other", 0));
        write(d, "report-en", ReportMail.message(new ReportMail.Context("en", SERVER, "admin@example.org", true, "weekly", WHEN), withKafka));
        write(d, "report-it", ReportMail.message(new ReportMail.Context("it", SERVER, "admin@example.org", true, "weekly", WHEN), withKafka));
        write(d, "report-none-en", ReportMail.message(new ReportMail.Context("en", SERVER, "admin@example.org", true, "weekly", WHEN), data(new JSONArray())));
        write(d, "report-none-it", ReportMail.message(new ReportMail.Context("it", SERVER, "admin@example.org", false, "weekly", WHEN), data(new JSONArray())));
        write(d, "code-login-en", CodeMail.message(CodeMail.Kind.LOGIN, "en", SERVER, "482913", 10, "203.0.113.7", WHEN));
        write(d, "code-step-up-it", CodeMail.message(CodeMail.Kind.STEP_UP, "it", SERVER, "482913", 10, "203.0.113.7", WHEN));
        write(d, "code-email-change-en", CodeMail.message(CodeMail.Kind.EMAIL_CHANGE, "en", SERVER, "482913", 15, null, WHEN));
        System.out.println("  written in " + d);
    }

    private static void write(java.nio.file.Path d, String name, PanelMail.Message m) throws Exception {
        java.nio.file.Files.writeString(d.resolve(name + ".html"), m.html());
        SmtpClient.Settings s = new SmtpClient.Settings();
        s.sender = "no-reply@example.org";
        s.senderName = "";
        java.nio.file.Files.writeString(d.resolve(name + ".eml"), SmtpClient.composeMessage(s, "admin@example.org", m,
                PanelMail.senderName(m.lang(), SERVER)));
    }

    private static String flat(String s) { return s.replaceAll("\\s+", " "); }

    private static int count(String s, String what) {
        int n = 0;
        for (int i = s.indexOf(what); i >= 0; i = s.indexOf(what, i + 1)) n++;
        return n;
    }

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + name);
        if (ok) passed++; else failed++;
    }
}
