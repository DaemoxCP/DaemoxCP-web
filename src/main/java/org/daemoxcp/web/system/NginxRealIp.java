package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.logging.Logger;

/**
 * The visitor's own address behind Cloudflare's proxy, for every site (VHOST-OVERHAUL.md stage 3).
 *
 * <p>Until then nginx saw only Cloudflare's addresses for a site behind its proxy: the site's logs, PHP's
 * {@code REMOTE_ADDR} and anything a site limits by address (a login's attempts) took Cloudflare for the visitor.
 * r18 asks for {@code CF-Connecting-IP}, believed only when the connection comes from one of Cloudflare's ranges. nginx's
 * realip module does exactly that: {@code real_ip_header CF-Connecting-IP} with a {@code set_real_ip_from} for each of
 * Cloudflare's ranges (the list the panel keeps up to date, CloudflareRanges); from any other address the header is
 * ignored and the connection's address stays. A site not behind Cloudflare is not changed.
 *
 * <p>One file in the panel's include folder of nginx's http block ({@link HttpRedirect#DIR}), which every server
 * inherits. The include line of that folder goes into nginx.conf at every start: until now it was added only when the
 * port 80 switch was turned on, so on a server set up before 26/11/2026 with the switch off nothing of the folder was read,
 * not even the default server for 443 (DefaultTlsServer). Every change is checked with nginx -t, put back if refused,
 * then nginx reloaded; at every start, after NGINX's installation, and whenever Cloudflare's list changes.
 */
public final class NginxRealIp {

    private static final Logger LOGGER = Logger.getLogger(NginxRealIp.class.getName());

    private NginxRealIp() {}

    static Path dir = Path.of(HttpRedirect.DIR);
    static final String FILE = "realip.conf";

    /** The file's text for these ranges, each checked again (a range that is not one is left out). Pure. */
    static String text(List<String> v4, List<String> v6) {
        StringBuilder b = new StringBuilder()
                .append("# Written by ").append(Product.NAME).append(" (NginxRealIp): the visitor's own address behind Cloudflare's proxy.\n")
                .append("# CF-Connecting-IP is believed only from Cloudflare's ranges, kept up to date by the panel (CloudflareRanges);\n")
                .append("# from any other address the connection's own stays. A site not behind Cloudflare is not changed.\n")
                .append("real_ip_header CF-Connecting-IP;\n");
        for (String c : v4) if (TrustedProxy.validCidr(c, false)) b.append("set_real_ip_from ").append(c).append(";\n");
        for (String c : v6) if (TrustedProxy.validCidr(c, true)) b.append("set_real_ip_from ").append(c).append(";\n");
        return b.toString();
    }

    /** What changed, or null when nothing did (or nginx is not installed). */
    static synchronized String apply() throws IOException {
        Path conf = HttpRedirect.nginxConf;
        if (!Files.isRegularFile(conf, LinkOption.NOFOLLOW_LINKS)) return null;
        String confBefore = Files.readString(conf, StandardCharsets.UTF_8);
        String confWanted = HttpRedirect.withInclude(confBefore);
        if (confWanted == null) return "LEFT: nginx.conf is not the panel's (no line including the virtual hosts), so its include folder is not added";
        if (Files.isSymbolicLink(dir)) return "LEFT: " + dir + " is a link, not the panel's folder";
        Path f = dir.resolve(FILE);
        String want = text(CloudflareRanges.v4(), CloudflareRanges.v6());
        String before = Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) ? Files.readString(f, StandardCharsets.UTF_8) : null;
        boolean fileChanges = !want.equals(before), confChanges = !confWanted.equals(confBefore);
        if (!fileChanges && !confChanges) return null;
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(dir);
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        if (Files.isSymbolicLink(f)) Files.delete(f);
        if (fileChanges) AtomicReplace.text(f, want, "rw-r--r--");
        if (confChanges) AtomicReplace.text(conf, confWanted, "rw-r--r--");
        VirtualHost.Outcome test = VirtualHost.nginx.probe();
        if (!test.ok()) {
            if (before == null) Files.deleteIfExists(f);
            else AtomicReplace.text(f, before, "rw-r--r--");
            if (confChanges) AtomicReplace.text(conf, confBefore, "rw-r--r--");
            return "LEFT: nginx -t did not pass, put back as it was: " + lastLine(test.output());
        }
        VirtualHost.Outcome reload = VirtualHost.nginx.reload();
        return "DONE: " + (fileChanges ? "the visitors' address behind Cloudflare from its " + (CloudflareRanges.v4().size() + CloudflareRanges.v6().size()) + " ranges" : "")
                + (fileChanges && confChanges ? "; " : "") + (confChanges ? "nginx.conf includes the panel's folder " + dir : "")
                + (reload.ok() ? ", nginx reloaded" : "; nginx reloads it at its next start");
    }

    /** At every start (before the sites are drawn) and after NGINX's installation, as root. */
    public static void ensureAtBoot() {
        try {
            String r = apply();
            if (r != null) {
                if (r.startsWith("DONE")) LOGGER.info("[NginxRealIp] " + r);
                else LOGGER.warning("[NginxRealIp] " + r);
            }
        } catch (Throwable t) {
            LOGGER.warning("[NginxRealIp] not checked at this start: " + t.getMessage());
        }
    }

    /** After Cloudflare's list changed: what happened to nginx, for CloudflareRanges's log line ("" when nothing). */
    static String afterRangesChanged() {
        try {
            String r = apply();
            return r == null ? "" : "; nginx: " + r;
        } catch (Exception e) {
            return "; nginx's list NOT written (" + e.getMessage() + ")";
        }
    }

    private static String lastLine(String output) {
        if (output == null || output.isBlank()) return "";
        String[] l = output.strip().split("\n");
        return l[l.length - 1];
    }
}
