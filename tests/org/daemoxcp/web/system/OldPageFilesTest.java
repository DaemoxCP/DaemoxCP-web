package org.daemoxcp.web.system;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * OldPageFiles, the startup step that removes the page files the panel wrote in admin_pages/ until CLASS-SPLIT.md
 * stage 2e: only those files, only as plain files, never through a link; nginx_default/ and anything else stays, the
 * folder goes only when empty; a second start changes nothing and says nothing (upgrade-panel.sh stops on a migration
 * line at the second start). Runs anywhere, in a temporary folder.
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.OldPageFilesTest
 */
public class OldPageFilesTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final List<String> said = new ArrayList<>();

    static Path pages(Path root, String name) throws Exception {
        Path dir = Files.createDirectories(root.resolve(name).resolve("admin_pages"));
        for (String page : OldPageFiles.NAMES) Files.writeString(dir.resolve(page), "<html>old " + page + "</html>");
        return dir;
    }

    public static void main(String[] args) throws Exception {
        Logger logger = Logger.getLogger(OldPageFiles.class.getName());
        logger.addHandler(new Handler() {
            @Override public void publish(LogRecord r) { said.add(r.getLevel() + ": " + r.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        });
        Path root = Files.createTempDirectory("old-pages");

        System.out.println("== The panel's pages next to nginx's default site ==");
        Path dir = pages(root, "a");
        Path phpinfo = Files.createDirectories(dir.resolve("nginx_default/public_html")).resolve("index.php");
        Files.writeString(phpinfo, "<?php\nphpinfo();\n");
        Files.createDirectories(dir.resolve("nginx_default/errors"));
        Files.writeString(dir.resolve("notes.txt"), "mine");
        int removed = OldPageFiles.remove(dir);
        check("the " + OldPageFiles.NAMES.size() + " page files removed: " + removed, removed == 17
                && OldPageFiles.NAMES.stream().noneMatch(n -> Files.exists(dir.resolve(n), LinkOption.NOFOLLOW_LINKS)));
        check("nginx_default/ stays, with its files", Files.readString(phpinfo).contains("phpinfo") && Files.isDirectory(dir.resolve("nginx_default/errors")));
        check("another file stays, and the folder with it", Files.readString(dir.resolve("notes.txt")).equals("mine") && Files.isDirectory(dir));
        check("one line, the kind upgrade-panel.sh reads as a migration: " + said, said.size() == 1
                && said.get(0).matches("INFO: \\[OldPageFiles\\] DONE: 17 page file\\(s\\) .* \\(the folder stays: it holds other things\\)"));

        System.out.println("\n== A second start ==");
        said.clear();
        check("nothing removed, nothing said", OldPageFiles.remove(dir) == 0 && said.isEmpty() && Files.exists(phpinfo));

        System.out.println("\n== Only the pages: the folder goes too ==");
        said.clear();
        Path only = pages(root, "b");
        check("17 removed, and the empty folder: " + said, OldPageFiles.remove(only) == 17 && !Files.exists(only)
                && said.size() == 1 && said.get(0).endsWith(", and the empty folder"));
        said.clear();
        check("  again: the folder is not there, nothing said", OldPageFiles.remove(only) == 0 && said.isEmpty());

        System.out.println("\n== Links are not followed ==");
        Path outside = Files.createDirectories(root.resolve("outside"));
        Path target = Files.writeString(outside.resolve("index.html"), "not the panel's");
        Path linked = pages(root, "c");
        Files.delete(linked.resolve("index.html"));
        Files.createSymbolicLink(linked.resolve("index.html"), target);
        check("a link named like a page stays, and what it points to: " + OldPageFiles.remove(linked) + " removed",
                Files.isSymbolicLink(linked.resolve("index.html")) && Files.readString(target).equals("not the panel's")
                        && Files.isDirectory(linked));
        Path farPages = pages(root, "d");
        Path linkedFolder = Files.createDirectories(root.resolve("e")).resolve("admin_pages");
        Files.createSymbolicLink(linkedFolder, farPages);
        said.clear();
        check("admin_pages itself a link: not entered, its pages untouched", OldPageFiles.remove(linkedFolder) == 0
                && Files.exists(farPages.resolve("home.html")) && said.isEmpty());
        check("no admin_pages at all: nothing", OldPageFiles.remove(root.resolve("none/admin_pages")) == 0);

        System.out.println("\n== The start runs it, and writes no page any more ==");
        Path main = Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java");
        if (!Files.exists(main)) check("the sources are next to the test (src/, as tests/README.md says)", false);
        else {
            String code = Files.readString(main);
            int i = code.indexOf("private static void bootRepairs()"), j = i < 0 ? -1 : code.indexOf("\n    }\n", i);
            String repairs = i < 0 || j < 0 ? "" : code.substring(i, j);
            check("bootRepairs() runs OldPageFiles", repairs.contains("org.daemoxcp.web.system.OldPageFiles.run();"));
            check("nothing writes the pages to disk (generateAllContent is gone)", !code.contains("generateAllContent"));
        }

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
