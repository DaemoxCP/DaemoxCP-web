package org.daemoxcp.web.webserver;

import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Rule r19 in the sources of the whole panel (PAGES-SHAPE.md section 18, phase B): no translated sentence carries an
 * exception's own text (getMessage), which may hold a path, a host, a query; a sentence says the exception's kind and,
 * where it says that the panel's log has the details, the same catch writes the exception to the log. The places left
 * as they are, each with its reason, are listed here and printed. Until 06/12/2026 eight answers of the pages (a version
 * jump's check, a fix's comparison, pkg audit, the report's preview and certificate, the repositories' folder, a branch
 * change) put the exception's text in the sentence.
 *
 * From a folder that links src/:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.webserver.ExceptionTextTest
 */
public class ExceptionTextTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** The places left as they are: the file, the sentence's key, and why. */
    static final Map<String, String> LEFT = new LinkedHashMap<>();
    static {
        String console = "the server's console, read by root at the server's terminal, not a page";
        for (String k : List.of("ConsoleCommands.java console.rootPw.failed", "ConsoleCommands.java console.genericError",
                "Main.java console.run.error", "Main.java console.run.interrupted", "Main.java console.mysql.secretsError",
                "ModifyData.java console.saveFailedWhy"))
            LEFT.put(k, console);
        String register = "an operation's register, kept on disk and shown on its page: as it is until the owner decides how much"
                + " of it a page may show (asked on 06/12/2026)";
        // FreebsdPatches' preview and PackageMaintenance went with the old Updates page (UPDATES-LIKE-MAIL.md stage 5c).
        for (String k : List.of("FreebsdPreparation.java server.os.preparation.22",
                "VersionJump.java server.os.preparation.22",
                "Mysql84Backups.java server.w.runMysql84UpgradeJob.37", "PackageUpgrade.java server.w.runMysql84UpgradeJob.37",
                "Mysql84Upgrade.java server.w.runMysql84UpgradeJob.37", "PackageUpdates.java server.w.runMysql84UpgradeJob.37"))
            LEFT.put(k, register);
        LEFT.put("Mysql84Preflight.java server.w.mysql84Preflight.datadir",
                "the exception is the panel's own sentence (SystemMysql84.checkedDataDir throws only translated ones)");
        LEFT.put("SiteCertificateCheck.java server.acme.untrusted",
                "the reason the JDK gives for a chain it does not trust, about the certificate only (as SiteApisTest allows)");
        LEFT.put("ConnectorMysql.java server.kafka.mysql.ssl", "the text is only looked into, never shown");
    }

    /** The entry of LEFT a found sentence is ("File.java key1,key2": the file and one of its keys), or null. */
    static String leftAs(String found) {
        int space = found.indexOf(' ');
        String file = found.substring(0, space);
        for (String key : found.substring(space + 1).split(",")) if (LEFT.containsKey(file + " " + key)) return file + " " + key;
        return null;
    }

    // ---- the sources, without their comments ----

    /** The source with its comments blanked (strings and characters kept as they are, so that a // in a string stays). */
    static String code(String s) {
        StringBuilder out = new StringBuilder(s.length());
        int i = 0, n = s.length();
        while (i < n) {
            if (s.startsWith("\"\"\"", i)) {
                int j = s.indexOf("\"\"\"", i + 3) + 3;
                out.append(s, i, j);
                i = j;
                continue;
            }
            char c = s.charAt(i);
            if (c == '"' || c == '\'') {
                int j = i + 1;
                while (s.charAt(j) != c) {
                    if (s.charAt(j) == '\\') j++;
                    j++;
                }
                out.append(s, i, j + 1);
                i = j + 1;
                continue;
            }
            if (s.startsWith("//", i)) {
                int j = s.indexOf('\n', i);
                if (j < 0) j = n;
                out.append(" ".repeat(j - i));
                i = j;
                continue;
            }
            if (s.startsWith("/*", i)) {
                int j = s.indexOf("*/", i) + 2;
                out.append(s.substring(i, j).replaceAll("[^\n]", " "));
                i = j;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /** The index of the brace closing the one at {@code open}, strings and characters skipped. */
    static int closing(String s, int open) {
        int depth = 0, j = open, n = s.length();
        while (j < n) {
            if (s.startsWith("\"\"\"", j)) {
                j = s.indexOf("\"\"\"", j + 3) + 3;
                continue;
            }
            char c = s.charAt(j);
            if (c == '"' || c == '\'') {
                int k = j + 1;
                while (s.charAt(k) != c) {
                    if (s.charAt(k) == '\\') k++;
                    k++;
                }
                j = k + 1;
                continue;
            }
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return j;
            j++;
        }
        return n - 1;
    }

    /** The statements of a source: what lies between ; { and } outside strings, spaces squeezed. */
    static List<String> statements(String s) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int i = 0, n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (s.startsWith("\"\"\"", i)) {
                int j = s.indexOf("\"\"\"", i + 3) + 3;
                cur.append(s, i, j);
                i = j;
                continue;
            }
            if (c == '"' || c == '\'') {
                int j = i + 1;
                while (s.charAt(j) != c) {
                    if (s.charAt(j) == '\\') j++;
                    j++;
                }
                cur.append(s, i, j + 1);
                i = j + 1;
                continue;
            }
            if (c == ';' || c == '{' || c == '}') {
                out.add(cur.toString().replaceAll("\\s+", " ").strip());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
            i++;
        }
        out.add(cur.toString().replaceAll("\\s+", " ").strip());
        return out;
    }

    static final Pattern KEY = Pattern.compile("I18n\\.tr\\(\"([^\"]+)\"");
    static final Pattern CATCH = Pattern.compile("catch\\s*\\(([^)]*?)\\s(\\w+)\\)\\s*\\{");

    /** What the rule finds in one source: the sentences with an exception's text, and the promised logs not written. */
    record Found(List<String> texts, List<String> unlogged, int promises) {}

    static Found scan(String file, String source, java.util.Set<String> logKeys) {
        String s = code(source);
        List<String> texts = new ArrayList<>();
        for (String st : statements(s)) {
            if (!st.contains("I18n.tr(") || !(st.contains("getMessage()") || st.contains("getLocalizedMessage()"))) continue;
            Matcher k = KEY.matcher(st);
            String keys = "";
            while (k.find()) keys += (keys.isEmpty() ? "" : ",") + k.group(1);
            texts.add(file + " " + keys);
        }
        List<String> unlogged = new ArrayList<>();
        int promises = 0;
        Matcher m = CATCH.matcher(s);
        while (m.find()) {
            String v = m.group(2);
            String block = s.substring(m.end() - 1, closing(s, m.end() - 1) + 1);
            boolean promise = Pattern.compile("ExchangeHelpers\\.failure\\(\\s*" + v + "\\s*\\)").matcher(block).find()
                    || !file.equals("CloudflareManager.java") && Pattern.compile("(?<![\\w.])failure\\(\\s*" + v + "\\s*\\)").matcher(block).find();
            Matcher k = KEY.matcher(block);
            while (!promise && k.find()) promise = logKeys.contains(k.group(1));
            if (!promise) continue;
            promises++;
            // The log gets the exception, or at least its own words.
            boolean logged = Pattern.compile("\\.(log|warning|severe|info)\\([^;]*\\b" + v + "\\b").matcher(block).find();
            if (!logged) unlogged.add(file + ": " + block.replaceAll("\\s+", " ").substring(0, Math.min(140, block.replaceAll("\\s+", " ").length())));
        }
        return new Found(texts, unlogged, promises);
    }

    public static void main(String[] args) throws Exception {
        JSONObject en = new JSONObject(Files.readString(Path.of("src/main/resources/lang/en.json")));
        java.util.Set<String> logKeys = new java.util.HashSet<>();
        for (String k : en.keySet()) if (en.getString(k).contains("panel's log")) logKeys.add(k);

        System.out.println("== The rule, on sources written here ==");
        java.util.Set<String> none = java.util.Set.of("x.logged");
        check("an exception's text in a translated sentence: found", scan("A.java",
                "class A { void a() { try { } catch (Exception e) { r.put(\"error\", I18n.tr(\"x.why\", Map.of(\"m\", String.valueOf(e.getMessage())))); } } }", none)
                .texts().equals(List.of("A.java x.why")));
        check("  over several lines, after a comment with a ; and a string with // : found", scan("A.java",
                "class A { void a() { // it stops; here\n String u = \"https://x\"; try { } catch (IOException e) {\n return I18n.tr(\"x.why\",\n"
                + " Map.of(\"m\", e.getMessage())); } } }", none).texts().equals(List.of("A.java x.why")));
        check("  its kind: not found", scan("A.java",
                "class A { void a() { try { } catch (Exception e) { return I18n.tr(\"x.why\", Map.of(\"kind\", e.getClass().getSimpleName())); } } }", none)
                .texts().isEmpty());
        check("  the text in the log, the kind in the sentence: not found", scan("A.java",
                "class A { void a() { try { } catch (Exception e) { LOGGER.warning(\"x: \" + e.getMessage()); return I18n.tr(\"x.why\", Map.of(\"kind\", e.getClass().getSimpleName())); } } }", none)
                .texts().isEmpty());
        check("  in a comment: not found", scan("A.java",
                "class A { /* I18n.tr(\"x.why\", e.getMessage()); */ void a() { } }", none).texts().isEmpty());
        check("a sentence that promises the log, without it: found", scan("A.java",
                "class A { void a() { try { } catch (Exception e) { return I18n.tr(\"x.logged\", Map.of(\"kind\", e.getClass().getSimpleName())); } } }", none)
                .unlogged().size() == 1);
        check("  ExchangeHelpers.failure without the log: found", scan("A.java",
                "class A { void a() { try { } catch (Exception ex) { return ExchangeHelpers.failure(ex); } } }", none).unlogged().size() == 1);
        check("  with LOGGER.log(..., e): not found", scan("A.java",
                "class A { void a() { try { } catch (Exception e) { LOGGER.log(Level.WARNING, \"x\", e); return I18n.tr(\"x.logged\", Map.of()); } } }", none)
                .unlogged().isEmpty());
        check("  another variable's log does not count", scan("A.java",
                "class A { void a() { try { } catch (Exception e) { LOGGER.log(Level.WARNING, \"x\", other); return I18n.tr(\"x.logged\", Map.of()); } } }", none)
                .unlogged().size() == 1);

        System.out.println("\n== The panel's sources ==");
        Path src = Path.of("src/main/java");
        if (!Files.isDirectory(src)) {
            check("the sources are here (run from the folder with src/)", false);
        } else {
            List<String> texts = new ArrayList<>(), unlogged = new ArrayList<>();
            int files = 0, promises = 0;
            try (Stream<Path> all = Files.walk(src)) {
                for (Path f : all.filter(x -> x.toString().endsWith(".java")).sorted().toList()) {
                    files++;
                    Found found = scan(f.getFileName().toString(), Files.readString(f), logKeys);
                    texts.addAll(found.texts());
                    unlogged.addAll(found.unlogged());
                    promises += found.promises();
                }
            }
            TreeSet<String> shown = new TreeSet<>(), left = new TreeSet<>(), stale = new TreeSet<>(LEFT.keySet());
            for (String t : texts) {
                String l = leftAs(t);
                if (l == null) shown.add(t);
                else { left.add(l); stale.remove(l); }
            }
            check(files + " classes: no translated sentence with an exception's text, but those left as they are" + (shown.isEmpty() ? "" : ": " + shown),
                    files > 300 && shown.isEmpty());
            for (String l : left) System.out.println("         left: " + l + " (" + LEFT.get(l) + ")");
            check("  each place left is still there (none to take off the list)" + (stale.isEmpty() ? "" : ": " + stale), stale.isEmpty());
            check(promises + " catches whose sentence says the panel's log has the details: each writes the exception there"
                    + (unlogged.isEmpty() ? "" : ": " + unlogged), promises >= 40 && unlogged.isEmpty());
        }

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
