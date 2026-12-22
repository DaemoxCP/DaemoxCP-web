package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * The lines of a crontab read the way FreeBSD's cron reads them (Cron).
 *
 * The cases come from the cron source (usr.sbin/cron/lib/entry.c, env.c; cron/do_command.c):
 * fields, names, steps, @ words, the -n and -q options, the % in the command, the variables
 * (even those that cron does NOT recognize, like MAILTO= without a value), the day of the
 * month "or" the day of the week. Then the sentences in Italian and the next runs, also at
 * the clock change (FreeBSD turns on cron -s by default: a time that disappears runs at the
 * change, one that repeats runs once).
 *
 * The test speaks English: the texts of the server are compared in English, read by key from
 * the language files. The section on the Italian sentences builds them from it.json, by key.
 */
public class CronTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK   " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final ZoneId ROME = ZoneId.of("Europe/Rome");
    /** Friday 2 October 2026, 10:00:20 in Rome. */
    static final ZonedDateTime NOW = ZonedDateTime.of(2026, 10, 2, 10, 0, 20, 0, ROME);

    static Cron.Job l(String line) { return Cron.parse(line, false); }

    static String explain(String line) {
        Cron.Job x = l(line);
        return x.valid() ? Cron.explain(x.p) : "INVALID: " + x.errors;
    }

    static List<String> nextRuns(String line, ZonedDateTime from, int n) {
        return Cron.nextRuns(l(line).p, from, n).stream().map(z -> z.toOffsetDateTime().toString()).toList();
    }

    // ---------- the expected sentences, from the language files (in the current language) ----------

    /** A text with one value. */
    static String t(String key, String name, Object value) { return I18n.tr(key, Map.of(name, value)); }

    /** "a, b and c", with the "and" of the language files, as Cron writes its lists. */
    static String list(String... items) {
        if (items.length == 1) return items[0];
        return String.join(", ", Arrays.asList(items).subList(0, items.length - 1)) + I18n.tr("server.cron.and") + items[items.length - 1];
    }

    /** The end of a sentence, as Cron.explain() writes it: capital first letter, full stop. */
    static String sentence(String text) { return Character.toUpperCase(text.charAt(0)) + text.substring(1) + "."; }

    static String field(String key) { return I18n.tr("server.cron.field." + key); }

    static String at(String... times) { return t("server.cron.at", "list", list(times)); }

    /** Days of the week by number (0 Sunday), in the order given. */
    static String onDays(int... days) {
        return t("server.cron.onDays", "list", list(Arrays.stream(days).mapToObj(d -> I18n.tr("server.cron.onDay." + d)).toArray(String[]::new)));
    }

    static String dayOfMonth(String... days) { return I18n.trn("server.cron.dayOfMonth", days.length, Map.of("list", list(days))); }

    static String inMonths(int... months) {
        return t("server.cron.inMonths", "list", list(Arrays.stream(months).mapToObj(m -> I18n.tr("server.cron.month." + m)).toArray(String[]::new)));
    }

    public static void main(String[] a) {
        I18n.setProcessLanguage("en");
        fields();
        words();
        optionsAndCommand();
        variables();
        file();
        sentences();
        sentencesInEnglish();
        when();
        System.out.println("\n" + (failed == 0 ? "ALL GREEN" : failed + " CHECKS FAILED"));
        if (failed > 0) System.exit(1);
    }

    static void fields() {
        System.out.println("\n== Fields: numbers, names, lists, ranges, steps ==");
        Cron.Job x = l("*/15 * * * * /usr/bin/true");
        check("*/15: minutes 0, 15, 30, 45", x.valid() && x.p.minutes[0] && x.p.minutes[15] && x.p.minutes[45] && !x.p.minutes[5]);
        x = l("10/15 * * * * c");
        check("10/15 means from 10 to the end in steps of 15: 10, 25, 40, 55", x.p.minutes[10] && x.p.minutes[25] && x.p.minutes[55] && !x.p.minutes[0]);
        x = l("0 0 * jan,JUL mon-fri c");
        check("month and day names, upper case or not", x.valid() && x.p.months[1] && x.p.months[7] && !x.p.months[2]
                && x.p.weekdays[1] && x.p.weekdays[5] && !x.p.weekdays[6]);
        x = l("0 0 * * 7 c");
        check("7 is Sunday, like 0", x.p.weekdays[0] && x.p.weekdays[7]);
        check("\"sun\" is 0 (and so 7 as well)", l("0 0 * * sun c").p.weekdays[7]);
        String minutes = field("minutes");
        // The field the error names, or the whole error where the field alone would not say enough.
        String[][] invalid = {
                { "60 * * * * c", minutes }, { "* 24 * * * c", field("hours") }, { "* * 0 * * c", field("dayOfMonth") },
                { "* * * 13 * c", field("month") }, { "* * * * 8 c", field("dayOfWeek") },
                { "*/0 * * * * c", t("server.cron.err.zeroStep", "field", minutes) },
                { "a * * * * c", minutes }, { "* * * * c", field("dayOfWeek") },
                { "1,,2 * * * * c", I18n.tr("server.cron.err.noNumberBefore", Map.of("field", minutes, "char", ",")) },
                { "5- * * * * c", I18n.tr("server.cron.err.noNumberBefore", Map.of("field", minutes, "char", " ")) },
                { "-5 * * * * c", I18n.tr("server.cron.err.noNumberBefore", Map.of("field", minutes, "char", "-")) },
                { "0 0 * * monday c", I18n.tr("server.cron.err.notNumberOrName", Map.of("field", field("dayOfWeek"), "value", "monday")) },
                { "1-5/x * * * * c", I18n.tr("server.cron.err.notNumber", Map.of("field", minutes, "value", "x")) } };
        for (String[] e : invalid) {
            Cron.Job y = l(e[0]);
            check("\"" + e[0] + "\" is not valid: " + y.errors, !y.valid() && String.join(" ", y.errors).contains(e[1]));
        }
        x = l("0 0 * * mon/2 c");
        check("mon/2: from Monday to the end in steps of 2, that is Mon, Wed, Fri, Sun (cron accepts it)", x.valid()
                && x.p.weekdays[1] && x.p.weekdays[3] && x.p.weekdays[5] && x.p.weekdays[7] && x.p.weekdays[0] && !x.p.weekdays[2]);
        x = l("5-1 * * * * c");
        String backwards = I18n.tr("server.cron.warn.backwards", Map.of("field", minutes, "range", "5-1"));
        check("5-1 cron accepts it but it never matches: warning", x.valid() && x.warnings.stream().anyMatch(s -> s.contains(backwards)));
        x = l("1;2,3 * * * * c");
        String ignored = I18n.tr("server.cron.warn.ignored", Map.of("field", minutes, "text", ";2,3"));
        check("\"1;2,3\": cron takes 1 and ignores \";2,3\" (warning)", x.valid() && x.p.minutes[1] && !x.p.minutes[3]
                && x.warnings.stream().anyMatch(s -> s.contains(ignored)));
    }

    static void words() {
        System.out.println("\n== The words with @ ==");
        Cron.Job x = l("@reboot /usr/local/bin/startup");
        check("@reboot: valid, at startup, no date", x.valid() && x.p.reboot() && Cron.nextRuns(x.p, NOW, 3).isEmpty());
        check("@daily = @midnight = 0 0 * * *", l("@daily c").p.hours[0] && l("@midnight c").p.minutes[0] && !l("@daily c").p.hours[1]);
        check("@weekly: Sunday at midnight", explain("@weekly c").equals(sentence(onDays(0) + " " + at("00:00"))));
        check("@monthly: the first of the month", explain("@monthly c").equals(
                sentence(dayOfMonth("1") + " " + I18n.tr("server.cron.everyMonth") + " " + at("00:00"))));
        check("@yearly and @annually: the first of January", explain("@yearly c").equals(sentence(dayOfMonth("1") + " " + inMonths(1) + " " + at("00:00")))
                && explain("@annually c").equals(explain("@yearly c")));
        check("@hourly", explain("@hourly c").equals(sentence(t("server.cron.everyHourAtMinute", "m", 0))));
        check("@every_minute", explain("@every_minute c").equals(sentence(I18n.tr("server.cron.everyMinute"))));
        check("@every_second", explain("@every_second c").equals(I18n.tr("server.cron.everySecond")));
        x = l("@300 c");
        check("@300: every 300 seconds from the end of the previous run", x.valid() && x.p.interval == 300
                && Cron.explain(x.p).startsWith(I18n.trn("server.cron.interval", 300, Map.of())));
        check("@0, @-5, @Daily, @weekly2: no", !l("@0 c").valid() && !l("@-5 c").valid() && !l("@Daily c").valid() && !l("@weekly2 c").valid());
    }

    static void optionsAndCommand() {
        System.out.println("\n== Options and command ==");
        Cron.Job x = l("* * * * * -n -q /usr/local/bin/backup.sh --all");
        check("-n and -q, and the command after them", x.valid() && x.onlyErrors && x.noLog && x.command.equals("/usr/local/bin/backup.sh --all"));
        check("-x: invalid option", !l("* * * * * -x c").valid());
        check("-n-q: a space is needed after the option", !l("* * * * * -n-q c").valid());
        check("-n repeated: no", !l("* * * * * -n -n c").valid());
        check("only -n without a command: no", !l("* * * * * -n ").valid());
        x = l("* * * * *");
        String empty = I18n.tr("server.cron.warn.emptyCommand");
        check("no command: cron accepts it, warning (among the command's ones)", x.valid() && x.commandWarnings.stream().anyMatch(s -> s.contains(empty))
                && x.warnings.isEmpty() && x.allWarnings().size() == 1);
        x = l("0 0 * * * tar czf /backup/site-$(date +%Y%m%d).tgz /www");
        String percent = I18n.tr("server.cron.warn.percent");
        check("date +%Y: warning about the unprotected %", x.commandWarnings.stream().anyMatch(s -> s.contains(percent)));
        check("with \\% no warning", l("0 0 * * * date +\\%Y").allWarnings().isEmpty());
        check("a # in the command is part of the command", l("* * * * * echo #hello").command.equals("echo #hello"));
        check("spaces and tabs between the fields", l("  0\t3  * *\t* \tcmd").valid() && l("  0\t3  * *\t* \tcmd").command.equals("cmd"));

        System.out.println("\n== The % in the command, like do_command.c ==");
        String[] d = Cron.splitCommand("echo a\\%b");
        check("\\% stays %, no input", d[0].equals("echo a%b") && d[1] == null);
        d = Cron.splitCommand("mail -s test root%line one%line two");
        check("the first % ends the command, the others are newlines: " + d[1].replace("\n", "|"),
                d[0].equals("mail -s test root") && d[1].equals("line one\nline two\n"));
        d = Cron.splitCommand("cat%a\\%b%");
        check("in the input \\% is %, and no double newline at the end", d[0].equals("cat") && d[1].equals("a%b\n"));
        d = Cron.splitCommand("x\\\\%y");
        check("\\\\ before % is a real backslash, and the % ends the command", d[0].equals("x\\") && d[1].equals("y\n"));
        d = Cron.splitCommand("echo \\n");
        check("\\n stays as it is", d[0].equals("echo \\n"));
    }

    static void variables() {
        System.out.println("\n== Variables, like load_env() ==");
        String[] v = Cron.parseVariable("MAILTO=admin@example.com");
        check("MAILTO=admin@example.com", v != null && v[0].equals("MAILTO") && v[1].equals("admin@example.com"));
        v = Cron.parseVariable("MAILTO=\"\"");
        check("MAILTO=\"\": empty value", v != null && v[1].isEmpty());
        check("MAILTO= without a value: for cron it is NOT a variable", Cron.parseVariable("MAILTO=") == null);
        v = Cron.parseVariable("PATH = /bin:/usr/bin   ");
        check("spaces around = and at the end: removed", v != null && v[0].equals("PATH") && v[1].equals("/bin:/usr/bin"));
        v = Cron.parseVariable("A='x y '");
        check("between quotes the spaces stay", v != null && v[1].equals("x y "));
        check("A=\"x not closed: no", Cron.parseVariable("A=\"x") == null);
        check("A=\"x\" y: no", Cron.parseVariable("A=\"x\" y") == null);
        check("* * * * * A=b: it is a job", Cron.parseVariable("* * * * * A=b") == null);
        check("variableLine: empty between double quotes", Cron.variableLine("MAILTO", "").equals("MAILTO=\"\""));
        check("variableLine: leading space between double quotes", Cron.variableLine("X", " a").equals("X=\" a\""));
        check("variableLine: with \" it uses single quotes", Cron.variableLine("X", "\"a\" ").equals("X='\"a\" '"));
        boolean refused;
        try { Cron.variableLine("X", " \"a'"); refused = false; } catch (Cron.ParseError e) { refused = true; }
        check("variableLine: with \" and ' and a space: refused", refused);
        for (String[] c : new String[][] { { "MAILTO", "" }, { "X", " a" }, { "X", "a\"b" }, { "X", "\"a\" " }, { "P", "/bin:/usr/bin" } }) {
            String[] r = Cron.parseVariable(Cron.variableLine(c[0], c[1]));
            check("reads back the same: " + Cron.variableLine(c[0], c[1]), r != null && r[0].equals(c[0]) && r[1].equals(c[1]));
        }
    }

    static void file() {
        System.out.println("\n== The file: comments, descriptions, disabled jobs, untouched lines ==");
        // "#[off] " is the panel's mark of a disabled job (Cron.OFF_MARK), as it is written in the crontabs.
        String t = "# my jobs\n"
                + "MAILTO=admin@example.com\n"
                + "\n"
                + "#: Nightly backup\n"
                + "30 3 * * * /usr/local/bin/backup.sh\n"
                + "#[off] */5 * * * * /usr/local/bin/check.sh\n"
                + "#[off] this is not a job\n"
                + "#: description without a job\n"
                + "\n"
                + "SHELL=/bin/sh\n"
                + "@reboot /usr/local/bin/startup\n"
                + "60 * * * * broken\n"
                + "# comment with an odd byte: ü\n";
        List<Cron.Line> r = Cron.read(t, false);
        check("13 lines in the file, 12 entries (the description joins its job): " + r.size(), r.size() == 12);
        check("variable", r.get(1).kind == Cron.Line.Kind.VARIABLE && r.get(1).name.equals("MAILTO"));
        check("job with description", r.get(3).kind == Cron.Line.Kind.JOB && r.get(3).description.equals("Nightly backup")
                && r.get(3).text.startsWith("#: Nightly backup\n"));
        check("disabled job", r.get(4).kind == Cron.Line.Kind.JOB && r.get(4).off && r.get(4).job.command.equals("/usr/local/bin/check.sh"));
        check("#[off] followed by something else: it is a comment", r.get(5).kind == Cron.Line.Kind.COMMENT);
        check("a description with no job below: comment", r.get(6).kind == Cron.Line.Kind.COMMENT);
        check("job with errors: it stays a job, with the error", r.get(10).kind == Cron.Line.Kind.JOB && !r.get(10).job.valid());
        check("rewritten identical, byte for byte", Cron.text(r).equals(t));
        check("without a newline at the end: one is added (cron wants it)", Cron.text(Cron.read("@daily c", false)).equals("@daily c\n"));
        String change = Cron.jobText("0 4 * * *", true, false, "/usr/bin/true", true, " Cleanup ");
        check("jobText: description, disabled, -n: " + change.replace("\n", "|"),
                change.equals("#: Cleanup\n#[off] 0 4 * * * -n /usr/bin/true"));
        List<Cron.Line> rr = Cron.read(change, false);
        check("and it reads back as a disabled job with its description", rr.size() == 1 && rr.get(0).off
                && rr.get(0).description.equals("Cleanup") && rr.get(0).job.onlyErrors);
        // Until 25/11/2026 the mark was "#[spento] " (Cron.LEGACY_OFF_MARK): the crontabs on disk still have it.
        String legacy = "#: Old job\n" + Cron.LEGACY_OFF_MARK + "*/5 * * * * /usr/local/bin/check.sh\n"
                + Cron.LEGACY_OFF_MARK + "this is not a job\n";
        List<Cron.Line> lr = Cron.read(legacy, false);
        check("the old mark is still read as a disabled job, with its description", lr.size() == 2
                && lr.get(0).kind == Cron.Line.Kind.JOB && lr.get(0).off && lr.get(0).description.equals("Old job")
                && lr.get(0).job.command.equals("/usr/local/bin/check.sh"));
        check("the old mark before something else: still a comment", lr.get(1).kind == Cron.Line.Kind.COMMENT);
        check("written again, the disabled job takes the current mark and the comment stays as it is",
                Cron.text(lr).equals("#: Old job\n" + Cron.OFF_MARK + "*/5 * * * * /usr/local/bin/check.sh\n"
                        + Cron.LEGACY_OFF_MARK + "this is not a job\n"));
        List<Cron.Line> s = Cron.read("SHELL=/bin/sh\n0 * * * * root /usr/libexec/atrun\n*/5 * * * * operator:wheel /x\n", true);
        check("system crontab: the user after the schedule", s.get(1).job.user.equals("root")
                && s.get(1).job.command.equals("/usr/libexec/atrun") && s.get(2).job.user.equals("operator:wheel"));
    }

    /**
     * The sentences in Italian, the language the panel is written in. The expected texts are
     * built from it.json by key, piece by piece as the sentence is made: each case says which
     * pieces it must be made of and in which order.
     */
    static void sentences() {
        System.out.println("\n== In words, in Italian ==");
        I18n.setCurrent("it");
        try {
            String everyDay = I18n.tr("server.cron.everyDay"), everyMonth = I18n.tr("server.cron.everyMonth"),
                   weekdays = I18n.tr("server.cron.weekdays");
            String[][] cases = {
                    { "* * * * * c", sentence(I18n.tr("server.cron.everyMinute")) },
                    { "*/5 * * * * c", sentence(t("server.cron.everyNMinutes", "n", 5)) },
                    { "0 * * * * c", sentence(t("server.cron.everyHourAtMinute", "m", 0)) },
                    { "15,45 * * * * c", sentence(t("server.cron.everyHourAtMinutes", "list", list("15", "45"))) },
                    { "30 3 * * * c", sentence(everyDay + " " + at("03:30")) },
                    { "0 8,20 * * * c", sentence(everyDay + " " + at("08:00", "20:00")) },
                    { "0 8 * * 1-5 c", sentence(weekdays + " " + at("08:00")) },
                    { "0 9 * * 6,0 c", sentence(onDays(6, 0) + " " + at("09:00")) },
                    { "0 0 * * 0 c", sentence(onDays(0) + " " + at("00:00")) },
                    { "0 0 1 * * c", sentence(dayOfMonth("1") + " " + everyMonth + " " + at("00:00")) },
                    { "0 0 1,15 * * c", sentence(dayOfMonth("1", "15") + " " + everyMonth + " " + at("00:00")) },
                    { "0 0 25 12 * c", sentence(dayOfMonth("25") + " " + inMonths(12) + " " + at("00:00")) },
                    { "0 12 * 6-8 * c", sentence(everyDay + " " + inMonths(6, 7, 8) + " " + at("12:00")) },
                    { "*/10 9-17 * * 1-5 c", sentence(t("server.cron.everyNMinutes", "n", 10) + ", "
                            + I18n.tr("server.cron.betweenHours", Map.of("from", "09", "to", "17")) + ", " + weekdays) },
                    { "0 0 1 * 1 c", sentence(I18n.tr("server.cron.domOrDow", Map.of("dom", dayOfMonth("1"), "dow", onDays(1))) + " " + at("00:00")) },
                    { "0 */6 * * * c", sentence(everyDay + " " + at("00:00", "06:00", "12:00", "18:00")) },
                    { "0 */2 * * * c", sentence(I18n.tr("server.cron.everyNHoursAtMinute", Map.of("n", 2, "m", 0))) },
                    { "0 0 1-31 * 1 c", sentence(everyDay + " " + at("00:00")) },
                    // Steps that do not split the hour or the day evenly: they are not "every N".
                    { "*/11 * * * * c", sentence(t("server.cron.everyHourAtMinutes", "list", list("0", "11", "22", "33", "44", "55"))) },
                    { "0 */5 * * * c", sentence(everyDay + " " + at("00:00", "05:00", "10:00", "15:00", "20:00")) },
                    { "0 */4 * * * c", sentence(everyDay + " " + at("00:00", "04:00", "08:00", "12:00", "16:00", "20:00")) },
                    { "30 */3 * * * c", sentence(I18n.tr("server.cron.everyNHoursAtMinute", Map.of("n", 3, "m", 30))) },
            };
            for (String[] c : cases) {
                String s = explain(c[0]);
                check(c[0] + " -> " + s, s.equals(c[1]));
            }
        } finally {
            I18n.clearCurrent();
        }
    }

    /** The same sentences for whoever chose English: same logic, English grammar. */
    static void sentencesInEnglish() {
        System.out.println("\n== In words, in English ==");
        I18n.setCurrent("en");
        try {
            String[][] cases = {
                    { "* * * * * c", "Every minute." },
                    { "*/5 * * * * c", "Every 5 minutes." },
                    { "15,45 * * * * c", "Every hour at minutes 15 and 45." },
                    { "30 3 * * * c", "Every day at 03:30." },
                    { "0 8 * * 1-5 c", "Monday to Friday at 08:00." },
                    { "0 9 * * 6,0 c", "On Saturday and Sunday at 09:00." },
                    { "0 0 1,15 * * c", "On days 1 and 15 of every month at 00:00." },
                    { "0 12 * 6-8 * c", "Every day in June, July and August at 12:00." },
                    { "*/10 9-17 * * 1-5 c", "Every 10 minutes, between 09:00 and 17:59, Monday to Friday." },
                    { "0 0 1 * 1 c", "On day 1 of the month and also on Monday (either is enough) at 00:00." },
                    { "0 0 */15 * 1 c", "On days 1, 16 and 31, but only on Monday, of every month at 00:00." },
                    { "*/11 * * * * c", "Every hour at minutes 0, 11, 22, 33, 44 and 55." },
                    { "30 */3 * * * c", "Every 3 hours at minute 30." },
                    { "@reboot c", "At server start (when cron starts)." },
                    { "@300 c", "Every 300 seconds after the previous run ends (the first time, 300 seconds after cron starts)." },
            };
            for (String[] c : cases) {
                String s = explain(c[0]);
                check(c[0] + " -> " + s, s.equals(c[1]));
            }
            check("the errors in English: " + l("61 * * * * c").errors, l("61 * * * * c").errors.equals(List.of("minutes: 61 is outside the range 0-59")));
            check("the warnings in English", l("* * * * *").commandWarnings.equals(List.of("The command is empty: cron accepts the line, but does nothing.")));
        } finally {
            I18n.clearCurrent();
        }
    }

    static void when() {
        System.out.println("\n== The next runs ==");
        check("*/15 at 10:00:20: 10:15, 10:30, 10:45 (10:00 has passed)",
                nextRuns("*/15 * * * * c", NOW, 3).equals(List.of("2026-10-02T10:15+02:00", "2026-10-02T10:30+02:00", "2026-10-02T10:45+02:00")));
        check("Monday to Friday at 8: Friday, then Monday",
                nextRuns("0 8 * * 1-5 c", NOW, 2).equals(List.of("2026-10-05T08:00+02:00", "2026-10-06T08:00+02:00")));
        check("the first of the month OR Monday",
                nextRuns("0 0 1 * 1 c", NOW, 3).equals(List.of("2026-10-05T00:00+02:00", "2026-10-12T00:00+02:00", "2026-10-19T00:00+02:00")));
        check("the first of the month AND Monday (with the asterisk: */1 in the day of month)",
                nextRuns("0 0 */1 * 1 c", NOW, 1).equals(List.of("2026-10-05T00:00+02:00")));
        check("29 February: in 2028", nextRuns("0 0 29 2 * c", NOW, 1).equals(List.of("2028-02-29T00:00+01:00")));
        check("30 February never comes", nextRuns("0 0 30 2 * c", NOW, 1).isEmpty());
        check("\"0 12 13 * 5\" is not Friday the 13th: either is enough, so today (Friday) at 12",
                nextRuns("0 12 13 * 5 c", NOW, 2).equals(List.of("2026-10-02T12:00+02:00", "2026-10-09T12:00+02:00")));

        System.out.println("\n== At the clock change (Europe/Rome) ==");
        ZonedDateTime march = ZonedDateTime.of(2026, 3, 28, 12, 0, 0, 0, ROME);
        List<String> p = nextRuns("30 2 * * * c", march, 3);
        check("29 March, 02:30 does not exist: it runs at the change (03:00 CEST): " + p,
                p.equals(List.of("2026-03-29T03:00+02:00", "2026-03-30T02:30+02:00", "2026-03-31T02:30+02:00")));
        p = nextRuns("0,30 2 * * * c", march, 2);
        check("02:00 and 02:30 both disappear: only once at the change: " + p,
                p.equals(List.of("2026-03-29T03:00+02:00", "2026-03-30T02:00+02:00")));
        ZonedDateTime october = ZonedDateTime.of(2026, 10, 24, 12, 0, 0, 0, ROME);
        p = nextRuns("30 2 * * * c", october, 2);
        check("25 October, 02:30 comes twice: only once, the first (CEST): " + p,
                p.equals(List.of("2026-10-25T02:30+02:00", "2026-10-26T02:30+01:00")));
        p = nextRuns("*/30 * * * * c", ZonedDateTime.of(2026, 10, 25, 1, 40, 0, 0, ROME), 4);
        check("every half hour in the night of the change: 02:00 and 02:30 once: " + p,
                p.equals(List.of("2026-10-25T02:00+02:00", "2026-10-25T02:30+02:00", "2026-10-25T03:00+01:00", "2026-10-25T03:30+01:00")));
    }
}
