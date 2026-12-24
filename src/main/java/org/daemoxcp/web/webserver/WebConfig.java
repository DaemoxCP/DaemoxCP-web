package org.daemoxcp.web.webserver;

import org.daemoxcp.web.Main;
import org.daemoxcp.web.system.SmtpClient;
import org.json.JSONObject;

import java.sql.ResultSet;
import java.util.function.Supplier;

/**
 * The few values of the panel's configuration that the sign-in and the web server need, and nothing else (27/11/2026,
 * stage 1b of PRIVILEGE-SEPARATION.md): the session cookie's name, the panel's name and port, the Cloudflare origin
 * certificate, the old administrator's name, the SMTP server for the one-time codes. Never a secret: the SMTP
 * password comes from the secrets file.
 *
 * <p>Why one place: with the privilege separation the web part never opens the panel's database, which also holds
 * what the root part puts into commands and the Cloudflare tokens. The code that runs in the web part reads these
 * values only from here; in one process they come from the panel's database, as they always have, and in the web part
 * from the root part over the socket.
 */
public final class WebConfig {

    /** The cookie's name of an installation without one, as Session has always used. */
    static final String DEFAULT_COOKIE = "Web_Java";
    /** The SMTP settings that travel, with the value of a setting never saved (as PeriodicReport reads them); the password does not travel. */
    static final java.util.Map<String, String> SMTP_SETTINGS = java.util.Map.of("smtp_host", "", "smtp_port", "587",
            "smtp_security", "starttls", "smtp_user", "", "smtp_sender", "", "smtp_sender_name", "");
    /** The services the menu shows only when installed (Layout's "requires"): the config row's <name>_installed. */
    static final java.util.List<String> SERVICES = java.util.List.of("nginx", "php", "mysql", "kafka");

    /**
     * Where the values come from: the panel's database (one process, the root part), or the root part (the web part).
     * From the database the SMTP settings are read only when a code is mailed: the configuration is read at every
     * request (the Host check), the six settings would make it seven reads instead of one.
     */
    static final Supplier<JSONObject> DATABASE = () -> fromDatabase(false);
    static final Supplier<JSONObject> DATABASE_SMTP = () -> fromDatabase(true).optJSONObject("smtp");
    static Supplier<JSONObject> source = DATABASE;
    static Supplier<JSONObject> smtpSource = DATABASE_SMTP;

    private WebConfig() {}

    /** Where the values come from from now on (the web part: the root part over the socket); returns the previous source. */
    public static synchronized Supplier<JSONObject> useSource(Supplier<JSONObject> next) {
        Supplier<JSONObject> before = source;
        source = next;
        // Back to the database (the previous source given back): the SMTP settings from there too.
        smtpSource = next == DATABASE ? DATABASE_SMTP : () -> {
            JSONObject o = next.get();
            return o == null ? null : o.optJSONObject("smtp");
        };
        return before;
    }

    /** The values, as the root part gives them to the web part. Read from the panel's database, never cached. */
    public static JSONObject fromDatabase() {
        return fromDatabase(true);
    }

    static JSONObject fromDatabase(boolean withSmtp) {
        JSONObject o = new JSONObject();
        if (Main.dbManager == null) return o;
        try (ResultSet r = Main.dbManager.get_data_config()) {
            if (r.next()) {
                o.put("cookie_name", nonNull(r.getString("panel_sessions_prefix")))
                 .put("panel_host", nonNull(r.getString("panel_ip")))
                 .put("panel_port", nonNull(r.getString("panel_port")))
                 .put("origin_certificate", nonNull(r.getString("panel_ssl_origin_cert")))
                 .put("certificate", nonNull(r.getString("panel_ssl_cert")))
                 .put("legacy_username", nonNull(r.getString("panel_username")))
                 .put("passkey_names", new org.json.JSONArray(org.daemoxcp.web.security.AuthStore.passkeyNames()));
                org.json.JSONArray installed = new org.json.JSONArray();
                for (String s : SERVICES) {
                    try {
                        if (r.getInt(s + "_installed") == 1) installed.put(s);
                    } catch (java.sql.SQLException e) {
                        // a column an older database does not have yet: not installed
                    }
                }
                o.put("installed", installed);
            }
        } catch (Exception e) {
            // a panel not installed yet: no values
        }
        if (!withSmtp) return o;
        // On a short connection of its own, in one query: the root part answers the web part from a thread beside the
        // handlers, which share the panel's connection.
        java.util.Map<String, String> saved = new java.util.HashMap<>();
        try (java.sql.Connection c = java.sql.DriverManager.getConnection("jdbc:sqlite:database/daemoxcp-web.db")) {
            try (java.sql.Statement st = c.createStatement()) { st.execute("PRAGMA busy_timeout=5000"); }
            try (java.sql.PreparedStatement p = c.prepareStatement(
                    "SELECT name, value FROM settings WHERE name IN (?, ?, ?, ?, ?, ?)")) {
                int i = 1;
                for (String k : SMTP_SETTINGS.keySet()) p.setString(i++, k);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) if (r.getString(2) != null) saved.put(r.getString(1), r.getString(2));
                }
            }
        } catch (Exception e) {
            // no settings table yet: the defaults
        }
        JSONObject smtp = new JSONObject();
        for (var k : SMTP_SETTINGS.entrySet()) smtp.put(k.getKey(), saved.getOrDefault(k.getKey(), k.getValue()));
        return o.put("smtp", smtp);
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private static JSONObject values() {
        JSONObject o = source.get();
        return o == null ? new JSONObject() : o;
    }

    /** True when the panel has its configuration (a panel not installed yet has none: the Host check refuses). */
    public static boolean configured() {
        return values().has("panel_host");
    }

    /** What the Host check needs, from one read. passkeyNames: the names the administrators' passkeys were made for. */
    public record Panel(boolean configured, String host, String port, java.util.Set<String> passkeyNames) {}

    public static Panel panel() {
        JSONObject o = values();
        java.util.Set<String> names = new java.util.HashSet<>();
        org.json.JSONArray a = o.optJSONArray("passkey_names");
        if (a != null) for (int i = 0; i < a.length(); i++) names.add(a.optString(i, ""));
        names.remove("");
        return new Panel(o.has("panel_host"), o.optString("panel_host", ""), o.optString("panel_port", ""), names);
    }

    /** The session cookie's name. */
    public static String cookieName() {
        String n = values().optString("cookie_name", "");
        return n.isEmpty() ? DEFAULT_COOKIE : n;
    }

    /**
     * The installed services among nginx, php, mysql and kafka, for the menu (stage 2: the web part draws the pages). One
     * read of the configuration instead of one per service, as PageRenderer did before.
     */
    public static java.util.Set<String> installedServices() {
        java.util.Set<String> out = new java.util.HashSet<>();
        org.json.JSONArray a = values().optJSONArray("installed");
        if (a == null) return out;
        for (int i = 0; i < a.length(); i++) {
            String s = a.optString(i, "");
            if (SERVICES.contains(s)) out.add(s);
        }
        return out;
    }

    /** The name (or address) the panel answers to, as configured. */
    public static String panelHost() {
        return values().optString("panel_host", "");
    }

    public static String panelPort() {
        return values().optString("panel_port", "");
    }

    /** The panel's own certificate (public; its key is in the secrets file), or "" when there is none yet. */
    public static String certificate() {
        return values().optString("certificate", "");
    }

    /**
     * The web part: the values from the root part over the socket (operation /op/web-config), asked again at most every
     * two seconds, on a thread of its own: the requests keep the last values meanwhile, so a root part that is slow or
     * stuck never holds the sign-in page (measured on the VM with SIGSTOP, 27/11/2026: before, every request waited for
     * it). Only the first values, before any answer, are waited for, up to the operation's deadline. When the root part
     * does not answer, the last ones it gave; the log says when it stops answering and when it answers again.
     */
    public static Supplier<JSONObject> fromRootPart(java.nio.file.Path socket) {
        return new FromRootPart(socket, 2000);
    }

    /** The values from the root part, refreshed beside the requests (fromRootPart). */
    static final class FromRootPart implements Supplier<JSONObject> {
        private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(WebConfig.class.getName());
        private final java.nio.file.Path socket;
        private final long everyMillis;
        private JSONObject last;
        private long at;
        private boolean refreshing;
        private boolean failing;
        /** The first values were asked (answered or not): from then on they are asked beside the requests. */
        private boolean asked;

        FromRootPart(java.nio.file.Path socket, long everyMillis) {
            this.socket = socket;
            this.everyMillis = everyMillis;
        }

        @Override
        public JSONObject get() {
            synchronized (this) {
                if (asked) {
                    if (!refreshing && System.currentTimeMillis() - at >= everyMillis) {
                        refreshing = true;
                        Thread.ofVirtual().name("web-config-refresh").start(this::refresh);
                    }
                    return last == null ? new JSONObject() : last;
                }
                asked = true;
            }
            // The first values (the web part's start, WebPartMain.runWebPart): waited for once, up to the operation's deadline.
            // Even when they got no answer, the next requests do not wait again: they are asked beside them.
            refresh();
            synchronized (this) {
                return last == null ? new JSONObject() : last;
            }
        }

        private void refresh() {
            JSONObject fresh = null;
            String why = null;
            try {
                fresh = RootChannel.operation(socket, "/op/web-config", null);
            } catch (java.io.IOException e) {
                why = e.getMessage();
            }
            synchronized (this) {
                // Also after a failure: the next try in everyMillis, not at every request.
                at = System.currentTimeMillis();
                refreshing = false;
                if (fresh != null) last = fresh;
                if (fresh == null && !failing) LOGGER.warning("[WebConfig] the root part does not answer: " + why
                        + (last == null ? "" : "; the last values given stay"));
                if (fresh != null && failing) LOGGER.info("[WebConfig] the root part answers again");
                failing = fresh == null;
            }
        }
    }

    /** Cloudflare's origin certificate, or "" when there is none. */
    public static String originCertificate() {
        return values().optString("origin_certificate", "");
    }

    /** The administrator of the old config table (sessions of before carry no name). */
    public static String legacyUsername() {
        return values().optString("legacy_username", "");
    }

    /** Whether a server is set for the one-time codes by email (the Home says when none is): the host only. */
    public static boolean smtpConfigured() {
        JSONObject s = smtpSource.get();
        return s != null && !s.optString("smtp_host", "").isBlank();
    }

    /** The SMTP server for the one-time codes: the settings from here, the password from the secrets file. */
    public static SmtpClient.Settings smtp() {
        JSONObject s = smtpSource.get();
        if (s == null) s = new JSONObject();
        SmtpClient.Settings i = new SmtpClient.Settings();
        i.host = s.optString("smtp_host", "");
        try { i.port = Integer.parseInt(s.optString("smtp_port", "587").trim()); } catch (Exception e) { i.port = 587; }
        i.security = s.optString("smtp_security", "starttls");
        i.user = s.optString("smtp_user", "");
        i.password = org.daemoxcp.web.security.PanelSecrets.smtpPassword();
        i.sender = s.optString("smtp_sender", "");
        i.senderName = s.optString("smtp_sender_name", "");
        return i;
    }
}
