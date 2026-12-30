package org.daemoxcp.web.system;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * EnglishComments: the comment lines the panel wrote in Italian until 25/11/2026 move to English, and nothing else moves.
 *
 * The decisive part is the last one: the texts the code writes today (jail, filter, newsyslog, package branch, rc.d,
 * the installation scripts with the files they write) are put back into Italian with the table and must come out of
 * the migration identical. So the table and the code cannot drift apart without this test seeing it.
 */
public class EnglishCommentsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** The fixed rows of the table (no {n}): Italian, English. */
    static List<String[]> fixedRows() throws Exception {
        List<String[]> rows = new ArrayList<>();
        try (InputStream in = EnglishComments.class.getResourceAsStream(EnglishComments.TABLE)) {
            for (String l : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (l.isBlank() || l.startsWith("//") || !l.contains("\t")) continue;
                String[] r = l.split("\t", 2);
                if (!r[0].contains("{1}")) rows.add(r);
            }
        }
        return rows;
    }

    /** Every row of the table, the other way round: the English line as a pattern, the Italian one as the replacement. */
    static List<Object[]> backwards() throws Exception {
        List<Object[]> rows = new ArrayList<>();
        try (InputStream in = EnglishComments.class.getResourceAsStream(EnglishComments.TABLE)) {
            for (String l : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (l.isBlank() || l.startsWith("//") || !l.contains("\t")) continue;
                String[] r = l.split("\t", 2);
                rows.add(new Object[] { EnglishComments.pattern(r[1]), EnglishComments.replacement(r[0]) });
            }
        }
        return rows;
    }

    /** The text as the code wrote it before: each English comment line of the table back to its Italian one. */
    static String italian(String text, List<Object[]> back) {
        StringBuilder out = new StringBuilder();
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int k = 0;
            while (k < line.length() && (line.charAt(k) == ' ' || line.charAt(k) == '\t')) k++;
            String body = line.substring(k), trimmed = body.stripTrailing();
            if (trimmed.startsWith("#")) {
                for (Object[] r : back) {
                    java.util.regex.Matcher m = ((java.util.regex.Pattern) r[0]).matcher(trimmed);
                    if (m.matches()) { line = line.substring(0, k) + m.replaceFirst((String) r[1]) + body.substring(trimmed.length()); break; }
                }
            }
            if (i > 0) out.append('\n');
            out.append(line);
        }
        return out.toString();
    }

    public static void main(String[] a) throws Exception {
        List<String[]> rows = fixedRows();

        System.out.println("== The table ==");
        check("read from the jar: " + EnglishComments.load().size() + " rows", EnglishComments.load().size() >= 90);
        int same = 0;
        for (String[] r : rows) if (EnglishComments.english(r[0]).equals(r[1]) && EnglishComments.english("    " + r[0]).equals("    " + r[1])) same++;
        check("every fixed Italian line becomes its English one, also indented: " + same + "/" + rows.size(), same == rows.size());
        int stays = 0;
        for (String[] r : rows) if (EnglishComments.english(r[1]).equals(r[1])) stays++;
        check("every English line stays as it is: " + stays + "/" + rows.size(), stays == rows.size());

        System.out.println("\n== The lines that change with a value ==");
        check("my.cnf, an option removed without a value", EnglishComments.english(
                "# disattivato dal pannello: query_cache_type e' rimosso in MySQL 8.4 ed era senza valore")
                .equals("# disabled by the panel: query_cache_type is removed in MySQL 8.4 and had no value"));
        check("my.cnf, a renamed option, two values carried over", EnglishComments.english(
                "# corretto dal pannello: log_slave_updates e' rimosso in MySQL 8.4, il nome attuale e' log_replica_updates")
                .equals("# fixed by the panel: log_slave_updates is removed in MySQL 8.4, the current name is log_replica_updates"));
        check("my.cnf, the days and the seconds", EnglishComments.english(
                "# corretto dal pannello: expire_logs_days e' rimosso in MySQL 8.2 (7 giorni = 604800 secondi)")
                .equals("# fixed by the panel: expire_logs_days is removed in MySQL 8.2 (7 days = 604800 seconds)"));
        String branchOld = "# Scritto dal pannello il 24/11/2026 alle 21:05 (UTC): ramo \"latest\" dei pacchetti.";
        check("package branch: the date turned around and the branch carried over",
                EnglishComments.english(branchOld).equals("# Written by the panel on 2026-11-24 at 21:05 (UTC): package branch \"latest\"."));
        check("and it is what the code writes today for the same moment",
                PkgBranch.content(List.of(), "latest", Instant.parse("2026-11-24T21:05:00Z")).startsWith(EnglishComments.english(branchOld) + "\n"));
        check("fail2ban's anchor line in someone else's pf.conf",
                EnglishComments.english("# Le regole di fail2ban (jail daemoxcp-web-auth): aggiunto dal pannello.")
                        .equals("# The fail2ban rules (jail daemoxcp-web-auth): added by the panel."));
        check("the rc.d script", EnglishComments.english("# Abilitazione:  sysrc daemoxcp_web_enable=YES")
                .equals("# Enable:  sysrc daemoxcp_web_enable=YES"));

        System.out.println("\n== What never changes ==");
        String mixed = "[mysqld]\nauthentication_policy = caching_sha2_password\n"
                + "echo \"Scritto dal pannello per far valere i blocchi di fail2ban.\"\n"
                + "# a comment of whoever administers the server\n"
                + "    # Configurazione SSL   \n";
        String done = EnglishComments.english(mixed);
        check("a line that is not a comment stays, even with the same Italian words inside", done.contains("echo \"Scritto dal pannello"));
        check("a comment that is not in the table stays", done.contains("# a comment of whoever administers the server\n"));
        check("the spaces in front and behind stay", done.endsWith("    # SSL configuration   \n"));
        check("only comment lines changed", EnglishComments.onlyCommentsChanged(mixed, done));
        check("onlyCommentsChanged sees a changed setting", !EnglishComments.onlyCommentsChanged("a = 1\n", "a = 2\n"));
        check("a second pass finds nothing", EnglishComments.english(done).equals(done));

        System.out.println("\n== Today's texts written the old way come back identical ==");
        String[][] texts = {
                { "fail2ban jail of the versions up to 1.0.6", Fail2banTest.JAIL_OF_1_0_6 },
                { "fail2ban filter", Fail2ban.filterText() },
                { "rc.d script", RcService.scriptText("/home/panel/daemoxcp-web.jar") },
                { "Kafka installation", new org.daemoxcp.web.scripts.KafkaScript().getScriptContent() },
                { "nginx and PHP installation", new org.daemoxcp.web.scripts.NginxScript().getScriptContent() },
                { "MySQL installation", new org.daemoxcp.web.scripts.MysqlScript().getScriptContent() } };
        List<Object[]> back = backwards();
        for (String[] t : texts) {
            String old = italian(t[1], back);
            check(t[0] + ": the old text differs (" + (old.equals(t[1]) ? "no Italian line found" : "Italian lines put back")
                    + ") and the migration gives today's text", !old.equals(t[1]) && EnglishComments.english(old).equals(t[1]));
        }

        System.out.println("\n== A file ==");
        Path dir = Files.createTempDirectory("english-comments-test");
        try {
            Path f = dir.resolve("my.cnf");
            String old = "[mysqld]\n# corretto dal pannello: skip_host_cache e' rimosso in MySQL 8.4\nhost_cache_size = 0\n";
            Files.writeString(f, old);
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r-----"));
            check("written: true", EnglishComments.translate(f));
            check("the comment in English, the setting as it was", Files.readString(f)
                    .equals("[mysqld]\n# fixed by the panel: skip_host_cache is removed in MySQL 8.4\nhost_cache_size = 0\n"));
            check("the same permissions (rw-r-----)", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)).equals("rw-r-----"));
            check("the second time: nothing to write", !EnglishComments.translate(f));
            try (Stream<Path> s = Files.list(dir)) {
                check("no temporary file left", s.count() == 1);
            }
            Path link = dir.resolve("link.conf");
            Path target = dir.resolve("target.conf");
            Files.writeString(target, "# Configurazione SSL\n");
            Files.createSymbolicLink(link, target);
            check("a link is not followed", !EnglishComments.translate(link) && Files.readString(target).equals("# Configurazione SSL\n"));
            Path latin1 = dir.resolve("latin1.conf");
            Files.write(latin1, "# Configurazione SSL è\n".getBytes(StandardCharsets.ISO_8859_1));
            check("a file that is not UTF-8 is left as it is", !EnglishComments.translate(latin1));
            check("a missing file is nothing to do", !EnglishComments.translate(dir.resolve("missing.conf")));
        } finally {
            try (Stream<Path> s = Files.walk(dir)) {
                s.sorted((x, y) -> y.compareTo(x)).forEach(p -> p.toFile().delete());
            }
        }

        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        if (failed > 0) System.exit(1);
    }
}
