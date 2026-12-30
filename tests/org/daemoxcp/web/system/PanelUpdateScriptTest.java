package org.daemoxcp.web.system;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The update program (daemoxcp-web-update, carried by the jar, ONE-CLICK-UPDATE.md stage 1). Each rule is shown to
 * hold on the program and to be broken by a sample that breaks it, so that a rule that no longer sees anything is
 * noticed.
 *
 * <p>Anywhere, from the project's folder (or with the jar's copy): the program's rules read in its text (no network,
 * never the panel's folder moved, MySQL's data copied only as mysql, no fixed name in /tmp, no signal to a pattern,
 * a time limit on what can hang, every mv and cp checked, the state functions in subshells), the names it shares with
 * the panel (the parts' users, pidfiles, titles and logs, the version jump's phases, the product, the key of DaemoxCP
 * Mail's releases), and its functions run alone in sh: a log read from its mark (and from its copy set aside), the
 * three logs of a start, the files of a release taken only as plain files within their size, the jails compared, a
 * site asked again before its code counts, the names of the sites asked, the services of the snapshot as rc chooses
 * them (on FreeBSD), the order of versions as ReleaseCheck's, --check-log, the old scripts as its wrappers.
 *
 * <p>As root on FreeBSD with the panel running as a service (the VM), also the program itself: a release signed with
 * a key made here, in a folder (--source, --trust-key: the options for the tests), and one defect at a time, each
 * refused with its reason and "failed" for the page, the running panel left as it was (same process, same jar, no
 * boot environment, no update folder); a signal during the snapshot; the lock; the usage; a full way back refused
 * when the PHP jails changed, before anything is touched; MySQL's data copied by mysql (a file mysql cannot read
 * stops the copy, which root would have read). The upgrade itself, which stops and starts the panel, is tried
 * separately on the VM (the button, the terminal, the way back by itself): it is not a test to run between two others.
 *
 * <pre>
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PanelUpdateScriptTest
 * </pre>
 *
 * Created by Pietro Giuseppe D'Amico.
 */
public class PanelUpdateScriptTest {

    static final String RESOURCE = "/upgrade/daemoxcp-web-update.sh";
    static final Path SOURCE = Path.of("src/main/resources/upgrade/daemoxcp-web-update.sh");
    static final String JAR = "daemoxcp-web.jar", MANIFEST = "daemoxcp-web-release.txt";
    static final String SCRIPT_NAME = "daemoxcp-web-update.sh";
    static final Path RC = Path.of("/usr/local/etc/rc.d/daemoxcp_web");

    static int failed = 0;
    static String text;
    static Path base, script, state, lock, release, testKey, testPub;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    record Result(int code, String out) {
        boolean says(String s) { return out.contains(s); }
    }

    /** A command with its words as arguments, its output and errors together; stopped after its time. */
    static Result sh(List<String> cmd, Map<String, String> env, int seconds) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().putAll(env);
        Process p = pb.start();
        p.getOutputStream().close();
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try (InputStream in = p.getInputStream()) {
                in.transferTo(said);
            } catch (IOException e) {
                // the process ended
            }
        });
        reader.start();
        boolean ended = p.waitFor(seconds, TimeUnit.SECONDS);
        if (!ended) p.destroyForcibly().waitFor();
        reader.join(5000);
        return new Result(ended ? p.exitValue() : -1, said.toString(StandardCharsets.UTF_8));
    }

    static Result sh(List<String> cmd, Map<String, String> env) throws Exception {
        return sh(cmd, env, 300);
    }

    static String out(String... cmd) throws Exception {
        return sh(List.of(cmd), Map.of()).out().trim();
    }

    static Result update(String... words) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("/bin/sh", script.toString()));
        cmd.addAll(List.of(words));
        return sh(cmd, Map.of("DAEMOXCP_WEB_UPDATE_STATE", state.toString(), "DAEMOXCP_WEB_UPDATE_LOCK",
                lock.toString()));
    }

    static Map<String, String> statusFile() throws IOException {
        Map<String, String> m = new HashMap<>();
        Path f = state.resolve("panel-update.status");
        if (!Files.exists(f)) return m;
        for (String l : Files.readAllLines(f, StandardCharsets.UTF_8)) {
            int i = l.indexOf('=');
            if (i > 0) m.put(l.substring(0, i), l.substring(i + 1));
        }
        return m;
    }

    static String status(String key) throws IOException {
        return statusFile().getOrDefault(key, "");
    }

    static boolean freebsd() {
        return "FreeBSD".equals(System.getProperty("os.name"));
    }

    // ---------------------------------------------------------------------------------------------------------------
    // The program, and its functions alone

    /** The program as the project has it, or as the jar carries it. */
    static String program() throws IOException {
        if (Files.isRegularFile(SOURCE)) {
            System.out.println("The program: " + SOURCE);
            return Files.readString(SOURCE, StandardCharsets.UTF_8);
        }
        try (InputStream in = PanelUpdateScriptTest.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IllegalStateException("neither " + SOURCE + " nor the jar's " + RESOURCE);
            System.out.println("The program: the jar's " + RESOURCE);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** One function of the program, from its line to its closing brace at the start of a line. */
    static String fn(String source, String name) {
        int i = source.indexOf("\n" + name + "() {");
        if (i < 0) throw new IllegalStateException("no function " + name + "() in the program");
        int e = source.indexOf("\n}\n", i);
        return source.substring(i + 1, e + 3);
    }

    static String fn(String name) {
        return fn(text, name);
    }

    /** One function of the program written as a subshell, "name() (", to its closing parenthesis alone on a line. */
    static String subshellFn(String name) {
        int i = text.indexOf("\n" + name + "() (");
        if (i < 0) throw new IllegalStateException("no function " + name + "() ( in the program");
        int e = text.indexOf("\n)\n", i);
        return text.substring(i + 1, e + 3);
    }

    /** The lines of the program that set a variable, in their order (MIGRATIONS is written in pieces). */
    static String assignments(String name) {
        StringBuilder b = new StringBuilder();
        for (String l : text.split("\n")) if (l.startsWith(name + "=")) b.append(l).append('\n');
        return b.toString();
    }

    /**
     * Functions run alone by sh, with their arguments. With {@code stub} timeout(1) only runs its command (its time
     * limit is not what is tested, and macOS has none); say prints its words.
     */
    static Result run(boolean stub, String body, String... args) throws Exception {
        Path f = Files.createTempFile(base, "run.", ".sh");
        String head = (stub ? "timeout() { shift 2; \"$@\"; }\n" : "") + "say() { printf '%s\\n' \"$*\"; }\n";
        Files.writeString(f, head + body + "\n", StandardCharsets.UTF_8);
        List<String> cmd = new ArrayList<>(List.of("/bin/sh", f.toString()));
        cmd.addAll(List.of(args));
        return sh(cmd, Map.of(), 120);
    }

    // ---------------------------------------------------------------------------------------------------------------
    // The rules read in the text

    /** The code lines: comment lines out, continued lines joined, a message split in two strings made one. */
    static List<String> joined(String source) {
        List<String> lines = new ArrayList<>();
        String cur = null;
        for (String line : source.split("\n", -1)) {
            String t = line.strip();
            if (cur == null && t.startsWith("#")) continue;
            if (cur != null) {
                if (cur.endsWith("\"\\") && t.startsWith("\"")) cur = cur.substring(0, cur.length() - 2)
                        + t.substring(1);
                else cur = cur.substring(0, cur.length() - 1) + " " + t;
            } else {
                cur = line;
            }
            if (cur.endsWith("\\")) continue;
            lines.add(cur);
            cur = null;
        }
        if (cur != null) lines.add(cur);
        return lines;
    }

    static final Pattern MESSAGE = Pattern.compile("(\\b(?:say|fail|echo)\\s+|\\b[A-Z_]+=)\"(?:[^\"\\\\]|\\\\.)*\"");

    /** A line without the words of its messages and of its single-quoted strings: what is left is commands. */
    static String plain(String line) {
        return MESSAGE.matcher(line).replaceAll("$1\"\"").replaceAll("'[^']*'", "''");
    }

    static boolean find(String regex, String s) {
        return Pattern.compile(regex).matcher(s).find();
    }

    interface Rule extends Function<String, List<String>> { }

    /** Root never goes to the network: no fetch, no curl, no download address; openssl and nc only towards the server itself. */
    static List<String> network(String source) {
        List<String> bad = new ArrayList<>();
        for (String l : joined(source))
            if (find("\\bfetch\\b|\\bwget\\b|github\\.com|https?://(?!127\\.0\\.0\\.1)", l)
                    || find("\\bcurl\\b", l) || (find("\\bs_client\\b|\\bnc -", l) && !l.contains("127.0.0.1"))) bad.add(l.strip());
        return bad;
    }

    /** The panel's folder holds every site: never moved nor removed whole, nor extracted again from its parent. */
    static List<String> panelFolder(String source) {
        List<String> bad = new ArrayList<>();
        for (String l : joined(source))
            if (find("\\bmv\\s+(-f\\s+)?\"\\$\\{?PANEL_DIR\\}?\"\\s", l)
                    || find("\\brm\\s+-[rf]+\\s+\"\\$\\{?PANEL_DIR(:\\?)?\\}?\"(\\s|;|$)", l)
                    || find("-C\\s+\"\\$\\{PANEL_DIR%/\\*\\}\"", l)) bad.add(l.strip());
        return bad;
    }

    /** MySQL's data is never copied by root (tar, cp, rsync, cpio): only by mysql, through mysql_copy. */
    static List<String> mysqlByRoot(String source) {
        List<String> bad = new ArrayList<>();
        for (String l : joined(source))
            if (l.contains("DATADIR") && find("\\b(tar|cp|rsync|cpio)\\b", plain(l))) bad.add(l.strip());
        return bad;
    }

    /** Root never writes a fixed name in /tmp: its folders are made by mktemp in /var/tmp. */
    static List<String> fixedTmp(String source) {
        List<String> bad = new ArrayList<>();
        for (String l : joined(source)) if (find("(?<!/var)/tmp/", l)) bad.add(l.strip());
        return bad;
    }

    /** No signal to a pattern: kill only -TERM to the pid that stop_part checked ("$p"), or -0 to ask. */
    static List<String> patternKills(String source) {
        List<String> bad = new ArrayList<>();
        Pattern kill = Pattern.compile("\\bkill\\s+(\\S+)(\\s+(\\S+))?");
        for (String l : joined(source)) {
            if (find("\\bpkill\\b|\\bkillall\\b", l)) bad.add(l.strip());
            Matcher m = kill.matcher(plain(l));
            while (m.find())
                if (!"-0".equals(m.group(1)) && !("-TERM".equals(m.group(1)) && "\"$p\"".equals(m.group(3))))
                    bad.add(l.strip());
        }
        return bad;
    }

    /** A function whose output goes to a file runs in a subshell, so that a signal's way out is not written there. */
    static List<String> redirectedFunctions(String source) {
        List<String> bad = new ArrayList<>();
        for (String l : joined(source))
            if (find("^\\s*(state|locked|jails_list|jails_changes|segment|start_lines|mysql_survey)\\b"
                    + "[^|]*>\\s*\"\\$", l))
                bad.add(l.strip());
        return bad;
    }

    static final Pattern HANGS = Pattern.compile("\\bservice\\s+(\"\\$\\w+\"|[a-z][a-z_-]*)\\s+(\"\\$\\w+\"|[a-z]+)\\b"
            + "|\\bbectl\\s+(create|mount|umount|activate|destroy|list|check)\\b|\\bzfs\\s+(get|list)\\b|\\bjexec\\b"
            + "|\\bjls\\b|\\bpkg\\s+(-r\\s+\"\\$MNT\"\\s+)?query\\b|\\bsysrc\\b|\\bfail2ban-client\\s+ping"
            + "|\\bnginx\\s+-t\\b|\\bphp-fpm\\s+-t\\b");

    /** What can hang (services, boot environments, ZFS, jails, pkg) runs under timeout -f. */
    static List<String> withoutTimeout(String source) {
        List<String> bad = new ArrayList<>();
        for (String l : joined(source)) {
            String p = plain(l);
            Matcher m = HANGS.matcher(p);
            while (m.find()) {
                String before = p.substring(0, m.start());
                if (!find("timeout\\s+-f\\s+[0-9]+\\s+[^;|&]*$", before) && !find("command -v\\s+$", before))
                    bad.add(m.group() + "  <<  " + l.strip());
            }
        }
        return bad;
    }

    /** Every mv, cp and install has its result looked at: an if, or a || after it. */
    static List<String> uncheckedMoves(String source) {
        List<String> bad = new ArrayList<>();
        Pattern move = Pattern.compile("(^|[\\s;&|(!{])(mv|cp|install)\\s+-?");
        for (String l : joined(source)) {
            String p = plain(l);
            Matcher m = move.matcher(p);
            while (m.find()) {
                String before = p.substring(0, m.start()), after = p.substring(m.end());
                if (after.contains("||") || find("^\\s*(if|elif|while)\\b", p) || find("\\bif\\s+(!\\s+)?$", before)
                        || (find("&&\\s*$", before) && after.contains("||"))) continue;
                bad.add(l.strip());
            }
        }
        return bad;
    }

    /**
     * A rule on the program finds nothing, and on each of its samples (old lines of DaemoxCP Mail's program, of the
     * old upgrade-panel.sh and rollback-panel.sh, or written to break it) finds the line; on {@code good} nothing.
     */
    static void rule(String what, Rule r, List<String> samples, List<String> good) {
        List<String> found = r.apply(text);
        for (String l : found) System.out.println("    " + (l.length() > 160 ? l.substring(0, 160) + "..." : l));
        check(what, found.isEmpty());
        List<String> missed = new ArrayList<>();
        for (String s : samples) if (r.apply(s).isEmpty()) missed.add(s);
        for (String s : good) if (!r.apply(s).isEmpty()) missed.add("(seen wrongly) " + s);
        for (String s : missed) System.out.println("    not told apart: " + s.replace('\n', ' '));
        check("  and the rule tells apart " + samples.size() + " lines that break it"
                + (good.isEmpty() ? "" : " and " + good.size() + " that do not"), missed.isEmpty());
    }

    static void textRules() {
        System.out.println("== The rules, in the program's text ==");
        rule("no network: no fetch, no curl (nobody installs it), no download address; openssl and nc only to 127.0.0.1", PanelUpdateScriptTest::network,
                List.of("fetch -q -o \"$DL/$1\" \"$URL/$1\"",
                        "URL=https://github.com/DaemoxCP/DaemoxCP-web/releases/download/v$V",
                        "curl -fsSL -o \"$DL/x\" \"$BASE/x\"", "code=$(curl -sk -m 15 --resolve \"$2:$3:127.0.0.1\" \"$1://$2:$3/\")",
                        "openssl s_client -connect example.net:443", "nc -w 15 example.net 80"),
                List.of("timeout -f 15 openssl s_client -quiet $sni -connect \"127.0.0.1:$3\"", "timeout -f 15 nc -w 15 127.0.0.1 \"$3\""));
        rule("the light way back never moves nor removes the panel's folder (it holds every site)",
                PanelUpdateScriptTest::panelFolder,
                List.of("        mv \"$PANEL_DIR\" \"$PANEL_DIR.$1-$STAMP\" \\\n            || fail x",
                        "    tar -xpf \"$WORK/panel-dir.tar\" -C \"${PANEL_DIR%/*}\" \\\n        || fail y",
                        "rm -rf \"$PANEL_DIR\""),
                List.of("            rm -rf \"${PANEL_DIR:?}/$d\" || { BACK_UNDONE=no; continue; }"));
        check("  it moves aside only the folders of the panel's data, one by one, and extracts the copy in their place",
                text.contains("if mv \"$PANEL_DIR/$d\" \"$(aside_path \"$d\" \"$tag\")\"; then")
                        && text.contains("tar -xpf \"$WORK/panel-data.tar\" -C \"$PANEL_DIR\"")
                        && text.contains("PANEL_DATA=\"database config configurations_files admin_pages install_scripts"
                        + " work work-config\""));
        rule("MySQL's data is never copied by root", PanelUpdateScriptTest::mysqlByRoot,
                List.of("    tar -cpf - -C \"${DATADIR%/*}\" \"${DATADIR##*/}\" | tar -xpf - -C " +
                        "\"$MNT${DATADIR%/*}\" \\\n"
                        + "        || fail z", "cp -Rp \"$DATADIR\" \"$MNT$DATADIR\" || fail z"), List.of());
        check("  it is copied by mysql, through chroot(8) with the user mysql and only its group",
                fn("mysql_copy").contains("/usr/sbin/chroot -u mysql -g mysql -G mysql / \\\n"
                        + "        /usr/bin/find \"$1\" -mindepth 1 -maxdepth 1 -user mysql -group mysql -exec " +
                                "/bin/cp -Rp {}"
                        + " \"$2/\" \\;"));
        rule("no fixed name in /tmp", PanelUpdateScriptTest::fixedTmp,
                List.of("MNT=$(mktemp -d /tmp/panel-rollback.XXXXXX)", "echo x > /tmp/daemoxcp-web-update.log"),
                List.of("DL=$(mktemp -d /var/tmp/daemoxcp-web-update.XXXXXX)"));
        rule("no signal to a pattern: kill -TERM only to the pid checked by stop_part",
                PanelUpdateScriptTest::patternKills,
                List.of("pkill -f daemoxcp-web-part", "kill -9 \"$p\"", "kill $(cat \"$PIDFILE\")", "killall java"),
                List.of("    kill -TERM \"$p\" 2>/dev/null && say x", "kill -0 \"$pid\" 2>/dev/null"));
        rule("a function written into a file runs in a subshell", PanelUpdateScriptTest::redirectedFunctions,
                List.of("state > \"$WORK/state-before.txt\" 2>&1", "    locked > \"$WORK/locked-after-$1.txt\""),
                List.of("( state \"\" ) > \"$WORK/state-before.txt\" 2>&1"));
        rule("what can hang runs under timeout -f", PanelUpdateScriptTest::withoutTimeout,
                List.of("service \"$SVC\" stop >> \"$(svc_log)\" 2>&1", "bectl create \"$BE\" || fail x",
                        "    if jexec \"$n\" service php_fpm status >/dev/null 2>&1; then", "v=$(sysrc -n x)",
                        "pkg -r \"$MNT\" query x"),
                List.of("say \"to cancel: bectl activate ${active:-?}\"",
                        "fail \"the reload FAILED: \"\\\n\" service nginx reload\"",
                        "NGINX_NOTE=\"nginx -t REFUSES: service nginx reload\"",
                        "timeout -f 20 jexec \"$n\" service php_fpm status"));
        rule("every mv, cp and install is checked", PanelUpdateScriptTest::uncheckedMoves,
                List.of("mv \"$JAR.new\" \"$JAR\"", "cp -p \"$JAR\" \"$WORK/previous.jar\"",
                        "install -o root -g wheel -m 644 \"$NEW_JAR\" \"$DEST/$JAR_NAME\""),
                List.of("mv -f \"$JAR.new\" \"$JAR\" || fail x", "if mv a b; then", "cp a b && [ x = y ] || fail q"));
        check("Ctrl-C and kill take the way out, a closed terminal does not stop the update",
                text.contains("\ntrap 'fail \"interrupted by a signal\"' INT TERM\ntrap '' HUP\n"));
        check("set -u, a fixed PATH, LC_ALL=C, umask 077", text.contains("\nset -u\n")
                && text.contains("\nPATH=/sbin:/bin:/usr/sbin:/usr/bin:/usr/local/sbin:/usr/local/bin\n")
                && text.contains("\nLC_ALL=C\n") && text.contains("\numask 077\n"));
        check("its author, and only ASCII", text.contains("\n# Created by Pietro Giuseppe D'Amico.\n")
                && text.chars().allMatch(c -> c == '\n' || (c >= 0x20 && c < 0x7f)));
        check("the full way back compares the jails before it stops the panel, mounts or activates anything",
                order(fn("full_back"), "jails_check", "stop_panel", "bectl mount", "mysql_carry", "bectl activate"));
        check("  (the order rule sees a full way back that compares too late)",
                !order("full_back() {\n    stop_panel\n    bectl mount\n    jails_check\n    mysql_carry\n"
                        + "    bectl activate\n}\n", "jails_check", "stop_panel", "bectl mount", "mysql_carry",
                        "bectl activate"));
    }

    /** Each word found, in this order. */
    static boolean order(String s, String... words) {
        int at = -1;
        for (String w : words) {
            int i = s.indexOf(w, at + 1);
            if (i < 0 || i < at) return false;
            at = i;
        }
        return true;
    }

    // ---------------------------------------------------------------------------------------------------------------
    // The names it shares with the panel

    static void sharedNames() throws Exception {
        System.out.println("== The names it shares with the panel ==");
        check("the product: " + Product.SLUG, text.contains("\nPRODUCT=" + Product.SLUG + "\n")
                && text.contains("\nJAR_NAME=" + Product.SLUG + ".jar\n"));
        check("the parts' users", text.contains("\nWEB_USER=" + PanelSeparation.USER + "\n")
                && text.contains("\nWORK_USER=" + WorkPart.USER + "\n"));
        check("the parts' pidfiles, as PanelSeparation and WorkPart write them",
                text.contains("\nWEB_SUPERVISOR=" + PanelSeparation.supervisorPid() + "\n")
                        && text.contains("\nWEB_CHILD=" + PanelSeparation.webPid() + "\n")
                        && text.contains("\nWORK_SUPERVISOR=" + WorkPart.supervisorPid() + "\n")
                        && text.contains("\nWORK_CHILD=" + WorkPart.workPid() + "\n"));
        check("the supervisors' titles, as the panel recognises them",
                text.contains("\"daemon: " + PanelSeparation.TITLE + "[\"") && text.contains("\"daemon: "
                        + WorkPart.TITLE + "[\""));
        check("the three logs: the root part's from the rc settings, the web part's and the work part's",
                text.contains("\nDATA_DIR=" + RcService.DATA_DIR + "\n")
                        && Path.of(RcService.DATA_DIR).resolve(PanelSeparation.webLog.getFileName())
                        .equals(PanelSeparation.webLog)
                        && text.contains("\nWEB_LOG=$DATA_DIR/" + PanelSeparation.webLog.getFileName() + "\n")
                        && text.contains("\nWORK_LOG=$DATA_DIR/" + WorkPart.log.getFileName() + "\n")
                        && fn("read_start").contains("segment \"$LOG\"")
                                && fn("read_start").contains("segment \"$WEB_LOG\"")
                        && fn("read_start").contains("segment \"$WORK_LOG\""));
        Matcher half = Pattern.compile("\\(([a-z|-]+)\\)\"'\\n").matcher(text.substring(text.indexOf("\nHALF_WAY=")));
        check("the version jump: its state file and its phases half way, VersionJump's",
                text.contains("\nJUMP_STATE=$DATA_DIR/system/version-jump.json\n")
                        && SystemUpgrade.BACKUP_FOLDER.equals(RcService.DATA_DIR + "/system")
                        && half.find() && Arrays.stream(half.group(1).split("\\|")).sorted().toList()
                        .equals(VersionJump.JUMP_HALF_WAY.stream().sorted().toList()));
        check("the key of DaemoxCP Mail's releases (one key for both products)",
                text.contains("PUBLIC_KEY='-----BEGIN PUBLIC KEY-----\n"
                        + "MCowBQYDK2VwAyEAqyVRBNQWvAPJCBsgKh47187HhHlOu/x0nLzqeFv0WDA=\n-----END PUBLIC KEY-----'"));
        check("its folders and boot environments, kept three by three, only its own names",
                text.contains("\nWORK_PREFIX=daemoxcp-web-update-\n")
                        && text.contains("\nBE_PREFIX=before-daemoxcp-web-update-\n")
                        && text.contains("\nKEEP=3\n") && text.contains("index($1, p) == 1 && $2 !~ /[NR]/"));
        try (InputStream in = PanelUpdateScriptTest.class.getResourceAsStream(RESOURCE)) {
            if (in == null) System.out.println("  (the jar on the class path does not carry " + RESOURCE + ")");
            else check("the jar carries the program as it is here", new String(in.readAllBytes(),
                    StandardCharsets.UTF_8)
                    .equals(text));
        }
        Path files = Path.of("tools/release-files.sh");
        if (Files.isRegularFile(files)) {
            String f = Files.readString(files, StandardCharsets.UTF_8);
            check("tools/release-files.sh signs with the key the program carries, and ships the program the jar " +
                    "carries",
                    f.contains("update=src/main/resources/upgrade/daemoxcp-web-update.sh")
                            && f.contains("unzip -p \"$jar\" upgrade/daemoxcp-web-update.sh | cmp -s - \"$update\"")
                            && f.contains("printf " +
                                    "'product=daemoxcp-web\\nversion=%s\\nbuild=%s\\ncommit=%s\\njar=daemoxcp-web.jar"
                            + "\\nsha256=%s\\n'"));
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Its functions alone

    /** The update started while the server still starts its services (23/12/2026: "service redis: DOWN", two minutes after a start). */
    static void serverStarting() throws Exception {
        System.out.println("== The server is still starting ==");
        // As ps wrote them two minutes after a start (23/12/2026), then what stays in the background, what only names it, a jail's.
        String rc = "  0 root       1 Is+  /bin/sh -o verify /etc/rc autoboot";
        String[] not = {"  0 root       1 I    /bin/sh -o verify /etc/rc autoboot", "  0 root       1 Is   vi /etc/rc", "  0 root     700 Is   /bin/sh /etc/rc autoboot",
                "  0 root       1 Is   /bin/sh /etc/rc", "  0 shop       1 Is   /bin/sh /etc/rc autoboot", "  3 root       1 Is   /bin/sh /etc/rc autoboot", ""};
        String is = fn("rc_at_work") + "printf '%s\\n' \"$1\" | rc_at_work\n";
        boolean told = run(true, is, "  0 root      18 I+   /bin/sh -o verify /etc/rc autoboot\n" + rc).code() == 0;
        for (String l : not) told &= run(true, is, l).code() != 0;
        check("the server's start is recognised, and nothing else is taken for it", told);
        Path left = base.resolve("starting");
        String body = "status() { echo \"status $3\"; }\nsleep() { :; }\nps() { n=$(cat \"$LEFT\"); [ $n -gt 0 ] || return 0; echo $((n - 1)) > \"$LEFT\"; echo '" + rc + "'; }\n"
                + fn("rc_at_work") + fn("wait_for_services") + "LEFT=$1; wait_for_services; echo \"then $(cat \"$LEFT\")\"\n";
        Files.writeString(left, "4\n");
        Result r = run(true, body, left.toString());
        check("the update waits for its end, and says it: " + r.out().replace('\n', '|'), r.out().contains("still starting its services: I wait for them")
                && r.out().contains("status the server is still starting its services") && r.out().endsWith("then 0\n"));
        Files.writeString(left, "0\n");
        check("  a server that has started: nothing said, nothing waited", run(true, body, left.toString()).out().equals("then 0\n"));
        Files.writeString(left, "9000\n");
        check("  a start that never ends is not waited for ever", run(true, body, left.toString()).out().endsWith("then 8549\n"));
    }

    /** Whose the programs are that the update waits for: a site's program can call itself as the panel's do, or "pkg" (29/12/2026). */
    static void whose() throws Exception {
        System.out.println("== The panel's own programs, and nobody else's ==");
        String body = "WEB_USER=daemoxcp_web; WORK_USER=daemoxcp_work\npgrep() { [ \"$1 $2 $3 $4 $5\" = \"-j none -f -- -jar /p/panel.jar\" ] && echo 41 42; }\n"
                + "ps() { case $4 in 41) echo 'shop    ' ;; 42) echo \"$OTHER\" ;; esac; }\n" + fn("panel_runs") + "OTHER=$1; panel_runs /p/panel.jar\n";
        boolean own = true;
        for (String u : List.of("root", "daemoxcp_web", "daemoxcp_work  ")) own &= run(true, body, u).code() == 0;
        check("root's and its two users' are the panel's", own);
        check("  a site's with the same words is not", run(true, body, "shop").code() == 1 && run(true, body, "").code() == 1);
        // A page of the panel left open reads with pkg: the update refused to start for that (29/12/2026).
        String pkg = "n=0; pgrep() { n=$((n + 1)); [ $n -le $FOR ]; }\nsleep() { :; }\nFOR=$1\nPKG_WAIT=120\n" + fn("pkg_over")
                + "pkg_over; echo \"code $? after $n\"\n";
        check("a pkg at work is waited for, and it is said once", run(true, pkg, "3").out().matches("A pkg is running: [^\n]*\ncode 0 after 4\n"));
        check("  none: nothing said, nothing waited", run(true, pkg, "0").out().equals("code 0 after 1\n"));
        check("  one that goes on is not waited for ever", run(true, pkg, "9000").out().endsWith("\ncode 1 after 121\n"));
        // The list of the banned addresses the sites refuse: a panel that never wrote it would never take one out of it.
        String bans = "WORK=$1/work; SITE_BANS=$1/banned.conf; mkdir -p \"$WORK\"; command() { return 1; }\n" + fn("nginx_reload");
        String noted = text.lines().filter(l -> l.contains("no-site-bans\"") && l.startsWith("[")).findFirst().orElse("echo NOT NOTED") + "\n";
        Path there = Files.createTempDirectory(base, "bans"), fresh = Files.createTempDirectory(base, "bans");
        Files.writeString(there.resolve("banned.conf"), "deny 198.51.100.7;\n");
        run(true, bans + noted + "echo 'deny 203.0.113.9;' > \"$SITE_BANS\"; nginx_reload\n", there.toString());
        run(true, bans + noted + "echo 'deny 203.0.113.9;' > \"$SITE_BANS\"; nginx_reload\n", fresh.toString());
        check("a way back takes away the sites' list of banned addresses only when the panel of before had none",
                Files.exists(there.resolve("banned.conf")) && Files.isDirectory(fresh.resolve("work")) && !Files.exists(fresh.resolve("banned.conf")));
        List<String> anybody = text.lines().filter(l -> !l.strip().startsWith("#") && l.contains("pgrep ") && !l.matches(".*pgrep (-q?U 0|-q?j none) .*")).toList();
        check("no process is looked for by its name alone" + (anybody.isEmpty() ? "" : ": " + anybody), anybody.isEmpty());
    }

    static void segments() throws Exception {
        System.out.println("== A start's lines, from its mark ==");
        Path d = Files.createDirectories(base.resolve("segment"));
        String body = fn("segment") + "MARKED=$1; segment \"$2\" \"$3\"\n";
        String mark = "=== daemoxcp-web-update 2026-12-18-101010: first-start ===";
        Path a = d.resolve("a.log");
        Files.writeString(a, "WARNING: an old line\n" + mark + "\nINFO: new\n");
        check("the lines after the mark, not those before",
                run(true, body, " " + a, a.toString(), mark).out().equals("INFO: new\n"));
        Path b = d.resolve("b.log");
        Files.writeString(d.resolve("b.log.1"), "WARNING: an old line\n" + mark + "\nINFO: new one\n");
        Files.writeString(b, "INFO: new two\n");
        Result r = run(true, body, " " + b, b.toString(), mark);
        check("the log set aside (NAME.1) after the mark, then the new log",
                r.out().equals("INFO: new one\nINFO: new two\n"));
        Result broken = run(true, body.replace("for f in \"$1\" \"$1.1\"; do", "for f in \"$1\"; do"), " " + b,
                b.toString(), mark);
        check("  (a reading that forgets NAME.1 loses them: " + broken.out().length() + " characters)",
                !broken.out().equals(r.out()));
        Path c = d.resolve("c.log");
        Files.writeString(c, "INFO: born with the start\n");
        check("a log that was not there at the mark is the start's own, whole",
                run(true, body, "", c.toString(), mark).out().equals("INFO: born with the start\n"));
        check("a log marked whose mark is gone gives nothing (not an old log read as the start's)",
                run(true, body, " " + c, c.toString(), mark).out().isEmpty());
    }

    static void threeLogs() throws Exception {
        System.out.println("== The three logs of a start ==");
        Path d = Files.createDirectories(base.resolve("logs"));
        String fns = assignments("MIGRATIONS") + fn("bad_lines") + fn("migration_lines") + fn("mark_logs")
                + fn("segment") + fn("read_start") + fn("start_lines");
        String body = "LOG=$1/panel.log; WEB_LOG=$1/panel-web.log; WORK_LOG=$1/panel-work.log; WORK=$1/work\n"
                + "mkdir -p \"$WORK\"\n"
                + "printf 'WARNING: [WorkPart] an old warning, before the update\\n' > \"$WORK_LOG\"\n"
                + "printf 'INFO: before\\n' > \"$LOG\"; printf 'INFO: before\\n' > \"$WEB_LOG\"\n"
                + "mark_logs '=== M ==='\n"
                + "printf 'INFO: DaemoxCP Web: the web part answers on port 2096\\n' >> \"$LOG\"\n"
                + "printf 'INFO: [WebPart] fine\\n' >> \"$WEB_LOG\"\n"
                + "printf 'WARNING: [WorkPart] the work database cannot be opened\\n' >> \"$WORK_LOG\"\n"
                + "read_start first-start '=== M ==='\n"
                + "start_lines bad_lines first-start\n";
        Result r = run(true, fns + body, d.toString());
        check("a warning in the work part's log stops, named with its log (" + r.out().strip() + ")",
                r.out().contains("panel-work.log:1:WARNING: [WorkPart] the work database cannot be opened")
                        && !r.out().contains("an old warning") && !r.out().contains("panel.log:"));
        Result broken = run(true, fns.replace("for part in \"\" -web -work; do", "for part in \"\"; do") + body,
                Files.createDirectories(base.resolve("logs-broken")).toString());
        check("  (reading only the root part's log, as before, it is not seen)", broken.out().isBlank());
        Path e = Files.createDirectories(base.resolve("logs-web"));
        r = run(true, fns + body.replace("'INFO: [WebPart] fine\\n'", "'SEVERE: [WebPart] java.io.IOException: x\\n'")
                .replace("WARNING: [WorkPart] the work database cannot be opened", "INFO: [WorkPart] fine"),
                        e.toString());
        check("an exception in the web part's log too", r.out().contains("panel-web.log:1:SEVERE: [WebPart]"));
    }

    /**
     * A start of a panel from before StartWork (0.9.0 of 11/12/2026, which the way back starts again) has no line of
     * the start's work over: its start is over with the line of the started server. On 18/12/2026 the way back to
     * such a panel waited BOOT_TIMEOUT, 15 minutes, and would have called it a failure while it ran.
     */
    static void olderPanelStart() throws Exception {
        System.out.println("== The start of a panel from before the line of the start's work over ==");
        Path d = Files.createDirectories(base.resolve("older"));
        Path older = d.resolve("older.jar"), newer = d.resolve("newer.jar");
        Files.write(older, jar("0.9.0", null));
        Files.write(newer, zipOf("build-info.properties", "version=1.0.0\n", "org/daemoxcp/web/system/StartWork.class",
                "\u00ca\u00fe\u00ba\u00be constants DaemoxCP Web: the work at start is over and the rest"));
        String knows = fn("knows_work_over") + "knows_work_over \"$1\" && echo knows || echo not\n";
        check("a jar with StartWork's line writes it, one without does not",
                run(false, knows, newer.toString()).out().strip().equals("knows")
                        && run(false, knows, older.toString()).out().strip().equals("not"));
        Path real = Path.of("target", JAR);
        if (Files.isRegularFile(real)) check("this panel's jar writes it (" + real + ")",
                run(false, knows, real.toString()).out().strip().equals("knows"));
        String fns = fn("work_over") + fn("knows_work_over") + fn("start_finished") + fn("not_started")
                + fn("old_started") + fn("mark_logs") + fn("segment") + fn("read_start") + fn("follow_names")
                + fn("rc_setting") + fn("boot");
        // The service started: the server's line, and the work's line when the third argument says "work".
        // timeout(1) runs its command (run's stub), sleep returns at once: BOOT_TIMEOUT is six turns.
        String body = "LOG=$1/panel.log; WEB_LOG=$1/panel-web.log; WORK_LOG=$1/panel-work.log; WORK=$1/work\n"
                + "STAMP=t; SVC=daemoxcp_web; BOOT_TIMEOUT=30; JAR=$2; WORK_LINE=${3:-}\n"
                + "mkdir -p \"$WORK\"; : > \"$LOG\"; : > \"$WEB_LOG\"; : > \"$WORK_LOG\"\n"
                + "svc_log() { echo /dev/null; }\nsleep() { :; }\n"
                + "service() { [ \"$2\" = status ] && return 0\n"
                + "  printf 'INFO: DaemoxCP Web: the web part answers on port 2096 as daemoxcp_web\\n' >> \"$LOG\"\n"
                + "  [ \"$WORK_LINE\" = work ] && printf 'DaemoxCP Web: the work at start is over\\n' >> \"$LOG\"\n"
                + "  return 0; }\n"
                + "boot back start; echo \"boot $?\"\n";
        String olderRun = run(true, fns + body, Files.createDirectories(d.resolve("a")).toString(), older.toString())
                .out().strip();
        String newerRun = run(true, fns + body, Files.createDirectories(d.resolve("b")).toString(), newer.toString())
                .out().strip();
        String newerWork = run(true, fns + body, Files.createDirectories(d.resolve("c")).toString(), newer.toString(),
                "work").out().strip();
        check("the panel from before: its start is over with the server's line (" + olderRun + ")",
                olderRun.endsWith("boot 0"));
        check("this panel: not before the work's line (" + newerRun + "), and over with it (" + newerWork + ")",
                newerRun.endsWith("boot 2") && newerWork.endsWith("boot 0"));
        String always = fns.replace("    knows_work_over \"$run_jar\" || wait_work=no\n", "");
        String alwaysRun = run(true, always + body, Files.createDirectories(d.resolve("broken")).toString(),
                older.toString()).out().strip();
        check("  (a start that always waits for the work's line, as before, waits the whole time for the panel from "
                + "before: " + alwaysRun + ")", !always.equals(fns) && alwaysRun.endsWith("boot 2"));
        // A panel from before 18/12/2026 that refuses to start writes its refusal with the tag of the class it is about
        // (PanelSeparation): seen at once, as the refusal of this panel is (startWebServer).
        for (String tag : new String[] {"PanelSeparation", "startWebServer"}) {
            String refused = body.replace("printf 'INFO: DaemoxCP Web: the web part answers on port 2096 as daemoxcp_web\\n'",
                    "printf 'SEVERE: [" + tag + "] NOT STARTED: the panel does not serve port 2096 as root (fail closed)\\n'")
                    .replace("[ \"$2\" = status ] && return 0", "[ \"$2\" = status ] && return 1");
            String refusedRun = run(true, fns + refused, Files.createDirectories(d.resolve("refused-" + tag)).toString(),
                    older.toString()).out().strip();
            check("  a refusal to start, written [" + tag + "] NOT STARTED: the start ended without serving at once ("
                    + refusedRun + ")", !refused.equals(body) && refusedRun.endsWith("boot 3"));
        }
    }

    // The panel of before, under its name of before (FreeBSD Web Panel, "webpanel"): found, followed while its first
    // start renames it, and given its names back on a way back. A folder of the test's stands for the system's.

    static final String OLD_NAMES_SETUP = "R=$1; shift\n"
            + "RC_DIR=$R/rc.d; RUN_DIR=$R/run; OLD_DATA=$R/db/webpanel; NEW_DATA=$R/db/daemoxcp-web\n"
            + "PANEL_DIR=$R/panel; WORK=$R/work; JAR=$R/panel/freebsd_web_panel-1.jar\n"
            + "mkdir -p \"$RC_DIR\" \"$RUN_DIR\" \"$R/db\" \"$PANEL_DIR\" \"$WORK\"; touch \"$R/rc.conf\"\n"
            // sysrc on a file of the test's: -n reads, -x removes, NAME=value writes.
            + "sysrc() { case $1 in\n"
            + "  -n) v=$(sed -n \"s/^$2=//p\" \"$R/rc.conf\" | tail -1); [ -n \"$v\" ] || return 1; printf '%s\\n' \"$v\" ;;\n"
            + "  -x) grep -v \"^$2=\" \"$R/rc.conf\" > \"$R/rc.t\"; mv \"$R/rc.t\" \"$R/rc.conf\" ;;\n"
            + "  *) grep -v \"^${1%%=*}=\" \"$R/rc.conf\" > \"$R/rc.t\"; printf '%s\\n' \"$1\" >> \"$R/rc.t\"; mv \"$R/rc.t\" \"$R/rc.conf\" ;;\n"
            + "esac; }\n";

    static void panelOfBefore() throws Exception {
        System.out.println("== The panel of before, under its name of before ==");
        check("its names are ProductRename's, which renames it at its first start",
                text.contains("\nOLD_SVC=" + ProductRename.OLD_ID + "\n")
                        && text.contains("\nOLD_DATA=" + ProductRename.OLD_DATA + "\n")
                        && text.contains("\nOLD_JAR=" + ProductRename.OLD_JAR + "\n")
                        && text.contains("\nNEW_SVC=$SVC\n") && text.contains("\nNEW_DATA=$DATA_DIR\n")
                        && text.contains("\nRC_DIR=" + Path.of(RcService.SCRIPT_PATH).getParent() + "\n")
                        && text.contains("\nRUN_DIR=/var/run\n"));
        String names = fn("use_names") + fn("detect_old_names") + fn("rc_setting") + fn("follow_names")
                + fn("old_names_back") + "OLD_SVC=webpanel; NEW_SVC=daemoxcp_web; SVC=daemoxcp_web; OLD_NAMES=no\n"
                + "JAR_NAME=daemoxcp-web.jar\n" + OLD_NAMES_SETUP;
        String show = "printf '%s %s %s %s\\n' \"$OLD_NAMES\" \"$SVC\" \"${DATA_DIR#$R/}\" \"${PIDFILE#$R/}\"\n";
        Path d = Files.createDirectories(base.resolve("old-names"));

        // Found: its rc script alone. Not with DaemoxCP Web's beside it, nor DaemoxCP Web alone.
        Map<String, String> found = new java.util.LinkedHashMap<>();
        for (String c : new String[] {"old", "both", "new"}) {
            String make = switch (c) {
                case "old" -> "touch \"$RC_DIR/webpanel\"\n";
                case "both" -> "touch \"$RC_DIR/webpanel\" \"$RC_DIR/daemoxcp_web\"\n";
                default -> "touch \"$RC_DIR/daemoxcp_web\"\n";
            };
            found.put(c, run(true, names + make + "DATA_DIR=$NEW_DATA; PIDFILE=/var/run/daemoxcp_web.pid\n"
                    + "detect_old_names\n" + show, Files.createDirectories(d.resolve("found-" + c)).toString())
                    .out().strip());
        }
        check("found by its rc script alone: the service, the data folder and the pidfile of before ("
                + found.get("old") + ")", found.get("old").equals("yes webpanel db/webpanel run/webpanel.pid"));
        check("  not with DaemoxCP Web's rc script beside it (" + found.get("both") + "), nor DaemoxCP Web alone ("
                + found.get("new") + ")", found.get("both").startsWith("no daemoxcp_web")
                && found.get("new").startsWith("no daemoxcp_web"));

        // Followed: its log read where its first start moves it, its service called by the new name once the rc
        // script has it; said once.
        String follow = names + "OLD_NAMES=yes; use_names webpanel; mkdir -p \"$OLD_DATA\"\n"
                + "LOG=$OLD_DATA/pannello.log; echo mark > \"$LOG\"\n"
                + "printf '#!/bin/sh\\n' > \"$RC_DIR/webpanel\"\n"
                + "follow_names; echo \"1 $SVC ${LOG#$R/}\"\n"
                + "mv \"$OLD_DATA\" \"$NEW_DATA\"; mv \"$NEW_DATA/pannello.log\" \"$NEW_DATA/panel.log\"\n"
                + "follow_names; echo \"2 $SVC ${LOG#$R/} ${WEB_LOG#$R/}\"\n"
                + "printf ': ${daemoxcp_web_log:=\"%s\"}\\n' \"$NEW_DATA/panel.log\" > \"$RC_DIR/daemoxcp_web\"\n"
                + "rm \"$RC_DIR/webpanel\"\n"
                + "follow_names; echo \"3 $SVC ${LOG#$R/} ${PIDFILE#$R/} ${RC#$R/}\"\n"
                + "follow_names; echo \"4 $SVC\"\n";
        String followed = run(true, follow, Files.createDirectories(d.resolve("follow")).toString()).out().strip();
        check("its log followed into the new data folder, then its service under the new name, said once:\n"
                + followed.indent(6).stripTrailing(), followed.equals("1 webpanel db/webpanel/pannello.log\n"
                + "2 webpanel db/daemoxcp-web/panel.log db/daemoxcp-web/panel-web.log\n"
                + "The panel took its new names: service daemoxcp_web, its log " + d.resolve("follow")
                + "/db/daemoxcp-web/panel.log\n"
                + "3 daemoxcp_web db/daemoxcp-web/panel.log run/daemoxcp_web.pid rc.d/daemoxcp_web\n"
                + "4 daemoxcp_web"));
        String notOld = run(true, names + "use_names daemoxcp_web; mkdir -p \"$NEW_DATA\"; LOG=$NEW_DATA/panel.log\n"
                + "touch \"$RC_DIR/daemoxcp_web\"; follow_names; echo \"$SVC ${LOG#$R/}\"\n",
                Files.createDirectories(d.resolve("follow-none")).toString()).out().strip();
        check("  a DaemoxCP Web panel is not followed (" + notOld + ")",
                notOld.equals("daemoxcp_web db/daemoxcp-web/panel.log"));

        // Given back: what its first start renamed, from the copies the update took before the swap.
        String renamed = "printf 'the rc script of before\\n' > \"$WORK/old-rc-script\"; chmod 555 \"$WORK/old-rc-script\"\n"
                + "printf 'enable YES\\nopts -Xmx512m -Dwebpanel.x=1\\n' > \"$WORK/old-rc-vars.txt\"\n"
                + "printf 'daemoxcp_web_enable=YES\\ndaemoxcp_web_jar=%s\\nother_enable=YES\\n' \"$PANEL_DIR/daemoxcp-web.jar\""
                + " > \"$R/rc.conf\"\n"
                + "printf ': ${daemoxcp_web_log:=\"%s\"}\\n' \"$NEW_DATA/panel.log\" > \"$RC_DIR/daemoxcp_web\"\n"
                + "mkdir -p \"$NEW_DATA/system\"; for f in panel.log panel.log.1 reboot.log webpanel.rc.previous"
                + " panel-web.log webpanel.rc.removed; do echo \"$f\" > \"$NEW_DATA/$f\"; done\n"
                + "echo old > \"$JAR\"; echo new > \"$PANEL_DIR/daemoxcp-web.jar\"; echo 9 > \"$RUN_DIR/daemoxcp_web.pid\"\n";
        String list = "old_names_back; echo \"back $? $SVC ${LOG#$R/}\"\n"
                + "(cd \"$R\" && find rc.d db panel run -type f | LC_ALL=C sort; cat rc.conf; cat rc.d/webpanel 2>/dev/null;"
                + " ls -l rc.d/webpanel 2>/dev/null | cut -c1-10)\n";
        String back = run(true, names + "OLD_NAMES=yes\n" + renamed + "use_names daemoxcp_web\n" + list,
                Files.createDirectories(d.resolve("back")).toString()).out().strip();
        String expected = """
                back 0 webpanel db/webpanel/pannello.log
                db/webpanel/panel-web.log
                db/webpanel/pannello.log
                db/webpanel/pannello.log.1
                db/webpanel/riavvio.log
                db/webpanel/webpanel.rc.precedente
                db/webpanel/webpanel.rc.removed
                panel/freebsd_web_panel-1.jar
                rc.d/webpanel
                other_enable=YES
                webpanel_enable=YES
                webpanel_opts=-Xmx512m -Dwebpanel.x=1
                the rc script of before
                -r-xr-xr-x""";
        check("its names given back: the rc script and its rc.conf variables, DaemoxCP Web's gone, the data folder"
                + " and its files as they were called, the jar's new name removed:\n" + back.indent(6).stripTrailing(),
                back.equals(expected) && !back.contains("system"));
        String sistema = run(true, names + "OLD_NAMES=yes\n" + renamed + "use_names daemoxcp_web\nold_names_back\n"
                + "[ -d \"$OLD_DATA/sistema\" ] && [ ! -e \"$OLD_DATA/system\" ] && echo sistema\n",
                Files.createDirectories(d.resolve("back-folder")).toString()).out().strip();
        check("  the folder system as sistema again (" + sistema + ")", sistema.equals("sistema"));
        // Before its first start renamed anything (an update stopped before): nothing to give back, nothing broken.
        String early = run(true, names + "OLD_NAMES=yes; use_names webpanel\n"
                + "printf 'enable YES\\n' > \"$WORK/old-rc-vars.txt\"; cp /dev/null \"$WORK/old-rc-script\"\n"
                + "printf 'the running one\\n' > \"$RC_DIR/webpanel\"; printf 'webpanel_enable=YES\\n' > \"$R/rc.conf\"\n"
                + "mkdir -p \"$OLD_DATA\"; echo log > \"$OLD_DATA/pannello.log\"; echo old > \"$JAR\"\n" + list,
                Files.createDirectories(d.resolve("back-early")).toString()).out().strip();
        check("  before anything was renamed: nothing changed (" + early.replace('\n', ' ') + ")", early.startsWith("""
                back 0 webpanel db/webpanel/pannello.log
                db/webpanel/pannello.log
                panel/freebsd_web_panel-1.jar
                rc.d/webpanel
                webpanel_enable=YES
                the running one
                -rw"""));
        String none = run(true, names + renamed + "use_names daemoxcp_web\n" + list,
                Files.createDirectories(d.resolve("back-none")).toString()).out().strip();
        check("  a DaemoxCP Web panel keeps its names (" + none.lines().findFirst().orElse("") + ")",
                none.startsWith("back 0 daemoxcp_web") && none.contains("rc.d/daemoxcp_web")
                        && none.contains("db/daemoxcp-web/panel.log") && none.contains("panel/daemoxcp-web.jar"));

        // The jar's name of before, linked to the new name by the first start: taken away before the second start,
        // which must find nothing to do (the rehearsal of the real server's update, try 4, 19/12/2026).
        String away = fn("rc_setting") + fn("old_jar_name_away") + "say() { printf '%s\\n' \"$*\"; }\n"
                + "SVC=daemoxcp_web\n" + OLD_NAMES_SETUP
                + "RC=$RC_DIR/daemoxcp_web; NEW=$PANEL_DIR/daemoxcp-web.jar; echo jar > \"$JAR\"\n"
                + "case $1 in\n"
                + "  same) ln \"$JAR\" \"$NEW\"; sysrc daemoxcp_web_jar=\"$NEW\" ;;\n"
                + "  copy) cp \"$JAR\" \"$NEW\"; sysrc daemoxcp_web_jar=\"$NEW\" ;;\n"
                + "  link) mv \"$JAR\" \"$NEW\"; ln -s \"$NEW\" \"$JAR\"; sysrc daemoxcp_web_jar=\"$NEW\" ;;\n"
                + "  unrenamed) sysrc daemoxcp_web_jar=\"$JAR\" ;;\n"
                + "  elsewhere) mkdir -p \"$R/other\"; ln \"$JAR\" \"$R/other/daemoxcp-web.jar\"; sysrc daemoxcp_web_jar=\"$R/other/daemoxcp-web.jar\" ;;\n"
                + "esac\n"
                + "old_jar_name_away; echo \"exit $?\"; (cd \"$R\" && find panel other -name '*.jar' 2>/dev/null | LC_ALL=C sort | tr '\\n' ' ')\n";
        Map<String, String> aways = new java.util.LinkedHashMap<>();
        for (String c : new String[] {"same", "copy", "link", "unrenamed", "elsewhere"}) {
            Path dir = Files.createDirectories(d.resolve("away-" + c));
            aways.put(c, run(true, away, dir.toString(), c).out().strip().replace(dir.toString(), "R"));
        }
        check("the jar's name of before taken away and said when the service runs the new name, the same file ("
                + aways.get("same").replace('\n', ' ') + ")", aways.get("same").equals("The jar's name of before removed"
                + " (R/panel/freebsd_web_panel-1.jar): the panel runs from R/panel/daemoxcp-web.jar, the same file\n"
                + "exit 0\npanel/daemoxcp-web.jar"));
        check("  left when it is another file (" + aways.get("copy").replace('\n', ' ') + "), a link ("
                + aways.get("link").replace('\n', ' ') + "), the name the service runs (" + aways.get("unrenamed").replace('\n', ' ')
                + "), or the new name is in another folder (" + aways.get("elsewhere").replace('\n', ' ') + ")",
                aways.get("copy").equals("exit 0\npanel/daemoxcp-web.jar panel/freebsd_web_panel-1.jar")
                        && aways.get("link").equals("exit 0\npanel/daemoxcp-web.jar panel/freebsd_web_panel-1.jar")
                        && aways.get("unrenamed").equals("exit 0\npanel/freebsd_web_panel-1.jar")
                        && aways.get("elsewhere").equals("exit 0\nother/daemoxcp-web.jar panel/freebsd_web_panel-1.jar"));
        check("  before the second start, a failure stopping the update",
                text.indexOf("old_jar_name_away || fail ") > text.indexOf("STEP=second_start")
                        && text.indexOf("old_jar_name_away || fail ") < text.indexOf("boot second-start restart"));

        // The new jar's first start, under the rc script of before (which sets no umask): private files, as the new
        // rc script makes them; the panel of before, on a way back, as it always started.
        String fns = fn("work_over") + fn("knows_work_over") + fn("start_finished") + fn("not_started")
                + fn("old_started") + fn("mark_logs") + fn("segment") + fn("read_start") + fn("use_names")
                + fn("follow_names") + fn("rc_setting") + fn("boot");
        String umaskBody = names + "umask 022; OLD_NAMES=yes; use_names webpanel; mkdir -p \"$OLD_DATA\"\n"
                + "LOG=$OLD_DATA/pannello.log; : > \"$LOG\"; touch \"$RC_DIR/webpanel\"; echo jar > \"$JAR\"\n"
                + "STAMP=t; BOOT_TIMEOUT=30\nsvc_log() { echo /dev/null; }\nsleep() { :; }\n"
                + "service() { [ \"$2\" = status ] && return 0; echo \"$1 $2 $(umask)\" >> \"$R/umask.txt\"\n"
                + "  printf 'Web Panel Server started on port 2096\\n' >> \"$LOG\"; }\n"
                + "boot first-start start; echo \"first $?\"; boot back start; echo \"back $?\"; cat \"$R/umask.txt\"\n";
        String umasks = run(true, fns + umaskBody, Files.createDirectories(d.resolve("umask")).toString()).out().strip();
        check("the new jar's first start under the rc script of before with umask 077, as RcService's ("
                + umasks.replace('\n', ' ') + ")", RcService.UMASK_LINE.endsWith("_umask:=\"077\"}")
                && umasks.equals("first 0\nback 0\nwebpanel start 0077\nwebpanel start 0022"));
        String notOldUmask = run(true, fns + umaskBody.replace("OLD_NAMES=yes; use_names webpanel",
                "OLD_NAMES=no; use_names webpanel"), Files.createDirectories(d.resolve("umask-none")).toString())
                .out().strip();
        check("  any other start as the caller's (" + notOldUmask.replace('\n', ' ') + ")",
                notOldUmask.endsWith("webpanel start 0022\nwebpanel start 0022"));

        // Its start, on the way back: the line with which it said it was over.
        Path log = d.resolve("old-start.log");
        Files.writeString(log, "[20:39:12] SSLWebServer.INFO: Server started on port 2096\n"
                + "\u001b[32mWeb Panel Server started on port 2096\u001b[0m\n");
        String started = run(false, fn("start_finished") + fn("not_started") + fn("old_started")
                + "start_finished \"$1\" && echo over || echo not\n", log.toString()).out().strip();
        Files.writeString(log, "[20:39:12] SSLWebServer.INFO: Server started on port 2096\n");
        String half = run(false, fn("start_finished") + fn("not_started") + fn("old_started")
                + "start_finished \"$1\" && echo over || echo not\n", log.toString()).out().strip();
        check("its start is over with its own line (" + started + "), not with its server's alone (" + half + ")",
                started.equals("over") && half.equals("not"));
    }

    /** A zip of names and texts, in their order. */
    static byte[] zipOf(String... nameThenText) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bytes)) {
            for (int i = 0; i < nameThenText.length; i += 2) {
                z.putNextEntry(new ZipEntry(nameThenText[i]));
                z.write(nameThenText[i + 1].getBytes(StandardCharsets.ISO_8859_1));
                z.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    /**
     * The ways back keep MySQL's certificates with MySQL's users, and on a way back to FreeBSD Web Panel give each
     * site's copies to its PHP of before, www (the rehearsal of the move, 20/12/2026: every site lost MySQL through
     * the way back, its PHP as www unable to read its certificate, and MySQL without TLS at its next start).
     */
    static void waysBackKeepMysql() throws Exception {
        System.out.println("\n== The ways back: MySQL's certificates stay, the sites' copies read by their PHP of before");
        String setup = "R=$1; shift\n"
                + "svc_log() { echo \"$R/service.txt\"; }\n" + assignments("MYSQL_CERTS")
                + "PANEL_DIR=$R/panel; WORK=$R/work; JAR=$PANEL_DIR/old.jar; SAME_FS=yes; STAMP=s\n"
                + "PANEL_DATA='configurations_files database'\n"
                + "C=$R/copy/configurations_files/mysql/ssl; N=$PANEL_DIR/configurations_files/mysql/ssl\n"
                + "mkdir -p \"$WORK\" \"$C/client\" \"$R/copy/database\" \"$PANEL_DIR/database\"\n"
                + "echo ca > \"$C/ca-cert.pem\"; echo shared > \"$C/client/client-key.pem\"\n"
                + "echo copy > \"$R/copy/configurations_files/other\"; echo copy > \"$R/copy/database/x\"\n"
                + "(cd \"$R/copy\" && tar -cf \"$WORK/panel-data.tar\" configurations_files database)\n"
                + "echo jar-of-before > \"$WORK/previous.jar\"; OLD_SHA=$(sha256 -q \"$WORK/previous.jar\")\n"
                + "mkdir -p \"$PANEL_DIR/configurations_files/mysql\"; echo newer > \"$PANEL_DIR/configurations_files/other\"\n"
                + "echo newer > \"$PANEL_DIR/database/x\"; echo new-jar > \"$JAR\"\n";
        String newer = "mkdir -p \"$N/accounts/a\"; echo ca > \"$N/ca-cert.pem\"; echo crl > \"$N/ca-crl.pem\"\n"
                + "echo own > \"$N/accounts/a/client.pem\"\n";
        String show = "back_data after-update; echo \"back $? $(cat \"$JAR\")\"\n"
                + "(cd \"$PANEL_DIR\" && find configurations_files database | LC_ALL=C sort | while read -r f; do"
                + " if [ -L \"$f\" ]; then echo \"$f link\"; elif [ -f \"$f\" ]; then echo \"$f $(cat \"$f\")\"; fi; done)\n"
                + "echo \"aside: $(cd \"$WORK/panel-data-after-update-s/configurations_files\" && find . | LC_ALL=C sort"
                + " | tr '\\n' ' ')\"\n";
        String fns = fn("aside_path") + fn("undo_data") + fn("mysql_certs_stay") + fn("back_data");
        Path d = Files.createDirectories(base.resolve("ways-back"));

        String kept = run(true, fns + setup + newer + show, Files.createDirectories(d.resolve("kept")).toString())
                .out().strip();
        check("the panel's data of before is back, MySQL's certificates of now stay (its CRL, each account's own),"
                + " the copy's shared certificate does not come back:\n" + kept.indent(6).stripTrailing(),
                kept.equals("""
                        MySQL's certificates stay as they are now, with its users: each account keeps the certificate of its own
                        back 0 jar-of-before
                        configurations_files/mysql/ssl/accounts/a/client.pem own
                        configurations_files/mysql/ssl/ca-cert.pem ca
                        configurations_files/mysql/ssl/ca-crl.pem crl
                        configurations_files/other copy
                        database/x copy
                        aside: . ./mysql ./other"""));
        String without = run(true, fns.replace("if ! mysql_certs_stay \"$tag\"; then", "if false; then") + setup
                + newer + show, Files.createDirectories(d.resolve("without")).toString()).out().strip();
        check("  (the rule sees a way back that puts the copy's certificates back: " + without.lines()
                .filter(l -> l.contains("client-key")).findFirst().orElse("none") + ")",
                without.contains("configurations_files/mysql/ssl/client/client-key.pem shared")
                        && !without.contains("configurations_files/mysql/ssl/ca-crl.pem crl"));
        String none = run(true, fns + setup + show, Files.createDirectories(d.resolve("none")).toString()).out().strip();
        check("  no certificates of now (the new panel never made them): the copy's stay ("
                + none.replace('\n', ' ') + ")", none.contains("configurations_files/mysql/ssl/client/client-key.pem"
                + " shared") && none.contains("configurations_files/mysql/ssl/ca-cert.pem ca")
                && !none.contains("stay as they are now"));
        String link = run(true, fns + setup + "mkdir -p \"$R/elsewhere\"; echo theirs > \"$R/elsewhere/ca-cert.pem\"\n"
                + "ln -s \"$R/elsewhere\" \"$N\"\n" + show, Files.createDirectories(d.resolve("link")).toString())
                .out().strip();
        check("  certificates of now that are a link: never followed, the copy's stay (" + link.replace('\n', ' ')
                + ")", link.contains("configurations_files/mysql/ssl/ca-cert.pem ca") && !link.contains("theirs")
                && !link.contains("stay as they are now"));
        check("the way back after a failed update, by hand and the full one keep them (back_data does it for all)",
                fn("back_data").indexOf("mysql_certs_stay \"$tag\"") > fn("back_data").indexOf("tar -xpf")
                        && fn("light_back").contains("back_data failed-update")
                        && fn("full_back").contains("back_data after-update"));

        // The revocation list named in MySQL's configuration of before, in the full way back's boot environment.
        check("the TLS file of before is the one the SSL page writes (" + MysqlCrl.CONF_PATHS.get(0) + "), the list"
                + " MysqlCrl's, valid for 20 years so that nobody renews it under the panel of before",
                text.contains("\nMYSQL_TLS_CNF=" + MysqlCrl.CONF_PATHS.get(0).substring(1) + "\n")
                        && fn("mysql_crl_in_be").contains("crl=$certs/" + MysqlCrl.FILE + "\n")
                        && MysqlCrl.DAYS >= 7300);
        check("  named while the boot environment is mounted, after MySQL's data and before it is unmounted",
                order(fn("full_back"), "bectl mount", "mysql_carry", "mysql_crl_in_be", "umount_be"));
        String crlSetup = "R=$1; shift\n" + assignments("MYSQL_CERTS") + assignments("MYSQL_TLS_CNF")
                + "PANEL_DIR=$R/panel; MNT=$R/be; C=$PANEL_DIR/configurations_files/mysql/ssl\n"
                + "F=$MNT/usr/local/etc/mysql/conf.d/panel-ssl.cnf\n"
                + "mkdir -p \"$C\" \"${F%/*}\"; echo crl > \"$C/ca-crl.pem\"\n"
                // As FreeBSD Web Panel wrote it on the rehearsal's copy of the real server: a line after ssl-key.
                + "printf '[mysqld]\\nssl-ca=%s/ca-cert.pem\\nssl-cert=%s/server-cert.pem\\nssl-key=%s/server-key.pem\\n"
                + "require_secure_transport=ON\\n' \"$C\" \"$C\" \"$C\" > \"$F\"; chmod 640 \"$F\"\n";
        String crlShow = "mysql_crl_in_be; echo \"in $?\"; sed \"s|$C|C|\" \"$F\"; stat -f '%Lp' \"$F\"; ls \"${F%/*}\"\n";
        Path cd = Files.createDirectories(d.resolve("crl"));
        String named = run(true, fn("mysql_crl_in_be") + crlSetup + crlShow,
                Files.createDirectories(cd.resolve("named")).toString()).out().strip();
        check("named after ssl-key, as the panel writes it, the file's mode kept, nothing left beside it:\n"
                + named.indent(6).stripTrailing(), named.equals("""
                        MySQL's configuration of before names the revocation list of its certificates of now (ssl-crl): a certificate the new panel revoked stays refused
                        in 0
                        [mysqld]
                        ssl-ca=C/ca-cert.pem
                        ssl-cert=C/server-cert.pem
                        ssl-key=C/server-key.pem
                        ssl-crl=C/ca-crl.pem
                        require_secure_transport=ON
                        640
                        panel-ssl.cnf"""));
        Map<String, String> left = new java.util.LinkedHashMap<>();
        left.put("a line of its own already (ssl_crl)", "printf 'ssl_crl=/elsewhere\\n' >> \"$F\"\n");
        left.put("another CA", "sed -i '' 's|^ssl-ca=.*|ssl-ca=/usr/local/etc/le/chain.pem|' \"$F\"\n");
        left.put("no ssl-key", "sed -i '' '/^ssl-key=/d' \"$F\"\n");
        left.put("a file that is a link", "mv \"$F\" \"$R/real.cnf\"; ln -s \"$R/real.cnf\" \"$F\"\n");
        left.put("no revocation list", "rm \"$C/ca-crl.pem\"\n");
        left.put("certificates that are a link", "mv \"$C\" \"$R/ssl\"; ln -s \"$R/ssl\" \"$C\"\n");
        int leftAt = 0;
        for (Map.Entry<String, String> e : left.entrySet()) {
            leftAt++;
            String o = run(true, fn("mysql_crl_in_be") + crlSetup + e.getValue() + "cp \"$F\" \"$R/before\" 2>/dev/null"
                    + " || cp \"$R/real.cnf\" \"$R/before\"\n" + "mysql_crl_in_be; echo \"in $?\"\n"
                    + "cmp -s \"$R/before\" \"$F\" && echo same; [ -L \"$F\" ] && cmp -s \"$R/before\" \"$R/real.cnf\""
                    + " && echo same-link; ls \"${F%/*}\" | wc -l | tr -d ' '\n",
                    Files.createDirectories(cd.resolve("left-" + leftAt)).toString())
                    .out().strip();
            check("  left as it was: " + e.getKey() + " (" + o.replace('\n', ' ') + ")", o.contains("in 0")
                    && (o.contains("\nsame\n") || o.contains("\nsame-link\n")) && o.endsWith("\n1")
                    && !o.contains("names the revocation list"));
        }

        // The sites' copies, for the PHP of before: www.
        String rollback = text.substring(text.indexOf("if [ \"$COMMAND\" = rollback ]; then"));
        check("given to www after the names of before come back, before nginx serves the sites again: by hand, after"
                + " a failed update; and in the full way back after the data",
                order(rollback, "back_data after-update", "old_names_back ||", "sites_tls_for_www", "nginx_reload")
                        && order(fn("light_back"), "old_names_back", "sites_tls_for_www", "nginx_reload")
                        && order(fn("full_back"), "back_data after-update", "sites_tls_for_www"));
        if (!"root".equals(System.getProperty("user.name")) || !freebsd()) {
            System.out.println("SKIP the sites' copies given to www: root on FreeBSD (the VM)");
            return;
        }
        String sites = "R=$1; PANEL_DIR=$R/panel; OLD_NAMES=$2\nsvc_log() { echo \"$R/service.txt\"; }\n"
                + "T=$PANEL_DIR/one/mysql_tls; mkdir -p \"$T\" \"$R/elsewhere\" \"$PANEL_DIR/two\"\n"
                + "echo c > \"$T/one_user.pem\"; echo ca > \"$T/ca.pem\"; echo theirs > \"$T/planted\"\n"
                + "echo target > \"$R/target\"; ln -s \"$R/target\" \"$T/link\"; ln -s \"$R/elsewhere\" \"$PANEL_DIR/two/mysql_tls\"\n"
                + "chown root:wheel \"$T\" \"$T/one_user.pem\" \"$T/ca.pem\" \"$R/target\" \"$R/elsewhere\"\n"
                + "chown nobody:wheel \"$T/planted\"; chmod 750 \"$T\"; chmod 640 \"$T/one_user.pem\" \"$T/ca.pem\"\n"
                + "chmod 644 \"$T/planted\" \"$R/target\"; chmod 755 \"$R/elsewhere\"\n"
                + "sites_tls_for_www\n"
                + "for f in \"$T\" \"$T/one_user.pem\" \"$T/ca.pem\" \"$T/planted\" \"$R/target\" \"$R/elsewhere\"; do"
                + " echo \"${f#$R/} $(stat -f '%Su:%Sg %Lp' \"$f\")\"; done\n";
        String www = run(true, fn("sites_tls_for_www") + sites, Files.createDirectories(d.resolve("www")).toString(),
                "yes").out().strip();
        check("back to FreeBSD Web Panel: the site's folder and its files root:www, their modes kept; a file of"
                + " another owner, a link inside and a folder that is a link left as they were:\n"
                + www.indent(6).stripTrailing(), www.equals("""
                        The sites' certificates readable by their PHP of before (www): 1 sites
                        panel/one/mysql_tls root:www 750
                        panel/one/mysql_tls/one_user.pem root:www 640
                        panel/one/mysql_tls/ca.pem root:www 640
                        panel/one/mysql_tls/planted nobody:wheel 644
                        target root:wheel 644
                        elsewhere root:wheel 755"""));
        String daemoxcp = run(true, fn("sites_tls_for_www") + sites, Files.createDirectories(d.resolve("daemoxcp"))
                .toString(), "no").out().strip();
        check("  back to DaemoxCP Web (its PHP as each site's user): nothing changed (" + daemoxcp.replace('\n', ' ')
                + ")", daemoxcp.startsWith("panel/one/mysql_tls root:wheel 750\npanel/one/mysql_tls/one_user.pem"
                + " root:wheel 640") && !daemoxcp.contains(":www"));
    }

    static void takeFiles() throws Exception {
        System.out.println("== The files of a release: plain files, within their size ==");
        Path src = Files.createDirectories(base.resolve("take-src")),
                dl = Files.createDirectories(base.resolve("take-dl"));
        String body = fn("take_file")
                + "SOURCE=$1; DL=$2; shift 2\ntake_file \"$@\" && echo TAKEN || echo \"REFUSED: $TAKE_ERROR\"\n";
        Files.writeString(src.resolve("m.txt"), "product=daemoxcp-web\n");
        // A link whose own size is its content's: only the type of the file tells it apart.
        Path target = src.resolve("target-of-the-link");
        Files.writeString(target, "x".repeat(target.toString().length()));
        Files.createSymbolicLink(src.resolve("link.txt"), target);
        out("mkfifo", src.resolve("fifo.txt").toString());
        try (RandomAccessFile f = new RandomAccessFile(src.resolve("big.txt").toFile(), "rw")) {
            f.setLength(4097);
        }
        Files.write(src.resolve("short.sig"), new byte[63]);
        Function<String[], String> take = w -> {
            try {
                String[] all = new String[w.length + 2];
                all[0] = src.toString();
                all[1] = dl.toString();
                System.arraycopy(w, 0, all, 2, w.length);
                return run(true, body, all).out().strip();
            } catch (Exception x) {
                return x.toString();
            }
        };
        check("a plain file is taken, whole", take.apply(new String[]{"m.txt", "1", "4096", "too big"}).equals("TAKEN")
                && Arrays.equals(bytes(dl.resolve("m.txt")), bytes(src.resolve("m.txt"))));
        String said = take.apply(new String[]{"link.txt", "1", "4096", "too big"});
        check("a link: refused (" + said + ")", said.startsWith("REFUSED") && said.contains("is not a regular file"));
        String loose = fn("take_file").replace("if [ -L \"$src\" ] || [ ! -f \"$src\" ]; then", "if false; then")
                .replace("case $before in \"Regular File|\"*) ;;", "case $before in *) ;;");
        check("  (without its two checks the link would be taken)", run(true, loose
                + body.substring(body.indexOf("\nSOURCE=") + 1),
                src.toString(), dl.toString(), "link.txt", "1", "4096", "too big").out().strip().equals("TAKEN"));
        said = take.apply(new String[]{"fifo.txt", "1", "4096", "too big"});
        check("a fifo: refused, without waiting (" + said + ")", said.startsWith("REFUSED")
                && said.contains("is not a regular file"));
        said = take.apply(new String[]{"missing.txt", "1", "4096", "too big"});
        check("a missing file: refused (" + said + ")", said.equals("REFUSED: missing.txt is not in " + src));
        said = take.apply(new String[]{"big.txt", "1", "4096", "larger than 4 KB"});
        check("one byte over its size: refused, with its reason (" + said + ")",
                said.equals("REFUSED: larger than 4 KB"));
        said = take.apply(new String[]{"short.sig", "64", "64", "not 64 bytes"});
        check("a signature of 63 bytes: refused (" + said + ")", said.equals("REFUSED: not 64 bytes"));
        check("the limits: description 4 KB, signature 64 bytes, program 1 MiB, jar 256 MiB",
                text.contains("\nMAX_MANIFEST=4096\n") && text.contains("\nSIG_SIZE=64\n")
                        && text.contains("\nMAX_SCRIPT=1048576 ") && text.contains("\nMAX_JAR=268435456 ")
                        && text.contains("DL=$(mktemp -d /var/tmp/daemoxcp-web-update.XXXXXX)"));
    }

    static byte[] bytes(Path p) {
        try {
            return Files.readAllBytes(p);
        } catch (IOException e) {
            return new byte[0];
        }
    }

    static void jailsCompared() throws Exception {
        System.out.println("== The PHP jails, compared ==");
        String body = fn("jails_changes") + "jails_changes \"$1\" \"$2\"\n";
        Path a = base.resolve("jails-a.txt"), b = base.resolve("jails-b.txt");
        Files.writeString(a, "jail daemoxcp_php83 configuration yes dataset zroot/daemoxcp_php/php83 guid 11 freebsd"
                + " 15.0-RELEASE-p1 newest-update-snapshot \n"
                + "jail daemoxcp_php84 configuration yes dataset zroot/daemoxcp_php/php84 guid 12 freebsd"
                + " 15.0-RELEASE-p1 newest-update-snapshot \n");
        Files.writeString(b, "jail daemoxcp_php84 configuration yes dataset zroot/daemoxcp_php/php84 guid 12 freebsd"
                + " 15.0-RELEASE-p2 newest-update-snapshot before-update-20261219T101010Z\n"
                + "jail daemoxcp_php85 configuration yes dataset zroot/daemoxcp_php/php85 guid 13 freebsd"
                + " 15.0-RELEASE-p1 newest-update-snapshot \n");
        check("the same jails: nothing", run(true, body, a.toString(), a.toString()).out().isEmpty());
        String said = run(true, body, a.toString(), b.toString()).out();
        check("one removed, one made, one updated: each named",
                said.equals("changed since the update (updated, or made again): daemoxcp_php84\n"
                        + "made since the update: daemoxcp_php85\nremoved since the update: daemoxcp_php83\n"));
        String names = fn("jails_changes").replaceAll("(?m)^.*changed since the update.*\\n", "");
        check("  (comparing the names only, the updated one is missed)",
                !run(true, names + "jails_changes \"$1\" \"$2\"\n", a.toString(),
                        b.toString()).out().contains("php84"));
        check("each jail's line: its configuration, its dataset and guid, its FreeBSD read and never run, its snapshot",
                fn("jails_list").contains("'jail %s configuration %s dataset %s guid %s freebsd %s " +
                        "newest-update-snapshot %s\\n'")
                        && fn("jail_userland").contains("USERLAND_VERSION") && !fn("jail_userland").contains("jexec"));
    }

    /** The code a page answers with, asked with FreeBSD's own programs, against real servers on this machine. */
    static void answers() throws Exception {
        System.out.println("== The code a page answers with, without curl ==");
        if (!freebsd()) {
            System.out.println("SKIP on " + System.getProperty("os.name") + ": timeout -f and nc are FreeBSD's");
            return;
        }
        List<String> heads = java.util.Collections.synchronizedList(new ArrayList<>());
        com.sun.net.httpserver.HttpServer http = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", x -> {
            heads.add(x.getRequestHeaders().getFirst("Host"));
            int code = x.getRequestURI().getPath().equals("/moved") ? 301 : x.getRequestURI().getPath().equals("/missing") ? 404 : 200;
            byte[] body = "x".repeat(200_000).getBytes();
            x.sendResponseHeaders(code, body.length);
            try (var out = x.getResponseBody()) { out.write(body); } catch (java.io.IOException e) { /* the first line was enough */ }
        });
        http.start();
        String port = String.valueOf(http.getAddress().getPort()), body = fn("http_code") + "http_code \"$@\"\n";
        try {
            check("http: 200, 301, 404, each its own", run(true, body, "http", "a.example", port, "/").out().equals("200")
                    && run(true, body, "http", "a.example", port, "/moved").out().equals("301") && run(true, body, "http", "a.example", port, "/missing").out().equals("404"));
            check("  asked by the site's name: " + heads.getFirst(), heads.getFirst().equals("a.example:" + port));
        } finally {
            http.stop(0);
        }
        check("nobody on the port: 000, never empty", run(true, body, "http", "a.example", port, "/").out().equals("000") && run(true, body, "https", "a.example", port, "/").out().equals("000"));
        Path tls = Files.createDirectories(base.resolve("tls"));
        run(false, "cd \"$1\" && openssl req -x509 -newkey rsa:2048 -nodes -keyout k.pem -out c.pem -days 2 -subj /CN=a.example 2>/dev/null", tls.toString());
        Process server = new ProcessBuilder("/usr/bin/openssl", "s_server", "-quiet", "-www", "-accept", "127.0.0.1:" + port, "-cert", tls.resolve("c.pem").toString(), "-key", tls.resolve("k.pem").toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        try {
            String said = "";
            for (int i = 0; i < 20 && !said.equals("200"); i++) {
                Thread.sleep(250);
                said = run(true, body, "https", "a.example", port, "/").out();
            }
            check("https with a certificate nobody signed: " + said, said.equals("200"));
            check("  and by the address, without a name", run(true, body, "https", "127.0.0.1", port, "/health").out().equals("200"));
        } finally {
            server.destroy();
        }
    }

    static void sitesAskedAgain() throws Exception {
        System.out.println("== A site asked again before its code counts ==");
        Path count = base.resolve("asked-count");
        String stub = "http_code() { n=$(cat \"$CF\" 2>/dev/null || echo 0); n=$((n + 1)); echo $n > \"$CF\"; "
                + "if [ $n -ge 2 ]; then printf 200; else printf 000; fi; }\nsleep() { :; }\n";
        String body = stub + fn("site_code") + "CF=$1; shift; site_code \"$@\"\n";
        Files.deleteIfExists(count);
        check("expected 200, the first answer 000: asked again, 200",
                run(true, body, count.toString(), "https", "a.example", "443", "200").out().equals("200"));
        Files.deleteIfExists(count);
        String once = fn("site_code").replace("[ $n -ge 3 ] && break", "break");
        check("  (asked once, it would count as a change)",
                run(true, stub + once + "CF=$1; shift; site_code \"$@\"\n", count.toString(), "https", "a.example",
                        "443", "200").out().equals("000"));
        String never = "http_code() { n=$(cat \"$CF\" 2>/dev/null || echo 0); echo $((n + 1)) > \"$CF\"; printf 000; }\n"
                + "sleep() { :; }\n";
        Files.deleteIfExists(count);
        Result r = run(true, never + fn("site_code") + "CF=$1; shift; site_code \"$@\"\n", count.toString(), "https",
                "a.example", "443", "200");
        check("a site that never answers: three times, then 000",
                r.out().equals("000") && Files.readString(count).strip().equals("3"));
        Path panel = base.resolve("sites-panel");
        Files.createDirectories(panel.resolve("configurations_files/vhosts"));
        Files.writeString(panel.resolve("configurations_files/vhosts/a.conf"),
                "server {\n    listen 443 ssl;\n    server_name a.example *.b.example _;\n}\n");
        String all = "http_code() { printf 200; }\nsleep() { :; }\n" + fn("site_code") + fn("sites_state")
                + "PANEL_DIR=$1; sites_state \"\"\n";
        String said = run(true, all, panel.toString()).out();
        check("every plain name of a site asked on its port; a wildcard and \"_\" listed, not asked",
                said.contains("site https://a.example:443: 200\n") && said.contains("*.b.example not asked")
                        && said.contains("_ not asked") && !said.contains("https://_"));
    }

    /**
     * The services in the snapshot are the ones rc runs, as "service -e" lists them: a package's old script left as
     * NAME.pkgsave (same name= and rcvar, never run) said DOWN and stopped the update of a real server where nothing
     * was wrong (20/12/2026). On FreeBSD only: rc.subr and rcorder choose.
     */
    static void servicesLikeRc() throws Exception {
        System.out.println("== The services of the snapshot: the ones rc runs ==");
        if (!freebsd() || !Files.isRegularFile(Path.of("/etc/rc.subr"))) {
            System.out.println("SKIP on " + System.getProperty("os.name") + ": rc.subr and rcorder choose");
            return;
        }
        Path dir = base.resolve("rc.d");
        Files.createDirectories(dir);
        String fake = "daemoxcptest";
        // name: {PROVIDE line or "" for none, KEYWORD, executable}; every rcvar is set to YES before the call.
        Object[][] files = {
            {fake + "_a", "a", "", true},              // the one rc runs
            {fake + "_a.pkgsave", "a", "", true},      // what a package upgrade leaves: same PROVIDE, name, rcvar
            {fake + "_a.sample", "a_sample", "", true},
            {fake + "_a.bak", "a_bak", "", true},
            {fake + "_a.orig", "a_orig", "", true},
            {fake + "_a~", "a_tilde", "", true},
            {fake + "_b", "b", "", false},             // not executable
            {fake + "_c", "", "", true},               // no PROVIDE line
            {fake + "_d", "d", "nostart", true},       // rcorder -s nostart
        };
        StringBuilder enable = new StringBuilder();
        for (Object[] f : files) {
            String name = ((String) f[0]).replaceAll("[.~].*$", "");
            String provide = (String) f[1];
            String body = "#!/bin/sh\n" + (provide.isEmpty() ? "" : "# PROVIDE: " + fake + "_" + provide + "\n")
                    + "# REQUIRE: LOGIN\n" + (((String) f[2]).isEmpty() ? "" : "# KEYWORD: " + f[2] + "\n")
                    + ". /etc/rc.subr\nname=\"" + name + "\"\nrcvar=\"" + name + "_enable\"\n";
            Path p = dir.resolve((String) f[0]);
            Files.writeString(p, body, StandardCharsets.UTF_8);
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString((Boolean) f[3] ? "rwxr-xr-x"
                    : "rw-r--r--"));
            enable.append(name).append("_enable=YES\n");
        }
        // One enabled by its script but not in rc.conf: never listed.
        Path off = dir.resolve(fake + "_e");
        Files.writeString(off, "#!/bin/sh\n# PROVIDE: " + fake + "_e\n. /etc/rc.subr\nname=\"" + fake + "_e\"\n"
                + "rcvar=\"" + fake + "_e_enable\"\n", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(off, PosixFilePermissions.fromString("rwxr-xr-x"));
        String call = enable + "RC_DIR=$1; enabled_local | sort\n";
        String listed = run(false, subshellFn("enabled_local") + call, dir.toString()).out().strip();
        check("only the script rc runs: not its .pkgsave, .sample, scratch copies, a script not executable, without"
                + " PROVIDE, with nostart, or not enabled (listed: " + listed.replace('\n', ' ') + ")",
                listed.equals(fake + "_a"));
        String fnText = subshellFn("enabled_local");
        String every = fnText.replaceAll("(?s)    local_startup=.*?\\n    for file in [^\\n]*\\n",
                "    for file in \"\\$RC_DIR\"/*; do\n");
        String wide = run(false, every + call, dir.toString()).out();
        check("  (every file of the folder, as before 20/12/2026: the .pkgsave listed)",
                wide.contains(fake + "_a.pkgsave") && !every.contains("find_local_scripts_new"));
        String noScratch = fnText.replace("        case ${file##*/} in *[~#]|*.OLD|*.bak|*.orig|*,v)"
                + " continue ;; esac\n", "");
        check("  (without the scratch names: the .bak listed)",
                run(false, noScratch + call, dir.toString()).out().contains(fake + "_a.bak"));
        String allKeywords = fnText.replace("rcorder -s nostart", "rcorder");
        check("  (rcorder without -s nostart: the nostart script listed)",
                run(false, allKeywords + call, dir.toString()).out().contains(fake + "_d"));
        String mine = run(false, fnText + "RC_DIR=/usr/local/etc/rc.d; enabled_local | sort\n").out();
        String rc = out("/bin/sh", "-c", "service -e | grep '^/usr/local/etc/rc.d/' | sed 's|.*/||' | sort");
        check("on this machine: the same services as service -e (" + mine.strip().replace('\n', ' ') + ")",
                !mine.isBlank() && mine.strip().equals(rc.strip()));
    }

    static void versionsInOrder() throws Exception {
        System.out.println("== The order of versions (the panel's ReleaseCheck) ==");
        String body = fn("newer") + "newer \"$1\" \"$2\"\n";
        String[] order = {"0.9.0", "0.9.1", "1.0.0-alpha", "1.0.0-alpha.1", "1.0.0-alpha.beta", "1.0.0-beta",
                "1.0.0-beta.2", "1.0.0-beta.11", "1.0.0-rc.1", "1.0.0", "1.0.1", "1.0.2", "1.0.3", "1.10.0", "2.0.0"};
        boolean sorted = true;
        for (int i = 0; i < order.length; i++)
            for (int j = 0; j < order.length; j++) {
                boolean said = run(false, body, order[i], order[j]).code() == 0;
                boolean java = ReleaseCheck.Version.parse(order[i]).compareTo(ReleaseCheck.Version.parse(order[j])) > 0;
                if (said != (i > j) || said != java) {
                    sorted = false;
                    System.out.println("    " + order[i] + " vs " + order[j] + ": " + said);
                }
            }
        check("every pair of " + order.length + " versions in the order of semver.org, as ReleaseCheck says", sorted);
    }

    static void checkLog() throws Exception {
        System.out.println("== --check-log, and the old scripts as wrappers ==");
        Path log = base.resolve("start.log");
        Files.writeString(log,
                "INFO: [Fail2banJailSetup] DONE: filter written\nINFO: DaemoxCP Web server started on port 2096\n");
        Result first = update("--check-log", log.toString(), "first");
        check("a first start with migrations and no warning: go", first.code() == 0 && first.says("outcome: go"));
        Result r = update("--check-log", log.toString(), "second");
        check("the same as a second start: stopped (it had to be silent)", r.code() == 1 && r.says("outcome: STOPPED"));
        Files.writeString(log, "SEVERE: [startWebServer] NOT STARTED: the web part did not answer\n");
        r = update("--check-log", log.toString(), "first");
        check("a start that ended without serving is over, and stops", r.code() == 1 && r.says("start finished: yes"));
        Files.writeString(log, "SEVERE: [PanelSeparation] NOT STARTED: the web part did not answer\n");
        r = update("--check-log", log.toString(), "first");
        check("  the same written by a panel from before 18/12/2026 (its tag the class's)", r.code() == 1
                && r.says("start finished: yes"));
        Files.writeString(log,
                "INFO: [Fail2banJailSetup] DONE: filter written\nINFO: DaemoxCP Web server started on port 2096\n");
        Path upgrade = Path.of("tools/upgrade/upgrade-panel.sh"), rollback = Path.of("tools/upgrade/rollback-panel.sh");
        if (!Files.isRegularFile(upgrade) || !Files.isRegularFile(rollback)) {
            System.out.println("  (not in the project's folder: the wrappers are not tried)");
            return;
        }
        Result w = sh(List.of("/bin/sh", upgrade.toString(), "--check-log", log.toString(), "first"), Map.of());
        check("upgrade-panel.sh --check-log: the program's answer", w.code() == first.code()
                && w.out().equals(first.out()));
        check("upgrade-panel.sh JAR SHA is the program's upgrade --jar --sha256; rollback-panel.sh FOLDER its " +
                "rollback --full",
                Files.readString(upgrade).contains("exec sh \"$update\" upgrade --jar \"$1\" --sha256 \"$2\"")
                        && Files.readString(rollback).contains("exec sh \"$update\" rollback --full \"$1\""));
        check("with other words, their usage (64)",
                sh(List.of("/bin/sh", upgrade.toString(), "one"), Map.of()).code() == 64
                        && sh(List.of("/bin/sh", rollback.toString()), Map.of()).code() == 64);
    }

    static void statusAndWords() throws Exception {
        System.out.println("== status ==");
        Files.createDirectories(state);
        Files.writeString(state.resolve("panel-update.status"), "state=running\nstep=first_start\ncommand=upgrade\n"
                + "version=9.9.9\nfrom=0.9.0\nwork=\nboot_environment=\npid=999999\n"
                + "updated=2026-12-18T10:00:00Z\nmessage=x\n");
        Result r = update("status");
        check("running, and its process gone: interrupted, then the state", r.code() == 0
                && r.says("state=interrupted (it said running, and its process 999999 is gone)")
                        && r.says("step=first_start"));
        Files.delete(state.resolve("panel-update.status"));
        r = update("status");
        check("no state yet: it says so", r.code() == 0 && r.says("No update from this program yet."));
        if (out("sh", "-c", "command -v lockf || true").isEmpty()) {
            System.out.println("  SKIP the words it accepts: no lockf(1) here (FreeBSD's)");
            return;
        }
        System.out.println("== The words it accepts ==");
        String[][] bad = {{}, {"upgrade-now"}, {"upgrade", "--jar", "/x"}, {"upgrade", "--sha256", "ab"},
                {"check", "--full"}, {"check", "/home/x"}, {"status", "-m", "a@b"}, {"status", "--full"},
                {"upgrade", "--jar", "/x", "--sha256", "ab", "--version", "9.9.9"},
                {"upgrade", "--jar", "/x", "--sha256", "ab", "--source", "/x"}, {"upgrade", "--version"},
                {"rollback", "/a", "/b"}, {"rollback", "--source", "/x"}, {"install", "--jar", "/x", "--sha256", "ab"},
                {"check", "--trust-key", "/k"}, {"upgrade", "--bogus"},
                {"rollback", "--own-cert-after", "x"}, {"install", "--own-cert-after", "x"}, {"status", "--own-cert-after", "x"},
                {"check", "--own-cert-after"}, {"check", "--own-cert-after", "../x"}, {"check", "--own-cert-after", ".x"},
                {"check", "--own-cert-after", "a/b"}, {"check", "--own-cert-after", ""}, {"upgrade", "--own-cert-after", "a b"},
                {"upgrade", "--own-cert-after", "x*"}, {"check", "--own-cert-after", "x".repeat(129)},
                {"rollback", "--account-after", "x"}, {"status", "--account-after", "x"}, {"check", "--account-after"}};
        boolean all = true;
        for (String[] words : bad) {
            r = update(words);
            if (r.code() != 64) {
                all = false;
                System.out.println("    accepted (" + r.code() + "): " + String.join(" ", words));
            }
        }
        check("wrong words: the usage, exit 64, nothing done", all);
    }

    // ---------------------------------------------------------------------------------------------------------------
    // A release in a folder (FreeBSD, root)

    /** A jar as far as the program looks: an intact zip with build-info.properties, and its own program if asked. */
    static byte[] jar(String version, String carried) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bytes)) {
            z.putNextEntry(new ZipEntry("build-info.properties"));
            z.write(("version=" + version + "\nbuild=4242\ncommit=" + "ab".repeat(20) + "\nmodified=false\n")
                    .getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
            z.putNextEntry(new ZipEntry("README.txt"));
            z.write("a stand-in for a release jar, never installed\n".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
            if (carried != null) {
                z.putNextEntry(new ZipEntry(RESOURCE.substring(1)));
                z.write(carried.getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    static byte[] jar(String version) throws Exception {
        return jar(version, null);
    }

    static String sha(Path p) throws Exception {
        return out("sha256", "-q", p.toString());
    }

    /** The release folder: the jar, its description signed with the test key. {@code edit} changes the text first. */
    static void release(String version, byte[] jarBytes, UnaryOperator<String> edit) throws Exception {
        sh(List.of("rm", "-rf", release.toString()), Map.of());
        Files.createDirectories(release);
        Path jar = release.resolve(JAR);
        Files.write(jar, jarBytes);
        String manifest = "product=daemoxcp-web\nversion=" + version + "\nbuild=4242\ncommit=" + "ab".repeat(20)
                + "\njar=" + JAR + "\nsha256=" + sha(jar) + "\n";
        Path m = release.resolve(MANIFEST);
        Files.writeString(m, edit.apply(manifest));
        String r = out("/usr/bin/openssl", "pkeyutl", "-sign", "-inkey", testKey.toString(), "-rawin", "-in",
                m.toString(),
                "-out", release.resolve(MANIFEST + ".sig").toString());
        if (!r.isEmpty()) System.out.println("    openssl: " + r);
    }

    static void release(String version) throws Exception {
        release(version, jar(version), t -> t);
    }

    record Panel(String status, String jarSha, String bes, String folders) { }

    static String rcJar() throws Exception {
        String jar = out("sysrc", "-n", "daemoxcp_web_jar");
        if (!jar.isEmpty() && !jar.contains("unknown variable")) return jar;
        Matcher m = Pattern.compile("(?m)^: \\$\\{daemoxcp_web_jar:=\"(.*)\"\\}$").matcher(Files.readString(RC));
        return m.find() ? m.group(1) : "/home/panel/daemoxcp-web.jar";
    }

    static Panel panel() throws Exception {
        String jar = rcJar();
        String parent = Path.of(jar).getParent().getParent().toString();
        return new Panel(out("service", "daemoxcp_web", "status"), out("sha256", "-q", jar), out("bectl", "list", "-H"),
                out("sh", "-c", "ls -1d \"$1\"/daemoxcp-web-update-* 2>/dev/null; true", "sh", parent));
    }

    static boolean same(Panel a, Panel b) {
        // The boot environments' sizes change by themselves: their names and flags are compared.
        Function<String, String> names = s -> s.lines().map(l -> l.split("\\s+")).filter(w -> w.length > 1)
                .map(w -> w[0] + " " + w[1]).sorted().reduce("", (x, y) -> x + y + "\n");
        return a.status().equals(b.status()) && a.jarSha().equals(b.jarSha())
                && names.apply(a.bes()).equals(names.apply(b.bes())) && a.folders().equals(b.folders());
    }

    static String[] concat(String first, String... rest) {
        String[] a = new String[rest.length + 1];
        a[0] = first;
        System.arraycopy(rest, 0, a, 1, rest.length);
        return a;
    }

    static String[] concat(String[] first, String... rest) {
        String[] a = Arrays.copyOf(first, first.length + rest.length);
        System.arraycopy(rest, 0, a, first.length, rest.length);
        return a;
    }

    static void refusals(Panel before) throws Exception {
        String[] trust = {"--source", release.toString(), "--trust-key", testPub.toString()};

        System.out.println("== A good release in a folder ==");
        release("9.9.9");
        Result r = update(concat("check", trust));
        check("check: the release, signature valid, and how to install it (exit 0)",
                r.code() == 0 && r.says("release: 9.9.9 (build 4242, commit " + "ab".repeat(20) + "), signature valid")
                        && r.says("to install it: daemoxcp-web-update upgrade --source " + release));
        check("check says the running panel and its build", r.says("running: ") && r.says("(build "));
        check("check writes no state for the page (only upgrade and rollback do)",
                !Files.exists(state.resolve("panel-update.status")));
        Files.writeString(release.resolve(SCRIPT_NAME), text);
        r = update(concat("check", trust));
        check("the program beside a jar that does not carry it: said, and not used",
                r.code() == 0 && r.says("WARNING: " + SCRIPT_NAME + " in " + release
                        + " is not the one inside the signed jar"));
        release("9.9.9", jar("9.9.9", text), t -> t);
        Files.writeString(release.resolve(SCRIPT_NAME), text);
        r = update(concat("check", trust));
        check("the program beside the jar that carries the same: said", r.code() == 0
                && r.says(SCRIPT_NAME + ": the same as the one inside the signed jar."));

        System.out.println("== Refused before anything, with its reason ==");
        release("9.9.9");
        r = update("check", "--source", release.toString());
        check("signed with another key, read with the project's: refused (" + r.code() + ")",
                r.code() == 1 && r.says("is not the project's: nothing was installed"));
        r = update("upgrade", "--source", release.toString());
        check("the same with upgrade: refused, \"failed\" at the step signature for the page", r.code() == 1
                && r.says("is not the project's") && "failed".equals(status("state"))
                        && "signature".equals(status("step")));
        check("the page's state says what stopped it", status("message").contains("is not the project's"));
        check("and the panel is as it was", same(before, panel()));

        release("9.9.9");
        Path m = release.resolve(MANIFEST);
        Files.writeString(m, Files.readString(m).replace("version=9.9.9", "version=9.9.8"));
        r = update(concat("upgrade", trust));
        check("a description changed after its signature: refused", r.code() == 1 && r.says("is not the project's"));

        release("9.9.9");
        Files.write(release.resolve(MANIFEST + ".sig"), new byte[63]);
        r = update(concat("upgrade", trust));
        check("a signature that is not 64 bytes: refused, at the step files", r.code() == 1
                && r.says("is not an Ed25519 signature (64 bytes)") && "files".equals(status("step")));

        release("9.9.9");
        Files.delete(release.resolve(MANIFEST + ".sig"));
        r = update(concat("upgrade", trust));
        check("no signature: refused", r.code() == 1 && r.says(MANIFEST + ".sig is not in " + release));

        release("9.9.9");
        Path real = base.resolve("manifest-elsewhere.txt");
        Files.move(m, real);
        Files.createSymbolicLink(m, real);
        r = update(concat("upgrade", trust));
        check("a description that is a link: refused", r.code() == 1 && r.says(MANIFEST + " in " + release
                + " is not a regular file"));

        release("9.9.9");
        Path j = release.resolve(JAR), realJar = base.resolve("jar-elsewhere.jar");
        Files.move(j, realJar);
        Files.createSymbolicLink(j, realJar);
        r = update(concat("upgrade", trust));
        check("a jar that is a link: refused", r.code() == 1 && r.says(JAR + " in " + release
                + " is not a regular file"));

        release("9.9.9");
        try (RandomAccessFile f = new RandomAccessFile(j.toFile(), "rw")) {
            f.setLength(256L * 1024 * 1024 + 1);
        }
        r = update(concat("upgrade", trust));
        check("a jar one byte over 256 MiB: refused before it is copied", r.code() == 1
                && r.says(JAR + " is larger than 256 MiB, or empty: it is not the panel's jar"));

        release("9.9.9");
        try (RandomAccessFile f = new RandomAccessFile(m.toFile(), "rw")) {
            f.setLength(4097);
        }
        r = update(concat("upgrade", trust));
        check("a description over 4 KB: refused", r.code() == 1 && r.says(MANIFEST + " is larger than 4 KB"));

        release("9.9.9", jar("9.9.9"), t -> t.replace("product=daemoxcp-web", "product=daemoxcp-mail"));
        r = update(concat("upgrade", trust));
        check("signed, but another product's: refused", r.code() == 1
                && r.says("the release is not daemoxcp-web's but daemoxcp-mail's"));

        release("9.9.9", jar("9.9.9"), t -> t + "note=a value with spaces\n");
        r = update(concat("upgrade", trust));
        check("signed, with a line that is not key=value: refused", r.code() == 1
                && r.says("has a line that is not key=value"));

        release("9.9.9", jar("9.9.9"), t -> t.replace("version=9.9.9", "version=9.9.9;reboot"));
        r = update(concat("upgrade", trust));
        check("signed, a version that is not one: refused", r.code() == 1
                && r.says("the release's version is not a version"));

        release("9.9.9", jar("9.9.9"), t -> t.replace("jar=" + JAR, "jar=../../etc/passwd"));
        r = update(concat("upgrade", trust));
        check("signed, another jar name: refused", r.code() == 1 && r.says("the release's jar is not " + JAR));

        release("9.9.9", jar("9.9.9"), t -> t.replaceAll("sha256=[0-9a-f]+", "sha256=XYZ"));
        r = update(concat("upgrade", trust));
        check("signed, a fingerprint that is not a SHA-256: refused", r.code() == 1
                && r.says("the release's fingerprint is not a SHA-256"));

        release("9.9.9", jar("9.9.9"), t -> t.replaceAll("commit=[0-9a-f]+", "commit=main"));
        r = update(concat("upgrade", trust));
        check("signed, a commit that is not one: refused", r.code() == 1
                && r.says("the release's commit is not a commit"));

        System.out.println("== Older, or not what was asked ==");
        release("0.0.1");
        r = update(concat("check", trust));
        check("check with an older release: nothing newer (exit 3)", r.code() == 3
                && r.says("nothing newer to install"));
        r = update(concat("upgrade", trust));
        check("upgrade to an older release: refused, nothing to do", r.code() == 1
                && r.says("(0.0.1) is not newer than the running panel"));
        check("and the panel is as it was", same(before, panel()));

        release("9.9.9");
        r = update(concat(concat("upgrade", "--version", "9.9.8"), trust));
        check("asked for 9.9.8, the release says 9.9.9: refused", r.code() == 1
                && r.says("asked for 9.9.8, the release says 9.9.9"));

        System.out.println("== The jar: the signed fingerprint, its version ==");
        release("9.9.9");
        Files.write(j, jar("9.9.9-other"));
        r = update(concat("upgrade", trust));
        check("a jar that is not the one signed: refused at the step signature", r.code() == 1
                && r.says("the jar's fingerprint is not the one the release signed: nothing was installed")
                && "signature".equals(status("step")));

        release("9.9.9", jar("9.9.7"), t -> t);
        r = update(concat("upgrade", trust));
        check("a signed jar whose own version is another: refused", r.code() == 1
                && r.says("the jar inside the release is not version 9.9.9"));

        release("9.9.9", "not a zip at all".getBytes(StandardCharsets.UTF_8), t -> t);
        r = update(concat("upgrade", trust));
        check("a signed file that is not an archive: refused", r.code() == 1 && r.says("is not an intact archive"));

        Path own = base.resolve("own.jar");
        Files.write(own, jar("9.9.9"));
        r = update("upgrade", "--jar", own.toString(), "--sha256", "0".repeat(64));
        check("a jar of one's own with another fingerprint: refused", r.code() == 1
                && r.says("the new jar's fingerprint is"));
        r = update("upgrade");
        check("upgrade without a folder: refused, naming the hand-off folder", r.code() == 1
                && r.says("--source DIR") && r.says("/var/db/daemoxcp-web/update-files"));
        check("after all of them the panel is as it was", same(before, panel()));
        check("and nothing left in /var/tmp by the copies of the releases",
                out("sh", "-c", "ls -d /var/tmp/daemoxcp-web-update.* 2>/dev/null; true").isEmpty());
    }

    /**
     * Ctrl-C or kill while the snapshot is taken: the way out is said where the program's output is read, not inside
     * the snapshot's file, which was the output of the function running when the shell handled the signal (found on
     * DaemoxCP Mail's VM on 16/12/2026). The panel is not touched yet.
     */
    static void signalDuringSnapshot() throws Exception {
        System.out.println("== A signal during the snapshot ==");
        release("9.9.9");
        Files.deleteIfExists(state.resolve("panel-update.status"));
        ProcessBuilder pb = new ProcessBuilder("/bin/sh", script.toString(), "upgrade", "--source", release.toString(),
                "--trust-key", testPub.toString()).redirectErrorStream(true);
        pb.environment().putAll(Map.of("DAEMOXCP_WEB_UPDATE_STATE", state.toString(), "DAEMOXCP_WEB_UPDATE_LOCK",
                lock.toString()));
        Process p = pb.start();
        p.getOutputStream().close();
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try {
                p.getInputStream().transferTo(said);
            } catch (IOException e) {
                // ended
            }
        });
        reader.start();
        for (int i = 0; i < 1200 && !"snapshot".equals(status("step")) && p.isAlive(); i++) Thread.sleep(50);
        String pid = status("pid");
        boolean there = "snapshot".equals(status("step")) && pid.matches("[0-9]{1,10}");
        check("the round reached the snapshot (step " + status("step") + ")" + (there ? "" : ": " + status("message")), there);
        if (there) out("kill", "-TERM", pid);
        if (!p.waitFor(300, TimeUnit.SECONDS)) p.destroyForcibly();
        reader.join(5000);
        String printed = said.toString(StandardCharsets.UTF_8);
        String work = status("work");
        check("it stops there, and says so where its output is read (exit " + p.exitValue() + ")",
                p.exitValue() == 1 && printed.contains("STOPPED (snapshot): interrupted by a signal"));
        Path snapshot = work.isEmpty() ? null : Path.of(work, "state-before.txt");
        check("not inside the snapshot's file", snapshot != null && Files.isRegularFile(snapshot)
                && !Files.readString(snapshot).contains("STOPPED"));
        check("the page's state: failed at the snapshot, interrupted by a signal", "failed".equals(status("state"))
                && "snapshot".equals(status("step")) && status("message").contains("interrupted by a signal"));
        check("no way back needed: the panel was never stopped", !printed.contains("BACK:")
                && !printed.contains("started again"));
        // Its folder goes, so that the panel ends as it began (no update folder).
        if (work.matches("/[A-Za-z0-9/_.-]*/daemoxcp-web-update-[0-9-]{17}")) sh(List.of("rm", "-rf", work), Map.of());
    }

    static void oneAtATime() throws Exception {
        System.out.println("== One at a time ==");
        Process holder = new ProcessBuilder("lockf", "-k", lock.toString(), "sleep", "30").start();
        try {
            for (int i = 0; i < 50 && !Files.exists(lock); i++) Thread.sleep(100);
            Thread.sleep(300);
            release("9.9.9");
            Files.deleteIfExists(state.resolve("panel-update.status"));
            long t0 = System.nanoTime();
            Result r = update("upgrade", "--source", release.toString(), "--trust-key", testPub.toString());
            long ms = (System.nanoTime() - t0) / 1_000_000;
            check("an upgrade while another holds the lock: it does not start, at once (" + ms + " ms, exit "
                    + r.code() + ")", r.code() == 75 && ms < 5000);
            check("and it writes nothing for the page (the other one's state stays)",
                    !Files.exists(state.resolve("panel-update.status")));
            check("a rollback too", update("rollback", "/nonexistent").code() == 75);
        } finally {
            holder.destroyForcibly().waitFor();
        }
    }

    /** An update's folder made here, for the full way back: it must refuse before it touches anything. */
    static Path fakeUpdate(String jails) throws Exception {
        Path w = base.resolve("fake-update");
        sh(List.of("rm", "-rf", w.toString()), Map.of());
        Files.createDirectories(w);
        Path panelDir = Files.createDirectories(base.resolve("fake-panel"));
        Files.write(w.resolve("previous.jar"), jar("0.0.1"));
        out("tar", "-cf", w.resolve("panel-data.tar").toString(), "-T", "/dev/null");
        Files.writeString(w.resolve("summary.txt"), "jar: " + rcJar() + "\nbefore: " + sha(w.resolve("previous.jar"))
                + "\nboot environment: before-daemoxcp-web-update-1999-01-01-000000\npanel folder: " + panelDir
                + "\npanel data: database config\nmysql datadir: /var/db/mysql\n"
                + "mysql datadir in the boot environment: yes\npanel log: " + base.resolve("fake-panel.log") + "\n");
        if (jails != null) Files.writeString(w.resolve("jails-before.txt"), jails);
        return w;
    }

    static void fullBackAndJails(Panel before) throws Exception {
        System.out.println("== The full way back and the PHP jails ==");
        Path notOne = Files.createDirectories(base.resolve("not-an-update"));
        Files.writeString(notOne.resolve("summary.txt"), "someone's own file\n");
        Result r = update("rollback", notOne.toString());
        check("a rollback from a folder that is not an update's: refused", r.code() == 1
                && r.says("is not the folder of an update"));
        check("  and nothing written into that folder", Files.readString(notOne.resolve("summary.txt"))
                .equals("someone's own file\n"));

        // The last update cut before its copies were whole (the power): nothing to go back from, and the one before it named.
        Path beside = Files.createDirectories(base.resolve("updates-beside"));
        for (String when : List.of("2026-01-01-000000", "2026-02-01-000000", "2026-04-01-000000"))
            for (String f : List.of("summary.txt", "panel-data.tar", "previous.jar"))
                Files.writeString(Files.createDirectories(beside.resolve("daemoxcp-web-update-" + when)).resolve(f), "x\n");
        Path cut = Files.createDirectories(beside.resolve("daemoxcp-web-update-2026-03-01-000000"));
        Files.writeString(cut.resolve("summary.txt"), "x\n");
        Files.delete(beside.resolve("daemoxcp-web-update-2026-02-01-000000/previous.jar"));
        String lastState = "state=failed\nstep=copy\ncommand=upgrade\nwork=" + cut + "\n";
        Files.writeString(state.resolve("panel-update.status"), lastState);
        r = update("rollback");
        check("a rollback after an update cut before it changed anything: nothing to go back from, and the whole one before it named", r.code() == 1
                && r.says("there is nothing to go back from") && r.says("daemoxcp-web-update rollback " + beside.resolve("daemoxcp-web-update-2026-01-01-000000")));
        check("  nothing written: asked again, it says the same", Files.readString(state.resolve("panel-update.status")).equals(lastState)
                && Files.readString(cut.resolve("summary.txt")).equals("x\n"));
        Files.delete(beside.resolve("daemoxcp-web-update-2026-01-01-000000/previous.jar"));
        r = update("rollback");
        check("  with no whole one before it: said, and none named", r.code() == 1 && r.says("there is nothing to go back from") && !r.says("before it: "));
        r = update("rollback", cut.toString());
        check("  that folder named by hand: refused", r.code() == 1 && r.says("is not the folder of an update"));
        Files.deleteIfExists(state.resolve("panel-update.status"));

        Path w = fakeUpdate("jail daemoxcp_php99 configuration yes dataset zroot/daemoxcp_php/php99 guid 1 freebsd"
                + " 15.0-RELEASE newest-update-snapshot \n");
        r = update("rollback", "--full", w.toString());
        check("a jail removed since the update: refused, named, nothing changed (" + r.code() + ")", r.code() == 1
                && r.says("removed since the update: daemoxcp_php99")
                        && r.says("the PHP jails changed since the update")
                && r.says("Nothing was changed") && "failed".equals(status("state")));
        check("  and the panel is as it was", same(before, panel()));
        String now;
        try (var list = Files.list(w)) {
            now = list.map(Path::toString).filter(s -> s.matches(".*/jails-now-[0-9-]{17}\\.txt")).findFirst()
                    .orElse("");
        }
        check("  the jails of now written beside the update's", !now.isEmpty());
        if (!now.isEmpty()) {
            Files.copy(Path.of(now), w.resolve("jails-before.txt"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            r = update("rollback", "--full", w.toString());
            check("the same jails: compared, then the next check (the boot environment is not there)", r.code() == 1
                    && r.says("The PHP jails are the same as at the update")
                    && r.says("the boot environment before-daemoxcp-web-update-1999-01-01-000000 is no longer there"));
        }
        Files.delete(w.resolve("jails-before.txt"));
        r = update("rollback", "--full", w.toString());
        check("an update's folder without the list (the old upgrade-panel.sh's): said, not compared", r.code() == 1
                && r.says("has no list of the PHP jails") && r.says("is no longer there: nothing was changed"));
        check("  and the panel is as it was", same(before, panel()));
    }

    /**
     * MySQL's data copied by mysql (MysqlDataCopy, #283): files copied are mysql's, a link stays a link, an entry at
     * the top that is not mysql's is left out and said, one deeper inside is found before the copy; a file mysql
     * cannot read stops the copy, which root would have read.
     */
    static void mysqlCopy() throws Exception {
        System.out.println("== MySQL's data, copied by mysql ==");
        if (out("sh", "-c", "id -u mysql 2>/dev/null || true").isEmpty()) {
            System.out.println("  SKIP: no user mysql here");
            return;
        }
        Path m = Files.createTempDirectory(Path.of("/var/tmp"), "panel-update-mysql-test.");
        try {
            out("chmod", "711", m.toString());
            Path data = m.resolve("data"), be = m.resolve("be");
            Files.createDirectories(data.resolve("db1"));
            Files.writeString(data.resolve("db1/t.ibd"), "rows\n");
            out("chown", "-R", "mysql:mysql", data.toString());
            // The link is made after chown -R and given to mysql by itself (-h): chown never follows it.
            Files.createSymbolicLink(data.resolve("link"), Path.of("/etc/master.passwd"));
            out("chown", "-h", "mysql:mysql", data.resolve("link").toString());
            out("chmod", "750", data.toString());
            Files.writeString(data.resolve("rootfile"), "root's\n");
            Files.createDirectories(be);
            out("chmod", "711", be.toString());
            String fns = fn("mysql_survey") + fn("mysql_folder") + fn("mysql_copy");
            String copy = "mysql_folder \"$2\" 750 && mysql_copy \"$1\" \"$2\" && echo COPIED || echo \"FAILED: " +
                    "$MYSQL_ERROR\"\n";
            Result r = run(false, fns + copy, data.toString(), be.resolve("data").toString());
            Path to = be.resolve("data");
            PosixFileAttributes a = Files.isRegularFile(to.resolve("db1/t.ibd"), LinkOption.NOFOLLOW_LINKS)
                    ? Files.readAttributes(to.resolve("db1/t.ibd"), PosixFileAttributes.class,
                            LinkOption.NOFOLLOW_LINKS)
                    : null;
            check("copied (" + r.out().strip() + "), the files mysql's", r.out().strip().equals("COPIED") && a != null
                    && "mysql".equals(a.owner().getName())
                            && Files.readString(to.resolve("db1/t.ibd")).equals("rows\n"));
            check("a link stays a link", Files.isSymbolicLink(to.resolve("link"))
                    && Files.readSymbolicLink(to.resolve("link")).equals(Path.of("/etc/master.passwd")));
            check("an entry at the top that is not mysql's is left out", !Files.exists(to.resolve("rootfile"),
                    LinkOption.NOFOLLOW_LINKS));
            PosixFileAttributes top = Files.readAttributes(to, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            check("the folder made by root for mysql: mysql's, rwxr-x---", "mysql".equals(top.owner().getName())
                    && "rwxr-x---".equals(PosixFilePermissions.toString(top.permissions())));
            Files.writeString(data.resolve("db1/foreign"), "root's, inside\n");
            r = run(false, fns + "mysql_survey \"$1\"\n", data.toString());
            check("the survey: the top entry skipped, the one inside foreign", r.says("skipped "
                    + data.resolve("rootfile"))
                    && r.says("foreign " + data.resolve("db1/foreign")));
            Files.delete(data.resolve("db1/foreign"));
            Path secret = data.resolve("db1/secret");
            Files.writeString(secret, "mysql's, unreadable\n");
            out("chown", "mysql:mysql", secret.toString());
            out("chmod", "000", secret.toString());
            r = run(false, fns + copy, data.toString(), be.resolve("data2").toString());
            check("a file mysql cannot read stops the copy (" + r.out().strip() + ")",
                    r.out().startsWith("FAILED: exit"));
            String asRoot = fn("mysql_copy").replace("/usr/sbin/chroot -u mysql -g mysql -G mysql / \\\n        ", "");
            r = run(false, fn("mysql_folder") + asRoot + copy, data.toString(), be.resolve("data3").toString());
            check("  (copied by root, it would have been read and copied: " + r.out().strip() + ")",
                    r.out().strip().equals("COPIED"));
        } finally {
            sh(List.of("rm", "-rf", m.toString()), Map.of());
        }
    }

    static void sitesBefore() throws Exception {
        System.out.println("== The sites of the panel of before and its shared certificate ==");
        check("its names are SitesBeforeUpdate's: the flag, the file for the first start, read where the data folder of"
                + " before is renamed to", text.contains("\nSITES_FLAG=" + SitesBeforeUpdate.FLAG + "\n")
                && text.contains("\nSITES_HANDOFF=" + SitesBeforeUpdate.HANDOFF + "\n")
                && SitesBeforeUpdate.dataDir.equals(Path.of(RcService.DATA_DIR)));
        String fns = fn("sites_before") + fn("sites_handoff") + assignments("SITES_FLAG") + assignments("SITES_HANDOFF")
                + "fail() { echo \"FAIL: $*\"; exit 1; }\n";
        Path d = Files.createDirectories(base.resolve("sites-before"));
        Path java = d.resolve("java");
        Files.writeString(java, "#!/bin/sh\nprintf '%s\\n' \"$@\" > \"$ARGS_OUT\"\n"
                + "[ -d \"${1#-Djava.io.tmpdir=}\" ] && echo 'its folder there' >> \"$ARGS_OUT\"\n"
                + "case $MODE in\n"
                + "    ready) printf 'u_a a.example\\n' > \"$6\"; echo 'Every site that uses it names its own certificate as well: ready.'; exit 0 ;;\n"
                + "    not) echo '  a.example: NOT READY'; exit 3 ;;\n"
                + "    *) echo 'Exception in thread main'; exit 1 ;;\n"
                + "esac\n");
        out("chmod", "755", java.toString());
        java.util.function.Function<String, String> body = mode -> fns
                + "rc_setting() { [ \"$1\" = java ] && echo \"$2\"; }\n".replace("$2", java.toString())
                + "WORK=$1; PANEL_DIR=/home/panel-of-test; NEW_JAR=/x/new.jar; MODE=" + mode + "; ARGS_OUT=$1/args\n"
                + "export MODE ARGS_OUT\nsites_before; echo \"RET $?\"; echo \"PAIRS $(cat \"$WORK/sites-before.txt\")\"\n"
                + "[ -e \"$WORK/sites-before-tmp\" ] && echo 'TMP LEFT'\n";
        Path w1 = Files.createDirectories(d.resolve("ready"));
        Result r = run(true, body.apply("ready"), w1.toString());
        List<String> asked = Files.exists(w1.resolve("args")) ? Files.readAllLines(w1.resolve("args")) : List.of("(the stand-in java never ran)");
        check("ready: on, the jar's words shown, the pairs kept, its folder gone (" + r.out().strip().replace("\n", " | ") + ")",
                r.out().contains("Every site that uses it names its own certificate as well: ready.") && r.out().contains("RET 0")
                && r.out().contains("PAIRS u_a a.example") && !r.out().contains("TMP LEFT"));
        check("  the new jar run with its own temporary folder, the flag, the panel's folder and the file (" + asked + ")",
                asked.equals(List.of("-Djava.io.tmpdir=" + w1.resolve("sites-before-tmp"), "-jar", "/x/new.jar", SitesBeforeUpdate.FLAG,
                        "/home/panel-of-test", w1.resolve("sites-before.txt").toString(), "its folder there")));
        check("  the pairs' file root's alone", "rw-------".equals(PosixFilePermissions.toString(Files.getPosixFilePermissions(w1.resolve("sites-before.txt")))));
        Path w2 = Files.createDirectories(d.resolve("after"));
        r = run(true, "AFTER_ARGS=' --own-cert-after prog --own-cert-after tool.v2'\n" + body.apply("ready"), w2.toString());
        asked = Files.exists(w2.resolve("args")) ? Files.readAllLines(w2.resolve("args")) : List.of("(the stand-in java never ran)");
        check("  the folders named with --own-cert-after given to the jar after its file, each a word of its own (" + asked + ")",
                r.out().contains("RET 0") && asked.equals(List.of("-Djava.io.tmpdir=" + w2.resolve("sites-before-tmp"), "-jar", "/x/new.jar",
                        SitesBeforeUpdate.FLAG, "/home/panel-of-test", w2.resolve("sites-before.txt").toString(), SitesBeforeUpdate.AFTER, "prog",
                        SitesBeforeUpdate.AFTER, "tool.v2", "its folder there")));
        r = run(true, body.apply("not"), Files.createDirectories(d.resolve("not")).toString());
        check("a site not ready: its list shown, stopped before anything changes (" + r.out().strip().replace("\n", " | ") + ")",
                r.out().contains("a.example: NOT READY") && r.out().contains("FAIL: what is NOT READY above would stop reaching MySQL after the update")
                && r.out().contains("Nothing has changed") && !r.out().contains("RET "));
        r = run(true, body.apply("broken"), Files.createDirectories(d.resolve("broken")).toString());
        check("the check not finished: stopped, with its exit and where its words are (" + r.out().strip().replace("\n", " | ") + ")",
                r.out().contains("FAIL: the new jar's check of the sites did not finish (exit 1,") && !r.out().contains("RET "));
        r = run(true, fns + "rc_setting() { echo; }\nPATH=/nonexistent\nWORK=$1; sites_before; echo \"RET $?\"\n",
                Files.createDirectories(d.resolve("nojava")).toString());
        check("no java: stopped (" + r.out().strip() + ")", r.out().contains("FAIL: no java"));

        // --own-cert-after at the command line: the jar's flag, names only, for check and upgrade from the panel of before.
        check("--own-cert-after is SitesBeforeUpdate's flag", text.contains("--own-cert-after) ") && SitesBeforeUpdate.AFTER.equals("--own-cert-after"));
        String words = text.substring(text.indexOf("WANTED=; OWN_JAR="), text.indexOf("# The panel of before, still under its old names"));
        String parse = "usage() { echo USAGE; exit 64; }\nCOMMAND=$1; shift\n" + words + "echo \"ARGS[$AFTER_ARGS] NAMES[$AFTER_NAMES]\"\n";
        r = run(false, parse, "upgrade", "--source", "/x", "--own-cert-after", "prog", "--own-cert-after", "tool.v2_x-1", "--version", "1.0.1");
        check("  two folders named: kept in order for the jar and for what is said (" + r.out().strip() + ")",
                r.out().contains("ARGS[ --own-cert-after prog --own-cert-after tool.v2_x-1] NAMES[prog, tool.v2_x-1]"));
        r = run(false, parse, "check", "--source", "/x", "--own-cert-after", "x".repeat(128));
        check("  128 characters taken, check too", r.out().contains("NAMES[" + "x".repeat(128) + "]"));
        boolean refused = true;
        for (String[] w : new String[][]{{"rollback", "--own-cert-after", "x"}, {"check", "--own-cert-after", "-x"}, {"check", "--own-cert-after", "x$y"},
                {"check", "--own-cert-after", "x;y"}, {"upgrade", "--own-cert-after", "x\ny"}, {"check", "--own-cert-after", "x".repeat(129)}}) {
            Result q = run(false, parse, w);
            if (q.code() != 64 || !q.out().contains("USAGE")) {
                refused = false;
                System.out.println("    taken: " + String.join(" ", w).replace("\n", "\\n"));
            }
        }
        check("  a name with a dash first, a dollar, a semicolon, a new line, 129 characters, with rollback: the usage", refused);
        String refuse = text.substring(text.indexOf("# The panel of before, still under its old names"), text.indexOf("\nSTAMP=$(date"));
        r = run(false, "detect_old_names() { :; }\nOLD_NAMES=no; AFTER_NAMES=prog\n" + refuse + "\necho GOES ON\n");
        check("  no panel of before: stopped, nothing done (" + r.out().strip() + ")", r.code() == 1
                && r.out().contains("STOPPED (checks): --own-cert-after and --account-after are only for the update from FreeBSD Web Panel")
                && !r.out().contains("GOES ON"));
        r = run(false, "detect_old_names() { :; }\nOLD_NAMES=no; ACCOUNT_NAMES=u_a\n" + refuse + "\necho GOES ON\n");
        check("  the same for an account named", r.code() == 1 && !r.out().contains("GOES ON"));
        // --account-after: the jar's flag, an account's name only.
        check("--account-after is SitesBeforeUpdate's flag", text.contains("--account-after) ") && SitesBeforeUpdate.ACCOUNT_AFTER.equals("--account-after"));
        String parseAccounts = parse.replace("NAMES[$AFTER_NAMES]", "NAMES[$AFTER_NAMES] ACCOUNTS[$ACCOUNT_NAMES]");
        r = run(false, parseAccounts, "upgrade", "--source", "/x", "--account-after", "u_a", "--own-cert-after", "prog", "--account-after", "_b.c-1");
        check("  two accounts and a folder: in order for the jar, each in its own list (" + r.out().strip() + ")", r.out().contains(
                "ARGS[ --account-after u_a --own-cert-after prog --account-after _b.c-1] NAMES[prog] ACCOUNTS[u_a, _b.c-1]"));
        boolean refusedAccounts = run(false, parseAccounts, "check", "--source", "/x", "--account-after", "x".repeat(32)).out().contains("ACCOUNTS[");
        for (String w : List.of("", "-x", ".x", "a b", "a/b", "x$y", "x;y", "x\ny", "x*", "x".repeat(33))) {
            Result q = run(false, parseAccounts, "check", "--source", "/x", "--account-after", w);
            if (q.code() != 64) { refusedAccounts = false; System.out.println("    taken: " + w.replace("\n", "\\n")); }
        }
        check("  32 characters taken; none, a dash or a dot first, a space, a slash, a dollar, a semicolon, a new line, a star, 33: the usage", refusedAccounts);
        r = run(false, "detect_old_names() { OLD_NAMES=yes; }\nOLD_NAMES=no; AFTER_NAMES=prog\n" + refuse + "\necho GOES ON\n");
        Result none = run(false, "detect_old_names() { :; }\nOLD_NAMES=no; AFTER_NAMES=\n" + refuse + "\necho GOES ON\n");
        check("  the panel of before, or no folder named: on", r.out().contains("GOES ON") && none.out().contains("GOES ON"));
        String doneBlock = text.substring(text.indexOf("\nAFTER_SAID=\n"));
        check("  said again when the update is done, on the screen and in its summary, with the SSL page and the README",
                doneBlock.indexOf("[ -z \"$AFTER_SAID\" ] || say \"$AFTER_SAID\"") > 0
                && doneBlock.indexOf("say \"DONE: $TARGET runs.") < doneBlock.lastIndexOf("[ -z \"$AFTER_SAID\" ] || say \"$AFTER_SAID\"")
                && doneBlock.contains(">> \"$WORK/summary.txt\"") && doneBlock.contains("from the SSL page (tools/upgrade/README.md"));
        // MySQL's one restart at the first start (MysqlListen), said by check and upgrade before anything changes: 11 s on
        // the rehearsal's copy of a real server, 20/12/2026.
        int said0 = text.indexOf("\nMYSQL_RESTART_SAID=") + 1;
        int said1 = said0;
        while (text.charAt(text.indexOf('\n', said1) - 1) == '\\') said1 = text.indexOf('\n', said1) + 1;
        r = run(false, text.substring(said0, text.indexOf('\n', said1) + 1) + "echo \"$MYSQL_RESTART_SAID\"\n");
        String restartSaid = r.out().strip();
        String checkPart = text.substring(text.indexOf("if [ \"$COMMAND\" = check ]"), text.indexOf("if [ \"$COMMAND\" = install ]"));
        String upgradePart = text.substring(text.indexOf("# Still before anything changes: the sites of the panel of before"),
                text.indexOf("STEP=snapshot"));
        check("MySQL's restart at the first start said by check and upgrade, after the sites' check, only from the panel of"
                + " before (" + restartSaid + ")", restartSaid.startsWith("At its first start the panel restarts MySQL once")
                && restartSaid.contains("the sites and every other MySQL client cannot reach their databases")
                && restartSaid.contains("tools/upgrade/README.md, \"From FreeBSD Web Panel\"")
                && checkPart.indexOf("say \"$MYSQL_RESTART_SAID\"") > checkPart.indexOf("        sites_before\n")
                && checkPart.indexOf("        sites_before\n") > checkPart.indexOf("if [ \"$OLD_NAMES\" = yes ]; then")
                && upgradePart.contains("if [ \"$OLD_NAMES\" = yes ]; then\n    sites_before\n    say \"$MYSQL_RESTART_SAID\"\nfi\n")
                && text.split("say \"\\$MYSQL_RESTART_SAID\"", -1).length - 1 == 2);

        // The file for the first start, in the data folder of before.
        Path w = Files.createDirectories(d.resolve("handoff")), data = Files.createDirectories(d.resolve("data"));
        Path other = d.resolve("someone-else.txt");
        Files.writeString(other, "someone else's\n");
        Path into = data.resolve(SitesBeforeUpdate.HANDOFF);
        String hand = fns + "WORK=$1\n";
        Files.writeString(w.resolve("sites-before.txt"), "u_a a.example\n");
        Files.writeString(into, "left by an earlier try\n");
        r = run(true, hand + "sites_handoff \"$2\"; echo \"RET $?\"\n", w.toString(), data.toString());
        PosixFileAttributes a = Files.readAttributes(into, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        check("the pairs put in its place, root's, rw-------, the earlier try's gone (" + r.out().strip() + ")", r.out().contains("RET 0")
                && Files.readString(into).equals("u_a a.example\n") && "root".equals(a.owner().getName())
                && "rw-------".equals(PosixFilePermissions.toString(a.permissions())));
        Files.delete(into);
        Files.createSymbolicLink(into, other);
        r = run(true, hand + "sites_handoff \"$2\"; echo \"RET $?\"\n", w.toString(), data.toString());
        check("  a link in its place: replaced, never followed", r.out().contains("RET 0") && Files.isRegularFile(into, LinkOption.NOFOLLOW_LINKS)
                && Files.readString(other).equals("someone else's\n"));
        Files.writeString(w.resolve("sites-before.txt"), "");
        r = run(true, hand + "sites_handoff \"$2\"; echo \"RET $?\"\n", w.toString(), data.toString());
        check("no site names the shared certificate: nothing for the first start, the earlier one gone", r.out().contains("RET 0")
                && !Files.exists(into, LinkOption.NOFOLLOW_LINKS));

        // Where they run.
        String upgrade = text.substring(text.indexOf("# upgrade: 1. the checks"));
        int made = upgrade.indexOf("mkdir -m 700 \"$WORK\""), checked = upgrade.indexOf("if [ \"$OLD_NAMES\" = yes ]; then\n    sites_before\n"),
                stop = upgrade.indexOf("stop_panel || fail"), be = upgrade.indexOf("bectl create \"$BE\""),
                copy = upgrade.indexOf("tar -cpf \"$WORK/panel-data.tar\""), handed = upgrade.indexOf("sites_handoff \"$OLD_DATA\""),
                swap = upgrade.indexOf("mv -f \"$JAR.new\" \"$JAR\"");
        check("upgrade: the sites checked in its folder before the panel stops or a boot environment is made", made > 0 && checked > made
                && checked < stop && checked < be);
        check("  the pairs left for the first start after the copy, before the new jar takes the old one's place",
                handed > copy && handed < swap);
        String checkBlock = text.substring(text.indexOf("if [ \"$COMMAND\" = check ]; then"));
        checkBlock = checkBlock.substring(0, checkBlock.indexOf("\nfi\n"));
        check("check: the sites of the panel of before checked too, after the release's jar, in a folder removed at the end",
                checkBlock.indexOf("sites_before") > checkBlock.indexOf("take_jar") && checkBlock.contains("[ \"$OLD_NAMES\" = yes ]")
                && checkBlock.contains("CHECK_TMP=$(mktemp -d /var/tmp/daemoxcp-web-check.XXXXXX)")
                && checkBlock.contains("say \"to install it: daemoxcp-web-update upgrade --source $SOURCE${WANTED:+ --version $WANTED}$AFTER_ARGS\"")
                && fn("cleanup").contains("[ -n \"$CHECK_TMP\" ] && rm -rf \"$CHECK_TMP\""));
    }

    // ---------------------------------------------------------------------------------------------------------------

    public static void main(String[] args) throws Exception {
        text = program();
        base = freebsd() ? Files.createTempDirectory(Path.of("/var/tmp"), "panel-update-script-test.")
                : Files.createTempDirectory("panel-update-script-test.");
        try {
            script = base.resolve("daemoxcp-web-update");
            Files.writeString(script, text, StandardCharsets.UTF_8);
            state = base.resolve("state");
            lock = base.resolve("update.lock");
            release = base.resolve("release");
            textRules();
            sharedNames();
            serverStarting();
            whose();
            segments();
            threeLogs();
            olderPanelStart();
            panelOfBefore();
            sitesBefore();
            waysBackKeepMysql();
            takeFiles();
            jailsCompared();
            answers();
        sitesAskedAgain();
            servicesLikeRc();
            versionsInOrder();
            checkLog();
            statusAndWords();
            boolean root = "root".equals(System.getProperty("user.name"));
            if (!freebsd() || !root || !Files.exists(RC)) {
                System.out.println("SKIP the program on a server: run as root on FreeBSD where the panel runs as a"
                        + " service (the VM)");
            } else if (!out("service", "daemoxcp_web", "status").contains("is running")) {
                System.out.println("SKIP the program on a server: the panel is not running");
            } else {
                testKey = base.resolve("test-key.pem");
                testPub = base.resolve("test-key-public.pem");
                out("/usr/bin/openssl", "genpkey", "-algorithm", "ed25519", "-out", testKey.toString());
                out("/usr/bin/openssl", "pkey", "-in", testKey.toString(), "-pubout", "-out", testPub.toString());
                Panel before = panel();
                System.out.println("The running panel: " + before.status().replace('\n', ' ') + " (this jar says "
                        + PanelInfo.build().version() + ")");
                refusals(before);
                signalDuringSnapshot();
                oneAtATime();
                fullBackAndJails(before);
                mysqlCopy();
                check("at the end the panel is as it was: same process, same jar, no boot environment, no update " +
                        "folder",
                        same(before, panel()));
            }
        } finally {
            sh(List.of("rm", "-rf", base.toString()), Map.of());
        }
        System.out.println(failed == 0 ? "\nALL PASSED" : "\nFAILED: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }
}
