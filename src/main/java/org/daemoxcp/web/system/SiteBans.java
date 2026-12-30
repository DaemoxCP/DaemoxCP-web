package org.daemoxcp.web.system;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import org.daemoxcp.web.security.BanList;
import org.daemoxcp.web.util.FileText;
import org.json.JSONObject;

/**
 * The banned addresses refused by the hosted sites too (29/12/2026).
 *
 * <p>pf drops a banned address that reaches the server by itself, and with it every site. A site behind Cloudflare's proxy is
 * reached from Cloudflare's addresses, so pf lets the visitor in: until then somebody banned went on opening those sites.
 * nginx knows the visitor's own address ({@link NginxRealIp}), and one file in the panel's include folder of its http block
 * says {@code deny} for each address {@link BannedAddresses} holds: fail2ban's for the panel's sign-in, and the ones banned by
 * hand. Every site inherits it, and no site's own file changes. FTP's bans stay FTP's, as in pf.
 *
 * <p>The file is also where the choice is kept: with a line {@code # off} the panel writes no address in it, whoever wrote
 * that line. Any other line written there by hand stays: the panel adds and takes away its own addresses only.
 * Every change is checked with {@code nginx -t} and put back if refused. The panel looks at the bans
 * every {@link AddressBans#EVERY}, and at once after a change made on the Fail2ban page; with the panel stopped the file stays
 * as it is. Only root reads it: nginx's own master process does.
 */
public final class SiteBans {

    private static final Logger LOGGER = Logger.getLogger(SiteBans.class.getName());

    private SiteBans() {}

    // Variables only so that the tests have a folder of their own.
    static Path dir = Path.of(HttpRedirect.DIR);
    static final String FILE = "banned.conf";

    /** True in the running panel only: neither the terminal's menu nor a test writes the server's own file. */
    static volatile boolean started = false;

    private static final Pattern OFF = Pattern.compile("(?mi)^\\s*#\\s*off\\b");
    private static final String HEAD = "# " + Product.WRITTEN + " (SiteBans): the banned addresses, for the sites behind Cloudflare's proxy.\n"
            + "# There pf sees Cloudflare's addresses and not the visitor's; nginx sees the visitor's, and answers 403.\n";
    /** What the file holds when the choice is not to. */
    static final String OFF_TEXT = HEAD + "# off: the choice made on the Fail2ban page. Without this line the panel writes the addresses here again.\n";

    /** The text nginx refused last, so that it is not asked the same thing at every look; asked again after {@link #AGAIN}: what was wrong elsewhere may be right. */
    private static String refused = null;
    private static long refusedAt;
    static java.time.Duration AGAIN = java.time.Duration.ofMinutes(5);

    static Path file() {
        return dir.resolve(FILE);
    }

    /** What a file's text chooses; no file is "on". Pure. */
    static boolean on(String text) {
        return text == null || !OFF.matcher(text).find();
    }

    /** The file for these bans: one line for each address or network, an IPv6 address with its whole /64. Pure. */
    static String text(List<BannedAddresses.Entry> banned) {
        TreeSet<String> lines = new TreeSet<>();
        for (BannedAddresses.Entry e : banned) lines.add("deny " + written(e.network()) + ";\n");
        return HEAD + "# To leave the sites out of the bans: the Fail2ban page, or a line that says \"# off\" in this file.\n"
                + String.join("", lines);
    }

    static final String ID = "site-bans";

    /** The addresses the panel wrote in a text of its own. */
    private static List<String> denies(String drawn) { return drawn == null ? List.of() : drawn.lines().filter(l -> l.startsWith("deny ")).toList(); }

    /**
     * A file somebody changed, with the panel's addresses of now: those it had written that are no longer banned go, the new
     * ones are added at the end, every other line stays. One of the panel's own taken away by hand is not put back. Pure.
     */
    static String into(String theirs, String drawn, String want) {
        List<String> had = denies(drawn), now = denies(want), out = new java.util.ArrayList<>();
        for (String l : theirs.lines().toList()) if (!had.contains(l.strip()) || now.contains(l.strip())) out.add(l);
        for (String l : now) if (!had.contains(l) && !out.contains(l)) out.add(l);
        return String.join("\n", out) + "\n";
    }

    /** Nobody changed it since the panel wrote it last, or the panel never did. */
    private static boolean untouched(String now, String drawn) {
        return now == null || org.daemoxcp.web.util.LinkTarget.link(file()) == null && (drawn == null || Redrawn.same(now, drawn));
    }

    /** For the page: the file with what somebody changed in it; nothing with the choice not to. */
    static HandEdits.Place place() {
        return HandEdits.Place.part(ID, file(), SiteBans::textNow, () -> {
            String bans = nginxThere() && started && on(textNow()) ? BannedAddresses.fileText() : null;
            return bans == null ? null : text(BannedAddresses.parse(bans));
        }, () -> {
            try {
                String bans = BannedAddresses.fileText(), want = bans == null ? null : text(BannedAddresses.parse(bans));
                String r = want == null ? null : put(textNow(), want);
                if (want != null && (r == null || !r.startsWith("LEFT"))) Redrawn.keep(ID, want);
            } catch (IOException e) {
                LOGGER.log(org.daemoxcp.web.util.LinkTarget.level(e), "[SiteBans] " + file() + " not written: " + e.getMessage());
            }
        }).mine(now -> {
            try {
                String drawn = Redrawn.drawn(ID);
                return drawn == null || now != null && Redrawn.same(now, drawn);
            } catch (IOException e) {
                throw new IllegalStateException(e.getMessage());
            }
        });
    }

    private static String written(BanList.Network n) {
        try {
            String a = InetAddress.getByAddress(n.address()).getHostAddress();
            return n.prefix() == n.address().length * 8 ? a : a + "/" + n.prefix();
        } catch (java.net.UnknownHostException e) {
            throw new IllegalStateException(e);     // 4 or 16 bytes: BanList gives nothing else
        }
    }

    private static String textNow() throws IOException {
        return Files.isRegularFile(file()) ? FileText.read(file()) : null;
    }

    private static boolean nginxThere() {
        return Files.isRegularFile(HttpRedirect.nginxConf) && Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS);
    }

    /** What changed, or null when nothing did (nginx not installed, the bans not read, the same text). */
    static synchronized String apply() throws IOException {
        if (!nginxThere()) return null;
        String before = textNow();
        String drawn = Redrawn.drawn(ID);
        // With the line "# off", or taken away by hand: left so.
        if (!on(before) || before == null && drawn != null) return null;
        String bans = BannedAddresses.fileText();
        // Not read is not "nobody": the sites keep refusing who they refuse.
        if (bans == null) return null;
        String all = text(BannedAddresses.parse(bans)), want = untouched(before, drawn) ? all : into(before, drawn, all);
        if (want.equals(refused) && System.nanoTime() - refusedAt < AGAIN.toNanos()) return null;
        String r = put(before, want);
        if (r == null || !r.startsWith("LEFT")) Redrawn.keep(ID, all);
        return r;
    }

    private static String put(String before, String want) throws IOException {
        if (want.equals(before)) return null;
        AtomicReplace.textKeepingRights(file(), want, "rw-------");
        VirtualHost.Outcome test = VirtualHost.nginx.probe();
        if (!test.ok()) {
            if (before == null) Files.deleteIfExists(file());
            else AtomicReplace.textKeepingRights(file(), before, "rw-------");
            refused = want;
            refusedAt = System.nanoTime();
            return "LEFT: nginx -t did not pass, put back as it was: " + HttpRedirect.lastLine(test.output());
        }
        refused = null;
        VirtualHost.Outcome reload = VirtualHost.nginx.reload();
        long now = want.lines().filter(l -> l.startsWith("deny ")).count();
        return "DONE: " + (on(want) ? "the sites refuse " + now + " banned address(es)" : "the sites do not look at the bans")
                + (reload.ok() ? ", nginx reloaded" : "; nginx reads it at its next start");
    }

    /** The bans as they are now, for the sites: at the start, at every look, after each change. */
    static void follow() {
        if (!started) return;
        try {
            String r = apply();
            // INFO also when nginx refused: something else in its files is wrong, which its own pages say.
            if (r != null) LOGGER.info("[SiteBans] " + r);
        } catch (Throwable t) {
            LOGGER.log(org.daemoxcp.web.util.LinkTarget.level(t), "[SiteBans] the sites' list of banned addresses not written: " + t.getMessage());
        }
    }

    /** The choice of the Fail2ban page. */
    public static synchronized void set(boolean wanted) throws LoginGuard.Refused, IOException {
        if (!nginxThere()) throw new LoginGuard.Refused("sitesNoNginx");
        String bans = BannedAddresses.fileText();
        if (wanted && bans == null) throw new LoginGuard.Refused("sitesNotRead");
        refused = null;
        String before = textNow(), drawn = Redrawn.drawn(ID), all = wanted ? text(BannedAddresses.parse(bans)) : OFF_TEXT, want = all;
        if (!untouched(before, drawn)) {
            String kept = before.lines().filter(l -> !OFF.matcher(l).find()).collect(java.util.stream.Collectors.joining("\n")) + "\n";
            want = into(kept, drawn, all) + (wanted ? "" : OFF_TEXT.substring(HEAD.length()));
        }
        String r = put(before, want);
        if (r == null || !r.startsWith("LEFT")) Redrawn.keep(ID, all);
        if (r == null) return;
        LOGGER.info("[SiteBans] " + r);
        if (r.startsWith("LEFT")) throw new LoginGuard.Refused("sitesRefused", Map.of("said", r.substring(r.indexOf(": ", 5) + 2)));
    }

    /** For the page: nginx there, its file reading the panel's folder, the choice, how many addresses are in the file. */
    static JSONObject status() {
        JSONObject out = new JSONObject().put("nginx", nginxThere()).put("file", file().toString()).put("line", HttpRedirect.INCLUDE);
        try {
            String now = textNow();
            return out.put("on", on(now) && (now != null || Redrawn.drawn(ID) == null)).put("count", now == null ? 0 : now.lines().filter(l -> l.startsWith("deny ")).count())
                    .put("read", nginxThere() && HttpRedirect.included(FileText.read(HttpRedirect.nginxConf)));
        } catch (IOException e) {
            return out.put("on", true).put("count", 0).put("read", false);
        }
    }
}
