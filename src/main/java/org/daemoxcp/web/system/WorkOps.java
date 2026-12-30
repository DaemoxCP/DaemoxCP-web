package org.daemoxcp.web.system;

import org.daemoxcp.web.webserver.ForwardedExchange;
import org.daemoxcp.web.webserver.RootChannel;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * The root operations of the work part (ROOT-REDUCTION.md stage 2, 29/11/2026): what a work route's code still needs
 * root for, asked over a socket of root's for the work part only, each tied to a real request.
 *
 * <p><b>The request token.</b> The root part opens one for every request it forwards to the work part, after its own
 * checks: the route, whether that request may change something (Access.changes: a request that passed the "manage"
 * permission and, where asked, the recent confirmation), the administrator, the session and the client's address, kept
 * here and never sent. An operation is accepted only with a live token, only if the token's route uses it, and, if it
 * changes something, only with a changing token. When the request ends the token closes; a job the request started (a
 * database's deletion) may still use the operations marked so for {@link #AFTER_REQUEST_MS}. So a work part taken over
 * can ask root for nothing without an administrator's request in flight, and nothing beyond what that request's route
 * and permission allow.
 *
 * <p><b>The socket.</b> {@code /var/run/daemoxcp-web-ops/ops.sock}, in a folder 0750 root:daemoxcp_work, the socket
 * 0660 root:daemoxcp_work, and only a peer running as daemoxcp_work is served (SO_PEERCRED, RootChannel). The framing is
 * root.sock's: route {@code /op/<name>}, body {@code {"token": ..., "args": {...}}}.
 */
public final class WorkOps {

    private static final Logger LOGGER = Logger.getLogger(WorkOps.class.getName());

    private WorkOps() {}

    /** How long after its request a token still serves the operations a job may use. */
    static final long AFTER_REQUEST_MS = 30L * 60 * 1000;
    static long now() { return System.currentTimeMillis(); }

    // ===================== The root part: the tokens =====================

    /** A forwarded request, as the root part checked it. */
    static final class Context {
        final String route, admin, session, clientIp, host;
        /** The request's query as it came (a GET's arguments): what an operation bound to the request compares with. */
        final String query;
        final boolean changing;
        volatile long closedAt;
        /** The Kafka turn this request took (kafka_turn, or root's for a stream), released when it ends. */
        volatile String kafkaTurn;
        /** A job of the request's keeps the turn after it ends (kafka_turn_keep), until it gives it back. */
        volatile boolean keepTurn;
        /** The work part gave the turn back (kafka_turn_release): a stream's creation is past its changes. */
        volatile boolean turnGivenBack;
        /**
         * The action root read from the request and checked the permission of (Access.ACTION_ATTRIBUTE); null without
         * one. An operation bound to actions ({@link Op#actions}) runs only for a request of one of them.
         */
        final String action;
        /** A site's key handed out for this request (site_key): one, once. */
        final java.util.concurrent.atomic.AtomicBoolean keyGiven = new java.util.concurrent.atomic.AtomicBoolean();
        /** The site's file this request is taking away, a piece at a time (site_files_read): its line is written. */
        volatile String fileTaken;
        /** The operations of {@link #once} this request has run. */
        private final java.util.Set<String> ran = ConcurrentHashMap.newKeySet();
        /**
         * The request's language, as root serves it (I18n.current when the token is opened, on the request's thread): the
         * texts an operation makes (a diagnosis, what a repair did) are in the administrator's language, never the ops
         * socket's own ("en").
         */
        final String lang = org.daemoxcp.web.i18n.I18n.current();

        Context(String route, boolean changing, String admin, String session, String clientIp, String host, String query, String action) {
            this.route = route;
            this.action = action;
            this.changing = changing;
            this.admin = admin;
            this.session = session;
            this.clientIp = clientIp;
            this.host = host;
            this.query = query == null ? "" : query;
        }

        /**
         * An operation an administrator's request asks once (a site made, changed, deleted; a certificate ordered): the
         * second call of the same request is refused. A work part taken over with one request in flight changes one
         * thing, the one kind of thing the request asked, never every site.
         */
        void once(String op) throws Refused {
            if (!ran.add(op)) throw new Refused(op + " already ran for this request");
        }
    }

    static final Map<String, Context> TOKENS = new ConcurrentHashMap<>();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern TOKEN = Pattern.compile("[0-9a-f]{64}");

    /** A token for a request the root part forwards; closed with {@link #close} when it ends. */
    public static String open(String route, boolean changing, String admin, String session, String clientIp, String host) {
        return open(route, changing, admin, session, clientIp, host, "");
    }

    /** The same, with the request's query as it came (an operation bound to what the request asked reads it). */
    public static String open(String route, boolean changing, String admin, String session, String clientIp, String host, String query) {
        return open(route, changing, admin, session, clientIp, host, query, null);
    }

    /** The same, with the action root read from the request and checked (null without one). */
    public static String open(String route, boolean changing, String admin, String session, String clientIp, String host, String query,
                              String action) {
        purge();
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        String t = HexFormat.of().formatHex(b);
        TOKENS.put(t, new Context(route, changing, admin, session, clientIp, host, query, action));
        return t;
    }

    /** The request has ended: only the operations a job may use, for a while. */
    public static void close(String token) {
        Context c = token == null ? null : TOKENS.get(token);
        if (c == null) return;
        c.closedAt = now();
        String turn = c.kafkaTurn;
        if (turn == null) return;
        // A job's turn: kept as long as the job may still use the operations, then it lapses (KafkaOperation).
        if (c.keepTurn) {
            KafkaOperation.keepUntil(turn, c.closedAt + AFTER_REQUEST_MS);
            return;
        }
        c.kafkaTurn = null;
        KafkaOperation.release(turn);
    }

    /** True once the work part has given back this request's Kafka turn (kafka_turn_release). */
    public static boolean turnGivenBack(String token) {
        Context c = token == null ? null : TOKENS.get(token);
        return c != null && c.turnGivenBack;
    }

    /** The Kafka turn root took for a request it hands to the work part (a stream): released with it, or earlier. */
    public static void holdTurn(String token, String turn) {
        Context c = token == null ? null : TOKENS.get(token);
        if (c != null && turn != null) c.kafkaTurn = turn;
    }

    private static void purge() {
        long t = now();
        TOKENS.values().removeIf(c -> c.closedAt > 0 && t - c.closedAt > AFTER_REQUEST_MS);
    }

    // ===================== The operations =====================

    @FunctionalInterface
    interface Handler {
        JSONObject run(Context ctx, JSONObject args) throws Exception;
    }

    /**
     * An operation: the routes that use it, whether it changes something, whether a job may use it after its request;
     * {@code actions}, when not null, the only actions of those routes it runs for (a route whose actions need different
     * permissions: the token of an action that needs less never runs one that needs more).
     */
    record Op(String name, Set<String> routes, boolean changing, boolean afterRequest, Handler handler, Set<String> actions) {
        Op(String name, Set<String> routes, boolean changing, boolean afterRequest, Handler handler) {
            this(name, routes, changing, afterRequest, handler, null);
        }
    }

    static final Map<String, Op> OPS = new ConcurrentHashMap<>();

    static void define(Op op) { OPS.put(op.name(), op); }

    private static final Pattern AUDIT_DETAIL = Pattern.compile("[\\x20-\\x7E]{0,500}");

    /** The audit lines the work part may ask root to write, by the route of the request it serves. */
    static final java.util.Map<String, Set<String>> AUDIT_LINES = java.util.Map.ofEntries(
            java.util.Map.entry("/mysql_user_remote", Set.of("MYSQL_USER_OPEN", "MYSQL_USER_LOCAL")),
            java.util.Map.entry("/mysql_user_site", Set.of("MYSQL_USER_SITE")),
            java.util.Map.entry("/insert_mysql_user_db", Set.of("MYSQL_DB_CREATED")),
            java.util.Map.entry("/change_mysql_user", Set.of("MYSQL_PASSWORD_CHANGED")),
            java.util.Map.entry("/mysql_user_password", Set.of("MYSQL_PASSWORD_REVEALED")),
            java.util.Map.entry("/update_mysql_description", Set.of("MYSQL_DESCRIPTION_CHANGED")),
            java.util.Map.entry("/api/truncate_database", Set.of("MYSQL_DB_EMPTIED")),
            java.util.Map.entry("/delete_mysql_user", Set.of("MYSQL_DB_DELETION_STARTED")),
            java.util.Map.entry("/api/sql/export/start", Set.of("SQL_EXPORT_STARTED")),
            java.util.Map.entry("/api/sql/export/delete", Set.of("SQL_EXPORT_DELETED")),
            java.util.Map.entry("/api/sql/export/download", Set.of("SQL_EXPORT_DOWNLOADED")),
            java.util.Map.entry("/api/sql/import/start", Set.of("SQL_IMPORT_STARTED")),
            java.util.Map.entry("/api/sql/import/cancel", Set.of("SQL_IMPORT_CANCELLED")),
            java.util.Map.entry("/mysql_config_api", Set.of("MYSQL_PROCESSES_KILLED")),
            java.util.Map.entry("/kafka_api", Set.of("KAFKA_TOPIC_CREATED", "KAFKA_TOPIC_DELETED", "KAFKA_CONNECTOR_RESUMED", "KAFKA_CONNECTOR_RESTARTED", "KAFKA_CONNECTOR_COPIED_AGAIN", "KAFKA_CONNECTOR_DELETED", "KAFKA_CONNECTOR_DELETION_STARTED",
                    "KAFKA_FAILED_CLEANUP_STARTED", "KAFKA_CONNECTOR_DESCRIPTION_CHANGED",
                    "KAFKA_PRESET_SAVED", "KAFKA_PRESET_CHANGED", "KAFKA_PRESET_DELETED", "KAFKA_PRESETS_IMPORTED")),
            java.util.Map.entry("/kafka_sse", Set.of("KAFKA_CONNECTOR_CREATED")),
            java.util.Map.entry("/cloudflare_api", Set.of("CLOUDFLARE_ACCOUNT_ADDED", "CLOUDFLARE_ACCOUNT_CHANGED", "CLOUDFLARE_ACCOUNT_DELETED")));
    /** Of those, the lines of a request that only reads (a dump downloaded: every row of a database). */
    static final Set<String> AUDIT_READ_LINES = Set.of("SQL_EXPORT_DOWNLOADED");
    /** A turn's label as the page shows it, in its language: no control character. */
    private static final Pattern LABEL = Pattern.compile("[\\x20-\\x7E\\u00A0-\\uFFFF]{1,200}");
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9_-]{8,200}");
    /** A password for a file of properties: printable, no control character (Properties escapes the rest). */
    private static final Pattern SECRET = Pattern.compile("[\\x20-\\x7E\\u00A0-\\uFFFF]+");


    static {
        // The audit line, written by root with the request's administrator and address: the work part cannot write one
        // in someone else's name, and the log stays root's.
        // Only the lines of the request's own route (AUDIT_LINES: the work part cannot write another page's line), and a
        // request that may only read writes only a reading's line (PAGES-SHAPE.md: the SQL pages' lines).
        define(new Op("audit", AUDIT_LINES.keySet(), false, true, (ctx, a) -> {
            String action = a.optString("action", ""), detail = a.optString("detail", "");
            // The action needs no shape of its own: it must be one of the route's names below, a fixed list.
            if (!AUDIT_DETAIL.matcher(detail).matches())
                throw new Refused("not an audit line");
            if (!AUDIT_LINES.getOrDefault(ctx.route, Set.of()).contains(action) || (!ctx.changing && !AUDIT_READ_LINES.contains(action)))
                throw new Refused("not a line of " + ctx.route);
            return new JSONObject().put("written", org.daemoxcp.web.security.AuthStore.audit(ctx.admin, action, detail, ctx.clientIp));
        }));
        // MySQL's "require client certificate" switch: a setting of root's, read for the pages that create or open a user.
        define(new Op("mysql_require_client", Set.of("/insert_mysql_user_db", "/mysql_user_remote", "/kafka_sse"), false, false, (ctx, a) ->
                new JSONObject().put("requireClient", org.daemoxcp.web.Main.dbManager.getMysqlSslConfigDb().optInt("requireClient", 0) == 1)));
        // MySQL's accounts and their own certificates (MysqlAccounts, MYSQL-ACCOUNT-CERTS.md, 19/12/2026): only root signs
        // a certificate. The clause of an account about to be made or moved, its certificate made first; once per request,
        // for a name of the panel's form and a site of the panel's names.
        define(new Op("mysql_account_require", Set.of("/insert_mysql_user_db", "/mysql_user_remote"), true, false, (ctx, a) -> {
            ctx.once("mysql_account_require");
            String user = a.optString("user", ""), site = a.optString("site", "");
            if (!org.daemoxcp.web.security.SafeNames.mysqlUser(user) || !(a.opt("open") instanceof Boolean open))
                throw new Refused("not an account");
            if (!site.isEmpty() && !org.daemoxcp.web.security.SafeNames.site(site)) throw new Refused("not a site's name");
            if (!site.isEmpty() && !MysqlAccounts.knownSite(site)) return new JSONObject().put("unknown_site", true);
            boolean requireClient = org.daemoxcp.web.Main.dbManager.getMysqlSslConfigDb().optInt("requireClient", 0) == 1;
            return new JSONObject().put("require", MysqlAccounts.requireFor(user, !open, site.isEmpty() ? null : site, requireClient));
        }));
        // An account given to a site or to none (the databases page, MYSQL-ACCOUNT-CERTS.md stage 2): root applies the rule
        // as the list will say, before the work part writes it; once per request.
        define(new Op("mysql_account_site", Set.of("/mysql_user_site"), true, false, (ctx, a) -> {
            ctx.once("mysql_account_site");
            String user = a.optString("user", ""), site = a.optString("site", "");
            if (!org.daemoxcp.web.security.SafeNames.mysqlUser(user)) throw new Refused("not an account");
            if (!site.isEmpty() && !org.daemoxcp.web.security.SafeNames.site(site)) throw new Refused("not a site's name");
            if (!site.isEmpty() && !MysqlAccounts.knownSite(site)) return new JSONObject().put("unknown_site", true);
            boolean requireClient = org.daemoxcp.web.Main.dbManager.getMysqlSslConfigDb().optInt("requireClient", 0) == 1;
            try (java.sql.Connection c = org.daemoxcp.web.db.MysqlLocal.root(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), "mysql")) {
                return new JSONObject().put("done", MysqlAccounts.moveToSite(c, user, site.isEmpty() ? null : site, requireClient));
            }
        }));
        // Each account's certificate for the databases list (MysqlAccountState, MYSQL-ACCOUNT-CERTS.md 3.6): what MySQL
        // requires of it, the panel's CA and its copy, which only root reads; the states, the end dates and MySQL's port
        // back, never a certificate or a key. Names of the panel's form only, a list's worth at most.
        define(new Op("mysql_account_certs", Set.of("/get_mysql_user_db_list"), false, false, (ctx, a) -> {
            org.json.JSONArray users = a.optJSONArray("users");
            if (users == null || users.length() > MysqlAccountState.MAX_ACCOUNTS) throw new Refused("not a list of accounts");
            java.util.List<String> names = new java.util.ArrayList<>();
            for (int i = 0; i < users.length(); i++) {
                if (!(users.opt(i) instanceof String u) || !org.daemoxcp.web.security.SafeNames.mysqlUser(u)) throw new Refused("not an account");
                if (!names.contains(u)) names.add(u);
            }
            return MysqlAccountState.reader.apply(names);
        }));
        // The sites an account may be given to (the databases page): the panel's sites' names, as the Sites list.
        define(new Op("mysql_sites", Set.of("/mysql_user_site"), false, false, (ctx, a) -> {
            java.util.List<String> all = VirtualHost.inventoryRead();
            if (all == null) throw new Refused("the sites' folder could not be read");
            return new JSONObject().put("sites", new org.json.JSONArray(all));
        }));
        // The SQL import connects as the account it imports into, with its own certificate: the account as the rule says
        // first (its certificate made when missing). One of the panel's list only (MysqlAccounts.applyOne).
        define(new Op("mysql_account_ready", Set.of("/api/sql/import/start"), true, false, (ctx, a) -> {
            ctx.once("mysql_account_ready");
            String user = a.optString("user", "");
            if (!org.daemoxcp.web.security.SafeNames.mysqlUser(user)) throw new Refused("not an account");
            return new JSONObject().put("ready", MysqlAccounts.ready(user));
        }));
        // An account whose database was deleted (a job, after its request): its certificate revoked and removed, only once
        // MySQL no longer has the account.
        define(new Op("mysql_account_forget", Set.of("/delete_mysql_user"), true, true, (ctx, a) -> {
            String user = a.optString("user", "");
            if (!org.daemoxcp.web.security.SafeNames.mysqlUser(user)) throw new Refused("not an account");
            try (java.sql.Connection c = org.daemoxcp.web.db.MysqlLocal.root(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), "mysql")) {
                if (SiteMysqlHost.existsAnywhere(c, user)) throw new Refused("the account is still in MySQL");
            }
            MysqlAccounts.forgetHere(user);
            return new JSONObject().put("forgotten", true);
        }));
        // A file to import that the work part cannot read (put in sql_imports by root, 0600): given to the work part, the
        // one file named, a regular file with one name only, never through a link (its own folder's, since stage 5).
        define(new Op("take_import_file", Set.of("/api/sql/import/start"), true, false, (ctx, a) -> {
            Path folder = WorkPart.sqlImports();
            Path f;
            try {
                f = org.daemoxcp.web.security.SafeNames.fileIn(folder, a.optString("file", ""));
            } catch (IllegalArgumentException e) {
                throw new Refused("not a file of sql_imports");
            }
            java.nio.file.attribute.PosixFileAttributes at = Files.readAttributes(f, java.nio.file.attribute.PosixFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            Object links = Files.getAttribute(f, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
            if (!at.isRegularFile() || !(links instanceof Integer n) || n != 1) throw new Refused("not a plain file of sql_imports");
            java.nio.file.attribute.PosixFileAttributeView v = Files.getFileAttributeView(f,
                    java.nio.file.attribute.PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            var lookup = f.getFileSystem().getUserPrincipalLookupService();
            v.setOwner(lookup.lookupPrincipalByName(WorkPart.USER));
            v.setGroup(lookup.lookupPrincipalByGroupName(WorkPart.GROUP));
            v.setPermissions(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            return new JSONObject().put("taken", true);
        }));
        // Kafka's turn (KafkaOperation): one for the root part and the work part, so two Kafka operations never run at once.
        // Taken for this request only, released by root when the request ends, whatever the work part does.
        define(new Op("kafka_turn", Set.of("/kafka_api"), true, false, (ctx, a) -> {
            String label = a.optString("label", "");
            if (!LABEL.matcher(label).matches()) throw new Refused("not a label");
            if (ctx.kafkaTurn != null) return new JSONObject();
            String id = "work-" + System.nanoTime();
            String busy = KafkaOperation.take(id, label);
            if (busy != null) return new JSONObject().put("busy", busy);
            ctx.kafkaTurn = id;
            return new JSONObject();
        }));
        // A job keeps the request's turn after the request ends (a connector deleted with its topics, the failed ones
        // cleaned), until it gives it back or AFTER_REQUEST_MS after the request (KafkaOperation.keepUntil).
        define(new Op("kafka_turn_keep", Set.of("/kafka_api"), true, false, (ctx, a) -> {
            if (ctx.kafkaTurn == null) throw new Refused("no Kafka turn to keep");
            ctx.keepTurn = true;
            return new JSONObject();
        }));
        // The turn given back: a creation once Connect has its connector, a job at its end.
        define(new Op("kafka_turn_release", Set.of("/kafka_api", "/kafka_sse"), true, true, (ctx, a) -> {
            String turn = ctx.kafkaTurn;
            ctx.kafkaTurn = null;
            if (turn != null) KafkaOperation.release(turn);
            ctx.turnGivenBack = true;
            return new JSONObject();
        }));
        // A new connector's MySQL password in its file, root:kafka 0640 in Kafka's authentication folder (KafkaAuth):
        // written by root, for a name the panel accepts, never over the file of a connector Connect has.
        define(new Op("kafka_connector_secret", Set.of("/kafka_sse"), true, false, (ctx, a) -> {
            String name = a.optString("connector", ""), password = a.optString("password", "");
            if (!KafkaConnect.validName(name)) throw new Refused("not a connector's name");
            if (password.isEmpty() || password.length() > 1024 || !SECRET.matcher(password).matches()) throw new Refused("not a password");
            if (KafkaConnect.get(KafkaConnect.connectorPath(name, null)).ok()) throw new Refused("a connector Connect has keeps its file");
            return new JSONObject().put("value", KafkaAuth.connectorPassword(name, password));
        }));
        // The file goes with its connector: only once Connect no longer has it (deleted, or a creation that failed).
        define(new Op("kafka_connector_secret_remove", Set.of("/kafka_api", "/kafka_sse"), true, true, (ctx, a) -> {
            String name = a.optString("connector", "");
            if (!KafkaConnect.validName(name)) throw new Refused("not a connector's name");
            for (int i = 0; KafkaConnect.get(KafkaConnect.connectorPath(name, null)).ok(); i++) {
                if (i == 10) throw new Refused("the connector is still in Kafka Connect");
                Thread.sleep(1000);
            }
            KafkaAuth.removeConnectorSecret(name);
            return new JSONObject().put("removed", true);
        }));
        // Debezium's keystore and truststore for MySQL's client certificates: signed with MySQL's CA key, written
        // root:kafka (DebeziumTls), root's both. The work part gets their paths and password for the connector.
        define(new Op("debezium_keystore", Set.of("/kafka_sse"), true, false, (ctx, a) -> {
            JSONObject k = org.daemoxcp.web.handlers.kafka.DebeziumTls.keystore();
            if (k == null) throw new Refused("Debezium's keystore not made (the log says why)");
            return k;
        }));
        // MySQL's address for a new connector: the panel's configuration, root's.
        define(new Op("kafka_mysql_host", Set.of("/kafka_api"), false, false, (ctx, a) -> {
            String h = mysqlHostOfConfig();
            return h == null ? new JSONObject() : new JSONObject().put("host", h);
        }));
        // The passkey confirmation of a deletion: decided here, with the session of the request, never one the work
        // part names (it has none).
        define(new Op("passkey_possible", Set.of("/delete_mysql_user"), false, false, (ctx, a) ->
                new JSONObject().put("possible", org.daemoxcp.web.security.PasskeyService.rpId(ctx.host) != null)));
        define(new Op("passkey_needed", Set.of("/delete_mysql_user"), false, false, (ctx, a) ->
                new JSONObject().put("needed", org.daemoxcp.web.security.AuthStore.adminByUsername(ctx.admin)
                        .map(ad -> !org.daemoxcp.web.security.AuthStore.passkeysOf(ad.id()).isEmpty()).orElse(false))));
        define(new Op("passkey_challenge", Set.of("/delete_mysql_user"), false, false, (ctx, a) -> {
            String rpId = org.daemoxcp.web.security.PasskeyService.rpId(ctx.host);
            if (rpId == null) throw new Refused("no passkey through this address");
            org.daemoxcp.web.security.AuthStore.Admin ad = org.daemoxcp.web.security.AuthStore.adminByUsername(ctx.admin)
                    .orElseThrow(() -> new Refused("no administrator"));
            org.daemoxcp.web.security.PasskeyService.Started st = org.daemoxcp.web.security.PasskeyService.startStepUp(ad,
                    ctx.session, rpId, org.daemoxcp.web.security.PasskeyService.origin(true, ctx.host));
            return new JSONObject().put("request", st.requestId()).put("options", new JSONObject(st.optionsJson()));
        }));
        define(new Op("passkey_verify", Set.of("/delete_mysql_user"), true, false, (ctx, a) -> {
            String request = a.optString("request", ""), credential = a.optString("credential", "");
            if (!REQUEST_ID.matcher(request).matches() || credential.isEmpty() || credential.length() > 16000)
                throw new Refused("not a passkey answer");
            org.daemoxcp.web.security.AuthStore.Admin ad = org.daemoxcp.web.security.AuthStore.adminByUsername(ctx.admin)
                    .orElseThrow(() -> new Refused("no administrator"));
            org.daemoxcp.web.security.PasskeyService.finishStepUp(request, ctx.session, ad.id(), credential);
            return new JSONObject().put("verified", true);
        }));
        // The sites' settings (SITES-OUT-OF-ROOT.md stage 6c): read and drawn by root, which writes the audit line.
        SiteOps.define();
        SiteFtp.define();
    }

    /**
     * MySQL's address for a new connector, from the panel's configuration (root's): the MySQL page's public host, or the
     * panel's address; null without a configuration.
     */
    public static String mysqlHostOfConfig() throws java.sql.SQLException {
        try (java.sql.ResultSet rs = org.daemoxcp.web.Main.dbManager.get_data_config()) {
            if (!rs.next()) return null;
            String pubH = rs.getString("mysql_public_host");
            String panelIp = rs.getString("panel_ip");
            // Neither written: none (until 06/12/2026 an empty address, which the page put in the form as it was).
            return pubH != null && !pubH.isEmpty() ? pubH : panelIp != null && !panelIp.isEmpty() ? panelIp : null;
        }
    }

    /** A refusal whose reason may go back to the work part. */
    static final class Refused extends Exception {
        Refused(String why) { super(why); }
    }

    /** Null if the operation may run with this token now; otherwise why not. Pure but for the clock and the tokens. */
    static String refusal(String token, String opName) {
        return refusal(token, token == null ? null : TOKENS.get(token), opName);
    }

    /** The same with the token's context read once by the caller, the one it then runs with. */
    private static String refusal(String token, Context c, String opName) {
        Op op = OPS.get(opName);
        if (op == null) return "no operation " + opName;
        if (token == null || !TOKEN.matcher(token).matches()) return "no request token";
        if (c == null) return "a token of no request";
        if (c.closedAt > 0 && (!op.afterRequest() || now() - c.closedAt > AFTER_REQUEST_MS)) return "the request has ended";
        if (!op.routes().contains(c.route)) return opName + " is not an operation of " + c.route;
        if (op.changing() && !c.changing) return opName + " changes something, and the request may only read";
        if (op.actions() != null && (c.action == null || !op.actions().contains(c.action)))
            return opName + " is not an operation of the request's action";
        return null;
    }

    /** Runs an operation for the work part: its answer, or a refusal ({@code {"refused": why}}). */
    static JSONObject run(String token, String opName, JSONObject args) {
        Context ctx = token == null ? null : TOKENS.get(token);
        String why = refusal(token, ctx, opName);
        if (why != null) {
            LOGGER.warning("[WorkOps] " + opName + " refused: " + why);
            return new JSONObject().put("refused", why);
        }
        JSONObject a = args == null ? new JSONObject() : args;
        Exception[] thrown = { null };
        JSONObject out = org.daemoxcp.web.i18n.I18n.inLanguage(ctx.lang, () -> {
            try {
                return OPS.get(opName).handler().run(ctx, a);
            } catch (Exception e) {
                thrown[0] = e;
                return null;
            }
        });
        try {
            if (thrown[0] != null) throw thrown[0];
            return out;
        } catch (Refused e) {
            LOGGER.warning("[WorkOps] " + opName + " refused: " + e.getMessage());
            return new JSONObject().put("refused", e.getMessage());
        } catch (Exception e) {
            LOGGER.log(java.util.logging.Level.WARNING, "[WorkOps] " + opName + " failed", e);
            return new JSONObject().put("failed", true);
        }
    }

    // ===================== The root part: the socket =====================

    static Path runDir = Path.of(System.getProperty("daemoxcp.web.ops.run.dir", "/var/run/" + Product.SLUG + "-ops"));
    public static Path socket() { return runDir.resolve("ops.sock"); }
    private static volatile RootChannel channel;

    /**
     * Why the socket could not be opened, said so that it can be acted on: a missing user or group by its name (the
     * exception has no message: "could not be opened: null" on a clean install's first start, 12/12/2026), otherwise
     * the exception's message or, without one, its kind. Pure but for the socket's path.
     */
    static String whyNotOpened(Exception e) {
        String what = e instanceof java.nio.file.attribute.UserPrincipalNotFoundException u ? "no user or group " + u.getName()
                : e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        return "the root operations' socket " + socket() + " could not be opened: " + what;
    }

    /** The root part opens the socket for the work part (its folder made again: /var/run is emptied at boot). */
    public static synchronized String open() {
        try {
            if (Files.isSymbolicLink(runDir) || (Files.exists(runDir, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(runDir, LinkOption.NOFOLLOW_LINKS)))
                Files.delete(runDir);
            Files.createDirectories(runDir);
            PanelSeparation.set(runDir, "root", WorkPart.GROUP, "rwxr-x---");
            if (channel != null) channel.close();
            channel = RootChannel.open(socket(), WorkPart.GROUP, WorkPart.USER, WorkOps::serve);
            return null;
        } catch (IOException | RuntimeException e) {
            return whyNotOpened(e);
        }
    }

    static void serve(RootChannel.Request r, ForwardedExchange exchange) throws IOException {
        byte[] b = answer(r.route(), r.body()).toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, b.length);
        try (OutputStream os = exchange.getResponseBody()) { os.write(b); }
    }

    /** Root's answer to a question of the work part's: its route ({@code /op/<name>}) and its body, as they came. */
    static JSONObject answer(String route, byte[] body) {
        if (!route.startsWith("/op/")) return new JSONObject().put("refused", "not an operation");
        JSONObject in;
        try {
            in = new JSONObject(new String(body, StandardCharsets.UTF_8));
        } catch (org.json.JSONException e) {
            in = new JSONObject();
        }
        return run(in.optString("token", null), route.substring("/op/".length()), in.optJSONObject("args"));
    }

    // ===================== The work part: asking =====================

    /** The token of the request this thread is serving (WorkChannel sets it), or of the job it runs. */
    static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    public static String currentToken() { return CURRENT.get(); }

    public static void setCurrent(String token) {
        if (token == null) CURRENT.remove();
        else CURRENT.set(token);
    }

    /** A job of the request's, with its token on its own thread. */
    public static Runnable withToken(Runnable job) {
        String t = CURRENT.get();
        return () -> {
            CURRENT.set(t);
            try {
                job.run();
            } finally {
                CURRENT.remove();
            }
        };
    }

    /** How the work part reaches root: a route ({@code /op/<name>}) and its body, root's answer. */
    interface Transport {
        JSONObject ask(String route, JSONObject body) throws IOException;
    }

    /** Root's socket; the tests answer in the same process, through {@link #answer} (FakeExchange). */
    static volatile Transport transport = (route, body) -> RootChannel.operation(socket(), route, body, 120);

    /** An operation, with this thread's token: its answer; IOException when refused, failed or not answered. */
    public static JSONObject call(String op, JSONObject args) throws IOException {
        JSONObject body = new JSONObject().put("token", String.valueOf(CURRENT.get())).put("args", args == null ? new JSONObject() : args);
        JSONObject a = transport.ask("/op/" + op, body);
        if (a.has("refused")) throw new IOException(op + " refused by the root part: " + a.optString("refused"));
        if (a.optBoolean("failed")) throw new IOException(op + " failed in the root part");
        return a;
    }
}
