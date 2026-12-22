package org.daemoxcp.web.system;

import org.json.JSONObject;
import org.daemoxcp.web.i18n.I18n;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * The TLS state <em>of the MySQL server</em>: a single answer, for all the places that
 * show it.
 *
 * <p>Before, the same question was computed twice, and the two answers appeared
 * even on the same page: the Home badge derived it via JDBC, the diagnostics
 * box derived it by launching the {@code mysql} client. Two different roads to the same
 * data always diverge, and the one looked at less falls behind: here they already diverged
 * in the "unknown" case, where one said "Not determinable" and the other "n/d".
 *
 * <p>The question this class does <strong>not</strong> answer is whether the panel's
 * connection is encrypted: that is another matter, it is measured on one's own session and
 * stays where it is.
 *
 * <h2>How it is measured</h2>
 * {@code have_ssl} was <strong>removed in MySQL 8.4</strong>. The replacement valid on
 * both versions is {@code performance_schema.tls_channel_status} (since 8.0.21), which
 * says whether the main channel really has TLS active. {@code Ssl_cipher} would not
 * do: the command-line client comes in through the unix socket, so it would be empty even
 * with TLS working perfectly, and the panel would wrongly say "No".
 *
 * <p>JDBC is tried first, which is how the panel talks to MySQL on its own, and only if it
 * does not answer does it fall back to the command-line client. If neither of them answers, the
 * result says <strong>{@code measured=false}</strong>: "I could not ask" is an answer
 * different from "TLS is off", and must not resemble it.
 */
public final class MysqlTlsStatus {

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(MysqlTlsStatus.class.getName());

    private MysqlTlsStatus() { }

    /**
     * Why a way did not answer, as the pages may show it (rule r19): MySQL's error code, or the exception's kind; never its
     * text, which names sockets, paths and hosts (until 06/12/2026 it reached the Home page and the diagnostics). The
     * whole of it goes to the log.
     */
    static String kind(Exception e) {
        LOGGER.log(java.util.logging.Level.FINE, "MySQL's TLS status not read", e);
        return e instanceof java.sql.SQLException s && s.getErrorCode() > 0
                ? I18n.tr("server.tls.mysqlError", java.util.Map.of("code", s.getErrorCode())) : e.getClass().getSimpleName();
    }

    /** The variables of interest, both via JDBC and from the command line. */
    private static final String[] VARIABLES = {
        "have_ssl", "require_secure_transport", "ssl_ca", "ssl_cert", "tls_version"
    };

    /**
     * Reads the TLS state of the server.
     *
     * <p>As root, over MySQL's socket checked to be MySQL's (MysqlLocal): before it went as root over TCP to
     * 127.0.0.1:3306 accepting any certificate, so whoever held the port got the password (security review 01/12/2026).
     *
     * @param password root's password
     * @return an object with {@code measured}, {@code fonte}, {@code tlsAttivo} (the text to
     *         show: "Yes"/"No"/"n/d"), {@code tlsState} (the state to look at: enabled,
     *         broken, disabled, unknown), {@code origineValore}, the variables read and, if it
     *         could not be measured, {@code error}
     */
    public static JSONObject read(String password) {
        JSONObject jdbcResult = viaJdbc(password);
        if (jdbcResult.optBoolean("measured")) return jdbcResult;

        JSONObject clientResult = viaClient(password);
        if (clientResult.optBoolean("measured")) {
            // It also says why it ended up on the fallback: if JDBC does not answer and the client
            // does, the problem is not TLS but the way the panel connects.
            return clientResult.put("fallbackNote", I18n.tr("server.tls.fallback", java.util.Map.of("err", String.valueOf(jdbcResult.optString("error")))));
        }
        return new JSONObject()
                .put("measured", false)
                .put("tlsEnabled", "n/d")
                .put("tlsState", "unknown")
                .put("source", "none")
                .put("error", I18n.tr("server.tls.noneAnswered", java.util.Map.of("jdbc", String.valueOf(jdbcResult.optString("error")), "cli", String.valueOf(clientResult.optString("error")))));
    }

    // ---------- the two ways ----------

    private static JSONObject viaJdbc(String password) {
        JSONObject r = new JSONObject();
        // The socket counts as secure transport: it works with require_secure_transport ON and OFF alike.
        try (Connection c = org.daemoxcp.web.db.MysqlLocal.connect("root", password, "mysql", 5000);
             Statement st = c.createStatement()) {
            for (String v : VARIABLES) {
                try (ResultSet rs = st.executeQuery("SHOW VARIABLES LIKE '" + v + "'")) {
                    if (rs.next()) r.put(v, rs.getString("Value"));
                } catch (Exception ignored) {
                    // A missing variable is not a fault: have_ssl no longer exists since 8.4.
                }
            }
            String channel = "";
            try (ResultSet rs = st.executeQuery(
                    "SELECT VALUE FROM performance_schema.tls_channel_status "
                    + "WHERE CHANNEL='mysql_main' AND PROPERTY='Enabled'")) {
                if (rs.next()) channel = rs.getString(1);
            } catch (Exception ignored) {
                // Missing table (before 8.0.21): only have_ssl is left.
            }
            return completeWith(r.put("source", "JDBC").put("measured", true), channel);
        } catch (Exception e) {
            return r.put("measured", false).put("source", "JDBC").put("error", kind(e));
        }
    }

    private static JSONObject viaClient(String password) {
        JSONObject r = new JSONObject();
        try (MysqlOptionFile options = MysqlOptionFile.of(password)) {
            StringBuilder in = new StringBuilder();
            for (String v : VARIABLES) {
                if (in.length() > 0) in.append(',');
                in.append('\'').append(v).append('\'');
            }
            // One argument each, no shell; the socket checked to be MySQL's just before (MysqlLocal.cliSocket).
            java.util.List<String> cmd = new java.util.ArrayList<>(java.util.List.of(MysqlClient.MYSQL, options.option()));
            cmd.addAll(org.daemoxcp.web.db.MysqlLocal.cliSocket());
            cmd.addAll(java.util.List.of("-u", "root", "-N", "-e", "SHOW VARIABLES WHERE Variable_name IN (" + in + "); "
                    // Two columns, not CONCAT('tls_enabled\t', VALUE): mysql -N writes a tab inside a value as the two
                    // characters \ and t, so that line never split and the status read "n/d" (measured on the VM).
                    + "SELECT 'tls_enabled', VALUE FROM performance_schema.tls_channel_status "
                    + "WHERE CHANNEL='mysql_main' AND PROPERTY='Enabled';"));
            // The output read beside the wait (Shell): until 18/12/2026 it was read to its end first, so a mysql that
            // hung held the page past its 15 seconds.
            org.daemoxcp.web.util.Shell.Result asked = org.daemoxcp.web.util.Shell.run(java.time.Duration.ofSeconds(15),
                    cmd.toArray(new String[0]));
            if (asked.exitCode() == -2) throw new java.io.IOException(asked.output());
            String all = asked.output();
            for (String line : all.split("\n")) {
                String[] kv = line.split("\\t", 2);
                if (kv.length == 2) r.put(kv[0], kv[1]);
            }
            boolean finished = !asked.timedOut();
            // The verdict is not read from the exit code but from what arrived: if there is
            // no variable, nothing was measured, whatever the code says.
            boolean something = false;
            for (String v : VARIABLES) if (r.has(v)) something = true;
            if (r.has("tls_enabled")) something = true;
            if (!something) {
                // What the client wrote (its error names the socket) only in the log.
                if (!all.isBlank()) LOGGER.fine("MySQL's TLS status: the mysql client wrote " + all.trim());
                return r.put("measured", false).put("source", "client mysql")
                        .put("error", (finished ? I18n.tr("server.tls.exited", java.util.Map.of("c", String.valueOf(asked.exitCode()))) : I18n.tr("server.tls.noAnswer15"))
                                + (all.isEmpty() ? " " + I18n.tr("server.tls.wroteNothing") : ""));
            }
            String channel = r.optString("tls_enabled", "");
            r.remove("tls_enabled");
            return completeWith(r.put("source", "client mysql").put("measured", true), channel);
        } catch (Exception e) {
            return r.put("measured", false).put("source", "client mysql").put("error", kind(e));
        }
    }

    /**
     * Derives {@code tlsAttivo} from {@code have_ssl} if present, otherwise from the
     * performance schema channel, saying <strong>where</strong> the value comes from.
     *
     * {@code tlsState} is the state to look at to decide (the color, a choice): the text
     * of {@code tlsAttivo} is only for showing. The Home page compared the text with the accented
     * Italian "yes" while here it had no accent, and TLS that was on showed up yellow.
     */
    private static JSONObject completeWith(JSONObject r, String channel) {
        String haveSsl = r.optString("have_ssl", "");
        if (!haveSsl.isEmpty()) {
            boolean enabled = "YES".equalsIgnoreCase(haveSsl);
            boolean broken = "DISABLED".equalsIgnoreCase(haveSsl);
            return r.put("tlsEnabled", enabled ? I18n.tr("server.tls.yes") : broken ? I18n.tr("server.tls.disabledCert") : I18n.tr("server.tls.no"))
                    .put("tlsState", enabled ? "enabled" : broken ? "broken" : "disabled")
                    .put("valueOrigin", "have_ssl");
        }
        if (!channel.isEmpty()) {
            boolean enabled = "Yes".equalsIgnoreCase(channel);
            return r.put("have_ssl", enabled ? "YES" : "NO")
                    .put("tlsEnabled", enabled ? I18n.tr("server.tls.yes") : I18n.tr("server.tls.no"))
                    .put("tlsState", enabled ? "enabled" : "disabled")
                    .put("valueOrigin", "performance_schema.tls_channel_status (" + I18n.tr("server.tls.haveSslRemoved") + ")");
        }
        // The server answered but neither of the two sources says whether TLS is there: measured
        // yes, determined no. They are two different things and must be kept different.
        return r.put("have_ssl", "n/d").put("tlsEnabled", "n/d").put("tlsState", "unknown")
                .put("valueOrigin", I18n.tr("server.tls.noSource"));
    }
}
