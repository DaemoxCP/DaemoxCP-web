package org.daemoxcp.web.system;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The access guard: that the lines the panel writes are the lines the fail2ban filter
 * looks for.
 *
 * What has to be tested here, and that compiling would not tell:
 *  - AuthLog and the filter are TWO PARTS of the same thing (r26): the panel writes the name
 *    of the event, the filter looks for it. Changing it on one side only does not break the
 *    compilation, does not break anything visibly: simply nobody gets blocked any more, and a
 *    guard that does not block looks just like a system with no attacks. Here the real line
 *    is put in front of the real regex, both taken from the code;
 *  - a SUCCESSFUL login must not count as a failure, otherwise five legitimate logins are
 *    enough to lock the administrator out;
 *  - one line per event: a value with a newline inside would break the count;
 *  - the anchor in pf.conf is recognized in the forms pf accepts and NOT in a comment, because
 *    mistaking a comment for a rule means writing "protected" on a machine that
 *    is not.
 *
 * It can be run from anywhere:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.Fail2banTest
 */
public class Fail2banTest {

    /** The jail as versions up to 1.0.6 wrote it: the servers already started have this one. */
    static final String JAIL_OF_1_0_6 = """
            # Written by DaemoxCP Web the first time. The values can be changed freely:
            # as long as the section exists, the panel does not touch it again.
            [daemoxcp-web-auth]
            enabled  = true
            filter   = daemoxcp-web-auth
            logpath  = /var/log/daemoxcp-web/auth.log
            maxretry = 5
            findtime = 600
            bantime  = 3600
            backend  = polling
            # Never blocked, whatever it does: the machine itself.
            ignoreip = 127.0.0.1/8 ::1
            # actiontype=<allports>: ALL the ports are blocked, not only the panel's.
            # Whoever was caught guessing the administration credentials has nothing
            # to do on the other ports either. The price is that an hour of blocking
            # takes SSH away too, from anyone: to limit it to the panel's port only,
            # change this line to
            #   action = pf[name=daemoxcp-web-auth, port="2096"]
            # The second action hands the same addresses to the panel itself: when its name goes
            # through Cloudflare's proxy, pf only sees Cloudflare's addresses (/var/db/daemoxcp-web/banned-addresses).
            action   = pf[name=daemoxcp-web-auth, actiontype=<allports>]
                       daemoxcp-web-panel
            """;

    static int failed = 0;
    static final PrintStream OUT = System.out;

    static void check(String what, boolean ok) {
        OUT.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("f2b");
        AuthLog.file = dir.resolve("auth.log");
        AuthLog.retry();

        OUT.println("\n== The lines the panel writes ==");
        AuthLog.failure("passkey", "203.0.113.9");
        AuthLog.success("email", "198.51.100.4", "boss");
        AuthLog.codeRequestRefused("203.0.113.10");
        AuthLog.csrfFailure("203.0.113.11");
        AuthLog.failure("email", "bad\nvalue 1.2.3.4");
        List<String> lines = Files.readAllLines(AuthLog.file);
        check("one line per event, five events" + (lines.size() == 5 ? "" : ": " + lines.size()),
                lines.size() == 5);
        check("the date is there and is in UTC, with the Z", lines.get(0).matches(
                "^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z \\[LOGIN_FAILURE\\] ip=203\\.0\\.113\\.9 method=passkey$"));
        check("a value with a newline inside does not break the line",
                lines.get(4).contains("ip=bad_value_1.2.3.4") && lines.get(4).split("\n").length == 1);
        check("the file is readable only by root and its group",
                permissionsOf(AuthLog.file).equals("rw-r-----") || permissionsOf(AuthLog.file).isEmpty());
        // The panel's own lines: SETUP makes the file exist before fail2ban's jail starts, PANEL_START at every start.
        // From stage 1b to 5 a filter of the sign-in's four events dropped them (found on 27/11/2026).
        AuthLog.write("SETUP", "0.0.0.0", "fail2ban=install");
        AuthLog.write("PANEL_START", "0.0.0.0", "");
        List<String> all = Files.readAllLines(AuthLog.file);
        check("the panel's own lines written too: SETUP and PANEL_START (" + all.size() + " lines)", all.size() == 7
                && all.get(5).contains("[SETUP] ip=0.0.0.0 fail2ban=install") && all.get(6).contains("[PANEL_START] ip=0.0.0.0"));
        Path fresh = dir.resolve("fresh.log");
        Path savedFile = AuthLog.file;
        AuthLog.file = fresh;
        AuthLog.write("SETUP", "0.0.0.0", "fail2ban=install");
        check("  on a server where the file is not there yet, SETUP creates it", Files.isRegularFile(fresh));
        AuthLog.file = savedFile;

        OUT.println("\n== The fail2ban filter against those lines ==");
        // The regex and the line come from the real code, not from a copy written here: that is
        // the point of the test. Of fail2ban's dialect, the two things that are not regex are
        // translated: <HOST>, which is the address to capture, and %% which becomes %.
        Pattern fail = regexOf(Fail2ban.filterText(), "failregex");
        check("a passkey failure counts", found(fail, lines.get(0), "203.0.113.9"));
        check("the code requested too many times counts", found(fail, lines.get(2), "203.0.113.10"));
        check("a wrong login page token counts", found(fail, lines.get(3), "203.0.113.11"));
        check("a SUCCESSFUL login does not count", !fail.matcher(withoutDate(lines.get(1))).find()
                && !fail.matcher(lines.get(1)).find());
        check("a line from another program does not count",
                !fail.matcher("Oct 17 16:40:25 host sshd[1]: Failed password for root from 203.0.113.9").find());
        // With the date removed or left in: fail2ban does one or the other depending on whether
        // the datepattern matches, and the filter must hold up in both forms.
        check("it also holds with the date removed from the line", found(fail, withoutDate(lines.get(0)), "203.0.113.9"));

        OUT.println("\n== Every AuthLog event is named in the filter ==");
        // Not a list written here, which would age silently: the events are asked
        // of AuthLog. That way adding one without putting it in the filter makes this test fail
        // instead of producing lines that nobody counts.
        String text = Fail2ban.filterText();
        int events = 0;
        for (java.lang.reflect.Field f : AuthLog.class.getDeclaredFields()) {
            if (!java.lang.reflect.Modifier.isPublic(f.getModifiers())
                    || !java.lang.reflect.Modifier.isStatic(f.getModifiers())
                    || f.getType() != String.class || !f.getName().equals(f.getName().toUpperCase())
                    || f.getName().equals("FILE")) continue;
            String event = (String) f.get(null);
            events++;
            check(event + " is named in the filter", text.contains(event));
        }
        check("the events found are all four" + (events == 4 ? "" : ": " + events), events == 4);
        check("the filter reads the file AuthLog really writes", text.contains(AuthLog.FILE));
        check("the jail of the versions before: only the line about who changes it is written again", Fail2ban.withTrueComment(JAIL_OF_1_0_6)
                .equals(JAIL_OF_1_0_6.replace(Fail2ban.SAID_UNTOUCHED, Fail2ban.WHO_CHANGES)) && JAIL_OF_1_0_6.contains(Fail2ban.SAID_UNTOUCHED)
                && Fail2ban.withTrueComment(Fail2ban.jailText()).equals(Fail2ban.jailText()));
        check("the jail reads the same file", Fail2ban.jailText().contains("logpath  = " + AuthLog.FILE));
        check("the jail and the filter have the same name",
                Fail2ban.jailText().contains("[" + Fail2ban.JAIL + "]")
                && Fail2ban.jailText().contains("filter   = " + Fail2ban.JAIL));

        OUT.println("\n== The date pattern takes the WHOLE moment ==");
        // The fault this test exists to catch: a datepattern that stops one
        // character before the Z. fail2ban then recognizes no date, writes
        // "Match without a timestamp" for every line and uses the time it read it instead of
        // the one written. It keeps blocking, so by eye it seems to work.
        Pattern datePattern = datePatternOf(Fail2ban.filterText());
        String moment = lines.get(0).split(" ")[0];
        Matcher md = datePattern.matcher(lines.get(0));
        check("the pattern takes the moment from the start", md.lookingAt());
        check("and takes ALL of it, Z included (\"" + moment + "\")",
                md.lookingAt() && md.end() == moment.length());

        OUT.println("\n== The anchor in pf.conf ==");
        check("anchor \"f2b/*\" is recognized", Fail2ban.hasAnchor("scrub in all\nanchor \"f2b/*\"\n"));
        check("also without quotes", Fail2ban.hasAnchor("anchor f2b/*\n"));
        check("the word f2b alone is not it: each jail has its own rules inside", !Fail2ban.hasAnchor("anchor \"f2b\"\n"));
        check("a COMMENT is not a rule", !Fail2ban.hasAnchor("# anchor \"f2b/*\" to be added\n"));
        check("someone else's anchor is not ours", !Fail2ban.hasAnchor("anchor \"sshguard/*\"\n"));
        check("an empty pf.conf does not have it", !Fail2ban.hasAnchor(""));

        OUT.println("\n== Who is blocked, from the output of fail2ban-client ==");
        String state = "Status for the jail: daemoxcp-web-auth\n|- Filter\n|  |- Currently failed:\t0\n"
                     + "`- Actions\n   |- Currently banned:\t2\n   `- Banned IP list:\t203.0.113.9 198.51.100.4\n";
        check("reads the two addresses", Fail2ban.ipList(state).equals(List.of("203.0.113.9", "198.51.100.4")));
        check("nobody blocked: empty list",
                Fail2ban.ipList("   `- Banned IP list:\t\n").isEmpty());
        check("an output that is not there: empty list, not an error", Fail2ban.ipList("").isEmpty());

        OUT.println("\n== What is not read is never \"nothing\" (DaemoxCP Mail's pull request 354) ==");
        notRead(dir);

        OUT.println("\n== No test writes to the real access log ==");
        noTestWritesInVarLog();

        OUT.println(failed == 0 ? "\nALL GREEN" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    /**
     * A jail.local, a pf.conf or the banned list that could not be read, and fail2ban's client that did not answer: until
     * 18/12/2026 each was "", and the panel wrote jail.local again with its jail alone, pf.conf with the anchor alone
     * (pf with no rule), and emptied the banned list.
     */
    static void notRead(Path dir) throws IOException {
        byte[] latin1 = "# Jails of the administrator: d\u00e9j\u00e0 vu\n[sshd]\nenabled = true\n".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        Path admin = Files.write(dir.resolve("jail.local"), latin1), folder = Files.createDirectories(dir.resolve("not-a-file"));
        check("a file that cannot be read: null, never \"\"", Fail2ban.read(folder) == null);
        check("  one with letters of ISO 8859-1: read, and the same bytes when it is written", Fail2ban.read(admin) != null
                && java.util.Arrays.equals(org.daemoxcp.web.util.FileText.bytes(Fail2ban.read(admin)), latin1));
        check("  one that is not there: null too; one in UTF-8: its text", Fail2ban.read(dir.resolve("none")) == null
                && "x\n".equals(Fail2ban.read(Files.writeString(dir.resolve("utf8"), "x\n"))));
        check("jail.local not read: left as it is (null), never written with the panel's jail alone", Fail2ban.withPanelJail(null) == null);
        String withJail = Fail2ban.withPanelJail("[sshd]\nenabled = true\n");
        check("  read without the panel's jail: the administrator's jails kept, the panel's after them",
                withJail != null && withJail.equals("[sshd]\nenabled = true\n\n" + Fail2ban.jailText()));
        check("  with the panel's jail already: left as it is", Fail2ban.withPanelJail(withJail) == null);

        Path keepPf = Fail2ban.pfConf;
        try {
            Fail2ban.pfConf = Files.createDirectories(dir.resolve("pf.conf"));
            org.json.JSONObject step = Fail2ban.pf();
            check("pf.conf not read: the anchor not added, said (" + step.optString("detail") + "), and nothing written in its place",
                    !step.optBoolean("ok", true) && Files.isDirectory(Fail2ban.pfConf));
        } finally {
            Fail2ban.pfConf = keepPf;
        }

        check("fail2ban's client that failed (no socket yet): not read (null), never nobody",
                Fail2ban.bannedNow(new PackagePlan.Result("ERROR   Failed to access socket path: /var/run/fail2ban/fail2ban.sock. Is fail2ban running?", 255)) == null);
        check("  an answer that is not the jail's list, exit 0: null", Fail2ban.bannedNow(new PackagePlan.Result("Sorry but the jail does not exist", 0)) == null);
        check("  its list: the addresses; nobody banned: an empty list",
                Fail2ban.bannedNow(new PackagePlan.Result("`- Banned IP list:\t203.0.113.9 198.51.100.4\n", 0)).equals(List.of("203.0.113.9", "198.51.100.4"))
                        && Fail2ban.bannedNow(new PackagePlan.Result("`- Banned IP list:\t\n", 0)).isEmpty());

        Path keepFile = BannedAddresses.file;
        try {
            BannedAddresses.file = Files.write(dir.resolve("banned"), new byte[] { '2', '0', '3', '.', '0', '.', '1', '1', '3', '.', '5', '\n', '#', (byte) 0xe9, '\n' });
            check("the panel's banned list with a letter that is not UTF-8: its addresses all the same", BannedAddresses.fileText().startsWith("203.0.113.5\n"));
            BannedAddresses.file = dir.resolve("no-list");
            check("  no list at all: \"\" (nobody banned)", "".equals(BannedAddresses.fileText()));
        } finally {
            BannedAddresses.file = keepFile;
        }
    }

    /** The value of failregex in the filter, translated from fail2ban's dialect to a Java regex. */
    static Pattern regexOf(String hasFilter, String name) {
        for (String line : hasFilter.split("\n")) {
            if (!line.startsWith(name)) continue;
            String v = line.substring(line.indexOf('=') + 1).trim();
            // <HOST> in fail2ban means "the address, and it is the one to block": here it is enough
            // that it captures an IP. %% is ConfigParser's escape, not the regex's.
            return Pattern.compile(v.replace("<HOST>", "([0-9a-fA-F.:]+)").replace("%%", "%"));
        }
        throw new IllegalStateException(name + " is not in the filter");
    }

    /**
     * Every test that calls the real handlers must move the access log.
     *
     * <p>The handlers write a line to it, and the file is the one fail2ban watches: a test
     * run on a real machine dirties the log with traffic that never existed and gets the
     * tests' address blocked. The static of FakeExchange covers whoever goes through there, but
     * it does not cover whoever touches the handlers by another route — and it really happened:
     * LoginSecurityTest triggers the limits of LoginCodes and wrote seven lines to
     * /var/log/daemoxcp-web-auth.log with the fix already made and believed complete. This
     * check is that oversight written down once and for all.
     */
    static void noTestWritesInVarLog() throws IOException {
        Path tests = Path.of("tests");
        if (!Files.isDirectory(tests)) {
            OUT.println("  NOT CHECKED  (run from the project folder for this check)");
            failed++;
            return;
        }
        List<String> found = new ArrayList<>();
        try (java.util.stream.Stream<Path> files = Files.walk(tests)) {
            for (Path f : files.filter(x -> x.toString().endsWith(".java")).toList()) {
                // Without the comments: the first version of this check looked at the whole
                // text, and the comment that EXPLAINS why the call is needed ("does not go through
                // FakeExchange...") was enough to make it pass. A comment is not a
                // call, exactly as a comment in pf.conf is not a rule.
                String text = withoutComments(Files.readString(f));
                if (!text.contains("static void main")) continue;
                boolean touches = text.contains("AuthHandlers") || text.contains("LoginCodes.")
                        || text.contains("PasskeyService.") || text.contains("Routes.all()");
                boolean move = text.contains("FakeExchange") || text.contains("useTemporaryAuthLog(");
                if (touches && !move) found.add(f.getFileName().toString());
            }
        }
        check("no test calls the handlers leaving the log in /var/log"
                + (found.isEmpty() ? "" : ": " + found), found.isEmpty());
    }

    /** The code without comments: what the program does, not what it says. */
    static String withoutComments(String java) {
        return java.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("(?m)//.*$", " ");
    }

    /** The datepattern of the filter, translated into a Java regex. */
    static Pattern datePatternOf(String hasFilter) {
        for (String line : hasFilter.split("\n")) {
            if (!line.startsWith("datepattern")) continue;
            String v = line.substring(line.indexOf('=') + 1).trim().replace("%%", "%");
            return Pattern.compile(v
                    .replace("%Y", "\\d{4}")
                    .replace("%m", "\\d{2}").replace("%d", "\\d{2}")
                    .replace("%H", "\\d{2}").replace("%M", "\\d{2}").replace("%S", "\\d{2}")
                    .replace("%z", "(?:Z|[+-]\\d{2}:?\\d{2})"));
        }
        throw new IllegalStateException("datepattern is not in the filter");
    }

    /** The regex matches the line, and the address it extracts is the right one. */
    static boolean found(Pattern p, String line, String ip) {
        Matcher m = p.matcher(line);
        return m.find() && ip.equals(m.group(1));
    }

    /** The line as fail2ban sees it when the datepattern matches: without the date in front. */
    static String withoutDate(String line) {
        return line.replaceFirst("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}", "");
    }

    static String permissionsOf(Path p) {
        try {
            return java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(p));
        } catch (Exception e) {
            return "";
        }
    }
}
