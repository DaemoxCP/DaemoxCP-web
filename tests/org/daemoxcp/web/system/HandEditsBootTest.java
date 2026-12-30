package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * No start of the panel, and no work of its own, writes over what somebody changed by hand (29/12/2026): what is changed in the
 * server's configuration goes through HandEdits or Redrawn, and this test refuses a repair that does not without a reason written here.
 *  1. every class the start calls looks first whether the file was changed by hand, or is in the list below;
 *  2. each place has its name, once, its sentence in both languages, and is in HandPlaces' list for the page;
 *  3. no file written by the panel says that what one writes in it is lost.
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.HandEditsBootTest      (in the sources' folder)
 */
public class HandEditsBootTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    private static final String OWN = "the panel's own files, folders or users", RIGHTS = "owners and permissions, not what a file says",
            MOVES = "from an old version's form to today's, once; a text somebody changed is left", RULES = "keeps the prints of what it wrote (PfWritten): a pf.conf of somebody's is left",
            SECRET = "its own password or certificate, with the service that uses it", WATCH = "looks and says, or works in memory";

    /** Who moves a file into place without looking for a link there, and why it may. */
    private static final Map<String, String> OWN_MOVES = Map.ofEntries(
            Map.entry("HandEdits", "asked by a person: the link gives way to a copy"),
            Map.entry("HttpRedirect", "the file itself, or its link, put beside and brought back"), Map.entry("FtpServer", "the folder of the FTP server's jail"),
            Map.entry("MysqlCrl", "the list of the revoked certificates, the panel's"), Map.entry("SiteUser", "the pool of a site taken away, to its archive"));

    /** What the start calls that needs no place, and why. */
    private static final Map<String, String> ALONE = new TreeMap<>(Map.ofEntries(
            Map.entry("PathMigration", MOVES), Map.entry("HandPlaces", "the list itself"), Map.entry("PanelUpdate", OWN), Map.entry("JavaUpdate", OWN), Map.entry("RcService", OWN),
            Map.entry("ServiceDataFolders", RIGHTS), Map.entry("OldPageFiles", OWN), Map.entry("NginxDefaultRoot", MOVES), Map.entry("OldTempFiles", OWN), Map.entry("PkgBranch", OWN),
            Map.entry("EnglishComments", MOVES), Map.entry("SiteKeys", RIGHTS), Map.entry("VhostHistory", OWN), Map.entry("Followers", "the DNS and the time zone follow the server's"),
            Map.entry("PackageDownloads", "pkg's old downloads"), Map.entry("VulnerabilityList", WATCH), Map.entry("SitePages", MOVES), Map.entry("SiteAcme", OWN),
            Map.entry("SitePermissionCheck", RIGHTS), Map.entry("CronMoves", MOVES), Map.entry("PanelSecrets", SECRET), Map.entry("MysqlSslDir", RIGHTS),
            Map.entry("MysqlTlsConf", RIGHTS + "; MySQL given what the file says"), Map.entry("MysqlServerCertMove", SECRET), Map.entry("MysqlSharedCerts", SECRET),
            Map.entry("MysqlSocket", RIGHTS + ", and the link of before"), Map.entry("MysqlReinstall", OWN), Map.entry("PhpJails", "its jails' files are JailCron's and PhpFpmGraceful's"),
            Map.entry("PfPolicy", RULES), Map.entry("AddressBans", "its own table and anchor in pf"), Map.entry("SiteFiles", RIGHTS), Map.entry("HalfMade", OWN), Map.entry("UpgradeCopies", RIGHTS),
            Map.entry("DebeziumPluginRights", RIGHTS), Map.entry("DebeziumTls", SECRET), Map.entry("ConnectorOwnUsers", SECRET), Map.entry("SiteUserGrants", SECRET),
            Map.entry("KafkaConnectAtBoot", WATCH)));

    /** Places whose first look asks nothing of the version before, and why. */
    private static final Map<String, String> NO_SINCE = Map.of(
            "cron-allow", "adds names, and takes none away",
            "accounting", "with the choice in loader.conf the repair writes nothing", "f.id", "Redrawn looks at the version before by itself");

    public static void main(String[] a) throws Exception {
        Path src = Path.of("src/main/java/org/daemoxcp/web");
        List<Path> files;
        try (var walk = Files.walk(src)) { files = walk.filter(f -> f.toString().endsWith(".java")).sorted().toList(); }
        Map<String, String> sources = new TreeMap<>();
        for (Path f : files) sources.put(f.getFileName().toString().replace(".java", ""), Files.readString(f));

        System.out.println("== 1. What the start calls");
        String start = sources.get("RootPartStart");
        start = start.substring(start.indexOf("void bootRepairs() {"));
        start = start.substring(0, start.indexOf("\n    }\n")).replaceAll("(?m)\\s*//.*$", "");
        TreeSet<String> met = new TreeSet<>(), wrong = new TreeSet<>();
        Matcher m = Pattern.compile("\\b([A-Z][A-Za-z0-9]+)(?:\\.|::)[a-z][A-Za-z]*\\b").matcher(start);
        while (m.find()) if (!m.group(1).matches("Path|Main|List|Duration")) met.add(m.group(1));
        check("the start was read: " + met.size() + " classes", met.size() > 45);
        for (String c : met) {
            boolean looks = sources.get(c) != null && sources.get(c).matches("(?s).*\\b(?:HandEdits|Redrawn)\\.(?:tend|settle)\\(.*");
            if (!looks && !ALONE.containsKey(c)) wrong.add(c);
        }
        check("each looks whether somebody changed its files, or is in the list with its reason: " + wrong, wrong.isEmpty());
        TreeSet<String> gone = new TreeSet<>(ALONE.keySet());
        gone.removeAll(met);
        check("  and the list has nobody more: " + gone, gone.isEmpty());

        System.out.println("\n== 2. The places");
        TreeSet<String> ids = new TreeSet<>(), hold = new TreeSet<>();
        List<String> twice = new ArrayList<>();
        Pattern made = Pattern.compile("(?:Place\\.(?:part|whole|change|elsewhere)|new Redrawn\\.File|SysctlConf\\.place|inJail|\\bconf)\\(\\s*\"([a-z0-9-]+):?\"");
        for (var s : sources.entrySet()) {
            if (s.getKey().equals("HandEdits") || s.getKey().equals("Redrawn")) continue;
            m = made.matcher(s.getValue());
            TreeSet<String> here = new TreeSet<>();
            while (m.find()) here.add(m.group(1));
            // The server's list of who may use cron, and each jail's: the same words are true of both.
            for (String id : here) if (!ids.add(id) && !id.equals("cron-allow")) twice.add(id);
            if (!here.isEmpty()) hold.add(s.getKey());
        }
        ids.add(SiteBans.ID);
        check("each name in one class (" + ids.size() + "): " + twice, twice.isEmpty() && ids.size() > 30);
        String list = sources.get("HandPlaces");
        hold.removeIf(c -> Pattern.compile("\\b" + c + "\\b").matcher(list).find() || c.equals("FtpGuard") && sources.get("FtpServer").contains("FtpGuard.places()")
                || c.equals("FtpJail") && sources.get("FtpServer").contains("FtpJail.files("));
        check("each class with places is in the page's list: " + hold, hold.isEmpty());
        for (String lang : List.of("en", "it")) {
            JSONObject t = new JSONObject(Files.readString(Path.of("src/main/resources/lang/" + lang + ".json")));
            TreeSet<String> missing = new TreeSet<>(), more = new TreeSet<>();
            for (String id : ids) if (!t.has("hand." + id)) missing.add(id);
            for (String k : t.keySet()) if (k.startsWith("hand.") && !ids.contains(k.substring(5))) more.add(k);
            check("each has its sentence, in " + lang + ": missing " + missing + ", of nobody " + more, missing.isEmpty() && more.isEmpty());
        }

        System.out.println("\n== 3. What the files say");
        Pattern lost = Pattern.compile("(?i)rewrit\\w+ (?:by the panel |by it |this block\\) )?at (?:every|each|startup|start|its start)|written again (?:at (?:every|each|its) start|\\.)|do not (?:edit|touch|change)|(?:is|are|will be) lost at");
        List<String> says = new ArrayList<>();
        for (Path f : files) {
            int n = 0;
            boolean text = false;   // inside a text block a line of comment is the file's, not the source's
            for (String l : Files.readAllLines(f)) {
                n++;
                String line = l.strip();
                boolean was = text;
                if (l.split("\"\"\"", -1).length % 2 == 0) text = !text;
                if (!was && (line.startsWith("*") || line.startsWith("//") || line.startsWith("/*"))) continue;
                // crontab's own first line, which FreeBSD writes in a user's crontab
                if (line.contains("DO NOT EDIT THIS FILE - edit the master and reinstall")) continue;
                if (lost.matcher(line.replaceAll("/\\*.*?\\*/|\\s//.*", "")).find()) says.add(f.getFileName() + ":" + n);
            }
        }
        check("none says that what one writes in it is lost: " + says, says.isEmpty());

        System.out.println("\n== 4. A link of somebody's in the place of a file");
        List<String> over = new ArrayList<>();
        for (String c : new TreeSet<>(List.of(list.split("[^A-Za-z0-9]+"))))
            if (sources.containsKey(c) && sources.get(c).contains("Files.move(") && !sources.get(c).contains("LinkTarget") && !OWN_MOVES.containsKey(c)) over.add(c);
        check("each class of the page's list that puts a file in its place writes through it (LinkTarget), or is here with its reason: " + over, over.isEmpty());

        System.out.println("\n== 5. The first start after a version that kept no notes");
        TreeSet<String> silent = new TreeSet<>();
        int places5 = 0;
        for (Path f : files) {
            if (f.getFileName().toString().equals("HandEdits.java")) continue;
            String source = Files.readString(f);
            Matcher p = Pattern.compile("Place\\.(?:whole|part|change|elsewhere)\\(\\s*(\"[^\"]*\"|[\\w.]+)").matcher(source);
            while (p.find()) {
                places5++;
                String s = statement(source, p.start());
                if (!s.contains(".since(") && !s.contains(".mine(") && !s.contains(".shownOnly(")) silent.add(p.group(1).replace("\"", ""));
            }
        }
        check("each place (" + places5 + ") says since which version it is written so, or is here with its reason: " + silent, places5 > 8 && silent.equals(NO_SINCE.keySet()));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    /** From there to where it ends: a comma, a semicolon or a bracket of whoever is around it. */
    private static String statement(String source, int from) {
        int depth = 0;
        boolean quoted = false;
        for (int i = from; i < source.length(); i++) {
            char c = source.charAt(i);
            if (quoted) {
                if (c == '\\') i++;
                else if (c == '"') quoted = false;
            } else if (c == '"') quoted = true;
            else if ("({".indexOf(c) >= 0) depth++;
            else if (")}".indexOf(c) >= 0) { if (--depth < 0) return source.substring(from, i); }
            else if ((c == ';' || c == ',') && depth == 0) return source.substring(from, i);
        }
        return source.substring(from);
    }
}
