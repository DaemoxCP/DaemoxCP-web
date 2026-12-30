package org.daemoxcp.web.handlers.vhost;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.content.PanelContent;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.Main;
import org.daemoxcp.web.webserver.PageRenderer;
import org.daemoxcp.web.webserver.SessionCookie;
import org.daemoxcp.web.webserver.HostCheck;
import org.daemoxcp.web.webserver.RequestOrigin;
import org.daemoxcp.web.webserver.Responses;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.logging.Level;
import java.util.logging.Logger;

public class EditVhostPage implements HttpHandler {
    private static final Logger LOGGER = Logger.getLogger(EditVhostPage.class.getName());
    private static final String DASHBOARD_PATH = "/index"; // Replace with your dashboard path

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        // The headers every page has (the strict policy, HSTS, nosniff...): this page had only the policy until 28/11/2026.
        Responses.addSecurityHeaders(exchange);
        try {
            if (!HostCheck.check_host(exchange)) {
                HostCheck.refuse(exchange);
                return;
            }
            // Check for session cookie
            String sessionId = SessionCookie.token(exchange);
            //LOGGER.info("sessionId = "+ sessionId );
            String userAgent = RequestOrigin.getUserAgent(exchange);
            if (!Main.sessionsManager.checkExistingSession(sessionId, userAgent, RequestOrigin.getRealIpAddress(exchange))) {
                // Valid session exists, redirect to dashboard
                redirectToDashboard(exchange);
                return;
            }
            // The query as it came, decoded once.
            String vhost = org.daemoxcp.web.webserver.ExchangeHelpers.param(exchange.getRequestURI().getRawQuery(), "vhostname");
            // Only a virtual host that exists: the name goes into the certificate paths
            // and into the page. Before, a link with an invented name put scripts into the page.
            if (!org.daemoxcp.web.system.VirtualHost.exists(vhost)) {
                exchange.getResponseHeaders().set("Location", "/virtualhosts");
                exchange.sendResponseHeaders(302, -1);
                exchange.getResponseBody().close();
                return;
            }
            // The page lives as files of its own (Pages, CLASS-SPLIT.md stage 2): drawn here, not read from admin_pages/.
            // The site's names and certificates go into its HTML only, never into its script.
            String htmlContent = PanelContent.getModVhostHtml();

            // The aliases from the site's settings, which its file is drawn from (SiteConfig), and the folder the drawing gives
            // it: until 05/12/2026 both were read from the file's text at a fixed path, through a link too, and only the first
            // server block's names were seen.
            org.daemoxcp.web.system.SiteConfig.Settings settings = org.daemoxcp.web.system.SiteConfig.settings(vhost);
            String aliases = java.util.Arrays.stream(settings.aliases().trim().split("\\s+")).filter(a -> !a.isEmpty())
                    .collect(java.util.stream.Collectors.joining(", "));
            String documentRoot = org.daemoxcp.web.system.SiteConfig.folder(vhost);

            // The certificate and its chain, never the key: the page no longer carries it (SITES-OUT-OF-ROOT.md stage 6a).
            // It leaves the server only on request (/api/vhost_key), confirmed every time.
            java.nio.file.Path ssl = org.daemoxcp.web.system.VirtualHost.sslFolder(vhost);
            java.nio.file.Path caFile = ssl.resolve(vhost + ".ca-bundle.crt");
            org.daemoxcp.web.system.SiteConfig.Certificate named = org.daemoxcp.web.system.SiteConfig.certificate(vhost);
            String certContent = named.text();
            htmlContent = htmlContent.replace("{by_hand}", org.daemoxcp.web.system.SiteConfig.byHand(vhost) ? "" : " hidden");
            htmlContent = htmlContent.replace("{vhost}", I18n.escapeHtml(vhost));
            htmlContent = htmlContent.replace("{aliases}", I18n.escapeHtml(aliases));
            htmlContent = htmlContent.replace("{document_root}", I18n.escapeHtml(documentRoot));

            // Never followed, never a FIFO, never more than a certificate (SmallFiles, security review of 01/12/2026, F68).
            if (!certContent.isEmpty()) {
                htmlContent = htmlContent.replace("{cert}", I18n.escapeHtml(certContent));
            } else {
                LOGGER.warning("Certificate not readable: " + named.file());
                htmlContent = htmlContent.replace("{cert}", "File not found");
            }

            if (named.panels() && org.daemoxcp.web.util.SmallFiles.present(caFile)) {
                String caContent = org.daemoxcp.web.util.SmallFiles.certificate(caFile);
                // If the file is empty or does not contain a valid certificate, show a message
                if (caContent.trim().isEmpty() || !caContent.contains("-----BEGIN")) {
                    htmlContent = htmlContent.replace("{ca}", "");
                    LOGGER.warning("CA Bundle file exists but is empty or invalid: " + caFile);
                } else {
                    htmlContent = htmlContent.replace("{ca}", I18n.escapeHtml(caContent));
                }
            } else {
                // File does not exist - CA Bundle is optional, leave empty
                // We do not show "File not found" because it is optional
                htmlContent = htmlContent.replace("{ca}", "");
            }

            // Add CSRF token for PHP settings API
            String csrfToken = Main.sessionsManager.getCsrfToken(sessionId);
            htmlContent = PageRenderer.render(exchange, htmlContent, csrfToken, sessionId);

            // A page of the panel's with a site's certificate: never kept by the browser (r15).
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            byte[] responseBytes = htmlContent.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, responseBytes.length);

            try (OutputStream os = exchange.getResponseBody()) {
                os.write(responseBytes);
            }
        } catch (IOException e) {
            // Never the exception's own text on the page (rule r19): it is in the log.
            LOGGER.log(Level.SEVERE, "Site edit page error", e);
            sendErrorResponse(exchange, 500, org.daemoxcp.web.i18n.I18n.tr("server.common.internalError"));
        }
    }

    private void redirectToDashboard(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Location", DASHBOARD_PATH);
        exchange.sendResponseHeaders(302, -1);
        exchange.getResponseBody().close();
    }

    private void sendErrorResponse(HttpExchange exchange, int statusCode, String message) throws IOException {
        byte[] responseBytes = message.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(statusCode, responseBytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(responseBytes);
        }
    }
}
