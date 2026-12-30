package org.daemoxcp.web.webserver;

import org.daemoxcp.web.security.SafeNames;
import org.daemoxcp.web.util.HostLiteral;
import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The closed list of what the root part accepts from the web part, before any handler (stage 4 of
 * PRIVILEGE-SEPARATION.md, 27/11/2026, as DaemoxCP Mail's RootGate):
 * <ul>
 *   <li>every route that stays the root part's, with the methods its handler uses ({@link #METHODS}); a route that is not
 *       here is refused;</li>
 *   <li>the shape of every value of the query and of the JSON body: field names of letters, digits, underscore and dot
 *       (php.ini's directives, sent as keys by the PHP page), no control character but the line ends and the tab,
 *       sizes and depths with a limit;</li>
 *   <li>the strict shape of the parameters that the handlers put into a command, a path or a configuration of root's
 *       ({@link #STRICT}), each of them with one meaning in every root route (measured on every handler, 27/11/2026).</li>
 * </ul>
 * The handlers check these values too, where they use them; here they are all checked once, for whoever writes on the
 * socket, and a handler that forgets one is still covered. Actions are not on the list: a handler refuses an action it
 * does not know without touching anything.
 */
public final class RootGate {

    private RootGate() {}

    static final Set<String> GET = Set.of("GET");
    static final Set<String> POST = Set.of("POST");
    static final Set<String> GET_POST = Set.of("GET", "POST");

    /** The root part's routes and the methods of their handlers, as the pages call them. */
    public static final Map<String, Set<String>> METHODS = Map.ofEntries(
            // Home
            Map.entry("/stats", GET), Map.entry("/services_status", GET), Map.entry("/services_action", POST),
            Map.entry("/api/panel_info", GET), Map.entry("/api/panel_details", GET),
            // Sites
            Map.entry("/get_vhosts", GET), Map.entry("/vhost_parent_certs", GET), Map.entry("/insert_vhost", GET_POST),
            Map.entry("/mod_vhost", GET), Map.entry("/modify_virtualhost", POST), Map.entry("/delete_vhost", GET_POST),
            Map.entry("/api/vhost_key", GET),
            Map.entry("/vhost_cf_sync", GET_POST), Map.entry("/api/vhost_users", GET_POST), Map.entry("/vhost_php_api", GET_POST),
            Map.entry("/api/fix_permissions", POST), Map.entry("/api/vhost_caching", GET_POST), Map.entry("/api/vhost_https", GET_POST), Map.entry("/api/vhost_certificate", GET_POST), Map.entry("/api/vhost_regenerate", POST), Map.entry("/api/ftp", GET_POST),
            Map.entry("/api/vhost_checker", GET_POST), Map.entry("/api/ssl_diagnostics", GET), Map.entry("/api/fix_all_ssl_permissions", POST),
            Map.entry("/api/nginx_health", GET_POST), Map.entry("/cloudflare_api", GET_POST),
            // Files and backups
            Map.entry("/files_api", GET_POST), Map.entry("/api/website_backups/list", GET), Map.entry("/api/website_backups/create", POST),
            Map.entry("/api/website_backups/delete", POST), Map.entry("/api/website_backups/download", GET),
            // Databases
            Map.entry("/get_mysql_user_db_list", GET), Map.entry("/insert_mysql_user_db", POST), Map.entry("/delete_mysql_user", GET_POST),
            Map.entry("/change_mysql_user", POST), Map.entry("/mysql_user_password", POST), Map.entry("/update_mysql_description", POST), Map.entry("/primary_keys_api", POST),
            Map.entry("/mysql_user_remote", POST), Map.entry("/mysql_user_site", GET_POST),
            Map.entry("/api/sql/files", GET), Map.entry("/api/sql/databases", GET), Map.entry("/api/sql/import/prerequisites", GET),
            Map.entry("/api/sql/import/start", POST), Map.entry("/api/sql/import/status", GET), Map.entry("/api/sql/import/cancel", POST),
            Map.entry("/api/sql/export/start", POST), Map.entry("/api/sql/export/status", GET), Map.entry("/api/sql/export/files", GET),
            Map.entry("/api/sql/export/download", GET), Map.entry("/api/sql/export/delete", POST), Map.entry("/api/truncate_database", POST),
            // Services
            Map.entry("/php_config_api", GET_POST), Map.entry("/mysql_config_api", GET_POST), Map.entry("/kafka_api", POST),
            Map.entry("/kafka_sse", GET),
            // System
            Map.entry("/system_api", POST), Map.entry("/cron_api", GET_POST),
            // The sign-in, the account and the administrators: the root part's since stage 6
            Map.entry("/api/passkeys/authenticate-options", POST), Map.entry("/api/passkeys/authenticate", POST),
            Map.entry("/api/login/code/request", POST), Map.entry("/api/login/code/verify", POST),
            Map.entry("/api/login/console/verify", POST), Map.entry("/logout", POST), Map.entry("/api/language", POST),
            Map.entry("/api/theme", GET_POST), Map.entry("/api/account", GET), Map.entry("/api/session", GET),
            Map.entry("/api/account/email/request", POST),
            Map.entry("/api/account/email/confirm", POST), Map.entry("/api/passkeys/register-options", POST),
            Map.entry("/api/passkeys/register", POST), Map.entry("/api/passkeys/delete", POST), Map.entry("/api/stepup", POST),
            Map.entry("/api/admins", GET_POST));

    /** Any value but the file manager's contents: a PEM certificate chain, a my.cnf, a whole php.ini are well below. */
    static final int MAX_STRING = 1024 * 1024;
    static final int MAX_DEPTH = 4;
    static final int MAX_ITEMS = 2000;
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.]{1,64}");
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}&&[^\\n\\r\\t]]");

    /**
     * The file manager's contents and names, as the site's user writes them (SiteFiles): any character but NUL, up to
     * what the socket carries. A site's file can hold a form feed or an escape, and a file with one in its name must
     * still be opened, renamed, moved or deleted ({@code to}: the folder it goes to). {@code content} is also a piece of
     * a file on its way in, in base64, longer than a value may be.
     */
    private static final Map<String, Set<String>> FREE_TEXT = Map.of("/files_api", Set.of("content", "path", "name", "newName", "to"));

    private static final Pattern PEM_LINE = Pattern.compile("[A-Za-z0-9+/=]{0,128}");
    private static final Pattern PEM_MARKER = Pattern.compile(
            "-----(BEGIN|END) (CERTIFICATE|PRIVATE KEY|RSA PRIVATE KEY|EC PRIVATE KEY|ENCRYPTED PRIVATE KEY)-----");

    /**
     * PEM blocks of certificates or private keys: inside a block only base64 lines, every block closed. Outside the blocks
     * the text exporters leave is accepted (openssl pkcs12 writes "Bag Attributes"): OpenSSL skips it.
     */
    public static boolean pem(String s) {
        if (s == null || s.isEmpty()) return false;
        boolean inside = false, any = false;
        for (String line : s.split("\\r?\\n")) {
            String l = line.trim();
            java.util.regex.Matcher m = PEM_MARKER.matcher(l);
            if (m.matches()) {
                boolean begin = m.group(1).equals("BEGIN");
                if (begin == inside) return false;
                inside = begin;
                any |= begin;
            } else if (inside && !PEM_LINE.matcher(l).matches()) {
                return false;
            }
        }
        return any && !inside;
    }

    private static Predicate<String> orEmpty(Predicate<String> p) {
        return s -> s.isEmpty() || p.test(s);
    }

    private static Predicate<String> shape(String regex) {
        Pattern p = Pattern.compile(regex);
        return orEmpty(s -> p.matcher(s).matches());
    }

    /**
     * The parameters with a strict shape, by name, in every root route: each name has one meaning wherever a root route
     * reads it. Names with several meanings (name, user, token, confirm, password, description, action...) are not
     * here: their handlers check them.
     */
    static final Map<String, Predicate<String>> STRICT = Map.ofEntries(
            Map.entry("vhost", orEmpty(SafeNames::site)), Map.entry("vhostname", orEmpty(SafeNames::site)),
            Map.entry("site", orEmpty(SafeNames::site)),
            Map.entry("domain", orEmpty(SafeNames::hostName)),
            Map.entry("package", orEmpty(SafeNames::packageName)),
            Map.entry("database", shape("[A-Za-z0-9_$]{1,64}")), Map.entry("databaseName", shape("[A-Za-z0-9_$]{1,64}")),
            Map.entry("dbName", shape("[A-Za-z0-9_$]{1,64}")),
            Map.entry("username", shape("[A-Za-z0-9_][A-Za-z0-9_-]{0,63}")),
            Map.entry("host", orEmpty(s -> HostLiteral.field(s) != null && !s.startsWith("-"))),
            Map.entry("dbHost", orEmpty(s -> HostLiteral.field(s) != null && !s.startsWith("-"))),
            Map.entry("publicHost", orEmpty(s -> HostLiteral.field(s) != null && !s.startsWith("-"))),
            Map.entry("port", shape("[0-9]{1,5}")),
            Map.entry("backupId", shape("[0-9]{8}-[0-9]{6}")),
            Map.entry("signature", shape("[0-9a-f]{16}")), Map.entry("fingerprint", shape("[0-9a-f]{16}")),
            Map.entry("target", shape("[0-9]{1,2}\\.[0-9]{1,2}")),
            Map.entry("topic", shape("[A-Za-z0-9._-]{1,249}")),
            Map.entry("connector", shape("[A-Za-z0-9_-]{1,100}")),
            Map.entry("sessionId", shape("[0-9a-f]{32}")),
            // A MySQL client certificate to revoke (MysqlTlsClientCert): a saved one by its row. The ones every user could
            // read are revoked at the start since 19/12/2026 (MysqlSharedCerts), no longer by their serial from the page.
            Map.entry("certId", shape("[0-9]{1,9}")),
            Map.entry("version", shape("[0-9a-f]{64}")),
            // A release of the panel to install (the Updates page's button, SystemRelease): PanelUpdate.VERSION's shape.
            Map.entry("release", shape("[0-9]{1,5}\\.[0-9]{1,5}\\.[0-9]{1,5}(-[0-9A-Za-z]{1,18}(\\.[0-9A-Za-z]{1,18}){0,4})?")),
            Map.entry("job", shape("[0-9a-f]{64}")),
            Map.entry("jobId", shape("[A-Za-z0-9_-]{1,80}")),
            // A PHP version whose jail is made or removed (PhpVersions, PHP-JAILS.md stage 1).
            Map.entry("phpVersion", shape("[0-9]\\.[0-9]{1,2}")),
            // A site's PHP version (SitePhp, PHP-JAILS.md stage 2).
            Map.entry("phpChoice", shape("host|default|[0-9]\\.[0-9]{1,2}")),
            // A new site's certificate: Let's Encrypt, or one given (CreateVhost, VHOST-OVERHAUL.md stage 5).
            Map.entry("source", shape("certificate|letsencrypt")),
            // The PHP the PHP page acts on: the server's, or a version's jail (PhpTarget, PHP-JAILS.md stage 4).
            Map.entry("phpTarget", shape("host|[0-9]\\.[0-9]{1,2}")),
            // A PHP jail's update snapshot, for its way back (JailUpdates, PHP-JAILS.md stage 6).
            Map.entry("snapshot", shape("before-update-[0-9]{8}T[0-9]{6}Z")),
            Map.entry("dir", shape("/root/kafka-migration-backup/[0-9]{8}-[0-9]{6}")),
            Map.entry("file", orEmpty(SafeNames::fileName)), Map.entry("filename", orEmpty(SafeNames::fileName)),
            Map.entry("fileName", orEmpty(SafeNames::fileName)), Map.entry("backup_file", orEmpty(SafeNames::fileName)),
            Map.entry("caCert", orEmpty(RootGate::pem)), Map.entry("serverCert", orEmpty(RootGate::pem)),
            Map.entry("serverKey", orEmpty(RootGate::pem)), Map.entry("certificate", orEmpty(RootGate::pem)),
            Map.entry("certificateKey", orEmpty(RootGate::pem)),
            // The CA of a site: a PEM, or a text without one, which means "no CA" (the page sends "File not found").
            Map.entry("caCertificate", s -> !s.contains("-----BEGIN") || pem(s)));

    /**
     * The routes where a name means something else than in STRICT (stage 6): in /api/admins {@code username} is an
     * administrator's name (rule r4's profile username, InputProfiles.USERNAME: a letter, then letters, digits, {@code _}
     * and {@code -}, 3 to 32), not a MySQL user's. It never goes into a command: it is a row of the sign-in's database.
     */
    static final Map<String, Map<String, Predicate<String>>> STRICT_BY_ROUTE = Map.of(
            "/api/admins", Map.of("username", orEmpty(SecurityUtils::isValidUsername)));

    /** What a route allows besides the general rules: its free texts and its own strict shapes. */
    private record Rules(Set<String> free, Map<String, Predicate<String>> own) {}

    /** Null if the request can pass; otherwise the reason, for the log (never the value). */
    public static String check(RootChannel.Request r) {
        Set<String> methods = METHODS.get(r.route());
        if (methods == null) return "route " + r.route() + " is not in the root part's list";
        if (!methods.contains(r.method())) return "method " + r.method() + " not used by " + r.route();
        Rules free = new Rules(FREE_TEXT.getOrDefault(r.route(), Set.of()), STRICT_BY_ROUTE.getOrDefault(r.route(), Map.of()));
        if (r.query() != null && !r.query().isEmpty()) {
            for (String pair : r.query().split("&")) {
                if (pair.isEmpty()) continue;
                int eq = pair.indexOf('=');
                String k, v;
                try {
                    k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
                    v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                } catch (IllegalArgumentException e) {
                    return "query not well encoded";
                }
                String why = value(k, v, free);
                if (why != null) return "query " + why;
            }
        }
        if (r.body() != null && r.body().length > 0) {
            String text = new String(r.body(), StandardCharsets.UTF_8);
            String t = text.trim();
            if (t.isEmpty()) return null;
            // The pages send JSON; a body that is not JSON is checked only for its shape.
            if (!t.startsWith("{")) return CONTROL.matcher(text).find() ? "body with control characters" : null;
            try {
                String why = object(new JSONObject(t), 0, free);
                if (why != null) return "body " + why;
            } catch (org.json.JSONException e) {
                return "body is not valid JSON";
            }
        }
        return null;
    }

    private static String object(JSONObject o, int depth, Rules free) {
        if (depth > MAX_DEPTH) return "too deep";
        if (o.length() > MAX_ITEMS) return "too many fields";
        for (String k : o.keySet()) {
            String why = any(k, o.opt(k), depth, free);
            if (why != null) return why;
        }
        return null;
    }

    private static String any(String key, Object v, int depth, Rules free) {
        if (!KEY.matcher(key).matches()) return "a field name that is not one";
        if (PASSKEY.contains(key)) return passkey(v, depth + 1);
        if (v instanceof JSONObject jo) return object(jo, depth + 1, free);
        if (v instanceof JSONArray ja) {
            if (ja.length() > MAX_ITEMS) return "field " + key + " has too many items";
            for (int i = 0; i < ja.length(); i++) {
                String why = any(key, ja.opt(i), depth + 1, free);
                if (why != null) return why;
            }
            return null;
        }
        if (v == null || v == JSONObject.NULL || v instanceof Boolean || v instanceof Number) return null;
        return value(key, String.valueOf(v), free);
    }

    /**
     * A passkey's answer (webauthnCredentialJson of the pages): {@code passkeyCredential} of a database's deletion, and
     * since stage 6 {@code credential} of the sign-in, of a new passkey and of a confirmation. Its own names, a
     * {@code signature} among them that is not a plan's, so no strict shape inside; every text base64url (the bytes and
     * the id) or a word ("public-key"). The WebAuthn verifier checks the rest.
     */
    private static final Set<String> PASSKEY = Set.of("passkeyCredential", "credential");
    private static final Pattern BASE64URL = Pattern.compile("[A-Za-z0-9_-]{0,16384}");

    private static String passkey(Object v, int depth) {
        if (depth > MAX_DEPTH) return "too deep";
        if (v instanceof JSONObject jo) {
            if (jo.length() > 32) return "a passkey with too many fields";
            for (String k : jo.keySet()) {
                if (!KEY.matcher(k).matches()) return "a field name that is not one";
                String why = passkey(jo.opt(k), depth + 1);
                if (why != null) return why;
            }
            return null;
        }
        if (v instanceof JSONArray) return "a passkey with a list";
        if (v == null || v == JSONObject.NULL || v instanceof Boolean || v instanceof Number) return null;
        return BASE64URL.matcher(String.valueOf(v)).matches() ? null : "a passkey that does not have its shape";
    }

    /** A value with its key: the general shape, then the strict one if the key has one (the route's own first). */
    private static String value(String key, String v, Rules rules) {
        if (!KEY.matcher(key).matches()) return "a field name that is not one";
        if (rules.free().contains(key)) return v.indexOf('\0') >= 0 ? "field " + key + " has a NUL" : null;
        if (v.length() > MAX_STRING) return "field " + key + " too long";
        if (CONTROL.matcher(v).find()) return "field " + key + " has control characters";
        Predicate<String> strict = rules.own().getOrDefault(key, STRICT.get(key));
        if (strict != null && !strict.test(v.trim())) return "field " + key + " does not have its shape";
        return null;
    }
}
