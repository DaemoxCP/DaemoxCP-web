package org.daemoxcp.web.handlers.files;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.daemoxcp.web.handlers.vhost.SiteApi;
import org.daemoxcp.web.handlers.vhost.SiteAudit;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.webserver.ExchangeHelpers;
import org.daemoxcp.web.webserver.HostCheck;
import org.daemoxcp.web.webserver.Responses;
import org.daemoxcp.web.webserver.SSLWebServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The sites' backups: {@code GET list}, {@code POST create {"domain"}}, {@code POST delete {"filename"}},
 * {@code GET download?file=<name>} (with {@code &check=1} only whether it can be taken, so that the page asks who you
 * are before it navigates: the route wants a recent confirmation every time, Routes). Each action that is not a list has
 * its audit line.
 *
 * <p>A backup holds the site's ssl/, its key with it. Until 05/12/2026 this route had no check of the host, compared the
 * token with equals, read the body whole whatever its size, followed links in the backups' folder, took any name ending
 * in .zip, put an exception's own text into JSON made by hand, and its page could neither download nor delete. Now the
 * answers are as in SiteApi, a name is only the shape the panel gives (BACKUP_NAME), and files are opened without
 * following links (SITES-OUT-OF-ROOT.md stage 6a).
 */
public class WebsiteBackupsApi implements HttpHandler {
    /**
     * The backups' folder: the tests move it, so that nothing of theirs lands among the real backups. Volatile: read by
     * every request, set by the tests (HandlerStateTest).
     */
    static volatile Path backupsDir = Path.of("/home/panel/websites_backups");
    private static final Logger LOGGER = Logger.getLogger(WebsiteBackupsApi.class.getName());

    /** A backup's name as create makes it: the site with "_" for its dots, the time, ".zip". */
    static final Pattern BACKUP_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,240}_[0-9]{8}_[0-9]{6}\\.zip");

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        Responses.addSecurityHeaders(exchange);
        if (!HostCheck.check_host(exchange)) { HostCheck.refuse(exchange); return; }
        try {
            String sessionId = SiteApi.session(exchange);
            if (sessionId == null) return;
            String path = exchange.getRequestURI().getPath();
            switch (path) {
                case "/api/website_backups/list" -> handleList(exchange, sessionId);
                case "/api/website_backups/create" -> handleCreate(exchange, sessionId);
                case "/api/website_backups/delete" -> handleDelete(exchange, sessionId);
                case "/api/website_backups/download" -> handleDownload(exchange, sessionId);
                default -> SiteApi.fail(exchange, 404, "server.common.notFound");
            }
        } catch (org.json.JSONException e) {
            SiteApi.fail(exchange, 400, "server.common.badRequest");
        } catch (Exception e) {
            // Never the exception's own text on the page (rule r19): it is in the log.
            LOGGER.log(Level.SEVERE, "Error in WebsiteBackupsApi", e);
            SiteApi.fail(exchange, 500, "server.common.internalError");
        }
    }

    private void handleList(HttpExchange exchange, String sessionId) throws IOException {
        if (!SiteApi.only(exchange, "GET")) return;
        String query = exchange.getRequestURI().getRawQuery(), job = ExchangeHelpers.param(query, "job");
        if (job != null) {
            // How a backup that takes long goes, for the administrator who asked it (FileJobs).
            String site = SiteApi.named(exchange, ExchangeHelpers.param(query, "site"));
            if (site == null) return;
            String admin = String.valueOf(org.daemoxcp.web.Main.sessionsManager.getUsername(sessionId));
            answer(exchange, SSLWebServer.unlocked(() -> org.daemoxcp.web.system.FileJobs.state(site, admin, job)));
            return;
        }
        JSONArray backups = new JSONArray();
        for (Backup b : backups()) {
            backups.put(new JSONObject().put("name", b.name()).put("size", formatSize(b.size()))
                    .put("date", b.modified().toString().substring(0, 19).replace("T", " ")));
        }
        SiteApi.send(exchange, 200, new JSONObject().put("success", true).put("backups", backups));
    }

    private void handleCreate(HttpExchange exchange, String sessionId) throws IOException {
        if (!SiteApi.only(exchange, "POST") || !SiteApi.csrf(exchange, sessionId)) return;
        JSONObject req = SiteApi.body(exchange);
        if (req == null) return;
        // A site the panel serves (its virtual host), not any folder of /home/panel: "config" archived the panel's
        // secrets for whoever can make a backup (28/11/2026). SiteFiles.zip checks it again.
        String domain = SiteApi.site(exchange, req.optString("domain", ""));
        if (domain == null) return;
        if (!Files.isDirectory(org.daemoxcp.web.system.VirtualHost.sitesRoot().resolve(domain), LinkOption.NOFOLLOW_LINKS)) {
            SiteApi.fail(exchange, 404, "server.backups.noDomainDir");
            return;
        }

        // The backups of every site, in a folder only root reads: before it was 0755 with 0644 archives under
        // /home/panel, and one site's PHP could read the others' backups (SiteFiles, 26/11/2026).
        Path backupsPath = org.daemoxcp.web.system.SiteFiles.privateFolder(backupsDir);

        // Generate filename with timestamp
        String timestamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        String filename = domain.replace(".", "_") + "_" + timestamp + ".zip";
        Path zipPath = backupsPath.resolve(filename);

        // The site's user archives its folders, root only ssl/, and links stay links (zip -y): before, root ran
        // zip -r, which follows links. A job (FileJobs), outside the handlers' lock: a large site takes minutes, and the
        // page asks how it goes. Its line is written when it ends, for who asked it.
        String admin = String.valueOf(org.daemoxcp.web.Main.sessionsManager.getUsername(sessionId));
        String ip = org.daemoxcp.web.webserver.RequestOrigin.getRealIpAddress(exchange);
        answer(exchange, SSLWebServer.unlocked(() -> org.daemoxcp.web.system.FileJobs.run(domain, admin, org.daemoxcp.web.system.FileJobs.BACKUP, () -> {
            JSONObject made = org.daemoxcp.web.system.SiteFiles.zip(domain, zipPath);
            boolean ok = made.optBoolean("success");
            org.daemoxcp.web.security.AuthStore.audit(admin, "BACKUP_CREATED", "site=" + domain + " name=" + filename + " success=" + ok, ip);
            if (!ok) LOGGER.warning("Backup of " + domain + " not made: " + made.optString("message", made.optString("code")));
            else LOGGER.info("Created backup: " + filename + " (" + formatSize(Files.size(zipPath)) + "), as " + made.optString("asUser"));
            return ok ? made.put("filename", filename).put("size", formatSize(Files.size(zipPath))) : made;
        })));
    }

    /** A backup's outcome for the page, or its number while it is being made. */
    private static void answer(HttpExchange exchange, JSONObject made) throws IOException {
        if (made.has("running")) {
            SiteApi.send(exchange, 200, new JSONObject().put("success", true).put("running", made.getString("running")));
            return;
        }
        if (!made.optBoolean("success")) {
            String code = made.optString("code");
            if (code.equals("busy") || code.equals("jobGone")) SiteApi.fail(exchange, 409, code.equals("busy") ? "server.w.fm.busy" : "server.backups.jobGone");
            else SiteApi.failText(exchange, 500, I18n.tr("server.backups.failed", java.util.Map.of("message", made.optString("message", code))));
            return;
        }
        JSONObject response = new JSONObject().put("success", true).put("filename", made.getString("filename")).put("size", made.getString("size"));
        if (made.optBoolean("skipped")) response.put("warning", I18n.tr("server.backups.skipped"));
        SiteApi.send(exchange, 200, response);
    }

    private void handleDelete(HttpExchange exchange, String sessionId) throws IOException {
        if (!SiteApi.only(exchange, "POST") || !SiteApi.csrf(exchange, sessionId)) return;
        JSONObject req = SiteApi.body(exchange);
        if (req == null) return;
        Path file = backup(exchange, req.optString("filename", ""));
        if (file == null) return;
        boolean deleted;
        try {
            Files.delete(file);
            deleted = true;
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Backup " + file.getFileName() + " not deleted", e);
            deleted = false;
        }
        SiteAudit.line(exchange, sessionId, "BACKUP_DELETED", "name=" + file.getFileName(), deleted);
        if (!deleted) {
            SiteApi.fail(exchange, 500, "server.common.internalError");
            return;
        }
        LOGGER.info("Deleted backup: " + file.getFileName());
        SiteApi.send(exchange, 200, new JSONObject().put("success", true));
    }

    private void handleDownload(HttpExchange exchange, String sessionId) throws IOException {
        if (!SiteApi.only(exchange, "GET")) return;
        String query = exchange.getRequestURI().getRawQuery();
        // Only "1", or no check at all: anything else is refused, never taken as either (rule r4).
        String check = ExchangeHelpers.param(query, "check");
        if (check != null && !check.equals("1")) {
            SiteApi.fail(exchange, 400, "server.common.badRequest");
            return;
        }
        Path file = backup(exchange, ExchangeHelpers.param(query, "file"));
        if (file == null) return;
        String name = file.getFileName().toString();
        if (check != null) {
            // Whether it can be taken: the page then navigates to the download, in the confirmation's time.
            SiteApi.send(exchange, 200, new JSONObject().put("success", true).put("name", name));
            return;
        }
        // A regular file, looked at without following (backup): the backups' folder is root's alone (0700,
        // SiteFiles.privateFolder), so nothing can put a link or a FIFO there between the look and the opening.
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            // Its size from what was opened.
            long size = ch.size();
            SiteAudit.line(exchange, sessionId, "BACKUP_DOWNLOADED", "name=" + name + " size=" + size, true);
            exchange.getResponseHeaders().set("Content-Type", "application/zip");
            // The name has only letters, digits, "_", "-" and ".zip" (BACKUP_NAME): nothing to escape in the header.
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + name + "\"");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, size);
            try (OutputStream os = exchange.getResponseBody()) {
                Channels.newInputStream(ch).transferTo(os);
            }
        }
    }

    /**
     * The backup named, if it is one: the shape the panel gives (BACKUP_NAME), a regular file (never a link, a folder or
     * a FIFO, which would hold the opening) of the backups' folder, itself a folder and not a link. Otherwise null, 400
     * or 404 answered.
     */
    private Path backup(HttpExchange exchange, String name) throws IOException {
        if (name == null || !BACKUP_NAME.matcher(name).matches()) {
            SiteApi.fail(exchange, 400, "server.sqlExport.badName");
            return null;
        }
        // The folder itself not a link, as in the list.
        Path file = backupsDir.resolve(name);
        if (!Files.isDirectory(backupsDir, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            SiteApi.fail(exchange, 404, "server.sqlExport.notFound");
            return null;
        }
        return file;
    }

    private record Backup(String name, long size, java.time.Instant modified) {}

    /** The backups there are, newest first: regular files with a backup's name, never through a link. */
    private static List<Backup> backups() {
        List<Backup> out = new ArrayList<>();
        Path dir = backupsDir;
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return out;
        try (Stream<Path> files = Files.list(dir)) {
            files.forEach(p -> {
                String name = p.getFileName().toString();
                if (!BACKUP_NAME.matcher(name).matches()) return;
                try {
                    BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (a.isRegularFile()) out.add(new Backup(name, a.size(), a.lastModifiedTime().toInstant()));
                } catch (IOException e) {
                    LOGGER.warning("Error reading backup file: " + name);
                }
            });
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Backups' folder not read", e);
        }
        out.sort(Comparator.comparing(Backup::modified).reversed());
        return out;
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024 * 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024));
        return String.format(java.util.Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }
}
