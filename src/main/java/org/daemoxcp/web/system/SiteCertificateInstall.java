package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * A site's certificate, key and chain put in its {@code ssl/}, one writer for a pasted certificate (UpdateVhost) and one
 * the panel got from Let's Encrypt (SiteAcme), VHOST-OVERHAUL.md stage 4: the files written with SiteKeys's rights, the
 * site's file drawn again (SiteConfig: the chain sent, nginx -t), reloaded; refused at any step, the files and the site's
 * file put back as they were. One at a time: a renewal and a paste of the same site never mix their files.
 */
public final class SiteCertificateInstall {

    private static final Logger LOGGER = Logger.getLogger(SiteCertificateInstall.class.getName());

    private SiteCertificateInstall() {}

    /** What an install did: done, or why not and what was put back. */
    public record Outcome(String notDone, String back) {
        public boolean ok() { return notDone == null && back == null; }
        /** Why not and what was put back, for the page. */
        public String why() { return (notDone == null ? "" : notDone + "; ") + back; }
    }

    /**
     * The files written and the site's file drawn with {@code aliases} (null: the site's own, unchanged), then reloaded.
     * The caller has checked them (SiteCertificateCheck): here only written. The chain empty or null: no chain file.
     */
    public static synchronized Outcome install(String domain, String certificate, String key, String chain, String aliases) throws IOException {
        if (!VirtualHost.exists(domain)) return new Outcome("not a site: " + domain, "nothing written");
        Path conf = VirtualHost.vhosts.resolve(domain + ".conf");
        if (!Files.isRegularFile(conf, LinkOption.NOFOLLOW_LINKS)) return new Outcome("the site's file is not there", "nothing written");
        SiteConfig.Settings before = SiteConfig.settings(domain);
        Map<Path, byte[]> files = snapshot(certificateFiles(domain));
        String notDone = write(domain, certificate, key, chain, aliases == null ? before : before.withAliases(names(domain, aliases)));
        if (notDone == null && NginxControl.reload.getAsBoolean()) return new Outcome(null, null);
        // Refused by nginx -t (the site's file and settings already put back by SiteConfig) or by the reload (its own
        // test first, rc.d's reload_precmd): the certificate files as they were, the file drawn from the settings of before.
        if (notDone == null) notDone = "nginx did not reload";
        String back = putBack(VirtualHost.sslFolder(domain).getParent(), files, domain, before);
        LOGGER.warning(domain + "'s certificate not installed (" + notDone + "): " + back);
        return new Outcome(notDone, back);
    }

    /** The other names, never the site's own (SiteConfig.Settings keeps only host names, each once). Pure. */
    static String names(String domain, String aliases) {
        StringBuilder names = new StringBuilder();
        for (String a : aliases.split("[,\\s]+")) if (!a.isBlank() && !a.equalsIgnoreCase(domain)) names.append(a).append(' ');
        return names.toString();
    }

    /** The files written (ssl/ root's 0700 before the key, the rights after: SiteKeys), the site's file drawn: null or why not. */
    private static String write(String domain, String certificate, String key, String chain, SiteConfig.Settings settings) {
        try {
            Path ssl = VirtualHost.sslFolder(domain);
            SiteKeys.secureQuietly(ssl.getParent());
            if (chain == null || !chain.contains("-----BEGIN")) Files.deleteIfExists(ssl.resolve(domain + ".ca-bundle.crt"));
            else AtomicReplace.text(ssl.resolve(domain + ".ca-bundle.crt"), chain, SiteKeys.CERTIFICATE_MODE);
            AtomicReplace.text(ssl.resolve(domain + ".crt"), certificate, SiteKeys.CERTIFICATE_MODE);
            AtomicReplace.text(ssl.resolve(domain + ".key"), key, SiteKeys.KEY_MODE);
            SiteKeys.secureQuietly(ssl.getParent());
            return SiteConfig.write(domain, settings, false).why();
        } catch (IOException e) {
            // Its kind in the reason the page shows, its text (a path) in the log (rule r19).
            LOGGER.warning(domain + "'s certificate not written: " + e.getMessage());
            return "not written: " + e.getClass().getSimpleName();
        }
    }

    /** The site's certificate, key and chain. */
    public static List<Path> certificateFiles(String domain) {
        Path ssl = VirtualHost.sslFolder(domain);
        return List.of(ssl.resolve(domain + ".crt"), ssl.resolve(domain + ".key"), ssl.resolve(domain + ".ca-bundle.crt"));
    }

    /** These files as they are (null for one that is not there), never through a link. */
    public static Map<Path, byte[]> snapshot(List<Path> files) {
        Map<Path, byte[]> m = new LinkedHashMap<>();
        for (Path f : files) {
            try {
                m.put(f, Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) ? Files.readAllBytes(f) : null);
            } catch (IOException e) {
                m.put(f, null);
            }
        }
        return m;
    }

    /**
     * The certificate files as they were before the change, their rights as SiteKeys keeps them in the site's folder; the
     * site's file drawn from its settings of before (SiteConfig: nginx tested), and reloaded.
     */
    public static String putBack(Path siteFolder, Map<Path, byte[]> before, String domain, SiteConfig.Settings settings) {
        try {
            for (var e : before.entrySet()) {
                if (e.getValue() == null) Files.deleteIfExists(e.getKey());
                else AtomicReplace.text(e.getKey(), new String(e.getValue(), StandardCharsets.UTF_8),
                        e.getKey().toString().endsWith(".key") ? SiteKeys.KEY_MODE : SiteKeys.CERTIFICATE_MODE);
            }
            SiteKeys.secureQuietly(siteFolder);
            SiteConfig.Outcome o = SiteConfig.write(domain, settings, true);
            return o.ok() ? "put back as it was" : "put back, and nginx still refuses: " + o.why();
        } catch (IOException e) {
            LOGGER.warning(domain + "'s certificate NOT put back: " + e.getMessage());
            return "NOT put back: " + e.getClass().getSimpleName();
        }
    }
}
