package org.daemoxcp.web.system;

import org.daemoxcp.web.handlers.kafka.KafkaJob;
import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.i18n.Translated;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * What the FTP users page asks: the server and the sites' users. Root's: the page's requests run in the work part and
 * arrive here through {@link WorkOps}, each change with its line in the audit log.
 *
 * <p>A password is said once, in the answer to who made it, and is nowhere else: not in a log, not in the audit log.
 */
final class SiteFtp {

    private static final Logger LOGGER = Logger.getLogger(SiteFtp.class.getName());

    private SiteFtp() {}

    /** Turning the server on or off, followed by the page. */
    static final Map<String, KafkaJob> jobs = new ConcurrentHashMap<>();
    static { RunningWork.watch(() -> KafkaJob.firstRunning(jobs.values())); }

    static JSONObject job(String id) {
        KafkaJob j = id == null ? null : jobs.get(id);
        return j == null ? null : j.toJson();
    }

    /** The server, the sites that may have users (their own user is there) and every user; {@code ip}: who is asking. */
    static JSONObject state(String ip) {
        JSONObject out = new JSONObject().put("success", true).put("you", ip == null ? "" : ip).put("maxAddresses", FtpUsers.MAX_ADDRESSES)
                .put("server", FtpServer.status().put("addresses", new JSONArray(serverAddresses())).put("acmeInstalled", AcmeSh.installed()));
        JSONArray sites = new JSONArray(), users = new JSONArray();
        for (String site : VirtualHost.inventory()) if (SiteUser.siteUserOf(site).isPresent()) sites.put(site);
        out.put("sites", sites);
        try {
            for (FtpUsers.User u : FtpUsers.read().users()) users.put(u.json().put("folderMissing", !folderThere(u.site(), u.folder())));
            out.put("users", users);
        } catch (IOException e) {
            LOGGER.warning("[SiteFtp] " + e.getMessage());
            out.put("notRead", true);
        }
        return out;
    }

    /** The public addresses the server has on its interface, IPv4 first; none behind a translation. */
    static List<String> serverAddresses() {
        List<String> out = new ArrayList<>();
        ServerAddresses.State now = ServerAddresses.read();
        for (ServerAddresses.Side side : List.of(now.v4(), now.v6())) {
            for (String a : side == null ? List.<String>of() : side.addresses()) {
                InetAddress i = SubdomainDns.publicAddress(a);
                if (i != null && out.stream().noneMatch(x -> (SubdomainDns.publicAddress(x) instanceof Inet6Address) == (i instanceof Inet6Address))) out.add(a);
            }
        }
        return out;
    }

    // ---------- the server ----------

    /** {"name", "kind": "acme"|"own" (its certificate), "publish": boolean, "passive"}: the job started, or why not. */
    static JSONObject turnOn(JSONObject a, String who, String ip) {
        String name = a.optString("name", ""), passive = a.optString("passive", ""), kind = a.optString("kind", "");
        boolean publish = a.opt("publish") instanceof Boolean b && b;
        if (!kind.equals("acme") && !kind.equals("own")) return refused("server.common.badRequest", Map.of());
        if (!name.isEmpty() && !serverName(name)) return refused("server.ftp.err.serverName", Map.of());
        // The sites' names go through nginx, and most of them through Cloudflare's proxy, which does not carry FTP.
        if (!name.isEmpty() && VirtualHost.exists(name)) return refused("server.ftp.err.serverNameSite", Map.of("name", name));
        if (kind.equals("acme") && name.isEmpty()) return refused("server.ftp.err.acmeName", Map.of());
        if (kind.equals("acme") && !AcmeSh.installed()) return refused("server.acme.notInstalled", Map.of());
        if (publish && name.isEmpty()) return refused("server.ftp.err.acmeName", Map.of());
        if (!passive.isEmpty() && (SubdomainDns.publicAddress(passive) == null || passive.contains(":"))) return refused("server.ftp.err.passive", Map.of());
        FtpServer.State wanted = new FtpServer.State(true, name, kind.equals("acme") ? FtpServer.Certificate.ACME : FtpServer.Certificate.OWN, passive);
        return started("ftp-on-", "server.ftp.job.on", "FTP_ON", "name=" + (name.isEmpty() ? "-" : name) + " certificate=" + kind, who, ip, log -> {
            if (publish) published(name, passive, log);
            return FtpServer.turnOn(wanted, log);
        }, "server.ftp.done.on");
    }

    /**
     * Whether it can be the server's name: one of the public DNS, with a dot and a last part that is not a number (the
     * address "198.51.100.7" is written like a name, and nobody certifies it as one). Pure.
     */
    static boolean serverName(String name) {
        return VirtualHost.acceptableName(name) && name.length() <= 64 && name.matches(".+\\.[a-z][a-z0-9-]*[a-z0-9]");
    }

    /** The name's records at Cloudflare, leading straight here. What is not made is said, and is no reason to stop. */
    private static void published(String name, String passive, PhpJails.Log log) {
        List<String> addresses = passive.isEmpty() ? serverAddresses() : List.of(passive);
        try {
            JSONObject answer = CloudflareDns.ask(new JSONObject().put("op", "straight").put("name", name).put("addresses", new JSONArray(addresses)), 60);
            String said = SubdomainDns.message(answer, name);
            log.line(said.isEmpty() ? name + ": its records already lead straight here" : said);
        } catch (IOException | RuntimeException e) {
            LOGGER.warning("[SiteFtp] the records of " + name + " not made: " + e.getMessage());
            log.line("Cloudflare: the records of " + name + " were not made (" + e.getClass().getSimpleName() + "): make them on its page, DNS only");
        }
    }

    static JSONObject turnOff(String who, String ip) {
        return started("ftp-off-", "server.ftp.job.off", "FTP_OFF", "", who, ip, FtpServer::turnOff, "server.ftp.done.off");
    }

    private interface Work { Translated run(PhpJails.Log log) throws Exception; }

    /** With the package turn: turning on installs a package, and no update may change the programs meanwhile. */
    private static JSONObject started(String prefix, String title, String action, String what, String who, String ip, Work work, String done) {
        String id = prefix + System.currentTimeMillis(), label = I18n.tr(title);
        String busy = PackageQueue.take(id, label);
        if (busy != null) return new JSONObject().put("success", false).put("error", busy);
        KafkaJob j = new KafkaJob(id, prefix.substring(0, prefix.length() - 1).replace('-', '_'), label);
        jobs.put(id, j);
        PackageQueue.start(id, id, I18n.withCurrent(() -> {
            j.status = "running";
            Path file = JailJobLog.file(id);
            Translated why;
            try {
                why = work.run(JailJobLog.of(id, j::appendLog));
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, label + " failed", e);
                why = Translated.words(e.getClass().getSimpleName());
            }
            j.status = why == null ? "completed" : "error";
            j.result = new JSONObject().put("success", why == null).put("message", why == null ? I18n.tr(done)
                    : I18n.tr("server.ftp.notDone", Map.of("why", why.here(), "log", file)));
            if (why != null) j.errorMessage = j.result.getString("message");
            SiteCertificate.audit(who, action, what, why == null ? null : why.english(), ip);
            j.endTime = System.currentTimeMillis();
        }));
        return new JSONObject().put("success", true).put("jobId", id).put("async", true);
    }

    // ---------- a site's users ----------

    private static JSONObject refused(String key, Map<String, ?> values) {
        return new JSONObject().put("success", false).put("error", I18n.tr(key, values));
    }

    private static JSONObject refused(FtpUsers.Refused r) {
        return refused(r.key, Map.of("hint", r.hint));
    }

    private interface Change { List<FtpUsers.User> made(FtpUsers.Saved saved) throws FtpUsers.Refused; }

    /** A change of the users, with {@link #put}, one at a time. */
    private static JSONObject changed(String site, String name, boolean ends, String action, String what, String who, String ip, Change change) {
        // The server's lock, not one of its own: the list is also written there, at a site's deletion, at the panel's start
        // and at the daily round, and one of those between the reading and the writing would undo what is asked here.
        synchronized (FtpServer.class) {
            return put(site, name, ends, action, what, who, ip, change);
        }
    }

    /** A change of the users: written, put in force, said. {@code ends}: whoever of the site is connected signs in again. */
    private static JSONObject put(String site, String name, boolean ends, String action, String what, String who, String ip, Change change) {
        // Again, now that nothing else changes the list: a site deleted a moment ago has taken its users with it.
        if (!VirtualHost.exists(site)) return refused("server.ftp.err.noOwnUser", Map.of());
        try {
            FtpUsers.Saved saved = FtpUsers.read(), now = saved.with(change.made(saved));
            FtpUsers.save(now);
            StringBuilder log = new StringBuilder();
            Translated not = FtpServer.apply(now, ends ? List.of(site) : List.of(), l -> log.append(l).append("; "));
            if (not != null) LOGGER.warning("[SiteFtp] " + action + " " + name + " written, not all in force: " + log);
            SiteCertificate.audit(who, action, "site=" + site + " user=" + name + (what.isEmpty() ? "" : " " + what), not == null ? null : not.english(), ip);
            JSONObject out = state(ip);
            return not == null ? out : out.put("warning", not.here());
        } catch (FtpUsers.Refused e) {
            return refused(e);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "[SiteFtp] " + action + " not saved", e);
            SiteCertificate.audit(who, action, "site=" + site + " user=" + name, e.getClass().getSimpleName(), ip);
            // Who had to go goes, even with a full disk: the site's files are taken away from the server, without writing.
            if (ends && FtpServer.on() && FtpServer.siteOut(site, l -> LOGGER.info("[SiteFtp] " + l))) return refused("server.ftp.err.notSavedOut", Map.of("site", site));
            return refused("server.ftp.err.notSaved", Map.of());
        }
    }

    /** Whether a user's folder is there, none of the folders to it a link. Without it the server lets nobody in. */
    static boolean folderThere(String site, String folder) {
        java.nio.file.Path at = SiteFiles.publicHtml(site);
        if (!java.nio.file.Files.isDirectory(at, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false;
        for (String name : folder.isEmpty() ? new String[0] : folder.split("/"))
            if (!java.nio.file.Files.isDirectory(at = at.resolve(name), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false;
        return true;
    }

    /**
     * The user's folder, made where it is not there yet: a user who enters and finds no folder is turned away without a
     * reason. Made as the file manager makes one, by the site's own user and with its rights; never through a link.
     */
    private static void folderReady(String site, String folder) throws FtpUsers.Refused {
        if (folderThere(site, folder)) return;
        String at = "";
        for (String name : folder.isEmpty() ? new String[0] : folder.split("/")) {
            String here = at.isEmpty() ? name : at + "/" + name;
            if (!folderThere(site, here)) {
                JSONObject r = SiteFiles.call(site, "mkdir", at, name, null);
                if (!r.optBoolean("success")) {
                    LOGGER.warning("[SiteFtp] the folder " + here + " of " + site + " not made: " + r.optString("code"));
                    throw new FtpUsers.Refused("server.ftp.err.folderNotMade", here);
                }
            }
            at = here;
        }
        if (!folderThere(site, folder)) throw new FtpUsers.Refused("server.ftp.err.folderNotMade", folder);
    }

    /** {"domain", "name", "folder", "addresses": [{"address", "label"}]}: made, with its password, said this once. */
    static JSONObject add(JSONObject a, String who, String ip) {
        String site = a.optString("domain", ""), name = a.optString("name", ""), folder = a.optString("folder", "");
        if (SiteUser.siteUserOf(site).isEmpty()) return refused("server.ftp.err.noOwnUser", Map.of());
        String password = FtpUsers.newPassword(), now = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        JSONObject r = changed(site, name, false, "FTP_USER_ADDED", "folder=/" + (FtpUsers.validFolder(folder) ? folder : "?"), who, ip, saved -> {
            List<FtpUsers.User> with = FtpUsers.added(saved.users(), new FtpUsers.User(name, site, folder, FtpUsers.addresses(a.optJSONArray("addresses")), true,
                    FtpUsers.hash(saved.key(), name, password), now, now));
            folderReady(site, folder);
            return with;
        });
        return r.optBoolean("success") ? r.put("name", name).put("password", password) : r;
    }

    /** {"domain", "name", "on"}: let in or not. {"domain", "name", "folder", "addresses"}: where, and from where. */
    static JSONObject change(JSONObject a, String who, String ip) {
        String site = a.optString("domain", ""), name = a.optString("name", "");
        if (a.opt("on") instanceof Boolean on)
            return changed(site, name, !on, on ? "FTP_USER_ON" : "FTP_USER_OFF", "", who, ip, s -> FtpUsers.changed(s.users(), site, name, u -> u.with(on)));
        if (!(a.opt("folder") instanceof String folder) || !(a.opt("addresses") instanceof JSONArray list)) return refused("server.common.badRequest", Map.of());
        return changed(site, name, true, "FTP_USER_CHANGED", "folder=/" + (FtpUsers.validFolder(folder) ? folder : "?") + " addresses=" + list.length(), who, ip, s -> {
            if (!FtpUsers.validFolder(folder)) throw new FtpUsers.Refused("server.ftp.err.folder", "");
            List<MysqlClients.Entry> given = FtpUsers.addresses(list);
            List<FtpUsers.User> with = FtpUsers.changed(s.users(), site, name, u -> u.withFolder(folder).with(given));
            folderReady(site, folder);
            return with;
        });
    }

    /** {"domain", "name"}: another password, the one of before no longer good. */
    static JSONObject password(JSONObject a, String who, String ip) {
        String site = a.optString("domain", ""), name = a.optString("name", ""), password = FtpUsers.newPassword();
        JSONObject r = changed(site, name, true, "FTP_USER_PASSWORD", "", who, ip,
                s -> FtpUsers.changed(s.users(), site, name, u -> u.withPassword(FtpUsers.hash(s.key(), name, password))));
        return r.optBoolean("success") ? r.put("name", name).put("password", password) : r;
    }

    static JSONObject remove(JSONObject a, String who, String ip) {
        String site = a.optString("domain", ""), name = a.optString("name", "");
        return changed(site, name, true, "FTP_USER_REMOVED", "", who, ip, s -> FtpUsers.without(s.users(), site, name));
    }

    /**
     * The list cannot be read, and an administrator says to start again: the old one put aside, a new one with nobody in
     * it in force, whoever is connected out. A list that can be read is never touched.
     */
    static JSONObject startAgain(String who, String ip) {
        synchronized (FtpServer.class) {
            return startedAgain(who, ip);
        }
    }

    private static JSONObject startedAgain(String who, String ip) {
        java.nio.file.Path kept = FtpUsers.setAside();
        if (kept == null) return refused("server.ftp.err.canBeRead", Map.of());
        try {
            FtpUsers.Saved now = FtpUsers.read();
            FtpUsers.save(now);
            Translated not = FtpServer.apply(now, List.copyOf(FtpServer.owners().keySet()), l -> LOGGER.info("[SiteFtp] " + l));
            SiteCertificate.audit(who, "FTP_USERS_AGAIN", "kept=" + kept, not == null ? null : not.english(), ip);
            JSONObject out = state(ip).put("message", I18n.tr("server.ftp.done.again", Map.of("file", kept)));
            return not == null ? out : out.put("warning", not.here());
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "[SiteFtp] the users' list not started again", e);
            return refused("server.ftp.err.notSaved", Map.of());
        }
    }

    // ---------- root's operations for the page ----------

    static final String ROUTE = "/api/ftp";

    private interface UserWork { JSONObject run(JSONObject a, String who, String ip); }

    static void define() {
        java.util.Set<String> route = java.util.Set.of(ROUTE);
        WorkOps.define(new WorkOps.Op("ftp_state", route, false, false, (ctx, a) -> state(ctx.clientIp)));
        WorkOps.define(new WorkOps.Op("ftp_job", route, false, false, (ctx, a) -> {
            JSONObject j = job(a.optString("job", ""));
            return j == null ? new JSONObject() : new JSONObject().put("job", j);
        }));
        WorkOps.define(new WorkOps.Op("ftp_on", route, true, false, (ctx, a) -> {
            ctx.once("ftp_on");
            return new JSONObject().put("result", turnOn(a, ctx.admin, ctx.clientIp));
        }, java.util.Set.of("turn_on")));
        WorkOps.define(new WorkOps.Op("ftp_off", route, true, false, (ctx, a) -> {
            ctx.once("ftp_off");
            return new JSONObject().put("result", turnOff(ctx.admin, ctx.clientIp));
        }, java.util.Set.of("turn_off")));
        WorkOps.define(new WorkOps.Op("ftp_users_again", route, true, false, (ctx, a) -> {
            ctx.once("ftp_users_again");
            return new JSONObject().put("result", startAgain(ctx.admin, ctx.clientIp));
        }, java.util.Set.of("start_again")));
        user("ftp_user_add", "add_user", SiteFtp::add);
        user("ftp_user_change", "change_user", SiteFtp::change);
        user("ftp_user_password", "new_password", SiteFtp::password);
        user("ftp_user_remove", "remove_user", SiteFtp::remove);
    }

    /** A change of a site's users: once a request, only for the request whose action root checked, only for a site there is. */
    private static void user(String op, String action, UserWork work) {
        WorkOps.define(new WorkOps.Op(op, java.util.Set.of(ROUTE), true, false, (ctx, a) -> {
            ctx.once(op);
            if (!VirtualHost.exists(a.optString("domain", ""))) return new JSONObject().put("exists", false);
            return new JSONObject().put("exists", true).put("result", work.run(a, ctx.admin, ctx.clientIp));
        }, java.util.Set.of(action)));
    }
}
