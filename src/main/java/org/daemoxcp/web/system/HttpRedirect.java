package org.daemoxcp.web.system;

import org.daemoxcp.web.util.FileText;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

/**
 * Port 80: closed, or open only to send every name to its https:// address (26/11/2026). A switch on the Settings
 * page, off by default.
 *
 * <p>pf let port 80 in "for the certificates' HTTP challenge and the redirect to HTTPS", but nothing listened there:
 * the certificates use the DNS challenge, and no virtual host had a server on 80. An open port with nobody behind
 * it. Off (the default) port 80 is closed in pf and nginx does not listen on it: behind Cloudflare's proxy, Cloudflare
 * itself sends http:// to https:// ("Always Use HTTPS") and reaches the server on 443. On, for names whose DNS points
 * straight at the server: one nginx server on 80 (IPv4 and IPv6) answers every name with a 301 to the same address
 * over https, and pf lets port 80 in. It serves nothing else.
 *
 * <p>Its file is outside the virtual hosts' folder, where the panel would take it for a site:
 * {@link #DIR}, included by nginx.conf with a wildcard, which nginx accepts empty. The include line is added to the
 * panel's nginx.conf when the switch is turned on and, since 05/12/2026, at every start by NginxRealIp, whose file
 * and the default server for 443 (DefaultTlsServer) are in the same folder. Every change is checked with
 * {@code nginx -t}: if it does not pass, the files go back as they were.
 */
public final class HttpRedirect {

    private static final Logger LOGGER = Logger.getLogger(HttpRedirect.class.getName());

    /** The setting: "on" or "off" (the default). */
    public static final String SETTING = "http_redirect";

    public static final String DIR = "/usr/local/etc/nginx/daemoxcp-http.d";
    public static final String INCLUDE = "include " + DIR + "/*.conf;";
    /** The line of the panel's nginx.conf after which the include goes. */
    static final String VHOSTS_INCLUDE = "include " + VirtualHost.VHOSTS + "/*.conf;";

    // Variables only so that the tests can use a folder of their own.
    static Path dir = Path.of(DIR);
    static Path nginxConf = Path.of("/usr/local/etc/nginx/nginx.conf");
    /** pf written again after a change: the tests never touch the real pf. */
    static Runnable pf = org.daemoxcp.web.security.PfPolicy::ensure;

    private HttpRedirect() {}

    /** True when the switch is on. */
    public static boolean on() {
        try {
            return org.daemoxcp.web.Main.dbManager != null && "on".equals(org.daemoxcp.web.Main.dbManager.setting(SETTING, "off"));
        } catch (Exception e) {
            return false;
        }
    }

    /** The server on 80. Pure. */
    static String serverText(boolean ipv6) {
        return "# Written by " + Product.NAME + " (HttpRedirect): port 80 sends every name to its https:// address.\n"
             + "# Turned on and off from the Settings page; off, this file is not here and pf closes port 80.\n"
             + "server {\n"
             + "    listen 80 default_server;\n"
             + (ipv6 ? "    listen [::]:80 default_server;\n" : "")
             + "    server_name _;\n"
             + "    return 301 https://$host$request_uri;\n"
             + "}\n";
    }

    /** nginx.conf with the include after the virtual hosts' one; the same text when it is there; null when it is not the panel's. Pure. */
    static String withInclude(String conf) {
        if (conf == null) return null;
        if (included(conf)) return conf;
        int at = conf.indexOf(VHOSTS_INCLUDE);
        if (at < 0) return null;
        int lineStart = conf.lastIndexOf('\n', at) + 1;
        String indent = conf.substring(lineStart, at);
        if (!indent.isBlank()) return null;                     // the include inside a comment or another line
        int lineEnd = conf.indexOf('\n', at);
        if (lineEnd < 0) lineEnd = conf.length();
        return conf.substring(0, lineEnd) + "\n" + indent + INCLUDE + conf.substring(lineEnd);
    }

    /** Whether nginx.conf reads the panel's folder: a line taken away with a # in front of it does not count. Pure. */
    static boolean included(String conf) { return conf.lines().anyMatch(l -> l.strip().startsWith(INCLUDE)); }

    static Path file() {
        return dir.resolve("redirect.conf");
    }

    /** Its place while the switch goes off, until nginx has said that it does without: a name nginx does not read. */
    private static Path away() { return dir.resolve(".redirect.conf.off"); }

    /** The switch: nginx first (checked), then the setting, then pf. */
    public static synchronized JSONObject set(boolean wanted) {
        JSONObject r = new JSONObject();
        String confBefore;
        String fileBefore;
        try {
            confBefore = Files.isRegularFile(nginxConf) ? FileText.read(nginxConf) : null;
            fileBefore = Files.isRegularFile(file()) ? FileText.read(file()) : null;
        } catch (IOException e) {
            return r.put("success", false).put("error", org.daemoxcp.web.i18n.I18n.tr("server.http.notRead"));
        }
        try {
            if (wanted) {
                String conf = withInclude(confBefore);
                if (conf == null) return r.put("success", false).put("error", org.daemoxcp.web.i18n.I18n.tr("server.http.notPanelConf"));
                // Whole or not at all (AtomicReplace), nginx.conf with the rights it has: until 18/12/2026 written in
                // place, so a stop half way left an nginx.conf nginx refused, every site down at its next reload.
                if (!conf.equals(confBefore)) AtomicReplace.textKeepingRights(nginxConf, conf, "rw-r--r--");
                if (!Files.isDirectory(dir)) Files.createDirectories(dir);
                HandEdits.putAside(place());
                AtomicReplace.textKeepingRights(file(), serverText(VhostIpv6.available()), "rw-r--r--");
            } else if (Files.exists(file(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                HandEdits.putAside(place());
                Files.move(file(), away(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            putBack(confBefore, fileBefore);
            return r.put("success", false).put("error", org.daemoxcp.web.i18n.I18n.tr("server.http.notWritten"));
        }
        VirtualHost.Outcome test = VirtualHost.nginx.probe();
        if (!test.ok()) {
            putBack(confBefore, fileBefore);
            LOGGER.warning("[HttpRedirect] nginx -t did not pass: put back as it was. " + lastLine(test.output()));
            return r.put("success", false).put("error", org.daemoxcp.web.i18n.I18n.tr("server.http.nginxRefused", java.util.Map.of("detail", lastLine(test.output()))));
        }
        try {
            Files.deleteIfExists(away());
        } catch (IOException e) {
            LOGGER.info("[HttpRedirect] " + away() + " stays, nginx does not read it: " + e.getMessage());
        }
        VirtualHost.Outcome reload = VirtualHost.nginx.reload();
        if (org.daemoxcp.web.Main.dbManager == null || !org.daemoxcp.web.Main.dbManager.saveSetting(SETTING, wanted ? "on" : "off"))
            LOGGER.warning("[HttpRedirect] the setting not saved");
        pf.run();
        HandEdits.settle(java.util.List.of(place()));
        LOGGER.info("[HttpRedirect] DONE: port 80 " + (wanted ? "sends every name to https://, pf lets it in" : "closed in pf, nginx does not listen on it")
                + (reload.ok() ? "" : "; nginx not reloaded: " + lastLine(reload.output())));
        return status();
    }

    private static void putBack(String confBefore, String fileBefore) {
        try {
            if (confBefore != null) AtomicReplace.textKeepingRights(nginxConf, confBefore, "rw-r--r--");
            if (Files.exists(away(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) Files.move(away(), file(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            else if (fileBefore != null) AtomicReplace.textKeepingRights(file(), fileBefore, "rw-r--r--");
            else Files.deleteIfExists(file());
        } catch (IOException e) {
            LOGGER.severe("[HttpRedirect] NOT put back: " + e.getClass().getSimpleName());
        }
    }

    /** At startup: the file follows the setting (written again if it got lost; taken away when the switch is off). */
    public static void ensureAtBoot() {
        if (Files.isRegularFile(nginxConf)) HandEdits.tend(place());
    }

    /** The file that is there with the switch on. Put there or taken away by hand, the switch follows it; changed, it stays. */
    static HandEdits.Place place() {
        return HandEdits.Place.part("port-80", file(), () -> java.util.Objects.requireNonNullElse(HandEdits.text(file()), ""), () -> on() ? serverText(VhostIpv6.available()) : "", () -> {
            try {
                boolean wanted = on();
                if (wanted == Files.isRegularFile(file()) && (!wanted || serverText(VhostIpv6.available()).equals(HandEdits.text(file())))) return;
                JSONObject r = set(wanted);
                if (!r.optBoolean("success")) LOGGER.warning("[HttpRedirect] port 80 not set as the switch says: " + r.optString("error"));
            } catch (Exception e) {
                LOGGER.warning("[HttpRedirect] not checked at this start: " + e.getClass().getSimpleName());
            }
        }).follow(() -> {
            boolean there = Files.isRegularFile(file());
            // pf too: the port is open when nginx listens there, and closed when it does not
            if (there != on() && org.daemoxcp.web.Main.dbManager != null && org.daemoxcp.web.Main.dbManager.saveSetting(SETTING, there ? "on" : "off")) pf.run();
        }).service("nginx").since(Redrawn.BEFORE);
    }

    /** For the page: the switch, nginx on 80 (which families), pf. */
    public static JSONObject status() {
        java.util.Set<String> families = Listening.families(80);
        return new JSONObject().put("success", true).put("on", on()).put("file", Files.isRegularFile(file()))
                .put("listening", !families.isEmpty()).put("ipv4", families.contains("4")).put("ipv6", families.contains("6"))
                .put("pfOpen", org.daemoxcp.web.security.PfPolicy.portOpen(80));
    }

    static String lastLine(String output) {
        if (output == null || output.isBlank()) return "";
        String[] l = output.strip().split("\n");
        return l[l.length - 1];
    }
}
