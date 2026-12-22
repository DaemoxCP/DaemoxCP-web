package org.daemoxcp.web.system;

import org.json.JSONObject;
import org.daemoxcp.web.i18n.I18n;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * A minimal SMTP client, for the panel that must send itself a report from a server that
 * <strong>does not</strong> have its own mail.
 *
 * <h2>Why written by hand</h2>
 * The mail panel delivers with {@code sendmail(1)}: it runs on the mail server, so it has no
 * credentials to guard and the message goes out signed like any other. Here there is
 * nothing like that: this is a web server, it has no mail, and the only way is to rely on
 * someone else's SMTP server with the credentials supplied by whoever installs the panel.
 *
 * <p>A library would have done the same work, but it would also have <strong>hidden the
 * dialogue</strong>: when a send fails, the question is always "at which command did it
 * stop and what did the server answer", and a library answers with a translated exception.
 * Here the complete dialogue comes back line by line — with the password replaced — because
 * a message like "I did not manage it" is a dead end.
 *
 * <h2>The three security modes, and what they really mean</h2>
 * <ul>
 *   <li><strong>tls</strong> (usually port 465): the connection is encrypted from the first
 *       byte.</li>
 *   <li><strong>starttls</strong> (usually 587): it starts in clear text and switches to TLS with
 *       the STARTTLS command. If the server does not offer it, <strong>it stops</strong>: going on
 *       would mean sending the password in clear text over a connection believed to be secure,
 *       and that is exactly the situation in which nobody notices.</li>
 *   <li><strong>none</strong>: clear text. It only makes sense towards
 *       {@code 127.0.0.1}, and the panel says so instead of letting it be chosen silently.</li>
 * </ul>
 *
 * <p>The SMTP server's certificate <strong>is verified</strong> by Java's trust store:
 * there is no option to ignore it. A TLS that verifies nobody protects against whoever
 * listens but not against whoever gets in the middle, and it would be yet another green
 * light that measures nothing.
 *
 * <h2>The message</h2>
 * The body goes out as quoted-printable (RFC 2045): seven-bit lines of at most 76 characters, whatever the server
 * announces. Italian has accented letters, and sending eight-bit bytes to a server that did not announce 8BITMIME,
 * or a line of a thousand characters (a long list of advisories), is what gets a message mangled or refused on the
 * way. The sender's name goes out as a quoted string, or as RFC 2047 encoded words of at most 75 characters.
 *
 * <h2>When it counts as sent</h2>
 * When the server answers 250 to the end of the message: from that moment it has it. What happens after (QUIT not
 * answered, the connection closed) no longer changes that: before 26/11/2026 it counted as a failure, and the report
 * went out again six hours later. The answer to the end of the message is waited for up to ten minutes, as RFC 5321
 * (4.5.3.2.6) asks: a busy server that scans the message takes time, and giving up early means sending it twice.
 *
 * <p>Sources: RFC 5321 (SMTP), RFC 3207 (STARTTLS), RFC 4954 (AUTH), RFC 2045 (quoted-printable), RFC 2047
 * (non-ASCII headers), RFC 5322 (the message).
 */
public final class SmtpClient {

    private SmtpClient() { }

    /** How long to wait for a reply line before saying the server is not answering. */
    private static final int TIMEOUT_MS = 30000;
    /** The answer to the end of the message: ten minutes (RFC 5321, 4.5.3.2.6). */
    static int dataEndTimeoutMs = 10 * 60 * 1000;

    // ---------- the dialogue ----------

    /**
     * A complete send, from the connection to QUIT.
     *
     * @return {@code success}, {@code dialog} (the line-by-line transcript, password replaced), and if it went wrong
     *         {@code error} with the exact step at which it stopped, and {@code permanent} when the server refused for
     *         good (a 5xx reply: the same message would be refused again)
     */
    public static JSONObject send(Settings settings, String recipient, PanelMail.Message message) {
        StringBuilder log = new StringBuilder();
        JSONObject r = new JSONObject();
        Socket s = null;
        try {
            String error = settings.validation();
            if (error != null) return r.put("success", false).put("error", error).put("dialog", "").put("permanent", true);
            if (!isValidEmail(recipient)) return r.put("success", false).put("error", I18n.tr("server.report.sendNow.1")).put("dialog", "")
                    .put("permanent", true);

            log.append(I18n.tr("server.smtp.log.connect", java.util.Map.of("host", String.valueOf(settings.host), "port", String.valueOf(settings.port), "sec", String.valueOf(settings.security)))).append('\n');

            Socket raw = connect(settings.host, settings.port, TIMEOUT_MS);
            s = raw;
            log.append("* ").append(raw.getInetAddress().getHostAddress()).append('\n');
            raw.setSoTimeout(TIMEOUT_MS);
            if ("tls".equals(settings.security)) {
                s = wrapTls(raw, settings.host, settings.port);
                log.append(I18n.tr("server.smtp.log.tlsFirst"))
                   .append(((SSLSocket) s).getSession().getProtocol()).append(' ')
                   .append(((SSLSocket) s).getSession().getCipherSuite()).append('\n');
            }

            Dialog d = new Dialog(s, log);
            d.readGreeting();
            String ehlo = d.command("EHLO " + settings.ehlo(), 250);

            if ("starttls".equals(settings.security)) {
                if (!extensions(ehlo).containsKey("STARTTLS"))
                    return r.put("success", false).put("dialog", log.toString()).put("permanent", true)
                            .put("error", I18n.tr("server.smtp.send.1"));
                d.command("STARTTLS", 220);
                s = wrapTls(s, settings.host, settings.port);
                log.append(I18n.tr("server.smtp.log.tlsStarttls"))
                   .append(((SSLSocket) s).getSession().getProtocol()).append(' ')
                   .append(((SSLSocket) s).getSession().getCipherSuite()).append('\n');
                d = new Dialog(s, log);
                // After STARTTLS the EHLO must be redone: the extensions announced before no
                // longer count (RFC 3207), and AUTH often appears only after encryption.
                ehlo = d.command("EHLO " + settings.ehlo(), 250);
            }

            if (!settings.user.isEmpty()) {
                authenticate(d, ehlo, settings, log);
            } else {
                log.append(I18n.tr("server.smtp.log.noUser")).append('\n');
            }

            d.command("MAIL FROM:<" + settings.sender + ">", 250);
            // 251: "not local, will forward" is an acceptance too (RFC 5321, 4.2.2).
            d.command("RCPT TO:<" + recipient + ">", 250, 251);
            d.command("DATA", 354);
            d.writeBody(composeMessage(settings, recipient, message,
                    PanelMail.senderName(message.lang(), PanelMail.serverName())));
            s.setSoTimeout(dataEndTimeoutMs);
            String accepted = d.expect(250);
            log.append(I18n.tr("server.smtp.log.accepted")).append('\n');
            // From here the server has the message: whatever QUIT does, it is sent.
            try {
                s.setSoTimeout(TIMEOUT_MS);
                d.command("QUIT", 221);
            } catch (IOException | SmtpError afterAccepted) {
                log.append(I18n.tr("server.smtp.log.quitIgnored")).append('\n');
            }
            return r.put("success", true).put("dialog", log.toString())
                    .put("finalReply", accepted)
                    .put("note", I18n.tr("server.smtp.send.2"));
        } catch (SmtpError e) {
            return r.put("success", false).put("dialog", log.toString()).put("error", e.getMessage()).put("permanent", e.code >= 500 && e.code < 600);
        } catch (Exception e) {
            return r.put("success", false).put("dialog", log.toString())
                    .put("error", I18n.tr("server.smtp.err.io", java.util.Map.of("what", networkWords(e))));
        } finally {
            if (s != null) try { s.close(); } catch (IOException ignored) { }
        }
    }

    /** A network failure in words, not as a Java class name. */
    static String networkWords(Exception e) {
        if (e instanceof java.net.SocketTimeoutException) return I18n.tr("server.smtp.err.timeout");
        if (e instanceof java.net.UnknownHostException) return I18n.tr("server.smtp.err.unknownHost");
        if (e instanceof java.net.ConnectException) return I18n.tr("server.smtp.err.refused");
        if (e instanceof javax.net.ssl.SSLHandshakeException) return I18n.tr("server.smtp.err.tls");
        return e.getClass().getSimpleName();
    }

    /**
     * Only the connection and the authentication, without sending anything.
     *
     * <p>It serves to separate two faults that look alike: "the credentials are wrong" and
     * "the message was not accepted". Without this test the whole send is retried every
     * time, and the same generic error is read every time.
     */
    public static JSONObject probe(Settings settings) {
        StringBuilder log = new StringBuilder();
        JSONObject r = new JSONObject();
        Socket s = null;
        try {
            String error = settings.validation();
            if (error != null) return r.put("success", false).put("error", error).put("dialog", "");

            log.append(I18n.tr("server.smtp.log.connect", java.util.Map.of("host", String.valueOf(settings.host), "port", String.valueOf(settings.port), "sec", String.valueOf(settings.security)))).append('\n');
            Socket raw = connect(settings.host, settings.port, TIMEOUT_MS);
            s = raw;
            log.append("* ").append(raw.getInetAddress().getHostAddress()).append('\n');
            raw.setSoTimeout(TIMEOUT_MS);
            if ("tls".equals(settings.security)) {
                s = wrapTls(raw, settings.host, settings.port);
                log.append("* TLS: ").append(((SSLSocket) s).getSession().getProtocol()).append('\n');
            }
            Dialog d = new Dialog(s, log);
            d.readGreeting();
            String ehlo = d.command("EHLO " + settings.ehlo(), 250);
            if ("starttls".equals(settings.security)) {
                if (!extensions(ehlo).containsKey("STARTTLS")) {
                    return r.put("success", false).put("dialog", log.toString())
                            .put("error", I18n.tr("server.smtp.probe.1"));
                }
                d.command("STARTTLS", 220);
                s = wrapTls(s, settings.host, settings.port);
                log.append("* TLS: ").append(((SSLSocket) s).getSession().getProtocol()).append('\n');
                d = new Dialog(s, log);
                ehlo = d.command("EHLO " + settings.ehlo(), 250);
            }
            if (settings.user.isEmpty()) {
                log.append(I18n.tr("server.smtp.log.noUser")).append('\n');
            } else {
                authenticate(d, ehlo, settings, log);
                log.append(I18n.tr("server.smtp.log.authOk")).append('\n');
            }
            d.command("QUIT", 221);
            return r.put("success", true).put("dialog", log.toString())
                    .put("note", settings.user.isEmpty()
                        ? I18n.tr("server.smtp.probe.2")
                        : I18n.tr("server.smtp.probe.3"));
        } catch (SmtpError e) {
            return r.put("success", false).put("dialog", log.toString()).put("error", e.getMessage());
        } catch (Exception e) {
            return r.put("success", false).put("dialog", log.toString())
                    .put("error", I18n.tr("server.smtp.err.io", java.util.Map.of("what", networkWords(e))));
        } finally {
            if (s != null) try { s.close(); } catch (IOException ignored) { }
        }
    }

    /**
     * The extensions announced in the reply to EHLO, as keywords and not as text.
     *
     * <p>The first version looked for {@code risposta.contains("STARTTLS")}. A server named
     * {@code senza-starttls} announces its own name in the first line, and that check said
     * yes: the panel sent STARTTLS to a server that did not offer it. It is not a lab case —
     * it happened with the first test server, by chance — and it is the same family as the
     * substring comparison that goes wrong wherever it is used instead of a real
     * comparison.
     *
     * <p>Here every {@code 250-PAROLA parametri} line becomes an entry. The first line is
     * skipped: per RFC 5321 it contains the server name and the greeting, not an extension.
     */
    static java.util.Map<String, String> extensions(String reply) {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        String[] lines = reply == null ? new String[0] : reply.split("\n");
        for (int i = 1; i < lines.length; i++) {          // line 0 is the greeting
            String t = lines[i].trim();
            if (t.length() < 5 || !t.startsWith("250")) continue;
            String rest = t.substring(4).trim();
            if (rest.isEmpty()) continue;
            int sp = rest.indexOf(' ');
            m.put((sp < 0 ? rest : rest.substring(0, sp)).toUpperCase(),
                  sp < 0 ? "" : rest.substring(sp + 1).trim());
        }
        return m;
    }

    // ---------- authentication ----------

    /**
     * AUTH PLAIN if the server announces it, otherwise AUTH LOGIN (RFC 4954).
     *
     * <p>If it announces neither, PLAIN is tried anyway: some servers announce AUTH
     * only after STARTTLS and some do not announce it at all while accepting it. Trying
     * costs one command; not trying makes the panel say "the server does not support
     * authentication" about a server that does support it.
     */
    private static void authenticate(Dialog d, String ehlo, Settings settings, StringBuilder log)
            throws IOException, SmtpError {
        // The mechanisms are the parameters of the AUTH line, not words scattered in the
        // reply: "250-SIZE 10240000" and a domain containing "login" have nothing to do
        // with it.
        String mechanisms = " " + extensions(ehlo).getOrDefault("AUTH", "").toUpperCase() + " ";
        boolean plain = mechanisms.contains(" PLAIN ");
        boolean login = mechanisms.contains(" LOGIN ");
        if (!plain && !login) {
            log.append(I18n.tr("server.smtp.log.noAuthAdvert")).append('\n');
            plain = true;
        }
        if (plain) {
            String token = Base64.getEncoder().encodeToString(
                    ("\0" + settings.user + "\0" + settings.password).getBytes(StandardCharsets.UTF_8));
            d.hiddenCommand("AUTH PLAIN " + token, "AUTH PLAIN <credentials>", 235);
        } else {
            d.command("AUTH LOGIN", 334);
            d.hiddenCommand(Base64.getEncoder().encodeToString(
                    settings.user.getBytes(StandardCharsets.UTF_8)), "<user>", 334);
            d.hiddenCommand(Base64.getEncoder().encodeToString(
                    settings.password.getBytes(StandardCharsets.UTF_8)), "<password>", 235);
        }
    }

    // ---------- the message ----------

    /**
     * The whole message (REPORT-LIKE-MAIL.md, stage 1, as DaemoxCP Mail's PanelMail): multipart/alternative with the text
     * and the HTML of the same email, both quoted-printable. {@code defaultSenderName} when the settings name nobody
     * ("Web control panel (server)").
     */
    static String composeMessage(Settings settings, String recipient, PanelMail.Message m, String defaultSenderName) {
        // "=_" never occurs in a quoted-printable body (an "=" there is always "=3D" or a soft break), and the prefix is as
        // long as DaemoxCP Mail's "=_mcp_": with 24 hex digits the Content-Type line is 78 characters, the most RFC 5322 wants.
        String boundary = "=_wcp_" + java.util.HexFormat.of().formatHex(randomBytes(12));
        StringBuilder b = new StringBuilder(m.text().length() * 2 + m.html().length() * 2 + 1024);
        String name = settings.senderName.isEmpty() ? defaultSenderName : settings.senderName;
        b.append(fold("From: " + phrase(name) + " <" + settings.sender + ">")).append("\r\n")
         .append("To: ").append(recipient).append("\r\n")
         .append(fold("Subject: " + unstructured(m.subject()))).append("\r\n")
         .append("Date: ").append(java.time.ZonedDateTime.now().format(
                 java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)).append("\r\n")
         .append("Message-ID: <").append(java.util.UUID.randomUUID()).append('@')
         .append(settings.senderDomain()).append(">\r\n")
         .append("MIME-Version: 1.0\r\n")
         .append("Content-Language: ").append(I18n.normalize(m.lang())).append("\r\n")
         // It is not mail written by a person: automatic responders (RFC 3834) and Outlook must not reply.
         .append("Auto-Submitted: auto-generated\r\n")
         .append("X-Auto-Response-Suppress: All\r\n")
         .append("X-Mailer: " + Product.NAME + "\r\n")
         .append("Content-Type: multipart/alternative; boundary=\"").append(boundary).append("\"\r\n")
         .append("\r\n")
         .append("--").append(boundary).append("\r\n")
         .append("Content-Type: text/plain; charset=UTF-8\r\n")
         .append("Content-Transfer-Encoding: quoted-printable\r\n")
         .append("\r\n")
         .append(quotedPrintable(m.text())).append("\r\n")
         .append("--").append(boundary).append("\r\n")
         .append("Content-Type: text/html; charset=UTF-8\r\n")
         .append("Content-Transfer-Encoding: quoted-printable\r\n")
         .append("\r\n")
         .append(quotedPrintable(m.html())).append("\r\n")
         .append("--").append(boundary).append("--\r\n");
        return b.toString();
    }

    private static byte[] randomBytes(int n) {
        byte[] r = new byte[n];
        new java.security.SecureRandom().nextBytes(r);
        return r;
    }

    /** A header cannot contain non-ASCII characters: RFC 2047, kept for the callers that encode a whole value. */
    static String header2047(String s) {
        return unstructured(s);
    }

    /**
     * An unstructured value (the subject): as it is if it is printable ASCII, otherwise RFC 2047 encoded words of at most
     * 75 characters, never cutting a character in two, separated by a space (folded by {@link #fold}).
     */
    static String unstructured(String s) {
        if (s == null) return "";
        if (s.chars().allMatch(c -> c >= 32 && c < 127)) return s;
        return encodedWords(s);
    }

    /**
     * The display name in From (a "phrase", RFC 5322 3.2.5): printable ASCII goes as a quoted string, so a comma or a
     * colon in it is not read as a second address; anything else as RFC 2047 encoded words.
     */
    static String phrase(String s) {
        if (s == null || s.isEmpty()) return "";
        if (s.chars().allMatch(c -> c >= 32 && c < 127))
            return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        return encodedWords(s);
    }

    /** RFC 2047 "B" words of at most 75 characters: at most 45 bytes of UTF-8 each, whole characters only. */
    static String encodedWords(String s) {
        StringBuilder out = new StringBuilder();
        StringBuilder chunk = new StringBuilder();
        int bytes = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            String c = new String(Character.toChars(cp));
            int n = c.getBytes(StandardCharsets.UTF_8).length;
            if (bytes + n > 45) {
                out.append(out.length() == 0 ? "" : " ").append(word(chunk.toString()));
                chunk.setLength(0);
                bytes = 0;
            }
            chunk.append(c);
            bytes += n;
            i += Character.charCount(cp);
        }
        if (chunk.length() > 0) out.append(out.length() == 0 ? "" : " ").append(word(chunk.toString()));
        return out.toString();
    }

    private static String word(String s) {
        return "=?UTF-8?B?" + Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8)) + "?=";
    }

    /** A header line folded at spaces so that no line passes 78 characters (RFC 5322 2.1.1, 2.2.3). */
    static String fold(String header) {
        if (header.length() <= 78) return header;
        StringBuilder out = new StringBuilder();
        int lineStart = 0, lastSpace = -1;
        for (int i = 0; i < header.length(); i++) {
            if (header.charAt(i) == ' ' && i > lineStart) lastSpace = i;
            if (i - lineStart >= 78 && lastSpace > lineStart) {
                out.append(header, lineStart, lastSpace).append("\r\n");
                lineStart = lastSpace;      // the space starts the continuation line
                lastSpace = -1;
            }
        }
        return out.append(header.substring(lineStart)).toString();
    }

    /**
     * The body as quoted-printable (RFC 2045 6.7): UTF-8, CRLF line ends, "=" and every byte outside printable ASCII as
     * =XX, a space or tab at the end of a line encoded, soft line breaks so that no line passes 76 characters.
     */
    static String quotedPrintable(String body) {
        StringBuilder out = new StringBuilder();
        String[] lines = body.replace("\r\n", "\n").split("\n", -1);
        for (int li = 0; li < lines.length; li++) {
            byte[] b = lines[li].getBytes(StandardCharsets.UTF_8);
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < b.length; i++) {
                int c = b[i] & 0xFF;
                boolean last = i == b.length - 1;
                String piece = (c >= 33 && c <= 126 && c != '=') || ((c == ' ' || c == '\t') && !last)
                        ? String.valueOf((char) c) : String.format("=%02X", c);
                if (line.length() + piece.length() > 75) {
                    out.append(line).append("=\r\n");
                    line.setLength(0);
                }
                line.append(piece);
            }
            out.append(line);
            if (li < lines.length - 1) out.append("\r\n");
        }
        return out.toString();
    }

    // ---------- TLS ----------

    private static SSLSocket wrapTls(Socket plain, String host, int port) throws IOException {
        SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
        SSLSocket ssl = (SSLSocket) f.createSocket(plain, host, port, true);
        ssl.setUseClientMode(true);
        // Server name verification is not automatic on a socket created this way: without
        // this, a certificate valid for another domain would be accepted.
        javax.net.ssl.SSLParameters p = ssl.getSSLParameters();
        p.setEndpointIdentificationAlgorithm("HTTPS");
        ssl.setSSLParameters(p);
        ssl.setSoTimeout(TIMEOUT_MS);
        ssl.startHandshake();
        return ssl;
    }

    // ---------- mechanics of the dialogue ----------

    private static final class SmtpError extends Exception {
        /** The server's reply code, or 0 when there was none (a closed connection, a line without a code). */
        final int code;
        SmtpError(String m) { this(m, 0); }
        SmtpError(String m, int code) { super(m); this.code = code; }
    }

    private static final class Dialog {
        private final BufferedReader in;
        private final OutputStream out;
        private final StringBuilder log;
        private final Socket socket;

        Dialog(Socket s, StringBuilder log) throws IOException {
            this.socket = s;
            this.in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            this.out = s.getOutputStream();
            this.log = log;
        }

        void readGreeting() throws IOException, SmtpError { expect(220); }

        String command(String c, int... expected) throws IOException, SmtpError {
            return hiddenCommand(c, c, expected);
        }

        /** Like command(), but the log shows {@code shown} instead of the real one. */
        String hiddenCommand(String real, String shown, int... expected) throws IOException, SmtpError {
            log.append("> ").append(shown).append('\n');
            out.write((real + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            return expect(expected);
        }

        void writeBody(String message) throws IOException {
            // A dot at the start of a line: it must be doubled, otherwise it ends the
            // message halfway (RFC 5321, transparency).
            StringBuilder b = new StringBuilder();
            for (String line : message.split("\r\n", -1)) {
                if (line.startsWith(".")) b.append('.');
                b.append(line).append("\r\n");
            }
            b.append(".\r\n");
            log.append("> [").append(I18n.tr("server.smtp.log.msgBytes", java.util.Map.of("n", String.valueOf(message.getBytes(StandardCharsets.UTF_8).length)))).append("]\n> .\n");
            out.write(b.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        /**
         * Reads a reply, including multi-line ones (RFC 5321: the hyphen after the
         * code means "there is more").
         */
        String expect(int... expected) throws IOException, SmtpError {
            StringBuilder all = new StringBuilder();
            while (true) {
                String line = in.readLine();
                if (line == null) {
                    log.append("< [").append(I18n.tr("server.smtp.log.closed")).append("]\n");
                    throw new SmtpError(all.length() == 0
                            ? I18n.tr("server.smtp.err.closed")
                            : I18n.tr("server.smtp.err.closedAfter", java.util.Map.of("out", String.valueOf(all.toString().trim()))));
                }
                log.append("< ").append(line).append('\n');
                all.append(line).append('\n');
                if (line.length() >= 4 && line.charAt(3) == '-') continue;
                break;
            }
            String before = all.toString().trim();
            int replyCode;
            try { replyCode = Integer.parseInt(before.substring(0, 3)); }
            catch (Exception e) {
                throw new SmtpError(I18n.tr("server.smtp.err.noCode", java.util.Map.of("line", String.valueOf(before))));
            }
            for (int e : expected) if (replyCode == e) return before;
            throw new SmtpError(I18n.tr("server.smtp.err.unexpected", java.util.Map.of("code", String.valueOf(replyCode),
                    "exp", String.valueOf(expected[0]), "line", String.valueOf(before))), replyCode);
        }

        void closeQuietly() {
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    // ---------- the settings, with their validation ----------

    /** What is needed to talk to someone else's SMTP server. */
    public static final class Settings {
        public String host = "", security = "starttls", user = "", password = "";
        public String sender = "", senderName = "";
        public int port = 587;

        public String ehlo() {
            // The name the panel introduces itself with. An EHLO with a made-up name is
            // refused by quite a few servers: the machine's real name is used.
            String h = SystemStatus.run("hostname", 10).output().trim();
            return h.isEmpty() || h.indexOf(' ') >= 0 ? "localhost" : h;
        }

        public String senderDomain() {
            int a = sender.indexOf('@');
            return a > 0 && a + 1 < sender.length() ? sender.substring(a + 1) : "localhost";
        }

        /** The reason why it cannot even be tried, or null if it can. */
        public String validation() {
            if (host.isEmpty()) return I18n.tr("server.smtp.validation.1");
            // A name, an IPv4 or an IPv6 address: anything else refused (r4), not only a new line.
            if (org.daemoxcp.web.util.HostLiteral.field(host) == null) return I18n.tr("server.smtp.badHost");
            if (port < 1 || port > 65535) return I18n.tr("server.smtp.validation.2");
            if (!java.util.List.of("tls", "starttls", "none").contains(security))
                return I18n.tr("server.smtp.validation.3");
            if (!isValidEmail(sender)) return I18n.tr("server.smtp.validation.4");
            // A password without a user is not sent anywhere: say so, instead of
            // connecting without authenticating and finding out later that the server refuses.
            if (user.isEmpty() && !password.isEmpty())
                return I18n.tr("server.smtp.validation.5");
            for (String v : new String[]{user, password, sender, senderName})
                if (v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0 || v.indexOf('\0') >= 0)
                    return I18n.tr("server.smtp.validation.6");
            // In clear text towards a machine that is not this one: refused here, at every send, and not only when the
            // settings are saved (a value written before that check, or by the migration of the old "nessuna").
            if ("none".equals(security) && !user.isEmpty() && !isLocal(host))
                return I18n.tr("server.report.saveSettings.8", java.util.Map.of("host", String.valueOf(host)));
            return null;
        }
    }

    /** This machine: the only place where clear text is acceptable. ::1 however it is written. */
    static boolean isLocal(String host) {
        return "127.0.0.1".equals(host) || "::1".equals(org.daemoxcp.web.util.HostLiteral.ipv6(host)) || "localhost".equalsIgnoreCase(host);
    }

    /**
     * The connection to the mail server, trying the other family when the first does not answer (26/11/2026).
     *
     * <p>Java connects to the first address of the name, and only that one. A mail server whose IPv6 is closed (a
     * DaemoxCP Mail sending over IPv6 only answers "no" to whoever comes in over IPv6) or a family that does not work
     * from here left the report unsent while the other family worked. Now: the first address of each family, in the
     * resolver's order, each with the same timeout.
     */
    static Socket connect(String host, int port, int timeoutMs) throws IOException {
        return connectFirst(attempts(java.net.InetAddress.getAllByName(host)), port, timeoutMs);
    }

    /** The first address of each family, in the order given. Pure. */
    static java.util.List<java.net.InetAddress> attempts(java.net.InetAddress[] all) {
        java.util.List<java.net.InetAddress> out = new java.util.ArrayList<>();
        boolean v4 = false, v6 = false;
        for (java.net.InetAddress a : all) {
            boolean six = a instanceof java.net.Inet6Address;
            if (six ? v6 : v4) continue;
            out.add(a);
            if (six) v6 = true; else v4 = true;
        }
        return out;
    }

    /** The first address that accepts the connection; the last error when none does. */
    static Socket connectFirst(java.util.List<java.net.InetAddress> addresses, int port, int timeoutMs) throws IOException {
        IOException last = null;
        for (java.net.InetAddress a : addresses) {
            Socket raw = new Socket();
            try {
                raw.connect(new InetSocketAddress(a, port), timeoutMs);
                return raw;
            } catch (IOException e) {
                last = e;
                try { raw.close(); } catch (IOException ignored) { /* closing a socket that never connected */ }
            }
        }
        throw last != null ? last : new java.net.UnknownHostException("no address");
    }

    /**
     * The sender's display name: letters and digits, a space between words, and . , - ' ( ) &amp; _ (rule r4: a whitelist,
     * printable ASCII only), 1 to 64 characters, no space at either end. Empty means the panel's own name.
     */
    public static boolean isValidSenderName(String s) {
        return s != null && (s.isEmpty() || s.matches("[A-Za-z0-9.,'()&_-]+( [A-Za-z0-9.,'()&_-]+)*") && s.length() <= 64);
    }

    /**
     * An address usable as sender or recipient: rule r4's profile email (InputProfiles.EMAIL), exactly as given. No
     * line break can be in it, as these addresses go into a header of the message. Until 06/12/2026 the local part
     * took every character RFC 5322 allows (! # $ & ' * / = ? ^ ` { | } ~ too), more than r4 does.
     */
    public static boolean isValidEmail(String s) {
        return org.daemoxcp.web.security.InputProfiles.EMAIL.fits(s);
    }
}
