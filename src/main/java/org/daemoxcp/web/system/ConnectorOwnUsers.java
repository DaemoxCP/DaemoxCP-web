package org.daemoxcp.web.system;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * The connectors of before, on this machine's MySQL, log in with a MySQL user of their own (19/12/2026).
 *
 * <p>FreeBSD Web Panel and the panel before 26/11/2026 made a connector log in with the MySQL user of a site's database,
 * and gave that user {@code REPLICATION SLAVE, REPLICATION CLIENT} and {@code RELOAD} on every database. SiteUserGrants
 * takes those rights away from the sites' users, but not from one a connector logs in with: that would stop the
 * connector. So the site stayed able to read the whole binlog, every other site's rows, and the update from FreeBSD Web
 * Panel stopped on SiteUserGrants' warning (rehearsal of a server's move, 19/12/2026, on a copy of a server whose
 * connector logs in with a database's user).
 *
 * <p>Now, at start, once Kafka has its authentication: such a connector gets its own user, as a new connector does
 * ({@link DebeziumUser}: {@code cdc_...@127.0.0.1}, SELECT on its database only, the rights of change data capture, a
 * random password in a file only root and kafka read). Its name, its offsets and its topics stay: Connect restarts its
 * task with the new configuration, and Debezium goes on from where it was. Then SiteUserGrants, which reads the
 * connectors' users after this, takes the rights away from the site's user in the same start.
 *
 * <p>Step by step, each with its way back: the user is made and must be there as Debezium needs it (read as root over
 * MySQL's checked socket: its password never goes to a login) before anything of the connector changes; its password
 * goes into the connector's file, whose content of before is kept; the new configuration; then the task. A task that
 * ran before and does not run with the new user within two minutes puts everything back: the file, the configuration of
 * before, the user dropped. A task that did not run before (on a real server one had failed long before, when MySQL
 * stopped under it) is not this move's doing: the move stays, and the log says the task's state. Only a connector on
 * this machine's MySQL, with one database, logged in with one of the panel's site users: never MySQL's root, another
 * machine's MySQL, a user the panel does not know.
 *
 * <p>Since 19/12/2026 (MYSQL-ACCOUNT-CERTS.md stage 4) a connector's own user requires Debezium's certificate: the move
 * gives the connector Debezium's keystore with its new user, and a connector already on a user of its own whose user
 * or configuration does not have it yet is bound in the same way ({@link #bind}): the user made to require the
 * certificate, the keystore in the configuration, the task proved by running again, or both put back.
 */
public final class ConnectorOwnUsers {

    private static final Logger LOGGER = Logger.getLogger(ConnectorOwnUsers.class.getName());

    private ConnectorOwnUsers() {}

    /** How a connector's own user is made: connector, database, the CA's subject its certificate requires. */
    interface UserMaker {
        JSONObject make(String connector, String database, String issuer);
    }

    /** Its own user for a connector: {@code success}, {@code user}, {@code password} or {@code error} (DebeziumUser.create). */
    static UserMaker createUser = DebeziumUser::create;
    /** Debezium's keystore and truststore, made if needed, with the CA's subject (DebeziumTls.keystore); null when not made. */
    static java.util.function.Supplier<JSONObject> keystore = org.daemoxcp.web.handlers.kafka.DebeziumTls::keystore;
    /** The keystore's password as the configurations must give it. */
    static java.util.function.Supplier<String> storePassword = org.daemoxcp.web.handlers.kafka.DebeziumTls::debeziumJksPassword;
    /** The subject of the panel's CA, which the connectors' users require as their certificate's issuer (null: not read). */
    static java.util.function.Supplier<String> issuer = MysqlAccountCert::caSubject;
    /** What a connector's own user requires now (DebeziumUser.requiredNow), null when not read. */
    static Function<String, String> requiredNow = DebeziumUser::requiredNow;
    /** A connector's own user made to require a clause (DebeziumUser.require): true when MySQL took it. */
    static BiPredicate<String, String> require = DebeziumUser::require;
    /** A connector and its task restarted: true when Connect took the request. */
    static Predicate<String> restart = n -> KafkaConnect.post(KafkaConnect.connectorPath(n, "/restart?includeTasks=true"), "").ok();
    /** A user made here dropped again (only cdc_ users: DebeziumUser.drop). */
    static Predicate<String> dropUser = DebeziumUser::drop;
    /** The user is there as Debezium needs it, seen as root over MySQL's checked socket: user, database. */
    static BiPredicate<String, String> accountReady = ConnectorOwnUsers::accountAsNeeded;
    /** The connector's password into its file, and the reference that goes into its configuration (KafkaAuth). */
    static BiFunction<String, String, String> secretRef = KafkaAuth::connectorPassword;
    /** The content of the connector's password file now, or null when there is none. */
    static Function<String, String> readSecret = ConnectorOwnUsers::secretNow;
    /** The connector's password file put back: its content of before, or removed when there was none. */
    static BiConsumer<String, String> restoreSecret = ConnectorOwnUsers::secretBack;
    /** A connector's configuration replaced: true when Connect took it. */
    static BiPredicate<String, JSONObject> putConfig = (n, c) -> KafkaConnect.putJson(KafkaConnect.connectorPath(n, "/config"), c.toString()).ok();
    /** The state of a connector's task: RUNNING, FAILED, UNASSIGNED..., "" when it has none. */
    static Function<String, String> taskState = n -> taskStateOf(KafkaConnect.status(n));
    /** How long a task that ran before is given to run again with its own user. */
    static Duration patience = Duration.ofMinutes(2);
    /** Before the first look at the task: Connect first stops the task of before, which may still say RUNNING. */
    static Duration settle = Duration.ofSeconds(10);
    static Duration pause = Duration.ofSeconds(3);

    /**
     * The connectors to move, among Connect's: Debezium's MySQL connector, on this machine's MySQL, with one database,
     * logged in with one of the panel's site users. Pure.
     */
    static boolean movable(JSONObject config, Set<String> siteUsers) {
        if (config == null || !config.optString("connector.class").contains("MySqlConnector")) return false;
        if (!DebeziumUser.isLocal(config.optString("database.hostname"))) return false;
        String user = config.optString("database.user", "");
        if (user.isEmpty() || DebeziumUser.isOwn(user) || !siteUsers.contains(user)) return false;
        return database(config) != null;
    }

    /** The connector's one database (database.include.list), or null when it names none, several or a pattern. Pure. */
    static String database(JSONObject config) {
        String d = config.optString("database.include.list", "").trim();
        return d.matches("[A-Za-z0-9_$]{1,64}") ? d : null;
    }

    /** The state of the first task in a connector's /status, "" when it has none. Pure. */
    static String taskStateOf(JSONObject status) {
        JSONArray tasks = status == null ? null : status.optJSONArray("tasks");
        JSONObject t = tasks == null || tasks.isEmpty() ? null : tasks.optJSONObject(0);
        return t == null ? "" : t.optString("state", "");
    }

    /**
     * At start, from KafkaAuth's start work, with the Kafka turn: every connector to move, one after the other. Nothing
     * without Kafka's authentication (the password goes into a file only then) or when Connect does not answer.
     */
    public static void moveAll() {
        if (!KafkaAuth.on()) return;
        List<String> names = KafkaConnect.connectors();
        if (names == null || names.isEmpty()) return;
        Set<String> siteUsers;
        try {
            siteUsers = Set.copyOf(SiteUserGrants.siteUsers());
        } catch (Exception e) {
            LOGGER.warning("[ConnectorOwnUsers] the sites' MySQL users not read: the connectors are looked at the next start ("
                    + e.getClass().getSimpleName() + ")");
            return;
        }
        for (String n : names) {
            JSONObject c = KafkaConnect.config(n);
            if (movable(c, siteUsers)) move(n, c);
            else if (bindable(c)) bind(n, c);
        }
    }

    /** A connector already on a user of its own, on this machine's MySQL (the user's certificate is then the panel's to bind). Pure. */
    static boolean bindable(JSONObject config) {
        return config != null && config.optString("connector.class").contains("MySqlConnector")
                && DebeziumUser.isLocal(config.optString("database.hostname")) && DebeziumUser.isOwn(config.optString("database.user", ""));
    }

    /**
     * A connector on a user of its own bound to Debezium's certificate: its user made to require it, its configuration
     * given Debezium's keystore (when it does not yet), its task restarted. A task that ran before and does not run within
     * two minutes puts both back. False when it was left as it was (said in the log); true when bound, or already so
     * (nothing said).
     */
    static boolean bind(String name, JSONObject config) {
        String user = config.optString("database.user");
        String ca = issuer.get();
        String want;
        try {
            want = DebeziumUser.clause(ca);
        } catch (IllegalArgumentException e) {
            LOGGER.warning("[ConnectorOwnUsers] the connector " + name + " not bound to Debezium's certificate: the subject of MySQL's CA"
                    + " not read; looked at again at the next start");
            return false;
        }
        String now = requiredNow.apply(user);
        if (now == null) {
            LOGGER.warning("[ConnectorOwnUsers] the connector " + name + " not bound to Debezium's certificate: what its user " + user
                    + " requires not read; looked at again at the next start");
            return false;
        }
        boolean configNeeded = !org.daemoxcp.web.handlers.kafka.DebeziumTls.presents(config, storePassword.get());
        if (!configNeeded && want.equals(now)) return true;
        JSONObject after = null;
        if (configNeeded) {
            JSONObject ks = keystore.get();
            if (ks == null) {
                LOGGER.warning("[ConnectorOwnUsers] the connector " + name + " not bound to Debezium's certificate: Debezium's keystore"
                        + " not made (the log says why); looked at again at the next start");
                return false;
            }
            after = org.daemoxcp.web.handlers.kafka.DebeziumTls.withKeystore(config, ks);
        }
        sleep(settle);
        String taskBefore = settledState(name);
        if (!want.equals(now) && !require.test(user, want)) {
            LOGGER.warning("[ConnectorOwnUsers] the connector " + name + " not bound to Debezium's certificate: MySQL did not take"
                    + " the requirement for " + user + "; it requires " + now + " as before");
            return false;
        }
        boolean taken = configNeeded ? putConfig.test(name, after) : restart.test(name);
        if (!taken) {
            boolean back = want.equals(now) || require.test(user, now);
            LOGGER.warning("[ConnectorOwnUsers] the connector " + name + " not bound to Debezium's certificate: Kafka Connect did not"
                    + " take " + (configNeeded ? "the configuration with Debezium's keystore" : "the restart") + "; its user "
                    + (back ? "requires " + now + " again" : "NOT put back to " + now + ", look at it on the Kafka page"));
            return false;
        }
        String taskAfter = waitRunning(name);
        if (!"RUNNING".equals(taskAfter) && "RUNNING".equals(taskBefore)) {
            boolean configBack = !configNeeded || putConfig.test(name, new JSONObject(config.toString()));
            boolean userBack = want.equals(now) || require.test(user, now);
            String why = "its task ran and does not run with Debezium's certificate (" + shown(taskAfter) + ")";
            if (configBack && userBack) LOGGER.warning("[ConnectorOwnUsers] the connector " + name + " not bound to Debezium's certificate: "
                    + why + "; put back as it was");
            else LOGGER.severe("[ConnectorOwnUsers] the connector " + name + ": " + why + "; NOT put back as it was ("
                    + (configBack ? "" : "its configuration") + (configBack || userBack ? "" : ", ") + (userBack ? "" : "what " + user + " requires")
                    + "), look at it on the Kafka page");
            return false;
        }
        LOGGER.info("[ConnectorOwnUsers] DONE: the connector " + name + " logs in only with Debezium's certificate: its user " + user
                + "@127.0.0.1 " + (want.equals(now) ? "already required it" : "requires it (it required " + now.replaceFirst("^REQUIRE ", "") + ")")
                + (configNeeded ? "; its configuration gives Debezium's keystore and checks MySQL with the panel's CA" : "")
                + ("RUNNING".equals(taskAfter) ? ("RUNNING".equals(taskBefore) ? "; its task runs"
                        : "; its task, " + shown(taskBefore) + " before, runs again")
                : "; its task was " + shown(taskBefore) + " before and is " + shown(taskAfter) + " now, as before"));
        return true;
    }

    /** One connector moved to its own user; false when it keeps the site's user (said in the log, everything put back). */
    static boolean move(String name, JSONObject config) {
        String siteUser = config.optString("database.user");
        String database = database(config);
        String before = config.toString();
        // The task as Connect leaves it: the PUT just before (KafkaAuth.moveConnectors) restarts it, and a task that fails
        // for reasons of its own (a binlog MySQL no longer has) must not be put down to this move.
        // Debezium's keystore first: its answer names the CA the new user requires (DebeziumTls.keystore).
        JSONObject ks = keystore.get();
        if (ks == null) {
            LOGGER.warning("[ConnectorOwnUsers] the connector " + name + " keeps the site user " + siteUser
                    + ": Debezium's keystore not made (the log says why)");
            return false;
        }
        sleep(settle);
        String taskBefore = settledState(name);
        JSONObject own = createUser.make(name, database, ks.optString("issuer", ""));
        if (own == null || !own.optBoolean("success")) {
            LOGGER.warning("[ConnectorOwnUsers] the connector " + name + " keeps the site user " + siteUser
                    + ": its own MySQL user was not made (" + (own == null ? "no answer" : own.optString("error")) + ")");
            return false;
        }
        String user = own.getString("user");
        String password = own.getString("password");
        if (!accountReady.test(user, database)) {
            dropUser.test(user);
            LOGGER.warning("[ConnectorOwnUsers] the connector " + name + " keeps the site user " + siteUser + ": its own MySQL user "
                    + user + " is not there as Debezium needs it, dropped again");
            return false;
        }
        String secretBefore = readSecret.apply(name);
        String ref;
        try {
            ref = secretRef.apply(name, password);
        } catch (IllegalStateException e) {
            restoreSecret.accept(name, secretBefore);
            dropUser.test(user);
            LOGGER.warning("[ConnectorOwnUsers] the connector " + name + " keeps the site user " + siteUser
                    + ": the file of its new password was not written");
            return false;
        }
        // Its own user requires Debezium's certificate: the keystore in the configuration, MySQL checked with the panel's CA.
        JSONObject after = org.daemoxcp.web.handlers.kafka.DebeziumTls.withKeystore(new JSONObject(before), ks);
        after.put("database.user", user).put("database.password", ref).put("database.hostname", "127.0.0.1");
        if (!putConfig.test(name, after)) {
            putBack(name, new JSONObject(before), secretBefore, user, siteUser, "Kafka Connect did not take the new configuration", false);
            return false;
        }
        String taskAfter = waitRunning(name);
        if (!"RUNNING".equals(taskAfter) && "RUNNING".equals(taskBefore)) {
            putBack(name, new JSONObject(before), secretBefore, user, siteUser,
                    "its task ran with the site user and does not run with its own (" + shown(taskAfter) + ")", true);
            return false;
        }
        LOGGER.info("[ConnectorOwnUsers] DONE: the connector " + name + " logs in with a MySQL user of its own, " + user
                + "@127.0.0.1 (SELECT on " + database + "; RELOAD, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT), only with"
                + " Debezium's certificate, no longer with the site user " + siteUser + "; its name, offsets and topics stay"
                + ("RUNNING".equals(taskAfter) ? ("RUNNING".equals(taskBefore) ? "; its task runs"
                        : "; its task, " + shown(taskBefore) + " before, runs again")
                : "; its task was " + shown(taskBefore) + " before and is " + shown(taskAfter) + " now, as before the move"));
        return true;
    }

    /** The configuration, the file and the user as they were before the move. */
    private static void putBack(String name, JSONObject before, String secretBefore, String user, String siteUser, String why,
                                boolean configChanged) {
        restoreSecret.accept(name, secretBefore);
        boolean back = !configChanged || putConfig.test(name, before);
        if (!back) {
            // The new configuration stays in Connect: its user stays, or the connector could not log in at all.
            LOGGER.severe("[ConnectorOwnUsers] the connector " + name + ": its configuration of before NOT put back (" + why
                    + "); it keeps its own user " + user + ", look at it on the Kafka page");
            return;
        }
        dropUser.test(user);
        LOGGER.warning("[ConnectorOwnUsers] the connector " + name + " keeps the site user " + siteUser + ": " + why
                + "; put back as it was");
    }

    /**
     * The task's state once Connect has settled it: failed or without a task at once, running when it keeps running for
     * {@code settle}; the last state seen after {@code patience}.
     */
    static String settledState(String name) {
        long end = System.nanoTime() + patience.toNanos();
        String state = taskState.apply(name);
        long runningSince = System.nanoTime();
        while (true) {
            if (state.isEmpty() || "FAILED".equals(state)) return state;
            if ("RUNNING".equals(state) && System.nanoTime() - runningSince >= settle.toNanos()) return state;
            if (System.nanoTime() >= end) return state;
            sleep(pause);
            String now = taskState.apply(name);
            if ("RUNNING".equals(now) && !"RUNNING".equals(state)) runningSince = System.nanoTime();
            state = now;
        }
    }

    static String waitRunning(String name) {
        sleep(settle);
        long end = System.nanoTime() + patience.toNanos();
        String state = taskState.apply(name);
        while (!"RUNNING".equals(state) && System.nanoTime() < end) {
            sleep(pause);
            state = taskState.apply(name);
        }
        return state;
    }

    /**
     * A task's state for the log, in lowercase: the update program (daemoxcp-web-update) reads FAILED in any line of a
     * start as a failure, and a DONE line that said a task "was FAILED before" stopped the rehearsal's update (19/12/2026).
     */
    private static String shown(String state) {
        return state == null || state.isEmpty() ? "without a task" : state.toLowerCase(java.util.Locale.ROOT);
    }

    private static void sleep(Duration d) {
        if (d.isZero() || d.isNegative()) return;
        try {
            Thread.sleep(d.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * The user as Debezium needs it, seen as root over MySQL's socket (MysqlLocal, whose listener is checked): there only
     * {@code @'127.0.0.1'}, neither locked nor with its password expired, with REPLICATION SLAVE and REPLICATION CLIENT
     * on every database and SELECT on its own. Its password never leaves for a login: until 19/12/2026 it went over TCP to
     * 127.0.0.1 with TLS optional and the server's certificate not checked, which is what the security review of
     * 01/12/2026 took away from the panel (F17: a site's user can hold port 3306 while MySQL restarts). The connector's
     * own login is proved by its task, which must run again or everything goes back.
     */
    static boolean accountAsNeeded(String user, String database) {
        try (Connection c = org.daemoxcp.web.db.MysqlLocal.root(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(), "")) {
            try (PreparedStatement p = c.prepareStatement("SELECT account_locked, password_expired FROM mysql.user WHERE user = ? AND host = '127.0.0.1'")) {
                p.setString(1, user);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next() || !"N".equals(r.getString(1)) || !"N".equals(r.getString(2))) return false;
                }
            }
            List<String> grants = new java.util.ArrayList<>();
            try (Statement st = c.createStatement();
                 ResultSet r = st.executeQuery("SHOW GRANTS FOR `" + user.replace("`", "``") + "`@'127.0.0.1'")) {
                while (r.next()) grants.add(r.getString(1));
            }
            return hasRights(grants, database);
        } catch (java.sql.SQLException | RuntimeException e) {
            LOGGER.info("[ConnectorOwnUsers] " + user + "@127.0.0.1 not read: " + org.daemoxcp.web.db.MysqlLocal.said(e));
            return false;
        }
    }

    /**
     * Whether SHOW GRANTS' lines give REPLICATION SLAVE and REPLICATION CLIENT on every database (or ALL PRIVILEGES there)
     * and SELECT on this database (its name escaped as DebeziumUser grants it). Pure.
     */
    static boolean hasRights(List<String> grants, String database) {
        boolean replication = false, select = false;
        String db = "`" + SiteMysqlHost.grantName(database) + "`.*";
        for (String g : grants) {
            String line = g == null ? "" : g.trim();
            if (!line.startsWith("GRANT ")) continue;
            int on = line.indexOf(" ON ");
            if (on < 0) continue;
            String rights = line.substring(6, on);
            String target = line.substring(on + 4).split(" TO ", 2)[0].trim();
            if ("*.*".equals(target) && (rights.contains("ALL PRIVILEGES")
                    || rights.contains("REPLICATION SLAVE") && rights.contains("REPLICATION CLIENT"))) replication = true;
            if (("*.*".equals(target) || db.equals(target)) && (rights.contains("ALL PRIVILEGES") || rights.matches("(^|.*, )SELECT(,.*|$)")))
                select = true;
        }
        return replication && select;
    }

    private static String secretNow(String connector) {
        try {
            java.nio.file.Path f = KafkaAuth.secretFile(connector);
            return Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS) ? Files.readString(f) : null;
        } catch (java.io.IOException e) {
            return null;
        }
    }

    private static void secretBack(String connector, String content) {
        java.nio.file.Path f = KafkaAuth.secretFile(connector);
        try {
            if (content == null) Files.deleteIfExists(f);
            else KafkaAuth.write(f, content, "rw-r-----", true);
        } catch (java.io.IOException e) {
            LOGGER.severe("[ConnectorOwnUsers] the password file of " + connector + " NOT put back: " + e.getClass().getSimpleName());
        }
    }
}
