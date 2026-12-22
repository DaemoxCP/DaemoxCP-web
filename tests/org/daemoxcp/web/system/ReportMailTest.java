package org.daemoxcp.web.system;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * The periodic report by email (26/11/2026): when it goes out, and how the message is written and handed over.
 *
 * <ol>
 *   <li>The schedule ({@link PeriodicReport#isTime}): every day, every Monday or on the 1st of the month at the chosen
 *       hour, once per period, once again after the panel was off; a failure waits six hours, a refusal for good the
 *       next period, an interrupted send counts as a failure; the values of earlier versions (local time) are read;
 *       the night of the change to summer time; a clock that went back. Before, weekly went out every six days.</li>
 *   <li>The message ({@link SmtpClient#composeMessage}): multipart/alternative with the text and the HTML of the same
 *       email (REPORT-LIKE-MAIL.md), the sender's name as a quoted string or as RFC 2047 words of at most 75 characters,
 *       the panel's name when the settings have none, header lines of at most 78, quoted-printable parts with lines of
 *       at most 76 that decode to what was written, seven-bit only.</li>
 *   <li>The dialogue with an SMTP server (a local fake one): a whole report arrives as it was written (its text, its HTML,
 *       its subject); 251 is an acceptance; a QUIT without answer after the 250
 *       does not undo the send (before, it was a failure and the report went out again); 5xx is a refusal for good,
 *       4xx is not; the connection is closed in every case; a line starting with a dot is doubled on the wire;
 *       STARTTLS chosen and not offered stops before anything is sent.</li>
 *   <li>The checks of the settings: clear text with a password only towards this machine, the sender's name, the
 *       addresses.</li>
 * </ol>
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.ReportMailTest
 */
public class ReportMailTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final ZoneId ROME = ZoneId.of("Europe/Rome");

    static ZonedDateTime at(String local) {
        return java.time.LocalDateTime.parse(local).atZone(ROME);
    }

    static String utc(String local) {
        return at(local).toInstant().toString();
    }

    static boolean due(String freq, int hour, String last, String tried, String outcome, String now) {
        return PeriodicReport.isTime(freq, String.valueOf(hour), last, tried, outcome, at(now));
    }

    public static void main(String[] args) throws Exception {
        schedule();
        message();
        dialogue();
        settings();
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void schedule() {
        System.out.println("== 1. When it goes out ==");
        String ok = PeriodicReport.SUCCEEDED;
        // 2026-11-23 is a Monday.
        String monday = utc("2026-11-23T07:02");
        check("weekly, sent Monday 07:02: not on Sunday at 07:17 (six days later, as before)", !due("weekly", 7, monday, monday, ok, "2026-11-29T07:17"));
        check("  not on Monday at 06:59", !due("weekly", 7, monday, monday, ok, "2026-11-30T06:59"));
        check("  yes on Monday at 07:00", due("weekly", 7, monday, monday, ok, "2026-11-30T07:00"));
        check("  and not again the same Monday at 15:00", !due("weekly", 7, monday, monday, ok, "2026-11-23T15:00"));
        check("the panel was off on Monday: on Wednesday it goes out, once", due("weekly", 7, utc("2026-11-16T07:01"), "", ok, "2026-11-25T10:00"));
        String wednesday = utc("2026-11-25T10:00");
        check("  then not on Thursday, and again on the next Monday at 07:00",
                !due("weekly", 7, wednesday, wednesday, ok, "2026-11-26T10:00") && due("weekly", 7, wednesday, wednesday, ok, "2026-11-30T07:00"));
        String two = utc("2026-11-26T02:05");
        check("daily at 02:00, sent at 02:05: not at 22:05 the same day (20 hours later, as before)", !due("daily", 2, two, two, ok, "2026-11-26T22:05"));
        check("  yes the next day at 02:00", due("daily", 2, two, two, ok, "2026-11-27T02:00"));
        String first = utc("2026-11-01T07:01");
        check("monthly, sent on the 1st: not on the 30th (29 days later, as before)", !due("monthly", 7, first, first, ok, "2026-11-30T09:00"));
        check("  yes on the 1st of the next month at 07:00", due("monthly", 7, first, first, ok, "2026-12-01T07:00"));
        check("never sent: at the hour of the current period", due("weekly", 7, "", "", "", "2026-11-26T10:00"));

        System.out.println();
        String tried = utc("2026-11-23T08:00");
        check("a failure at 08:00: not at 10:00", !due("weekly", 7, "", tried, PeriodicReport.FAILED + "timeout", "2026-11-23T10:00"));
        check("  yes at 14:00, six hours later", due("weekly", 7, "", tried, PeriodicReport.FAILED + "timeout", "2026-11-23T14:00"));
        check("a refusal for good (5xx) on Monday: not on Tuesday, though more than six hours passed",
                !due("weekly", 7, "", tried, PeriodicReport.REFUSED + "550 no such user", "2026-11-24T09:00"));
        check("  yes on the next Monday", due("weekly", 7, "", tried, PeriodicReport.REFUSED + "550 no such user", "2026-11-30T07:00"));
        check("a send interrupted by a stop of the panel: not at once after the restart", !due("weekly", 7, "", tried, PeriodicReport.SENDING, "2026-11-23T08:05"));
        check("  but six hours later, as a failure", due("weekly", 7, "", tried, PeriodicReport.SENDING, "2026-11-23T14:01"));
        check("the value of an earlier version (local time, no zone): read as the server's time",
                !due("weekly", 7, "2026-11-23T07:02:00", "2026-11-23T07:02:00", ok, "2026-11-29T07:17")
                        && due("weekly", 7, "2026-11-23T07:02:00", "2026-11-23T07:02:00", ok, "2026-11-30T07:01"));
        check("an unreadable value: it is not a reason never to send", due("weekly", 7, "yesterday", "", ok, "2026-11-30T07:01"));
        // 2027-03-28: in Rome 02:00 does not exist (the clocks go from 02:00 to 03:00).
        boolean dst;
        try {
            dst = due("daily", 2, utc("2027-03-27T02:00"), "", ok, "2027-03-28T03:10") && !due("daily", 2, utc("2027-03-27T02:00"), "", ok, "2027-03-28T01:30");
        } catch (RuntimeException e) {
            dst = false;
        }
        check("daily at 02:00 on the night summer time starts (02:00 does not exist): at 03:00, no error", dst);
        check("a clock that went back (the last send is in the future): nothing goes out",
                !due("daily", 7, utc("2026-12-01T07:00"), "", ok, "2026-11-30T08:00"));
    }

    static SmtpClient.Settings settings(int port) {
        SmtpClient.Settings s = new SmtpClient.Settings();
        s.host = "127.0.0.1";
        s.port = port;
        s.security = "none";
        s.sender = "panel@example.com";
        s.senderName = "";
        return s;
    }

    /** RFC 2045 quoted-printable decoding, for the check. */
    static String decodeQp(String qp) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String t = qp.replace("=\r\n", "");
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '=' && i + 2 < t.length()) {
                out.write(Integer.parseInt(t.substring(i + 1, i + 3), 16));
                i += 2;
            } else {
                out.write(c);
            }
        }
        return out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    /** The body of one part of a multipart message: after its headers, without the CRLF before the next boundary. */
    static String partBody(String part) {
        String p = part.substring(part.indexOf("\r\n\r\n") + 4);
        return p.endsWith("\r\n") ? p.substring(0, p.length() - 2) : p;
    }

    static void message() {
        System.out.println("\n== 2. The message ==");
        SmtpClient.Settings s = settings(25);
        s.senderName = "Web panel, Rome";
        String body = "What to do:\n - update 3 packages; the newest version is already in the catalog (cafe, naive, Zoe)\n"
                + ".a line that starts with a dot\n" + "x".repeat(300) + "\nend with a space \n";
        String html = "<p>caf\u00e9, na\u00efve, Zo\u00eb</p>\n<p>" + "y".repeat(200) + "</p>";
        String m = SmtpClient.composeMessage(s, "admin@example.com",
                new PanelMail.Message("[web1] All good - 2026-11-26", body, html, "en"), "Web control panel (web1)");
        String head = m.substring(0, m.indexOf("\r\n\r\n"));
        check("the name with a comma as a quoted string: one sender, not two", head.contains("\r\nFrom: \"Web panel, Rome\" <panel@example.com>")
                || head.startsWith("From: \"Web panel, Rome\" <panel@example.com>"));
        check("no name in the settings: the panel's, with the server (as DaemoxCP Mail)",
                SmtpClient.composeMessage(settings(25), "admin@example.com", new PanelMail.Message("x", "x", "x", "en"), "Web control panel (web1)")
                        .startsWith("From: \"Web control panel (web1)\" <panel@example.com>\r\n"));
        check("Auto-Submitted, X-Auto-Response-Suppress, Content-Language, Message-ID",
                head.contains("\r\nAuto-Submitted: auto-generated") && head.contains("\r\nX-Auto-Response-Suppress: All")
                        && head.contains("\r\nContent-Language: en") && head.contains("\r\nMessage-ID: <") && head.contains("@example.com>"));
        java.util.regex.Matcher bm = java.util.regex.Pattern.compile("boundary=\"([^\"]+)\"").matcher(head);
        check("multipart/alternative with its boundary", head.contains("Content-Type: multipart/alternative;") && bm.find());
        String[] parts = m.split("--" + java.util.regex.Pattern.quote(bm.group(1)));
        check("  two parts and the closing", parts.length == 4 && parts[3].startsWith("--"));
        check("  first the text, then the HTML (programs show the last one they can read)",
                parts[1].contains("Content-Type: text/plain; charset=UTF-8") && parts[2].contains("Content-Type: text/html; charset=UTF-8")
                        && parts[1].contains("Content-Transfer-Encoding: quoted-printable") && parts[2].contains("Content-Transfer-Encoding: quoted-printable"));
        check("no header line over 78 characters", head.lines().allMatch(l -> l.length() <= 78));
        check("no line of the message over 76 characters but the headers' 78", m.lines().allMatch(l -> l.length() <= 78)
                && java.util.Arrays.stream(partBody(parts[1]).split("\r\n", -1)).allMatch(l -> l.length() <= 76)
                && java.util.Arrays.stream(partBody(parts[2]).split("\r\n", -1)).allMatch(l -> l.length() <= 76));
        check("seven-bit only, lines ended by CRLF", m.chars().allMatch(c -> c < 128) && !m.replace("\r\n", "").contains("\n"));
        check("the text decodes to what was written, the long line and the final space included", decodeQp(partBody(parts[1])).equals(body));
        check("the HTML decodes to what was written, accents included", decodeQp(partBody(parts[2])).equals(html));
        check("a line starting with a dot is left to the dialogue (doubled on the wire, part 3), not changed here",
                decodeQp(partBody(parts[1])).contains("\n.a line that starts with a dot\n"));
        s.senderName = "Panel of Zo\u00eb, H\u00f6chst\u00e4dt an der Donau and the villages around it in Bavaria";
        String m2 = SmtpClient.composeMessage(s, "admin@example.com", new PanelMail.Message(
                "Report: caf\u00e9, na\u00efve fa\u00e7ade, d\u00e9j\u00e0 vu, Z\u00fcrich: nothing to do today nor tomorrow", "x", "y", "en"), "z");
        String h2 = m2.substring(0, m2.indexOf("\r\n\r\n"));
        java.util.regex.Matcher words = java.util.regex.Pattern.compile("=\\?UTF-8\\?B\\?[A-Za-z0-9+/=]+\\?=").matcher(h2);
        int n = 0;
        boolean short75 = true;
        while (words.find()) { n++; if (words.group().length() > 75) short75 = false; }
        check("an accented name and subject: RFC 2047 words of at most 75 characters (" + n + ")", n >= 4 && short75);
        check("  folded: no header line over 78", h2.lines().allMatch(l -> l.length() <= 78));
        StringBuilder decoded = new StringBuilder();
        java.util.regex.Matcher w2 = java.util.regex.Pattern.compile("=\\?UTF-8\\?B\\?([A-Za-z0-9+/=]+)\\?=").matcher(h2.substring(h2.indexOf("Subject:")));
        ByteArrayOutputStream subjectBytes = new ByteArrayOutputStream();
        while (w2.find()) subjectBytes.writeBytes(java.util.Base64.getDecoder().decode(w2.group(1)));
        decoded.append(subjectBytes.toString(StandardCharsets.UTF_8));
        check("  and the subject decodes back whole, no character cut in two",
                decoded.toString().startsWith("Report: caf\u00e9, na\u00efve fa\u00e7ade, d\u00e9j\u00e0 vu, Z\u00fcrich: nothing to do today nor tomorrow"));
        check("a newline in the subject does not open a new header", !SmtpClient.composeMessage(settings(25), "admin@example.com",
                new PanelMail.Message("x\r\nBcc: someone@example.com", "x", "y", "en"), "z").contains("\r\nBcc:"));
    }

    /** A fake SMTP server for one connection: the reply to each command comes from the script. */
    static final class FakeServer implements AutoCloseable {
        final ServerSocket server;
        final List<String> received = new ArrayList<>();
        final AtomicBoolean clientClosed = new AtomicBoolean();
        final Thread thread;

        FakeServer(Function<String, String> script) throws Exception {
            server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            thread = new Thread(() -> {
                try (Socket c = server.accept()) {
                    c.setSoTimeout(15000);
                    BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
                    OutputStream out = c.getOutputStream();
                    out.write("220 fake.test ESMTP\r\n".getBytes(StandardCharsets.UTF_8));
                    boolean data = false;
                    String line;
                    while ((line = in.readLine()) != null) {
                        received.add(line);
                        if (data) {
                            if (!line.equals(".")) continue;
                            data = false;
                            line = "<end of data>";
                        }
                        String reply = script.apply(line);
                        if (reply == null) return;                    // hang up without answering
                        if (reply.startsWith("354")) data = true;
                        out.write((reply + "\r\n").getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                    // The client hung up first: it closed the connection.
                    clientClosed.set(true);
                } catch (Exception ignored) {
                    // the test reads what arrived
                }
            });
            thread.start();
        }

        int port() { return server.getLocalPort(); }

        @Override
        public void close() throws Exception {
            thread.join(20000);
            server.close();
        }
    }

    static Function<String, String> script(Map<String, String> special) {
        return line -> {
            for (Map.Entry<String, String> e : special.entrySet()) if (line.startsWith(e.getKey())) return e.getValue();
            if (line.startsWith("EHLO")) return "250-fake.test\r\n250 SIZE 10240000";
            if (line.startsWith("MAIL FROM")) return "250 sender ok";
            if (line.startsWith("RCPT TO")) return "250 recipient ok";
            if (line.equals("DATA")) return "354 go ahead";
            if (line.equals("<end of data>")) return "250 2.0.0 queued as ABC123";
            if (line.equals("QUIT")) return "221 bye";
            return "500 unexpected";
        };
    }

    /** A message for the dialogue: its content does not matter there. */
    static PanelMail.Message mail(String text) {
        return new PanelMail.Message("subject", text, "<p>body</p>", "en");
    }

    static void dialogue() throws Exception {
        System.out.println("\n== 3. The dialogue with an SMTP server ==");
        try (FakeServer f = new FakeServer(line -> line.equals("QUIT") ? null : script(Map.of("RCPT TO", "251 user not local; will forward")).apply(line))) {
            var r = SmtpClient.send(settings(f.port()), "admin@example.com", mail("line one\n.a dot line\nline three\n"));
            f.close();
            check("251 to RCPT is an acceptance, and a QUIT the server never answers does not undo the send: success",
                    r.optBoolean("success") && r.optString("finalReply").startsWith("250"));
            check("  the line starting with a dot was doubled on the wire, and QUIT was sent", f.received.contains("..a dot line")
                    && f.received.contains("QUIT"));
        }
        // A whole report, as the panel sends it: what arrives on the wire, with its dots taken back, is the message.
        try (FakeServer f = new FakeServer(script(Map.of()))) {
            PanelMail.Message report = ReportMail.message(new ReportMail.Context("en", "web.example.org", "admin@example.com", true,
                    "weekly", ZonedDateTime.now()), PanelMailTest.data(PanelMailTest.four()));
            var r = SmtpClient.send(settings(f.port()), "admin@example.com", report);
            f.close();
            int from = f.received.indexOf("DATA") + 1, to = f.received.lastIndexOf(".");
            String wire = String.join("\r\n", f.received.subList(from, Math.max(from, to)).stream()
                    .map(l -> l.startsWith("..") ? l.substring(1) : l).toList()) + "\r\n";
            int end = wire.indexOf("\r\n\r\n");
            String head = end < 0 ? "" : wire.substring(0, end);
            java.util.regex.Matcher bm = java.util.regex.Pattern.compile("boundary=\"([^\"]+)\"").matcher(head);
            String[] parts = bm.find() ? wire.split("--" + java.util.regex.Pattern.quote(bm.group(1))) : new String[0];
            check("a whole report through the dialogue: accepted, and what arrived decodes to its text and its HTML",
                    r.optBoolean("success") && parts.length == 4
                            && decodeQp(partBody(parts[1])).equals(report.text()) && decodeQp(partBody(parts[2])).equals(report.html()));
            String subject = null;
            for (String l : head.replace("\r\n ", " ").split("\r\n")) if (l.startsWith("Subject: ")) subject = l.substring(9);
            check("  its subject arrived whole, folded within 78 columns", report.subject().equals(subject)
                    && head.lines().allMatch(l -> l.length() <= 78));
        }
        try (FakeServer f = new FakeServer(script(Map.of("RCPT TO", "550 5.1.1 no such user")))) {
            var r = SmtpClient.send(settings(f.port()), "nobody@example.com", mail("body"));
            f.close();
            check("550 to RCPT: not sent, refused for good (permanent), and the connection closed",
                    !r.optBoolean("success") && r.optBoolean("permanent") && f.clientClosed.get());
        }
        try (FakeServer f = new FakeServer(script(Map.of("RCPT TO", "451 4.7.1 try again later")))) {
            var r = SmtpClient.send(settings(f.port()), "admin@example.com", mail("body"));
            f.close();
            check("451 to RCPT: not sent, not permanent (it is retried), and the connection closed",
                    !r.optBoolean("success") && !r.optBoolean("permanent") && f.clientClosed.get());
        }
        try (FakeServer f = new FakeServer(script(Map.of()))) {
            SmtpClient.Settings s = settings(f.port());
            s.security = "starttls";
            var r = SmtpClient.send(s, "admin@example.com", mail("body"));
            f.close();
            check("STARTTLS chosen and not offered: it stops before MAIL FROM, and says why",
                    !r.optBoolean("success") && f.received.stream().noneMatch(l -> l.startsWith("MAIL FROM")) && !r.optString("error").isEmpty());
        }
        SmtpClient.Settings s = settings(1);
        s.host = "127.0.0.1";
        var r = SmtpClient.send(s, "admin@example.com", mail("body"));
        check("no server listening: not sent, the reason in words (not a Java class name)",
                !r.optBoolean("success") && !r.optString("error").contains("Exception"));
    }

    static void settings() {
        System.out.println("\n== 4. The settings ==");
        SmtpClient.Settings s = settings(25);
        s.host = "smtp.example.com";
        s.user = "panel";
        s.password = "secret";
        check("clear text with a user towards another machine: refused at every send, not only when saving", s.validation() != null);
        s.host = "127.0.0.1";
        check("  towards this machine: allowed", s.validation() == null);
        check("the sender's name: letters, digits, spaces and . , - ' ( ) & _",
                SmtpClient.isValidSenderName("Web panel, Rome (2)") && SmtpClient.isValidSenderName(""));
        check("  no accents, no quotes, no angle brackets, no double spaces, no space at the ends, at most 64",
                !SmtpClient.isValidSenderName("Città") && !SmtpClient.isValidSenderName("a \"b\"") && !SmtpClient.isValidSenderName("a <b>")
                        && !SmtpClient.isValidSenderName("a  b") && !SmtpClient.isValidSenderName(" a") && !SmtpClient.isValidSenderName("x".repeat(65)));
        check("addresses: a plain one, a sub-domain, an xn-- top-level domain",
                SmtpClient.isValidEmail("admin@example.com") && SmtpClient.isValidEmail("a.b+report@mail.example.co.uk")
                        && SmtpClient.isValidEmail("admin@example.xn--p1ai"));
        check("  not a dot at either end of the local part, nor two in a row, nor a label ending with a hyphen, nor over 254",
                !SmtpClient.isValidEmail(".a@example.com") && !SmtpClient.isValidEmail("a.@example.com") && !SmtpClient.isValidEmail("a..b@example.com")
                        && !SmtpClient.isValidEmail("a@example-.com") && !SmtpClient.isValidEmail("a@" + "b".repeat(250) + ".com")
                        && !SmtpClient.isValidEmail("a@example") && !SmtpClient.isValidEmail("a b@example.com"));
    }
}
