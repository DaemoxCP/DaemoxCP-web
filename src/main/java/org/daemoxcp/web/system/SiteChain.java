package org.daemoxcp.web.system;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a site's ssl/ gives its nginx file (VHOST-OVERHAUL.md stage 3): the certificate with its chain, and OCSP stapling.
 *
 * <p><b>The chain sent.</b> Until then the chain pasted apart ({@code <site>.ca-bundle.crt}) was named only in
 * {@code ssl_trusted_certificate}, which nginx uses to check OCSP answers and clients' certificates, never to send:
 * visitors got the chain only if it had been pasted with the certificate, and a browser without the intermediate
 * certificate refused the site. Now {@code <site>.fullchain.crt} holds the certificate's blocks and then the chain's
 * (each once), and nginx's {@code ssl_certificate} names it; with no chain apart, the certificate file is named as it is.
 *
 * <p><b>OCSP stapling</b>, when the certificate names an OCSP responder and its issuer is known (in the chain): nginx
 * asks the responder and sends its signed answer with the handshake, so the visitor's browser need not ask it.
 * {@code <site>.ocsp.crt} is what nginx checks the answer against: the chain and the system's roots
 * ({@code /etc/ssl/cert.pem}). Measured on the VM on 05/12/2026 with a responder of openssl's: an answer signed by the
 * issuer itself is taken with the chain alone, one signed by a responder's own certificate (as many CAs do) only with
 * the root too. A certificate without a responder (Let's Encrypt's since 2025, a self-signed one) has none: nginx would
 * only warn.
 *
 * <p>Both files are root's in ssl/ (0644, as the certificate), written only when their text changes and removed when
 * not needed. ssl/ sits in the site's folder, which a PHP jail's root could change: every file is read and written
 * from the folder of the sites down without following a link (JailFiles), as SiteKeys does.
 */
public final class SiteChain {

    private static final Logger LOGGER = Logger.getLogger(SiteChain.class.getName());

    private SiteChain() {}

    /** The system's roots; the tests give their own. */
    static List<Path> systemRoots = List.of(Path.of("/etc/ssl/cert.pem"), Path.of("/usr/local/share/certs/ca-root-nss.crt"));

    /** The most a certificate file is read: a chain is a few kilobytes. */
    static final long MAX_PEM = 1024 * 1024;

    /**
     * What the drawing needs: the chain sent; and, when stapling applies, the name servers nginx asks for the responder's
     * address (empty when the address is a number), else null.
     */
    public record State(boolean chainSent, List<String> stapling) {
        public static final State NONE = new State(false, null);
    }

    static String fullChainName(String domain) { return domain + ".fullchain.crt"; }
    static String ocspName(String domain) { return domain + ".ocsp.crt"; }

    private static final Pattern PEM = Pattern.compile("-----BEGIN CERTIFICATE-----([A-Za-z0-9+/=\\s]+?)-----END CERTIFICATE-----");

    /** The certificate blocks of a text, each in its normal form (64 columns), in order, each once. Pure. */
    static List<String> blocks(String text) {
        Set<String> out = new LinkedHashSet<>();
        if (text == null) return List.of();
        Matcher m = PEM.matcher(text);
        while (m.find()) {
            String b64 = m.group(1).replaceAll("\\s+", "");
            if (b64.isEmpty()) continue;
            StringBuilder b = new StringBuilder("-----BEGIN CERTIFICATE-----\n");
            for (int i = 0; i < b64.length(); i += 64) b.append(b64, i, Math.min(b64.length(), i + 64)).append('\n');
            out.add(b.append("-----END CERTIFICATE-----\n").toString());
        }
        return List.copyOf(out);
    }

    /** The blocks of {@code first}, then those of {@code then} not already there. Pure. */
    static List<String> joined(List<String> first, List<String> then) {
        Set<String> all = new LinkedHashSet<>(first);
        all.addAll(then);
        return List.copyOf(all);
    }

    /**
     * The OCSP responder's address a certificate names (its Authority Information Access, id-ad-ocsp), or null: none,
     * not an http(s) address, or a block that is not a certificate. Pure.
     */
    static String ocspUrl(String pemBlock) {
        try {
            X509Certificate c = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(pemBlock.getBytes(StandardCharsets.US_ASCII)));
            byte[] ext = c.getExtensionValue("1.3.6.1.5.5.7.1.1");
            if (ext == null) return null;
            Der outer = Der.read(ext, 0);
            if (outer.tag != 0x04) return null;
            Der seq = Der.read(ext, outer.start);
            if (seq.tag != 0x30) return null;
            for (int at = seq.start; at < seq.end; ) {
                Der desc = Der.read(ext, at);
                at = desc.end;
                if (desc.tag != 0x30) continue;
                Der oid = Der.read(ext, desc.start);
                if (oid.tag != 0x06 || !java.util.Arrays.equals(java.util.Arrays.copyOfRange(ext, oid.start, oid.end), ID_AD_OCSP)) continue;
                Der name = Der.read(ext, oid.end);
                if (name.tag != 0x86) continue;                   // [6] uniformResourceIdentifier
                String url = new String(ext, name.start, name.end - name.start, StandardCharsets.US_ASCII);
                if (url.matches("https?://[A-Za-z0-9.\\-\\[\\]:]+(/[\\x21-\\x7E]*)?")) return url;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 1.3.6.1.5.5.7.48.1, DER. */
    private static final byte[] ID_AD_OCSP = { 0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x30, 0x01 };

    /** One DER element: its tag, where its content starts and ends. */
    private record Der(int tag, int start, int end) {
        static Der read(byte[] b, int at) {
            int tag = b[at] & 0xFF;
            int len = b[at + 1] & 0xFF, start = at + 2;
            if (len > 0x7F) {
                int n = len & 0x7F;
                if (n == 0 || n > 3) throw new IllegalArgumentException("DER length");
                len = 0;
                for (int i = 0; i < n; i++) len = (len << 8) | (b[start + i] & 0xFF);
                start += n;
            }
            if (start + len > b.length) throw new IllegalArgumentException("DER past the end");
            return new Der(tag, start, start + len);
        }
    }

    /** The host of a responder's address. Pure. */
    static String host(String url) {
        try {
            String h = URI.create(url).getHost();
            return h == null ? null : h.replaceAll("^\\[|\\]$", "");
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The site's chain and stapling files made as its certificate says, and what the drawing needs. Never an error of its
     * own: anything that cannot be read or written is in the log, and the site is drawn without what it would have given.
     */
    public static State sync(Path sitesRoot, String domain, boolean ipv6) { return sync(sitesRoot, domain, ipv6, ""); }

    /** The same facts, no file made or taken away: for a page that only shows what the panel would write. */
    static State look(Path sitesRoot, String domain, boolean ipv6) { return sync(sitesRoot, domain, ipv6, null); }

    /** {@code used}: the site's nginx file, whose names are not taken away from under it; null to change nothing. */
    static State sync(Path sitesRoot, String domain, boolean ipv6, String used) {
        Path ssl = sitesRoot.resolve(domain).resolve("ssl");
        try {
            List<String> leaf = blocks(read(sitesRoot, ssl.resolve(domain + ".crt")));
            List<String> pasted = blocks(read(sitesRoot, ssl.resolve(domain + ".ca-bundle.crt")));
            if (leaf.isEmpty()) {
                remove(sitesRoot, ssl, domain, true, true, used);
                return State.NONE;
            }
            List<String> full = joined(leaf, pasted);
            boolean sent = full.size() > leaf.size();
            if (sent && used != null) put(sitesRoot, ssl.resolve(fullChainName(domain)), String.join("", full));
            List<String> stapling = stapling(leaf.get(0), full.size() > 1, ipv6);
            if (stapling != null && used != null) {
                List<String> trust = joined(full.subList(1, full.size()), roots());
                put(sitesRoot, ssl.resolve(ocspName(domain)), String.join("", trust));
            }
            remove(sitesRoot, ssl, domain, !sent, stapling == null, used);
            return new State(sent, stapling);
        } catch (IOException e) {
            LOGGER.warning("[SiteChain] " + domain + "'s ssl/ not read safely, drawn without its chain: " + e.getMessage());
            return State.NONE;
        }
    }

    /**
     * Whether nginx can staple for this certificate: it names a responder, its issuer is known (in the chain), and the
     * responder's address is a number or there is a name server to ask. The name servers (empty for a number), or null.
     */
    static List<String> stapling(String leafBlock, boolean issuerKnown, boolean ipv6) {
        String url = issuerKnown ? ocspUrl(leafBlock) : null;
        String host = url == null ? null : host(url);
        if (host == null || host.isEmpty()) return null;
        if (TrustedProxy.isAddress(host)) return List.of();
        List<String> r = resolvers(resolvConf, ipv6);
        return r.isEmpty() ? null : r;
    }

    private static String read(Path root, Path file) throws IOException {
        try {
            return new String(JailFiles.readBytes(root, file, MAX_PEM), StandardCharsets.US_ASCII);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    private static void put(Path root, Path file, String text) throws IOException {
        String now;
        try {
            now = read(root, file);
        } catch (IOException e) {
            now = null;                                           // a link or a folder there: replaced, never followed
        }
        if (!text.equals(now)) JailFiles.replace(root, file, text, SiteKeys.CERTIFICATE_MODE);
    }

    private static void remove(Path root, Path ssl, String domain, boolean fullChain, boolean ocsp, String used) throws IOException {
        if (used == null) return;
        if (fullChain && !used.contains("/" + fullChainName(domain) + ";")) JailFiles.delete(root, ssl.resolve(fullChainName(domain)));
        if (ocsp && !used.contains("/" + ocspName(domain) + ";")) JailFiles.delete(root, ssl.resolve(ocspName(domain)));
    }

    /** The system's roots, from the first bundle there (root's system files: a link there is the system's own). */
    static List<String> roots() {
        for (Path p : systemRoots) {
            try {
                if (Files.isRegularFile(p)) return blocks(Files.readString(p, StandardCharsets.US_ASCII));
            } catch (IOException e) {
                LOGGER.warning("[SiteChain] the system's roots not read from " + p + ": " + e.getMessage());
            }
        }
        return List.of();
    }

    /**
     * The name servers nginx asks for a responder's address: those of resolv.conf that are addresses as the site's guard
     * takes them (SiteConfig.nameServer: never one with a zone such as fe80::1%vtnet0, which nginx does not take), an
     * IPv6 one only when the machine has IPv6, in brackets, at most three. Pure but for the file.
     */
    static List<String> resolvers(Path resolvConf, boolean ipv6) {
        List<String> out = new ArrayList<>();
        try {
            for (String l : Files.readAllLines(resolvConf, StandardCharsets.US_ASCII)) {
                String[] w = l.trim().split("\\s+");
                if (w.length < 2 || !w[0].equals("nameserver") || out.size() >= 3) continue;
                String a = w[1].contains(":") ? "[" + w[1] + "]" : w[1];
                if (!SiteConfig.nameServer(a) || (a.startsWith("[") && !ipv6)) continue;
                out.add(a);
            }
        } catch (IOException e) {
            return List.of();
        }
        return out;
    }

    static Path resolvConf = Path.of("/etc/resolv.conf");
}
