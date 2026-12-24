package org.daemoxcp.web.system;

import org.daemoxcp.web.Main;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Every night, the permissions of each site's files looked at, and what is more open than it should be closed.
 *
 * <p>A site's files are opened wider than they need by the site itself: a program that installs its own updates writes
 * them 0644, an old guide says "chmod 777", an archive carries the modes of another server. A file others may read is a
 * configuration with a password in it that another site on the server reads; a file the web server may write is one a hole
 * in it changes.
 *
 * <p><b>It only takes away, and never what the site needs.</b> Each entry keeps, of the permissions it has, those of
 * {@link #MOST} and no other: what someone closed further (a configuration at 0600) stays as it is. The web server reads a
 * site through its group, www; a file of the site's in another group (PHP on the server writes them so, in the folder it
 * keeps uploads in) was read through "others", and goes to www with what others had. A file of another user's (root's, left
 * by hand) is read by the site itself through "others": it loses only what could be written, and the page says how many
 * there are. "Fix permissions" in the site's page gives everything its owner and its usual permissions instead, and is
 * somebody's choice.
 *
 * <p>Walked by {@link SafeTree}: through descriptors, never through a link, never a file with another name somewhere.
 * What it closed is written in the panel's log and kept for the site's page; the report by email says it only for what
 * could be written by others, which no program needs.
 */
public final class SitePermissionCheck {

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(SitePermissionCheck.class.getName());

    private SitePermissionCheck() {}

    /** The settings row with the last check. */
    static final String STATE = "site_permissions_state";

    /** When, by the server's clock: after the backups and FreeBSD's own nightly jobs (periodic daily, 3:01). */
    static final LocalTime AT = LocalTime.of(4, 20);

    /** Of the folders looked at, the one where the site's alone is what is wanted: PHP's own temporary files. */
    private static final String OWN = "tmp";
    /** The folders looked at, and the widest permissions of what is in them, with the site's own user. */
    static final Map<String, Integer> MOST = Map.of("public_html", 0750, "errors", 0750, "filemanager_backups", 0750, "tmp", 0700);

    /** Files named in the state for each site, at most. */
    static final int NAMED = 20;

    private static ScheduledExecutorService scheduler;

    /** At every start: the check of the coming night prepared. */
    public static synchronized void ensureAtBoot() {
        if (scheduler != null) return;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "site-permission-check");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
        next();
    }

    /** One night at a time: the clock moves twice a year, and a fixed delay would drift with it. */
    private static void next() {
        scheduler.schedule(() -> {
            try {
                all();
            } catch (RuntimeException | Error e) {
                LOGGER.log(java.util.logging.Level.WARNING, "[SitePermissionCheck] not done: " + e.getMessage(), e);
            } finally {
                next();
            }
        }, untilNext(ZonedDateTime.now()).toSeconds() + 1, TimeUnit.SECONDS);
    }

    /** How long from {@code now} to the next {@link #AT}, never zero. Pure function. */
    static Duration untilNext(ZonedDateTime now) {
        ZonedDateTime at = now.with(AT);
        if (!at.isAfter(now)) at = now.toLocalDate().plusDays(1).atTime(AT).atZone(now.getZone());
        return Duration.between(now, at);
    }

    /** Every site looked at, one after the other; what was found, kept and returned. */
    static synchronized JSONObject all() {
        Instant start = Instant.now();
        JSONObject sites = new JSONObject();
        int looked = 0, closed = 0;
        for (String site : VirtualHost.inventory()) {
            java.util.Optional<SiteUser.User> user = SiteUser.siteUserOf(site);
            if (user.isEmpty()) continue; // read as "others" by its PHP: nothing to take away
            JSONObject found;
            try {
                found = one(site, user.get().uid());
            } catch (RuntimeException | Error e) {
                // One site's folders never keep the others from being looked at.
                LOGGER.log(java.util.logging.Level.WARNING, "[SitePermissionCheck] " + site + " not looked at", e);
                found = new JSONObject().put("errors", new JSONArray().put(e.getClass().getSimpleName()));
            }
            looked++;
            closed += found.optInt("closed");
            if (!found.isEmpty()) sites.put(site, found);
        }
        JSONObject state = new JSONObject().put("checkedAt", start.truncatedTo(ChronoUnit.SECONDS).toString())
                .put("seconds", Duration.between(start, Instant.now()).toSeconds()).put("looked", looked).put("sites", sites);
        LOGGER.info("[SitePermissionCheck] " + looked + " sites looked at, " + closed + " files and folders closed"
                + (sites.isEmpty() ? "" : ": " + summary(sites)));
        if (!save(state)) LOGGER.warning("[SitePermissionCheck] the outcome was not kept");
        return state;
    }

    /**
     * One site, whose user is {@code uid}: {"closed", "writable" (of those, how many others could write), "some": [names],
     * "otherNames", "notTheirs", "errors"}, empty when there was nothing to close and nothing to say.
     */
    static JSONObject one(String site, int uid) {
        Path root = VirtualHost.sitesRoot();
        int closed = 0, writable = 0, otherNames = 0, notTheirs = 0, www = NativeFiles.gid("www");
        JSONArray some = new JSONArray(), errors = new JSONArray();
        for (String folder : new java.util.TreeSet<>(MOST.keySet())) {
            if (!Files.isDirectory(root.resolve(site).resolve(folder), LinkOption.NOFOLLOW_LINKS)) continue;
            SafeTree.Result r = folder.equals(OWN) ? SafeTree.close(root, List.of(site, folder), MOST.get(folder))
                    : SafeTree.close(root, List.of(site, folder), MOST.get(folder), uid, www);
            closed += r.changed();
            writable += r.writable();
            otherNames += r.otherNamesCount();
            notTheirs += r.notTheirs();
            String before = root.resolve(site) + "/";
            for (String c : r.changes()) if (some.length() < NAMED) some.put(named(c, before));
            // A site deleted meanwhile is not an error.
            if (VirtualHost.exists(site)) for (String e : r.errors()) if (errors.length() < NAMED) errors.put(e.startsWith(before) ? e.substring(before.length()) : e);
        }
        JSONObject out = new JSONObject();
        if (closed > 0) out.put("closed", closed).put("some", some);
        if (writable > 0) out.put("writable", writable);
        if (otherNames > 0) out.put("otherNames", otherNames);
        if (notTheirs > 0) out.put("notTheirs", notTheirs);
        if (!errors.isEmpty()) out.put("errors", errors);
        return out;
    }

    /**
     * SafeTree's line ("/home/panel/site/public_html/a: 1001:80 644 -> 1001:80 640") without the owners, of which only
     * the group can change here: "public_html/a: 644 -> 640". Pure function.
     */
    static String named(String change, String before) {
        String s = change.startsWith(before) ? change.substring(before.length()) : change;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?s)(.*): \\d+:\\d+ ([0-7]+) -> \\d+:\\d+ ([0-7]+)").matcher(s);
        return m.matches() ? m.group(1) + ": " + m.group(2) + " -> " + m.group(3) : s;
    }

    private static String summary(JSONObject sites) {
        StringBuilder b = new StringBuilder();
        for (String site : new java.util.TreeSet<>(sites.keySet())) {
            JSONObject s = sites.getJSONObject(site);
            b.append(b.isEmpty() ? "" : "; ").append(site).append(" ").append(s.optInt("closed"));
            if (s.optInt("writable") > 0) b.append(" (").append(s.optInt("writable")).append(" others could write)");
            if (s.optInt("notTheirs") > 0) b.append(" (").append(s.optInt("notTheirs")).append(" of another user)");
            if (s.has("errors")) b.append(" (").append(s.getJSONArray("errors").length()).append(" not looked at: ").append(s.getJSONArray("errors").optString(0)).append(")");
        }
        return b.toString();
    }

    /** The last check, or null when there has been none. */
    public static JSONObject last() {
        try {
            String s = Main.dbManager.setting(STATE, "");
            return s.isEmpty() ? null : new JSONObject(s);
        } catch (Exception e) {
            return null;
        }
    }

    /** The last check of one site: {"checkedAt"} and what {@link #one} says of it; null when there has been none. */
    static JSONObject of(String site) {
        JSONObject state = last();
        if (state == null || SiteUser.siteUserOf(site).isEmpty()) return null;
        JSONObject found = state.optJSONObject("sites") == null ? null : state.getJSONObject("sites").optJSONObject(site);
        return (found == null ? new JSONObject() : new JSONObject(found.toString())).put("checkedAt", state.optString("checkedAt"));
    }

    /**
     * For the report: the sites where the last check, at most two days old, found files others could write ({site: how
     * many}), which no program needs. Those others could only read are not a thing to do: a program that updates itself
     * writes them so every time, and the night closes them.
     */
    static Map<String, Integer> openToWrite(JSONObject state, Instant now) {
        Map<String, Integer> out = new java.util.TreeMap<>();
        if (state == null || state.optJSONObject("sites") == null) return out;
        try {
            if (Instant.parse(state.optString("checkedAt")).isBefore(now.minus(Duration.ofDays(2)))) return out;
        } catch (java.time.format.DateTimeParseException e) {
            return out;
        }
        JSONObject sites = state.getJSONObject("sites");
        for (String site : sites.keySet()) {
            int n = sites.optJSONObject(site) == null ? 0 : sites.getJSONObject(site).optInt("writable");
            if (n > 0) out.put(site, n);
        }
        return out;
    }

    private static boolean save(JSONObject state) {
        try {
            return Main.dbManager.saveSetting(STATE, state.toString());
        } catch (Exception e) {
            return false;
        }
    }
}
