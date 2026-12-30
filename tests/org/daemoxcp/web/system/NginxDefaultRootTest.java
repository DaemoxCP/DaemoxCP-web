package org.daemoxcp.web.system;

import org.daemoxcp.web.scripts.NginxScript;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * NginxDefaultRoot, the startup step that removes admin_pages/nginx_default/, the web root with a phpinfo() file that
 * the console's NGINX + PHP installer made until 28/11/2026 and that nothing served: removed only when it is exactly
 * the installer's, never through a link, with admin_pages/ when that is left empty; kept, with a line that is not a
 * migration's, in every other case; silent at the second start. And the installer no longer makes it. Runs anywhere,
 * in a temporary folder; the last checks read ServerSetup.java from src/ next to it and parse the installer with sh -n.
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.NginxDefaultRootTest
 */
public class NginxDefaultRootTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final List<String> said = new ArrayList<>();
    // The lines upgrade-panel.sh reads as migrations (migration_lines), its first alternative.
    static final Pattern MIGRATION = Pattern.compile("^(INFO|WARNING|SEVERE): \\[[A-Za-z0-9]+\\] [A-Z_]+: .*");

    /** An admin_pages/ with the installer's web root in it, exactly as the installer made it. */
    static Path installers(Path root, String name) throws Exception {
        Path pages = Files.createDirectories(root.resolve(name).resolve("admin_pages"));
        Files.writeString(Files.createDirectories(pages.resolve("nginx_default/public_html")).resolve("index.php"), NginxDefaultRoot.PHPINFO);
        Files.createDirectories(pages.resolve("nginx_default/errors"));
        return pages;
    }

    static boolean kept(Path pages, String why) throws Exception {
        said.clear();
        boolean removed = NginxDefaultRoot.remove(pages);
        boolean line = said.size() == 1 && said.get(0).contains(why) && !MIGRATION.matcher(said.get(0)).matches();
        if (!line) System.out.println("           said: " + said);
        return !removed && Files.exists(pages.resolve("nginx_default")) && line;
    }

    public static void main(String[] args) throws Exception {
        Logger.getLogger(NginxDefaultRoot.class.getName()).addHandler(new Handler() {
            @Override public void publish(LogRecord r) { said.add(r.getLevel() + ": " + r.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        });
        Path root = Files.createTempDirectory("nginx-default");

        System.out.println("== Exactly the installer's ==");
        Path only = installers(root, "a");
        check("removed, and admin_pages/ with it (empty): " + said, NginxDefaultRoot.remove(only) && !Files.exists(only)
                && said.size() == 1 && MIGRATION.matcher(said.get(0)).matches() && said.get(0).contains("; and the empty"));
        said.clear();
        check("  a second start: nothing, nothing said", !NginxDefaultRoot.remove(only) && said.isEmpty());
        Path withOther = installers(root, "b");
        Files.writeString(withOther.resolve("notes.txt"), "mine");
        said.clear();
        check("next to another file: removed, admin_pages/ and the file stay", NginxDefaultRoot.remove(withOther)
                && !Files.exists(withOther.resolve("nginx_default")) && Files.readString(withOther.resolve("notes.txt")).equals("mine")
                && said.size() == 1 && !said.get(0).contains("empty"));

        System.out.println("\n== Anything else: kept, said, not a migration ==");
        Path changed = installers(root, "c");
        Files.writeString(changed.resolve("nginx_default/public_html/index.php"), NginxDefaultRoot.PHPINFO + "echo 1;\n");
        check("index.php changed", kept(changed, "index.php is not the installer's")
                && Files.readString(changed.resolve("nginx_default/public_html/index.php")).endsWith("echo 1;\n"));
        Path more = installers(root, "d");
        Files.writeString(more.resolve("nginx_default/public_html/site.html"), "a page");
        check("another file in public_html", kept(more, "public_html holds [index.php, site.html]"));
        Path errors = installers(root, "e");
        Files.writeString(errors.resolve("nginx_default/errors/404.html"), "x");
        check("errors not empty", kept(errors, "errors holds [404.html]"));
        Path extra = installers(root, "f");
        Files.createDirectories(extra.resolve("nginx_default/logs"));
        check("another folder next to them", kept(extra, "it holds [errors, logs, public_html]"));

        System.out.println("\n== Links are not followed ==");
        Path outside = Files.createDirectories(root.resolve("outside"));
        Path target = Files.writeString(outside.resolve("index.php"), NginxDefaultRoot.PHPINFO);
        Path linkedFile = installers(root, "g");
        Files.delete(linkedFile.resolve("nginx_default/public_html/index.php"));
        Files.createSymbolicLink(linkedFile.resolve("nginx_default/public_html/index.php"), target);
        check("index.php a link to the installer's content: kept, and what it points to",
                kept(linkedFile, "index.php is not a plain file") && Files.readString(target).equals(NginxDefaultRoot.PHPINFO));
        Path far = installers(root, "h");
        Path linkedRoot = Files.createDirectories(root.resolve("i").resolve("admin_pages"));
        Files.createSymbolicLink(linkedRoot.resolve("nginx_default"), far.resolve("nginx_default"));
        check("nginx_default a link to a copy of the installer's: kept, the copy untouched",
                kept(linkedRoot, "not a plain folder") && Files.exists(far.resolve("nginx_default/public_html/index.php")));
        Path linkedHtml = installers(root, "j");
        Path farHtml = Files.createDirectories(root.resolve("k"));
        Files.move(linkedHtml.resolve("nginx_default/public_html"), farHtml.resolve("public_html"));
        Files.createSymbolicLink(linkedHtml.resolve("nginx_default/public_html"), farHtml.resolve("public_html"));
        check("public_html a link: kept, what it points to untouched", kept(linkedHtml, "public_html or errors is not a plain folder")
                && Files.exists(farHtml.resolve("public_html/index.php")));
        said.clear();
        check("no admin_pages/nginx_default at all: nothing, nothing said",
                !NginxDefaultRoot.remove(root.resolve("none/admin_pages")) && said.isEmpty());

        System.out.println("\n== The installer and the start ==");
        String script = new NginxScript().getScriptContent();
        check("the installer makes no nginx_default and no phpinfo() file",
                !script.replaceAll("(?m)^#.*$", "").contains("nginx_default") && !script.replaceAll("(?m)^#.*$", "").contains("phpinfo"));
        check("  and needs no argument (the Home tells to run it as it is)", !script.contains("<base_directory>") && !script.contains("BASE_DIR"));
        Path sh = root.resolve("install_nginx_php.sh");
        Files.writeString(sh, script);
        Process p = new ProcessBuilder("sh", "-n", sh.toString()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        check("  its shell is valid (sh -n)" + (out.isBlank() ? "" : ": " + out.trim()), p.waitFor() == 0);
        Path main = Path.of("src/main/java/org/daemoxcp/web/RootPartStart.java");
        if (!Files.exists(main)) check("the sources are next to the test (src/, as tests/README.md says)", false);
        else {
            String code = Files.readString(main);
            int i = code.indexOf("private static void bootRepairs()"), j = i < 0 ? -1 : code.indexOf("\n    }\n", i);
            String repairs = i < 0 || j < 0 ? "" : code.substring(i, j);
            int pages = repairs.indexOf("OldPageFiles.run();"), web = repairs.indexOf("NginxDefaultRoot.run();");
            check("bootRepairs() runs it, after the old pages' cleanup", web > 0 && pages > 0 && web > pages);
            // The menu's installation is ServerSetup's (28/12/2026).
            String setup = Files.readString(Path.of("src/main/java/org/daemoxcp/web/ServerSetup.java"));
            check("the installation runs the installer with no argument", setup.contains("script(\"install_nginx_php.sh\", Map.of())")
                    && setup.contains("new ProcessBuilder(\"/bin/sh\", scripts.resolve(name).toString())"));
        }

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
