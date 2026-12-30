package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * nginx's main file repaired by the health page (NginxRepair, SITES-OUT-OF-ROOT.md stage 6a): the text a repair makes,
 * and the file written in one step, tested, put back when nginx refuses it. In a temporary folder, with nginx's test
 * replaced (NginxControl.test): nothing of the server's is touched.
 */
public class NginxRepairTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final String INCLUDE = "include " + NginxRepair.VHOSTS_INCLUDE + ";";

    public static void main(String[] args) throws Exception {
        I18n.setCurrent("en");
        texts();
        files();
        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }

    static long count(String s, String what) {
        long n = 0;
        for (int i = s.indexOf(what); i >= 0; i = s.indexOf(what, i + 1)) n++;
        return n;
    }

    // ===================== The text of a repair (pure) =====================

    static void texts() {
        System.out.println("== The text a repair makes ==");
        String installer = org.daemoxcp.web.scripts.NginxScript.NGINX_CONF;
        NginxRepair.Repaired none = NginxRepair.repaired(null), blank = NginxRepair.repaired("  \n\t\n");
        check("no file, or an empty one: the installer's own, said as regenerated",
                installer.equals(none.text()) && installer.equals(blank.text())
                        && none.fixed().equals(List.of(I18n.tr("server.health.fix.regenerated"))) && none.failed().isEmpty());
        NginxRepair.Repaired same = NginxRepair.repaired(installer);
        check("the installer's file: nothing to repair (its include is in the http block)",
                installer.equals(same.text()) && same.fixed().isEmpty() && same.failed().isEmpty() && NginxRepair.includedInHttp(installer));

        String noHttp = "events {\n    worker_connections 1024;\n}\n" + INCLUDE + "\n";
        NginxRepair.Repaired nh = NginxRepair.repaired(noHttp);
        check("no http block: left as it is, said (not even the include outside removed)",
                noHttp.equals(nh.text()) && nh.fixed().isEmpty() && nh.failed().equals(List.of(I18n.tr("server.health.fix.noHttpBlock"))));

        String missing = "events {\n}\nhttp {\n    sendfile on;\n}\n";
        NginxRepair.Repaired added = NginxRepair.repaired(missing);
        check("no include: added at the end of the http block, every other byte as it was",
                "events {\n}\nhttp {\n    sendfile on;\n    include /home/panel/configurations_files/vhosts/*.conf;\n}\n".equals(added.text())
                        && added.fixed().equals(List.of(I18n.tr("server.health.fix.includeAdded"))));

        String inServer = "http {\n    server {\n        " + INCLUDE + "\n    }\n}\n";
        NginxRepair.Repaired deeper = NginxRepair.repaired(inServer);
        check("an include inside a server block is not the http block's: one added to the http block",
                !NginxRepair.includedInHttp(inServer) && NginxRepair.includedInHttp(deeper.text()) && count(deeper.text(), INCLUDE) == 2);

        String commented = "http {\n    # " + INCLUDE + "\n}\n";
        check("an include in a comment is no include: one added",
                !NginxRepair.includedInHttp(commented) && NginxRepair.includedInHttp(NginxRepair.repaired(commented).text()));

        String braces = "# an old { brace in a comment\nhttp {\n    log_format x '{ \"a\": \"}\" }';\n    # }\n}\n";
        NginxRepair.Repaired b = NginxRepair.repaired(braces);
        check("braces in comments and quoted strings do not count: the include goes inside the real http block",
                b.text().endsWith("    # }\n    " + INCLUDE + "\n}\n") && NginxRepair.includedInHttp(b.text()));

        String wrong = "http {\n    include /usr/local/etc/nginx/vhosts/*.conf;\n}\n";
        NginxRepair.Repaired w = NginxRepair.repaired(wrong);
        check("an include of another vhosts folder: its path made the panel's, nothing added twice",
                ("http {\n    " + INCLUDE + "\n}\n").equals(w.text()) && w.fixed().equals(List.of(I18n.tr("server.health.fix.includePath"))));

        // Until 05/12/2026 this case lost every site: the include outside was taken for one inside, then removed.
        String orphan = INCLUDE + "\nhttp {\n    sendfile on;\n}\n";
        NginxRepair.Repaired o = NginxRepair.repaired(orphan);
        check("the include only outside every block: removed there and put in the http block (never no include at all)",
                ("http {\n    sendfile on;\n    " + INCLUDE + "\n}\n").equals(o.text()) && count(o.text(), INCLUDE) == 1
                        && o.fixed().equals(List.of(I18n.tr("server.health.fix.duplicates"), I18n.tr("server.health.fix.includeAdded"))));

        String both = "http {\n    " + INCLUDE + "\n}\n    " + INCLUDE + "\n";
        check("the include in the http block and again outside: the outside one removed",
                ("http {\n    " + INCLUDE + "\n}\n").equals(NginxRepair.repaired(both).text()));

        String withBrace = "http {\n}\n" + INCLUDE + " events { }\n";
        check("a line outside with a brace is not only an include: kept as it is",
                NginxRepair.repaired(withBrace).text().contains(INCLUDE + " events { }"));
        String braceInComment = "http {\n}\n" + INCLUDE + " # }\n";
        check("  a brace in its comment is no brace: removed", !NginxRepair.repaired(braceInComment).text().contains(INCLUDE + " # }"));

        String noNewline = "http {\n    " + INCLUDE + "\n}";
        NginxRepair.Repaired nn = NginxRepair.repaired(noNewline);
        check("a file without a newline at its end, already right: not changed (until 05/12/2026 one was added and called a fix)",
                noNewline.equals(nn.text()) && nn.fixed().isEmpty());

        boolean stable = true;
        for (String t : List.of(missing, inServer, commented, braces, wrong, orphan, both, installer)) {
            NginxRepair.Repaired once = NginxRepair.repaired(t), twice = NginxRepair.repaired(once.text());
            stable &= once.text().equals(twice.text()) && twice.fixed().isEmpty();
        }
        check("a repaired text needs no second repair", stable);
    }

    // ===================== The file =====================

    static Path dir;

    static Path fresh(String text, String permissions) throws Exception {
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.toList()) Files.delete(p);
        }
        Path conf = dir.resolve("nginx.conf");
        if (text != null) {
            Files.write(conf, text.getBytes(StandardCharsets.ISO_8859_1));
            Files.setPosixFilePermissions(conf, PosixFilePermissions.fromString(permissions));
        }
        NginxRepair.conf = conf;
        return conf;
    }

    static List<String> names() throws Exception {
        try (Stream<Path> s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    static void files() throws Exception {
        System.out.println("\n== The file, written, tested, put back ==");
        dir = Files.createTempDirectory("nginx-repair");
        Supplier<String> realTest = NginxControl.test;
        AtomicInteger tests = new AtomicInteger();
        AtomicReference<String> seen = new AtomicReference<>();
        AtomicReference<String> answer = new AtomicReference<>();
        // nginx's test as the repair calls it: it records what the file holds at that moment.
        NginxControl.test = () -> {
            tests.incrementAndGet();
            try {
                seen.set(Files.isRegularFile(NginxRepair.conf, LinkOption.NOFOLLOW_LINKS)
                        ? new String(Files.readAllBytes(NginxRepair.conf), StandardCharsets.ISO_8859_1) : null);
            } catch (Exception e) {
                seen.set("unreadable");
            }
            return answer.get();
        };
        try {
            // A byte that is not UTF-8 in a comment: everything the repair does not touch stays byte for byte.
            String before = "# café\nhttp {\n    sendfile on;\n}\n";
            Path conf = fresh(before, "rw-r-----");
            answer.set(null);
            tests.set(0);
            NginxRepair.Result ok = NginxRepair.fixFile();
            String after = new String(Files.readAllBytes(conf), StandardCharsets.ISO_8859_1);
            Path copy = dir.resolve("nginx.conf" + NginxRepair.COPY_SUFFIX);
            check("taken by nginx: the file repaired, tested once with the new text already in place",
                    ok.changed() && !ok.putBack() && ok.failed().isEmpty() && tests.get() == 1 && after.equals(seen.get())
                            && NginxRepair.includedInHttp(after));
            check("  every byte of before still there (é in ISO-8859-1 included)",
                    after.equals("# café\nhttp {\n    sendfile on;\n    " + INCLUDE + "\n}\n")
                            && Files.readAllBytes(conf)[5] == (byte) 0xE9);
            check("  the file of before kept beside it, byte for byte, and said",
                    Arrays.equals(Files.readAllBytes(copy), before.getBytes(StandardCharsets.ISO_8859_1))
                            && ok.fixed().contains(I18n.tr("server.health.fix.copyKept", java.util.Map.of("path", copy.toString())))
                            && ok.fixed().contains(I18n.tr("server.health.fix.includeAdded")));
            check("  the permissions of before kept, on the file and on its copy",
                    "rw-r-----".equals(PosixFilePermissions.toString(Files.getPosixFilePermissions(conf)))
                            && "rw-r-----".equals(PosixFilePermissions.toString(Files.getPosixFilePermissions(copy))));
            check("  nothing else left in the folder (no half-written file)",
                    names().equals(List.of("nginx.conf", "nginx.conf" + NginxRepair.COPY_SUFFIX)));

            conf = fresh(before, "rw-r--r--");
            answer.set("nginx: [emerg] unknown directive");
            tests.set(0);
            NginxRepair.Result refused = NginxRepair.fixFile();
            check("refused by nginx: the file of before back, byte for byte (until 05/12/2026 the refused one stayed)",
                    !refused.changed() && refused.putBack() && Arrays.equals(Files.readAllBytes(conf), before.getBytes(StandardCharsets.ISO_8859_1))
                            && seen.get() != null && seen.get().contains(INCLUDE) && tests.get() == 1);
            check("  said, and nothing called fixed", refused.fixed().isEmpty()
                    && refused.failed().equals(List.of(I18n.tr("server.health.fix.putBack"))));

            String right = "http {\n    " + INCLUDE + "\n}\n";
            conf = fresh(right, "rw-r--r--");
            long mtime = Files.getLastModifiedTime(conf).toMillis();
            tests.set(0);
            NginxRepair.Result nothing = NginxRepair.fixFile();
            check("nothing to repair: not written, no copy, nginx not tested here",
                    !nothing.changed() && !nothing.putBack() && nothing.fixed().isEmpty() && nothing.failed().isEmpty()
                            && tests.get() == 0 && names().equals(List.of("nginx.conf")) && Files.getLastModifiedTime(conf).toMillis() == mtime);

            fresh(null, null);
            Path elsewhere = Files.createTempFile("nginx-target", ".conf");
            Files.writeString(elsewhere, "events {}\nhttp {\n}\n");
            answer.set(null);
            Files.createSymbolicLink(NginxRepair.conf, elsewhere);
            NginxRepair.Result link = NginxRepair.fixFile();
            check("nginx.conf a link to a file of theirs: that one repaired, the link stays (" + link.failed() + ")", link.changed() && link.failed().isEmpty()
                    && Files.isSymbolicLink(NginxRepair.conf) && NginxRepair.repaired(Files.readString(elsewhere)).fixed().isEmpty());
            Files.delete(NginxRepair.conf);
            Files.createSymbolicLink(NginxRepair.conf, elsewhere.resolveSibling("missing"));
            tests.set(0);
            link = NginxRepair.fixFile();
            check("  one that leads nowhere: left alone, said", !link.changed() && link.failed().equals(List.of(I18n.tr("server.health.fix.notRegular")))
                    && Files.isSymbolicLink(NginxRepair.conf) && tests.get() == 0);
            Files.delete(elsewhere);

            conf = fresh(null, null);
            answer.set(null);
            NginxRepair.Result made = NginxRepair.fixFile();
            check("no file: the installer's, rw-r--r--, no copy of a file that was not there",
                    made.changed() && org.daemoxcp.web.scripts.NginxScript.NGINX_CONF.equals(Files.readString(conf))
                            && "rw-r--r--".equals(PosixFilePermissions.toString(Files.getPosixFilePermissions(conf)))
                            && names().equals(List.of("nginx.conf")) && made.fixed().equals(List.of(I18n.tr("server.health.fix.regenerated"))));

            conf = fresh(null, null);
            answer.set("refused");
            NginxRepair.Result gone = NginxRepair.fixFile();
            check("  refused: no file again, as it was", gone.putBack() && !Files.exists(conf, LinkOption.NOFOLLOW_LINKS) && names().isEmpty());

            conf = fresh("# " + "x".repeat(NginxRepair.MAX_SIZE) + "\n", "rw-r--r--");
            NginxRepair.Result big = NginxRepair.fixFile();
            check("a file bigger than nginx.conf can be: not read, not touched, said",
                    !big.changed() && big.failed().equals(List.of(I18n.tr("server.health.fix.readFailed"))) && names().equals(List.of("nginx.conf")));

            String noBlock = "events {\n}\n";
            conf = fresh(noBlock, "rw-r--r--");
            NginxRepair.Result nb = NginxRepair.fixFile();
            check("no http block: not written, said", !nb.changed() && noBlock.equals(Files.readString(conf))
                    && nb.failed().equals(List.of(I18n.tr("server.health.fix.noHttpBlock"))));

            boolean asFile = noBlock.equals(NginxRepair.text()) && NginxRepair.present();
            fresh(null, null);
            boolean noFile = NginxRepair.text() == null && !NginxRepair.present();
            Path target = Files.createTempFile("nginx-target", ".conf");
            Files.writeString(target, noBlock);
            Files.createSymbolicLink(NginxRepair.conf, target);
            boolean throughLink = noBlock.equals(NginxRepair.text()) && NginxRepair.present();
            Files.delete(target);
            boolean toNothing = NginxRepair.text() == null && !NginxRepair.present();
            check("the text read for the page: the file's, as nginx reads it, through a link too; none for no file", asFile && noFile && throughLink && toNothing);
        } finally {
            NginxControl.test = realTest;
            NginxRepair.conf = Path.of(NginxRepair.NGINX_CONF);
            try (Stream<Path> s = Files.list(dir)) {
                for (Path p : s.toList()) Files.delete(p);
            }
            Files.delete(dir);
        }
    }
}
