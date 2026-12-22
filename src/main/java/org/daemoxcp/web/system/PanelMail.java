package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The look shared by all the panel's emails: the periodic report and the codes (sign-in, confirmation of an operation,
 * change of the sign-in email). The same template as DaemoxCP Mail's (REPORT-LIKE-MAIL.md, stage 1), so that the two
 * panels' emails read the same way.
 *
 * <p>Until 21/12/2026 every email of this panel was a bare text from "Control panel", and the report's subject carried
 * hostname(1), which on a server installed from an image is often a generic name. Here are the three things every
 * email has the same:
 *
 * <ol>
 *   <li><strong>Who writes</strong>: "Web control panel (panel.example.org)", with the name the panel answers to
 *       ({@link #serverName}).</li>
 *   <li><strong>The MIME envelope</strong> ({@link SmtpClient#composeMessage}): multipart/alternative with a text part
 *       and an HTML part, both UTF-8 and quoted-printable, Content-Language, and the headers that say the message is
 *       automatic.</li>
 *   <li><strong>The look</strong>: one HTML template, with the styles inside the elements because Gmail and several
 *       other mail programs strip style sheets. No image, no external font, no link: the message reads the same
 *       everywhere and does not look like a message asking you to click.</li>
 * </ol>
 *
 * The texts are in the language files ({@code mail.*}); here there are only the form and the escaping.
 */
public final class PanelMail {

    private PanelMail() {}

    /** A ready email: subject, plain text and HTML, in the language it is written in. */
    public record Message(String subject, String text, String html, String lang) {}

    // ===================== who writes =====================

    /** The name the panel answers to (panel_host), when it is one; "" otherwise, and the emails say "web server". */
    public static String serverName() {
        return serverName(org.daemoxcp.web.webserver.WebConfig.panelHost());
    }

    /**
     * Only a host name or an IPv4 address goes in a subject and in a sender's name: a value of another shape, the
     * wildcard address or a loopback says nothing about which server wrote. hostname(1) is not asked: on a server
     * installed from an image it is "freebsd" (measured on DaemoxCP Mail's production server, 05/11/2026), and the web
     * part runs no command.
     */
    static String serverName(String panelHost) {
        String h = panelHost == null ? "" : panelHost.trim().toLowerCase(Locale.ROOT);
        if (!validHost(h) || h.equals("0.0.0.0") || h.equals("localhost") || h.startsWith("127.")) return "";
        return h;
    }

    /** A host name that may end up in a header: only letters, digits, dots and hyphens. */
    static boolean validHost(String h) {
        return h != null && h.length() <= 253 && h.matches("[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?");
    }

    /** The server in a sentence: its name, or "web server" when there is none. */
    static String serverOrUnnamed(String lang, String server) {
        return server == null || server.isEmpty() ? I18n.t(lang, "mail.report.unnamedServer") : server;
    }

    /** The sender's display name, with the server if it is known. */
    public static String senderName(String lang, String server) {
        return server == null || server.isEmpty()
                ? I18n.t(lang, "mail.common.senderNameBare")
                : I18n.t(lang, "mail.common.senderName", Map.of("server", server));
    }

    /** The long date in the email's language: "5 November 2026", "5 novembre 2026". */
    static String longDate(String lang, ZonedDateTime when) {
        return when.format(DateTimeFormatter.ofPattern(I18n.t(lang, "mail.common.datePattern"), localeOf(lang)));
    }

    /** Date and time with the time zone, in the email's language: "5 November 2026 at 20:15 CET". */
    static String longDateTime(String lang, ZonedDateTime when) {
        return when.format(DateTimeFormatter.ofPattern(I18n.t(lang, "mail.common.dateTimePattern"), localeOf(lang)));
    }

    static Locale localeOf(String lang) {
        return Locale.forLanguageTag(I18n.normalize(lang));
    }

    // ===================== the look =====================

    /** The shades of the things to do: background, border and text. Text contrast at least 4.5:1 on the background. */
    public enum Tone {
        NOW("#fef2f2", "#b91c1c", "#991b1b"),
        URGENT("#fff7ed", "#c2410c", "#9a3412"),
        TODO("#eff6ff", "#1d4ed8", "#1e40af"),
        LATER("#f3f4f6", "#6b7280", "#374151"),
        GOOD("#f0fdf4", "#15803d", "#166534");

        final String background, border, text;
        Tone(String background, String border, String text) {
            this.background = background; this.border = border; this.text = text;
        }

        /** The shade of a thing to do, from its urgency (0 right away ... 3 when possible). */
        public static Tone of(int urgency) {
            return switch (urgency) { case 0 -> NOW; case 1 -> URGENT; case 2 -> TODO; default -> LATER; };
        }
    }

    static final String FONT = "-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,Helvetica,Arial,sans-serif";
    static final String MONO = "ui-monospace,SFMono-Regular,Menlo,Consolas,'Liberation Mono',monospace";
    private static final String TEXT = "#111827", MUTED = "#4b5563", LINE = "#e5e7eb";

    public static String esc(String s) { return I18n.escapeHtml(s == null ? "" : s); }

    /**
     * The whole page: header with the panel's and the server's name, the content, the footer. "preheader" is the line
     * that Gmail and Apple Mail show in the list next to the subject: if it is missing, they show the start of the body,
     * which here would be the panel's name.
     */
    static String page(String lang, String title, String preheader, String server, String content, String footer) {
        String l = I18n.normalize(lang);
        return "<!DOCTYPE html>\n"
             + "<html lang=\"" + l + "\">\n<head>\n"
             + "<meta charset=\"UTF-8\">\n"
             + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n"
             // Light only: without this declaration some programs in dark mode invert the colours their own way, and
             // the urgency colours become unreadable.
             + "<meta name=\"color-scheme\" content=\"light\">\n"
             + "<meta name=\"supported-color-schemes\" content=\"light\">\n"
             + "<title>" + esc(title) + "</title>\n"
             + "</head>\n"
             + "<body style=\"margin:0;padding:0;background-color:#f3f4f6;color:" + TEXT + ";font-family:" + FONT + ";\">\n"
             + "<div style=\"display:none;max-height:0;overflow:hidden;opacity:0;color:transparent;font-size:1px;line-height:1px;\">"
             + esc(preheader) + "</div>\n"
             + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"background-color:#f3f4f6;\">\n"
             + "<tr><td align=\"center\" style=\"padding:24px 12px;\">\n"
             + "<table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"width:100%;max-width:640px;background-color:#ffffff;border:1px solid " + LINE + ";border-radius:8px;\">\n"
             + "<tr><td style=\"padding:20px 28px;border-bottom:1px solid " + LINE + ";\">"
             + "<p style=\"margin:0;font-family:" + FONT + ";font-size:12px;line-height:16px;font-weight:700;letter-spacing:1px;text-transform:uppercase;color:" + MUTED + ";\">"
             + esc(I18n.t(l, "mail.common.product")) + "</p>"
             + (server == null || server.isEmpty() ? ""
                : "<p style=\"margin:4px 0 0;font-family:" + FONT + ";font-size:18px;line-height:24px;font-weight:600;color:" + TEXT + ";\">" + esc(server) + "</p>")
             + "</td></tr>\n"
             + "<tr><td style=\"padding:24px 28px;font-family:" + FONT + ";font-size:15px;line-height:22px;color:" + TEXT + ";\">\n"
             + content
             + "</td></tr>\n"
             + "<tr><td style=\"padding:16px 28px;border-top:1px solid " + LINE + ";background-color:#f9fafb;border-radius:0 0 8px 8px;font-family:" + FONT + ";font-size:12px;line-height:18px;color:" + MUTED + ";\">\n"
             + footer
             + "</td></tr>\n"
             + "</table>\n"
             + "</td></tr>\n</table>\n"
             + "</body>\n</html>\n";
    }

    static String h1(String text) {
        return "<h1 style=\"margin:0 0 4px;font-family:" + FONT + ";font-size:22px;line-height:28px;font-weight:700;color:" + TEXT + ";\">" + esc(text) + "</h1>\n";
    }

    static String h2(String text) {
        return "<h2 style=\"margin:28px 0 10px;font-family:" + FONT + ";font-size:17px;line-height:24px;font-weight:700;color:" + TEXT + ";\">" + esc(text) + "</h2>\n";
    }

    static String h3(String text) {
        return "<h3 style=\"margin:20px 0 6px;font-family:" + FONT + ";font-size:14px;line-height:20px;font-weight:700;color:" + TEXT + ";\">" + esc(text) + "</h3>\n";
    }

    static String p(String text) {
        return "<p style=\"margin:0 0 12px;\">" + esc(text) + "</p>\n";
    }

    static String muted(String text) {
        return "<p style=\"margin:0 0 12px;font-size:13px;line-height:20px;color:" + MUTED + ";\">" + esc(text) + "</p>\n";
    }

    /** A highlighted status line: bold title and a sentence below. Colour is never the only signal. */
    static String banner(Tone tone, String title, String detail) {
        return "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"margin:16px 0 4px;\">"
             + "<tr><td style=\"padding:14px 16px;background-color:" + tone.background + ";border-left:4px solid " + tone.border + ";border-radius:4px;\">"
             + "<p style=\"margin:0;font-size:16px;line-height:22px;font-weight:700;color:" + tone.text + ";\">" + esc(title) + "</p>"
             + (detail == null || detail.isEmpty() ? ""
                : "<p style=\"margin:4px 0 0;font-size:14px;line-height:20px;color:" + TEXT + ";\">" + esc(detail) + "</p>")
             + "</td></tr></table>\n";
    }

    /** A thing to do: the urgency label in words, the title, the explanation and where to do it in the panel. */
    static String item(Tone tone, String label, String title, String detail, String whereLabel, String where) {
        StringBuilder b = new StringBuilder();
        b.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"margin:0 0 12px;border:1px solid ").append(LINE)
         .append(";border-left:4px solid ").append(tone.border).append(";border-radius:4px;\">")
         .append("<tr><td style=\"padding:12px 16px;\">")
         .append("<p style=\"margin:0 0 6px;\"><span style=\"display:inline-block;padding:1px 8px;border-radius:10px;background-color:")
         .append(tone.background).append(";color:").append(tone.text).append(";font-size:12px;line-height:18px;font-weight:700;\">")
         .append(esc(label)).append("</span></p>")
         .append("<p style=\"margin:0 0 4px;font-size:16px;line-height:22px;font-weight:700;color:").append(TEXT).append(";\">").append(esc(title)).append("</p>");
        if (detail != null && !detail.isEmpty() && !detail.equals(title))
            b.append("<p style=\"margin:0 0 6px;font-size:14px;line-height:20px;color:#374151;\">").append(esc(detail)).append("</p>");
        if (where != null && !where.isEmpty())
            b.append("<p style=\"margin:0;font-size:13px;line-height:18px;color:").append(MUTED).append(";\">")
             .append(esc(whereLabel)).append(" <strong style=\"color:").append(TEXT).append(";\">").append(esc(where)).append("</strong></p>");
        b.append("</td></tr></table>\n");
        return b.toString();
    }

    /**
     * A two-column data table: name and value. The first column is the row header. Its name is the heading drawn just
     * above it (the section's title), given to a screen reader as aria-label: a visible caption would say it twice.
     */
    static String facts(String name, List<String[]> rows) {
        StringBuilder b = new StringBuilder();
        b.append("<table aria-label=\"").append(esc(name)).append("\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" width=\"100%\" style=\"border-collapse:collapse;margin:0 0 4px;font-size:14px;line-height:20px;\">");
        for (String[] r : rows) {
            b.append("<tr><th scope=\"row\" style=\"text-align:left;vertical-align:top;font-weight:400;color:").append(MUTED)
             .append(";padding:5px 12px 5px 0;border-top:1px solid ").append(LINE).append(";width:40%;\">").append(esc(r[0])).append("</th>")
             .append("<td style=\"vertical-align:top;color:").append(TEXT).append(";padding:5px 0;border-top:1px solid ").append(LINE)
             .append(";word-break:break-word;\">").append(esc(r[1])).append("</td></tr>");
        }
        b.append("</table>\n");
        return b.toString();
    }

    /** A bulleted list of ready-made lines (packages, vulnerabilities). */
    static String list(List<String> lines) {
        if (lines.isEmpty()) return "";
        StringBuilder b = new StringBuilder("<ul style=\"margin:4px 0 12px;padding:0 0 0 20px;font-size:13px;line-height:20px;color:#374151;\">");
        for (String l : lines)
            b.append("<li style=\"margin:0 0 2px;font-family:").append(MONO).append(";\">").append(esc(l)).append("</li>");
        return b.append("</ul>\n").toString();
    }

    /** The one-time code, large and in fixed-width characters, easy to read and to copy. */
    static String code(String code) {
        return "<table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"margin:16px 0;\">"
             + "<tr><td style=\"padding:14px 22px;background-color:#f3f4f6;border:1px solid " + LINE + ";border-radius:6px;"
             + "font-family:" + MONO + ";font-size:30px;line-height:36px;font-weight:700;letter-spacing:6px;color:" + TEXT + ";\">"
             + esc(code) + "</td></tr></table>\n";
    }

    static String footerLine(String text) {
        return "<p style=\"margin:0 0 6px;\">" + esc(text) + "</p>\n";
    }

    // ===================== the plain text =====================

    /** The title of a plain-text section, underlined. */
    static String textHeading(String title) {
        return title + "\n" + "-".repeat(Math.min(60, Math.max(3, title.length()))) + "\n";
    }

    /**
     * Wraps at 72 columns, keeping the indentation: the plain text is read in a terminal or in a program that does not
     * show HTML, and a 300-character line there becomes a strip to scroll.
     */
    static String wrap(String text, int width, String indent) {
        return wrap(text, width, indent, indent);
    }

    /** Like wrap, with one indentation for the first line and another for the following ones (lists: "- " then aligned). */
    static String wrap(String text, int width, String first, String rest) {
        StringBuilder out = new StringBuilder();
        boolean firstLine = true;
        for (String paragraph : text.split("\n", -1)) {
            StringBuilder line = new StringBuilder(firstLine ? first : rest);
            firstLine = false;
            boolean empty = true;
            for (String word : paragraph.split(" ")) {
                if (word.isEmpty()) continue;
                if (!empty && line.length() + 1 + word.length() > width) {
                    out.append(line).append('\n');
                    line = new StringBuilder(rest);
                    empty = true;
                }
                if (!empty) line.append(' ');
                line.append(word);
                empty = false;
            }
            out.append(empty ? "" : line).append('\n');
        }
        return out.toString();
    }
}
