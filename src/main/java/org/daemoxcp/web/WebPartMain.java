package org.daemoxcp.web;

import java.io.*;
import org.daemoxcp.web.handlers.account.Login;
import org.daemoxcp.web.webserver.SSLWebServer;

/**
 * The web part's process (PRIVILEGE-SEPARATION.md): daemoxcp_web, started by the root part with --web-part, the
 * port, TLS and the pages, everything else forwarded to the root part.
 *
 * <p>Split out of {@link Main} (CLASS-SPLIT.md, stage 4).
 */
final class WebPartMain {

    private WebPartMain() {}

    /**
     * The web part of the separated panel (--web-part), as daemoxcp_web, started by the root part (PanelSeparation):
     * the sign-in's database and its own secrets file only; the configuration, the audit lines, the sign-in log and the
     * banned addresses through the root part over the socket. Its exit code: daemon(8) starts it again if it stops.
     */
    static int runWebPart() {
        System.out.println("Starting the web part");   // the update program looks for it: what is said from here on, this start said
        // No system command from here on (stage 5): every process of the panel starts in Shell, which refuses them here.
        org.daemoxcp.web.util.Shell.webPartOnly();
        SSLWebServer.mode = SSLWebServer.Mode.WEB_PART;
        org.daemoxcp.web.security.PanelSecrets.useWebPartFile();
        // No sign-in database here (stage 6): the root part signs in, keeps the sessions and writes the administrators.
        org.daemoxcp.web.security.AuthDatabase.webPart = true;
        java.nio.file.Path socket = org.daemoxcp.web.system.PanelSeparation.socket();
        org.daemoxcp.web.webserver.WebConfig.useSource(org.daemoxcp.web.webserver.WebConfig.fromRootPart(socket));
        org.daemoxcp.web.webserver.SessionView.remote = org.daemoxcp.web.webserver.SessionView.overSocket(socket);
        // One second at most: the operation never waits behind the root part's handlers, so it answers in milliseconds.
        // With the root part stuck the sign-in page still comes at once (stage 2), without a token: signing in needs the
        // root part anyway, and the attempt then says it does not answer.
        Login.tokenSource = () -> {
            try {
                return org.daemoxcp.web.webserver.RootChannel.operation(socket, "/op/pre-login-token", null, 1).optString("token", "");
            } catch (IOException e) {
                java.util.logging.Logger.getLogger(Main.class.getName()).warning("Web part: no sign-in token from the root part: " + e.getMessage());
                return "";
            }
        };
        org.daemoxcp.web.system.BannedAddresses.remote = () -> {
            try {
                // Null when the root part could not read its file, or said nothing: the list as it was (loadRemote).
                org.json.JSONObject answer = org.daemoxcp.web.webserver.RootChannel.operation(socket, "/op/banned", null);
                return answer.has("text") && !answer.isNull("text") ? answer.optString("text", null) : null;
            } catch (IOException e) {
                return null;
            }
        };
        // The first list now, while the root part that started this process answers (BannedAddresses.preload).
        org.daemoxcp.web.system.BannedAddresses.preload();
        // The configuration from the root part: it opened the socket before starting this process.
        int port = -1;
        for (int i = 0; i < 30 && port < 0; i++) {
            try { port = Integer.parseInt(org.daemoxcp.web.webserver.WebConfig.panelPort()); }
            catch (NumberFormatException e) { try { Thread.sleep(1000); } catch (InterruptedException ie) { return 1; } }
        }
        if (port < 0) {
            System.out.println("Web part: no configuration from the root part on " + socket);
            return 1;
        }
        try {
            SSLWebServer server = new SSLWebServer(port, org.daemoxcp.web.webserver.WebConfig.certificate(),
                    org.daemoxcp.web.security.PanelSecrets.panelTlsKey());
            org.daemoxcp.web.webserver.Routes.register(server);
            server.start();
            org.daemoxcp.web.system.TimeSetup.follow();
        } catch (Exception e) {
            System.out.println("Web part: the HTTPS server did not start: " + e.getMessage());
            return 1;
        }
        System.out.println(org.daemoxcp.web.system.Product.NAME + " web part on port " + port + " as "
                + System.getProperty("user.name") + ", pid " + ProcessHandle.current().pid()
                + (org.daemoxcp.web.util.Shell.inWebPart() ? ", no system commands" : ""));
        System.out.flush();
        try {
            new java.util.concurrent.CountDownLatch(1).await();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        return 0;
    }
}
