package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;
import org.daemoxcp.web.i18n.I18n;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.zone.ZoneOffsetTransition;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The lines of a FreeBSD crontab, read as cron reads them.
 *
 * The rules come from the cron source (usr.sbin/cron/lib/entry.c, env.c, misc.c and
 * cron/do_command.c), not from a generic manual:
 *  - a line that is empty or starts with # (after any spaces) is a comment;
 *  - a line that reads as NAME=value is a variable (load_env), and applies to the jobs
 *    that come AFTER it in the file; an empty value must be written in quotes (NAME=""),
 *    otherwise cron does not recognize it as a variable;
 *  - the others are jobs: five fields (minutes 0-59, hours 0-23, day of month 1-31,
 *    month 1-12 or jan-dec, day of week 0-7 or sun-sat, where 0 and 7 are Sunday),
 *    with lists (1,5), ranges (1-5), steps (*&#47;10, 1-30/5, 10/5 = from 10 to the end in steps
 *    of 5), or a word: @reboot @yearly @annually @monthly @weekly @daily @midnight
 *    @hourly @every_minute @every_second, or @N (N seconds after the end of the previous run);
 *    then the options -n (email only if the command fails) and -q (do not write to the log), then
 *    the command, up to the end of the line;
 *  - if day of month and day of week are both restricted (neither of them starts with *), it
 *    is enough that one of the two matches: "0 0 1 * 1" is the first of the month AND every
 *    Monday. If one of the two starts with *, both must match;
 *  - in the command, the first % not protected by \ ends the command: the rest goes to the
 *    command as input, with the other % becoming newlines.
 *
 * The panel adds two comments of its own, which cron ignores like all comments:
 *  - "#: text" right above a job is its description;
 *  - `"#[off] "` in front of a job disables it without losing it (until 25/11/2026 it was `"#[spento] "`, still
 *    read: see LEGACY_OFF_MARK).
 *
 * Nothing is launched here: text is read and dates are computed. The real operations (reading and
 * installing the crontabs, running a job) are in CronManagement.
 */
public final class Cron {

    private Cron() {}

    /** cron reads at most 999 characters of command and truncates the rest silently (MAX_COMMAND). */
    static final int MAX_COMMAND = 900;
    static final int MAX_DESCRIPTION = 200;
    /** "NAME=value" fits in MAX_ENVSTR (1000) characters; beyond that cron does not read it as a variable. */
    static final int MAX_VALUE = 900;
    static final int MAX_WHEN = 120;

    /** The mark of a disabled job: the line stays, commented out, and is re-enabled by removing it. */
    static final String OFF_MARK = "#[off] ";
    /**
     * The same mark as the panel wrote it until 25/11/2026 (r26), in Italian. The crontabs on disk still have it:
     * it is read as a disabled job, and every crontab the panel writes again comes out with OFF_MARK.
     */
    static final String LEGACY_OFF_MARK = "#[spento] ";

    /** The line without the mark of a disabled job, the current one or the old one; as it is if it has none. */
    static String withoutOffMark(String line) {
        if (line.startsWith(OFF_MARK)) return line.substring(OFF_MARK.length());
        if (line.startsWith(LEGACY_OFF_MARK)) return line.substring(LEGACY_OFF_MARK.length());
        return line;
    }
    /** The description of a job: a comment like this, right above. */
    static final String DESCRIPTION = "#: ";

    private static final String[] MONTHS = { "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec" };
    private static final String[] DAYS = { "Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun" };
    /** The names of the fields, in the language of whoever asks (server.cron.field.*). */
    private static final String[] FIELD_NAMES = { "minutes", "hours", "dayOfMonth", "month", "dayOfWeek" };
    private static final int[] LOW = { 0, 0, 1, 1, 0 };
    private static final int[] HIGH = { 59, 23, 31, 12, 7 };


    /** A parse error: the message goes to the administrator. */
    static final class ParseError extends RuntimeException {
        ParseError(String message) { super(message, null, false, false); }
    }

    // ===================== The schedule =====================

    /** When a job starts: the five fields already expanded into sets, or an @ word. */
    public static final class Schedule {
        /** reboot, yearly, annually, monthly, weekly, daily, midnight, hourly, every_minute, every_second; null for the five fields. */
        String special;
        /** @N: seconds from the end of the previous run; 0 if it is not one. */
        long interval;
        final boolean[] minutes = new boolean[60], hours = new boolean[24], days = new boolean[32],
                        months = new boolean[13], weekdays = new boolean[8];
        /** The field starts with *: it changes how day of month and day of week combine. */
        boolean domStar, dowStar;
        /** The five fields as written; null for the @ words. */
        String[] fields;

        boolean reboot() { return "reboot".equals(special); }
        boolean everySecond() { return "every_second".equals(special); }
        boolean isInterval() { return interval > 0; }
        /** It starts at precise minutes of the calendar, so the next runs can be listed. */
        boolean isCalendar() { return !reboot() && !everySecond() && !isInterval(); }

        /** Whether the job starts on that day (at some hour). */
        boolean matchesDay(LocalDate d) {
            if (!months[d.getMonthValue()]) return false;
            int dow = d.getDayOfWeek().getValue() % 7;   // domenica 0, come tm_wday
            boolean g = days[d.getDayOfMonth()], s = weekdays[dow];
            return (domStar || dowStar) ? (g && s) : (g || s);
        }
    }

    /** A job read from a line: schedule, options, command and what is wrong. */
    public static final class Job {
        String when = "";
        Schedule p;
        boolean onlyErrors, noLog;
        /** Only in system crontabs (/etc/crontab, cron.d): the user it runs as. */
        String user;
        String command = "";
        /** What crontab would reject. */
        final List<String> errors = new ArrayList<>();
        /** What cron accepts but is almost certainly not what was meant (in the schedule). */
        final List<String> warnings = new ArrayList<>();
        /** The same warnings on the command: a schedule alone does not have them. */
        final List<String> commandWarnings = new ArrayList<>();

        /** All the warnings, of the schedule and of the command. */
        List<String> allWarnings() {
            List<String> all = new ArrayList<>(warnings);
            all.addAll(commandWarnings);
            return all;
        }

        boolean valid() { return errors.isEmpty() && p != null; }
    }

    /** A cursor on a line, with the end of the line in place of cron's \n character. */
    private static final class Cursor {
        final String s;
        int i = 0;
        Cursor(String s) { this.s = s; }
        int ch() { return i < s.length() ? s.charAt(i) : -1; }
        void advance() { i++; }
        boolean atSpace() { return ch() == ' ' || ch() == '\t'; }
        void skipSpaces() { while (atSpace()) i++; }
        void skipNonSpaces() { while (ch() >= 0 && !atSpace()) i++; }
        String nextWord() { int da = i; skipNonSpaces(); return s.substring(da, i); }
    }

    private static boolean alnum(int c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean digits(String t) {
        if (t.isEmpty()) return false;
        for (int k = 0; k < t.length(); k++) if (t.charAt(k) < '0' || t.charAt(k) > '9') return false;
        return true;
    }

    /** get_number(): letters and digits in a row; a name from the list, or only digits. */
    private static int number(Cursor c, int low, String[] names, String field) {
        int da = c.i;
        while (alnum(c.ch())) c.advance();
        String t = c.s.substring(da, c.i);
        if (t.isEmpty()) throw new ParseError(c.ch() < 0 ? I18n.tr("server.cron.err.noNumberEnd", Map.of("field", fieldName(field)))
                : I18n.tr("server.cron.err.noNumberBefore", Map.of("field", fieldName(field), "char", String.valueOf((char) c.ch()))));
        if (names != null)
            for (int k = 0; k < names.length; k++) if (names[k].equalsIgnoreCase(t)) return k + low;
        if (digits(t)) {
            if (t.length() > 9) throw new ParseError(I18n.tr("server.cron.err.outOfRange", Map.of("field", fieldName(field), "value", t)));
            return Integer.parseInt(t);
        }
        throw new ParseError(I18n.tr(names == null ? "server.cron.err.notNumber" : "server.cron.err.notNumberOrName", Map.of("field", fieldName(field), "value", t)));
    }

    private static void set(boolean[] bit, int low, int high, int n, String field) {
        if (n < low || n > high) throw new ParseError(I18n.tr("server.cron.err.outOfRangeLimits", Map.of("field", fieldName(field), "value", n, "low", low, "high", high)));
        bit[n] = true;
    }

    /** get_range(): *, n, n-m, with an optional /step; n/step means from n to the end. */
    private static void interval(Cursor c, boolean[] bit, int low, int high, String[] names, String field, List<String> warnings) {
        int da = c.i, n1, n2, step = 1;
        if (c.ch() == '*') {
            n1 = low; n2 = high;
            c.advance();
        } else {
            n1 = number(c, low, names, field);
            if (c.ch() == '/') {
                n2 = high;
            } else if (c.ch() != '-') {
                set(bit, low, high, n1, field);
                return;
            } else {
                c.advance();
                n2 = number(c, low, names, field);
            }
        }
        if (c.ch() == '/') {
            c.advance();
            step = number(c, 0, null, field);
            if (step == 0) throw new ParseError(I18n.tr("server.cron.err.zeroStep", Map.of("field", fieldName(field))));
        }
        if (n1 > n2) warnings.add(I18n.tr("server.cron.warn.backwards", Map.of("field", fieldName(field), "range", c.s.substring(da, c.i))));
        for (int k = n1; k <= n2; k += step) set(bit, low, high, k, field);
    }

    /** get_list(): ranges separated by commas. */
    private static void parseList(Cursor c, boolean[] bit, int low, int high, String[] names, String field, List<String> warnings) {
        while (true) {
            interval(c, bit, low, high, names, field, warnings);
            if (c.ch() != ',') return;
            c.advance();
        }
    }

    private static void all(boolean[] bit, int da, int a) { for (int k = da; k <= a; k++) bit[k] = true; }

    /**
     * Reads a job line like load_entry(). In system crontabs the user comes after the schedule.
     * It does not throw: whatever is wrong ends up in errors and warnings.
     */
    static Job parse(String line, boolean isSystem) {
        Job l = new Job();
        Cursor c = new Cursor(line);
        c.skipSpaces();
        int start = c.i;
        Schedule p = new Schedule();
        try {
            if (c.ch() == '@') {
                c.advance();
                String word = c.nextWord();
                switch (word) {
                    case "reboot" -> p.special = word;
                    case "yearly", "annually" -> { p.special = word; p.minutes[0] = p.hours[0] = p.days[1] = p.months[1] = true; all(p.weekdays, 0, 7); p.dowStar = true; }
                    case "monthly" -> { p.special = word; p.minutes[0] = p.hours[0] = p.days[1] = true; all(p.months, 1, 12); all(p.weekdays, 0, 7); p.dowStar = true; }
                    case "weekly" -> { p.special = word; p.minutes[0] = p.hours[0] = true; all(p.days, 1, 31); p.domStar = true; all(p.months, 1, 12); p.weekdays[0] = true; }
                    case "daily", "midnight" -> { p.special = word; p.minutes[0] = p.hours[0] = true; all(p.days, 1, 31); all(p.months, 1, 12); all(p.weekdays, 0, 7); }
                    case "hourly" -> { p.special = word; p.minutes[0] = true; all(p.hours, 0, 23); all(p.days, 1, 31); all(p.months, 1, 12); all(p.weekdays, 0, 7); }
                    case "every_minute" -> { p.special = word; all(p.minutes, 0, 59); all(p.hours, 0, 23); all(p.days, 1, 31); all(p.months, 1, 12); all(p.weekdays, 0, 7); }
                    case "every_second" -> p.special = word;
                    default -> {
                        if (!digits(word) || word.length() > 9 || Long.parseLong(word) <= 0)
                            throw new ParseError(I18n.tr("server.cron.err.unknownSpecial", Map.of("word", word)));
                        p.interval = Long.parseLong(word);
                    }
                }
                l.when = line.substring(start, c.i);
                c.skipSpaces();
            } else {
                p.fields = new String[5];
                boolean[][] bit = { p.minutes, p.hours, p.days, p.months, p.weekdays };
                String[][] namesByField = { null, null, null, MONTHS, DAYS };
                for (int k = 0; k < 5; k++) {
                    int da = c.i;
                    if (k == 2 && c.ch() == '*') p.domStar = true;
                    if (k == 4 && c.ch() == '*') p.dowStar = true;
                    parseList(c, bit[k], LOW[k], HIGH[k], namesByField[k], FIELD_NAMES[k], l.warnings);
                    int fine = c.i;
                    c.skipNonSpaces();
                    if (c.i > fine) l.warnings.add(I18n.tr("server.cron.warn.ignored", Map.of("field", fieldName(FIELD_NAMES[k]), "text", line.substring(fine, c.i))));
                    p.fields[k] = line.substring(da, fine);
                    c.skipSpaces();
                }
                l.when = String.join(" ", p.fields);
            }
            // Sunday is 0 and also 7.
            if (p.weekdays[0] || p.weekdays[7]) p.weekdays[0] = p.weekdays[7] = true;

            if (isSystem) {
                l.user = c.nextWord();
                if (l.user.isEmpty()) throw new ParseError(I18n.tr("server.cron.err.noUser"));
                c.skipSpaces();
            }
            while (c.ch() == '-') {
                c.advance();
                int o = c.ch();
                if (o == 'n') {
                    if (l.onlyErrors) throw new ParseError(I18n.tr("server.cron.err.repeatedN"));
                    l.onlyErrors = true;
                } else if (o == 'q') {
                    if (l.noLog) throw new ParseError(I18n.tr("server.cron.err.repeatedQ"));
                    l.noLog = true;
                } else {
                    throw new ParseError(I18n.tr("server.cron.err.badOption", Map.of("option", o < 0 ? "" : String.valueOf((char) o))));
                }
                c.advance();
                if (!c.atSpace()) throw new ParseError(I18n.tr("server.cron.err.spaceAfterOption", Map.of("option", String.valueOf((char) o))));
                c.skipSpaces();
                if (c.ch() < 0) throw new ParseError(I18n.tr("server.cron.err.noCommand"));
            }
            l.command = line.substring(c.i);
            l.p = p;
        } catch (ParseError e) {
            l.errors.add(e.getMessage());
            return l;
        }
        if (l.command.isEmpty()) l.commandWarnings.add(I18n.tr("server.cron.warn.emptyCommand"));
        if (l.command.length() > 999) l.commandWarnings.add(I18n.tr("server.cron.warn.longCommand", Map.of("n", l.command.length())));
        if (splitCommand(l.command)[1] != null) l.commandWarnings.add(I18n.tr("server.cron.warn.percent"));
        return l;
    }

    /**
     * Command and input, as cron separates them (do_command.c): the first unprotected % ends the
     * command; in the command \% becomes % and \\ becomes \; in the input \% becomes %, % a newline,
     * and a newline at the end if missing. The input is null if there is no unprotected %.
     */
    static String[] splitCommand(String cmd) {
        StringBuilder command = new StringBuilder();
        boolean escaped = false;
        int k = 0;
        String rest = null;
        for (; k < cmd.length(); k++) {
            char ch = cmd.charAt(k);
            if (escaped) {
                if (ch == '%' || ch == '\\') command.setLength(command.length() - 1);
                command.append(ch);
                escaped = false;
                continue;
            }
            if (ch == '\\') { command.append(ch); escaped = true; continue; }
            if (ch == '%') { rest = cmd.substring(k + 1); break; }
            command.append(ch);
        }
        if (rest == null) return new String[] { command.toString(), null };
        StringBuilder input = new StringBuilder();
        boolean lineBreak = false;
        escaped = false;
        for (int j = 0; j < rest.length(); j++) {
            char ch = rest.charAt(j);
            if (escaped) {
                if (ch != '%') input.append('\\');
            } else if (ch == '%') {
                ch = '\n';
            }
            escaped = ch == '\\';
            if (!escaped) {
                input.append(ch);
                lineBreak = ch != '\n';
            }
        }
        if (escaped) input.append('\\');
        if (lineBreak) input.append('\n');
        return new String[] { command.toString(), input.toString() };
    }

    // ===================== Variables =====================

    private static boolean spaceChar(char c) { return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == 0x0B; }

    /**
     * {name, value} if the line is a variable as load_env() understands it, otherwise null.
     * The line is without the leading spaces (cron skips them first).
     */
    static String[] parseVariable(String line) {
        final int NAMEI = 0, NAME = 1, EQ1 = 2, EQ2 = 3, VALUEI = 4, VALUE = 5, FINI = 6, ERROR = 7;
        StringBuilder name = new StringBuilder(), value = new StringBuilder(), str = name;
        int state = NAMEI, i = 0;
        char quote = 0;
        while (state != ERROR && i < line.length()) {
            char c = line.charAt(i);
            switch (state) {
                case NAMEI, VALUEI -> {
                    if (c == '\'' || c == '"') { quote = c; i++; }
                    state++;
                    if (i >= line.length()) {
                        // A quote at the end of the line: here cron reads past the end. It is not a variable.
                        state = ERROR;
                    }
                }
                case NAME, VALUE -> {
                    if (quote != 0) {
                        if (c == quote) { state++; i++; break; }
                        if (state == NAME && c == '=') { state = ERROR; break; }
                    } else if (state == NAME) {
                        if (spaceChar(c)) { i++; state++; break; }
                        if (c == '=') { state++; break; }
                    }
                    str.append(c);
                    i++;
                }
                case EQ1 -> {
                    if (c == '=') { state++; str = value; quote = 0; }
                    else if (!spaceChar(c)) state = ERROR;
                    i++;
                }
                default -> {  // EQ2, FINI
                    if (spaceChar(c)) i++;
                    else state++;
                }
            }
        }
        if (state != FINI && !(state == VALUE && quote == 0)) return null;
        String v = value.toString();
        if (state == VALUE) {
            int fine = v.length();
            while (fine > 0 && spaceChar(v.charAt(fine - 1))) fine--;
            v = v.substring(0, fine);
        }
        if (name.length() + 1 + v.length() >= 1000) return null;
        return new String[] { name.toString(), v };
    }

    /** The line of a variable: without quotes if possible, otherwise between the ones it does not contain. */
    static String variableLine(String name, String value) {
        boolean plain = !value.isEmpty() && !spaceChar(value.charAt(0)) && !spaceChar(value.charAt(value.length() - 1))
                && value.charAt(0) != '"' && value.charAt(0) != '\'';
        if (plain) return name + "=" + value;
        if (value.indexOf('"') < 0) return name + "=\"" + value + "\"";
        if (value.indexOf('\'') < 0) return name + "='" + value + "'";
        throw new ParseError(I18n.tr("server.cron.err.bothQuotes", Map.of("name", name)));
    }

    // ===================== The crontab =====================

    /** A line of the crontab, with its original text: untouched lines are rewritten identical. */
    public static final class Line {
        public enum Kind { EMPTY, COMMENT, VARIABLE, JOB }
        final Kind kind;
        /** The text as it is in the file; for a job with a description, the two lines. */
        String text;
        String name, value;          // `VARIABLE`
        Job job;                // JOB
        boolean off;               // JOB
        String description = "";      // JOB
        Line(Kind kind, String text) { this.kind = kind; this.text = text; }
    }

    /** Splits the text into lines as cron sees them, joining each job with its description. */
    static List<Line> read(String text, boolean isSystem) {
        List<Line> lines = new ArrayList<>();
        if (text == null || text.isEmpty()) return lines;
        String[] rawLines = text.split("\n", -1);
        int n = text.endsWith("\n") ? rawLines.length - 1 : rawLines.length;   // after the last newline there is no line
        for (int k = 0; k < n; k++) {
            Line r = line(rawLines[k], isSystem);
            Line previous = lines.isEmpty() ? null : lines.get(lines.size() - 1);
            if (r.kind == Line.Kind.JOB && previous != null && previous.kind == Line.Kind.COMMENT
                    && previous.text.startsWith(DESCRIPTION)) {
                r.description = previous.text.substring(DESCRIPTION.length()).strip();
                r.text = previous.text + "\n" + r.text;
                lines.set(lines.size() - 1, r);
            } else {
                lines.add(r);
            }
        }
        return lines;
    }

    private static Line line(String rawLine, boolean isSystem) {
        // skip_comments(): only spaces and tabs in front, then # or the end of the line.
        int k = 0;
        while (k < rawLine.length() && (rawLine.charAt(k) == ' ' || rawLine.charAt(k) == '\t')) k++;
        if (k == rawLine.length()) return new Line(Line.Kind.EMPTY, rawLine);
        if (rawLine.charAt(k) == '#') {
            if (rawLine.startsWith(OFF_MARK) || rawLine.startsWith(LEGACY_OFF_MARK)) {
                String rest = withoutOffMark(rawLine);
                Job l = parse(rest, isSystem);
                if (l.valid() && parseVariable(rest.stripLeading()) == null) {
                    Line r = new Line(Line.Kind.JOB, rawLine);
                    r.job = l;
                    r.off = true;
                    return r;
                }
            }
            return new Line(Line.Kind.COMMENT, rawLine);
        }
        String[] v = parseVariable(rawLine.substring(k));
        if (v != null) {
            Line r = new Line(Line.Kind.VARIABLE, rawLine);
            r.name = v[0];
            r.value = v[1];
            return r;
        }
        Line r = new Line(Line.Kind.JOB, rawLine);
        r.job = parse(rawLine, isSystem);
        return r;
    }

    /** The text of a crontab from its lines: one per line, with the trailing newline cron wants. */
    static String text(List<Line> lines) {
        StringBuilder t = new StringBuilder();
        for (Line r : lines) t.append(current(r)).append('\n');
        return t.toString();
    }

    /** A disabled job with the old mark comes out with the current one: any crontab the panel writes moves it. */
    private static String current(Line r) {
        if (r.kind != Line.Kind.JOB || !r.off) return r.text;
        int a = r.text.lastIndexOf('\n');
        String entry = r.text.substring(a + 1);
        return entry.startsWith(LEGACY_OFF_MARK) ? r.text.substring(0, a + 1) + OFF_MARK + withoutOffMark(entry) : r.text;
    }

    /** The lines of a job written by the panel: description, disabled, schedule, options, command. */
    static String jobText(String when, boolean onlyErrors, boolean noLog, String command, boolean off, String description) {
        String r = when + " " + (onlyErrors ? "-n " : "") + (noLog ? "-q " : "") + command;
        if (off) r = OFF_MARK + r;
        if (description != null && !description.isBlank()) r = DESCRIPTION + description.strip() + "\n" + r;
        return r;
    }

    // ===================== When it starts =====================

    /**
     * The next runs, after `after`. The minutes of the server clock are scanned, like cron does.
     * At the clock change FreeBSD enables the special handling by default (cron_dst="YES", that is
     * cron -s): a time that disappears (in spring) runs at the instant of the change, one that
     * repeats (in autumn) runs only once. This calculation does the same.
     */
    static List<ZonedDateTime> nextRuns(Schedule p, ZonedDateTime after, int count) {
        List<ZonedDateTime> out = new ArrayList<>();
        if (p == null || !p.isCalendar() || count <= 0) return out;
        ZoneId zone = after.getZone();
        LocalDateTime da = after.toLocalDateTime().withSecond(0).withNano(0);
        Set<Instant> seen = new LinkedHashSet<>();
        LocalDate day = da.toLocalDate();
        // Ten years are enough even for 29 February (2100 is not a leap year: between two there are eight).
        for (int g = 0; g < 3660 && out.size() < count; g++, day = day.plusDays(1)) {
            if (!p.matchesDay(day)) continue;
            for (int h = 0; h < 24 && out.size() < count; h++) {
                if (!p.hours[h]) continue;
                for (int m = 0; m < 60 && out.size() < count; m++) {
                    if (!p.minutes[m]) continue;
                    LocalDateTime t = day.atTime(h, m);
                    if (!t.isAfter(da)) continue;
                    ZoneOffsetTransition transition = zone.getRules().getTransition(t);
                    ZonedDateTime z = (transition != null && transition.isGap())
                            ? transition.getInstant().atZone(zone)
                            : t.atZone(zone);
                    if (seen.add(z.toInstant())) out.add(z);
                }
            }
        }
        return out;
    }

    // ===================== In words =====================

    private static String twoDigits(int n) { return n < 10 ? "0" + n : String.valueOf(n); }

    private static List<Integer> valuesIn(boolean[] bit, int da, int a) {
        List<Integer> v = new ArrayList<>();
        for (int k = da; k <= a; k++) if (bit[k]) v.add(k);
        return v;
    }

    private static boolean allSet(boolean[] bit, int da, int a) { return valuesIn(bit, da, a).size() == a - da + 1; }

    /**
     * A regular step from the start (0, 15, 30, 45 -> 15), or 0 if it is not regular. The step must
     * split the field evenly: in steps of 11 the minutes are 0, 11, ..., 55, and between :55 and :00 there
     * are 5, not 11; better to list the minutes one by one than say "every 11 minutes".
     */
    private static int regularStep(List<Integer> v, int low, int high) {
        if (v.size() < 2 || v.get(0) != low) return 0;
        int step = v.get(1) - v.get(0);
        for (int k = 1; k < v.size(); k++) if (v.get(k) - v.get(k - 1) != step) return 0;
        return v.get(v.size() - 1) + step > high && (high - low + 1) % step == 0 ? step : 0;
    }

    /** The name of a field, for the messages. */
    private static String fieldName(String key) { return I18n.tr("server.cron.field." + key); }

    private static String listOf(List<String> v) {
        if (v.size() == 1) return v.get(0);
        return String.join(", ", v.subList(0, v.size() - 1)) + I18n.tr("server.cron.and") + v.get(v.size() - 1);
    }

    private static String weekdayList(boolean[] s) {
        List<Integer> v = valuesIn(s, 0, 6);
        if (v.equals(List.of(1, 2, 3, 4, 5))) return I18n.tr("server.cron.weekdays");
        List<String> names = new ArrayList<>();
        // From Monday to Sunday, as an Italian (and a European) calendar is read.
        for (int g : new int[] { 1, 2, 3, 4, 5, 6, 0 })
            if (s[g]) names.add(I18n.tr("server.cron.onDay." + g));
        return I18n.tr("server.cron.onDays", Map.of("list", listOf(names)));
    }

    private static boolean contiguous(List<Integer> v) {
        for (int k = 1; k < v.size(); k++) if (v.get(k) != v.get(k - 1) + 1) return false;
        return true;
    }

    private static String numbers(List<Integer> v) { return listOf(v.stream().map(String::valueOf).toList()); }

    /** The time of day, and whether it is a precise time ("at 03:30") that goes at the end of the sentence. */
    private record TimeOfDay(String text, boolean exact) {}

    /** The time of day: "every 5 minutes", "every hour at minute 0", "at 03:30", ... */
    private static TimeOfDay timeOf(List<Integer> h, List<Integer> m) {
        if (m.size() == 60 && h.size() == 24) return new TimeOfDay(I18n.tr("server.cron.everyMinute"), false);
        int pm = regularStep(m, 0, 59), ph = regularStep(h, 0, 23);
        if (h.size() == 24) {
            if (pm > 0) return new TimeOfDay(I18n.tr("server.cron.everyNMinutes", Map.of("n", pm)), false);
            return new TimeOfDay(m.size() == 1 ? I18n.tr("server.cron.everyHourAtMinute", Map.of("m", m.get(0)))
                    : I18n.tr("server.cron.everyHourAtMinutes", Map.of("list", numbers(m))), false);
        }
        if (h.size() * m.size() <= 6) {
            List<String> t = new ArrayList<>();
            for (int hh : h) for (int mm : m) t.add(twoDigits(hh) + ":" + twoDigits(mm));
            return new TimeOfDay(I18n.tr("server.cron.at", Map.of("list", listOf(t))), true);
        }
        String hours = contiguous(h) ? I18n.tr("server.cron.betweenHours", Map.of("from", twoDigits(h.get(0)), "to", twoDigits(h.get(h.size() - 1))))
                : ph > 0 ? I18n.tr("server.cron.everyNHours", Map.of("n", ph)) : I18n.tr("server.cron.inHours", Map.of("list", numbers(h)));
        if (m.size() == 1) return new TimeOfDay(ph > 0 && !contiguous(h) ? I18n.tr("server.cron.everyNHoursAtMinute", Map.of("n", ph, "m", m.get(0)))
                : I18n.tr("server.cron.atMinuteThen", Map.of("m", m.get(0), "hours", hours)), false);
        String minutes = m.size() == 60 ? I18n.tr("server.cron.everyMinute") : pm > 0 ? I18n.tr("server.cron.everyNMinutes", Map.of("n", pm))
                : I18n.tr("server.cron.atMinutes", Map.of("list", numbers(m)));
        return new TimeOfDay(minutes + ", " + hours, false);
    }

    /** A sentence that says when it runs: clear for the common cases, field by field for the others. */
    static String explain(Schedule p) {
        if (p == null) return "";
        if (p.reboot()) return I18n.tr("server.cron.reboot");
        if (p.everySecond()) return I18n.tr("server.cron.everySecond");
        if (p.isInterval()) return I18n.trn("server.cron.interval", p.interval, Map.of());
        TimeOfDay o = timeOf(valuesIn(p.hours, 0, 23), valuesIn(p.minutes, 0, 59));
        String time = o.text();
        boolean allDom = allSet(p.days, 1, 31), allDow = allSet(p.weekdays, 0, 7);
        List<Integer> dom = valuesIn(p.days, 1, 31);
        String dayOfMonth = I18n.trn("server.cron.dayOfMonth", dom.size(), Map.of("list", numbers(dom)));
        // How cron combines the two day fields: see `Schedule.matchesDay()`.
        boolean eitherOr = !p.domStar && !p.dowStar;
        String days = "";
        boolean everyMonth = false, onlyIf = false;
        if (eitherOr) {
            if (!allDom && !allDow)
                days = I18n.tr("server.cron.domOrDow", Map.of("dom", dayOfMonth, "dow", weekdayList(p.weekdays)));
        } else if (!allDom && !allDow) {
            days = I18n.tr("server.cron.domOnlyIfDow", Map.of("dom", dayOfMonth, "dow", weekdayList(p.weekdays)));
            everyMonth = true;
            onlyIf = true;
        } else if (!allDom) {
            days = dayOfMonth;
            everyMonth = true;
        } else if (!allDow) {
            days = weekdayList(p.weekdays);
        }
        String months = allSet(p.months, 1, 12) ? (everyMonth ? I18n.tr("server.cron.everyMonth") : "")
                : I18n.tr("server.cron.inMonths", Map.of("list", listOf(valuesIn(p.months, 1, 12).stream().map(k -> I18n.tr("server.cron.month." + k)).toList())));
        boolean withTime = o.exact();
        String sentence;
        if (days.isEmpty()) {
            sentence = withTime ? I18n.tr("server.cron.everyDay") + (months.isEmpty() ? "" : " " + months) + " " + time
                              : time + (months.isEmpty() ? "" : ", " + months);
        } else {
            String g = days + (months.isEmpty() ? "" : (onlyIf ? ", " : " ") + months);
            sentence = withTime ? g + " " + time : time + ", " + g;
        }
        return cap(sentence) + ".";
    }

    private static String cap(String s) { return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1); }

    // ===================== In JSON, for the page =====================

    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    /** A schedule explained: whether it is valid, the sentence, the next runs, what is wrong. */
    static JSONObject explanation(String when, ZonedDateTime now, int count) {
        // It is read as a line with the command "true": so the same rules as the file apply.
        Job l = parse(when + " true", false);
        if (l.valid() && (!"true".equals(l.command) || l.onlyErrors || l.noLog)) {
            l.errors.add(I18n.tr("server.cron.err.onlyFields"));
        }
        JSONObject o = new JSONObject().put("valid", l.errors.isEmpty())
                .put("errors", new JSONArray(l.errors));
        if (!l.errors.isEmpty()) return o.put("warnings", new JSONArray());
        // The warnings on the fake command (commandWarnings) are not about this schedule.
        List<String> warnings = new ArrayList<>(l.warnings);
        JSONArray next = new JSONArray();
        for (ZonedDateTime z : nextRuns(l.p, now, count)) next.put(ISO.format(z));
        return o.put("warnings", new JSONArray(warnings)).put("when", l.when)
                .put("explanation", explain(l.p)).put("next", next);
    }

    /** One row for the page. */
    static JSONObject json(Line r, int index, ZonedDateTime now) {
        JSONObject o = new JSONObject().put("index", index).put("type", r.kind.name().toLowerCase(Locale.ROOT));
        switch (r.kind) {
            case VARIABLE -> o.put("name", r.name).put("value", r.value);
            case COMMENT, EMPTY -> o.put("text", r.text);
            case JOB -> {
                Job l = r.job;
                o.put("off", r.off).put("description", r.description).put("when", l.when)
                 .put("command", l.command).put("errorsOnly", l.onlyErrors).put("noLog", l.noLog)
                 .put("errors", new JSONArray(l.errors)).put("warnings", new JSONArray(l.allWarnings()))
                 .put("text", r.text);
                if (l.user != null) o.put("user", l.user);
                if (l.p != null) {
                    // `continuo`: it runs continuously (@every_second, @N), with no "next runs" to show
                    o.put("explanation", explain(l.p)).put("reboot", l.p.reboot()).put("continuous", l.p.everySecond() || l.p.isInterval());
                    JSONArray next = new JSONArray();
                    if (!r.off) for (ZonedDateTime z : nextRuns(l.p, now, 3)) next.put(ISO.format(z));
                    o.put("next", next);
                    if (l.p.fields != null) o.put("fields", new JSONArray(l.p.fields));
                }
            }
        }
        return o;
    }
}
