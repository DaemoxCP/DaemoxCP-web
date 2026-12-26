package org.daemoxcp.web.system;

import com.sun.net.httpserver.HttpServer;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.security.AuthStore;
import org.daemoxcp.web.security.LoginCodes;
import org.daemoxcp.web.db.DatabaseManager;
import org.daemoxcp.web.webserver.SSLWebServer;
import org.daemoxcp.web.webserver.WebSessions;

import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;

/**
 * The panel's real login, Account and database-deletion handlers on plain HTTP, for
 * login-browser-test.js. Chromium allows WebAuthn on http://*.localhost (a secure context),
 * not on a site with a certificate error, so the server listens on 127.0.0.1 and the browser
 * calls it panel.localhost. Everything else is the real code: the pages and their files (/assets/),
 * the SQLite database, sessions, CSRF, PasskeyService. Two things are fake:
 * MySQL (the deletion works on an in-memory database list) and the mail server (each email is
 * appended to mail.log, where the browser test reads the codes).
 *
 * Run from a directory holding database/ and a copy of the jar (the pages go next to it):
 *   java -cp "tests:$D/daemoxcp-web.jar" org.daemoxcp.web.system.LoginE2EServer <port>
 * It prints READY on stderr when it listens.
 */
public class LoginE2EServer {

    static final class MemoryMysql implements DeleteDatabase.Mysql {
        final List<String> databases = new ArrayList<>(List.of("db_shop"));
        @Override public boolean databaseExists(String db) { return databases.contains(db); }
        @Override public long[] tablesAndSize(String db) { return new long[] { 4, 2L * 1024 * 1024 }; }
        @Override public List<String> otherDatabases(String u, String db) { return List.of(); }
        @Override public List<String> host(String u, String db) { return databases.isEmpty() ? List.of() : List.of("localhost"); }
        @Override public Path copy(String db) throws Exception {
            Path f = Paths.get("backups").resolve(db + ".sql");
            Files.createDirectories(f.getParent());
            Files.writeString(f, "-- " + db + "\n");
            return f.toAbsolutePath();
        }
        @Override public void delete(String db, String u, List<String> h) { databases.remove(db); }
    }

    /** As SSLWebServer.addContext: the language of each request (cookie or browser) for I18n.tr. */
    static void ctx(HttpServer s, String path, com.sun.net.httpserver.HttpHandler h) {
        s.createContext(path, SSLWebServer.withLanguage(h));
    }

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        PrintStream err = System.err;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        // The real handlers run here, and they write to the access log: not the system
        // one, or a test session with the browser would get an address blocked.
        FakeExchange.useTemporaryAuthLog();
        Main.dbManager = new DatabaseManager();
        if (Main.dbManager.check_tables() < 2) { Main.dbManager.create_tables(); Main.dbManager.insert_data_default(); }
        Main.dbManager.ensureAuthTablesExist();
        AuthStore.migrate();
        try (Statement st = Main.dbManager.get_connection().createStatement()) {
            st.executeUpdate("UPDATE config SET panel_ip = 'panel.localhost', panel_port = '" + port + "'");
        }
        // A server with what the pages of this test are for: the page of a service that is not installed is not there.
        for (String service : List.of("nginx", "php", "mysql")) Main.dbManager.setServiceInstalled(service, true);
        Main.dbManager.insertMysqlUser("u_shop", "Shop-Pw-9", "db_shop", "Shop");
        Main.sessionsManager = new WebSessions();
        DeleteDatabase.mysql = new MemoryMysql();
        LoginCodes.mailer = (to, m) -> Files.writeString(Paths.get("mail.log"),
                "TO " + to + "\nSUBJECT " + m.subject() + "\n" + m.text() + "\n.\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        LoginCodes.synchronousMail = true;

        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        s.setExecutor(Executors.newCachedThreadPool());
        // The real route table, each route behind its access check, as Main registers them.
        java.util.Set<String> served = java.util.Set.of("/vendor/", "/fa/", "/assets/", "/", "/home", "/logout", "/account", "/i18n/",
                "/api/language", "/api/passkeys/authenticate-options", "/api/passkeys/authenticate", "/api/login/code/request",
                "/api/login/code/verify", "/api/login/console/verify", "/api/account", "/api/account/email/request",
                "/api/account/email/confirm", "/api/passkeys/register-options", "/api/passkeys/register", "/api/passkeys/delete",
                "/list_mysql_user_db", "/get_mysql_user_db_list", "/delete_mysql_user", "/admins", "/api/admins", "/files", "/settings",
                // Confirming who you are before changing the administrators (Access.CONFIRMED).
                "/api/stepup");
        for (org.daemoxcp.web.webserver.Routes.Route r : org.daemoxcp.web.webserver.Routes.all())
            if (served.contains(r.path()))
                ctx(s, r.path(), org.daemoxcp.web.webserver.Access.guard(r.access(), r.handler().get()));
        // What the home page asks for and this test does not need (they run system commands):
        // an empty JSON answer, so the page shows "not available" instead of the login HTML.
        com.sun.net.httpserver.HttpHandler notHere = ex -> {
            byte[] b = "{\"success\":false}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(404, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        };
        for (String path : List.of("/stats", "/services_action", "/services_status", "/kafka_api", "/system_api", "/api/panel_info", "/api/panel_details"))
            s.createContext(path, notHere);
        s.start();
        err.println("READY");
    }
}
