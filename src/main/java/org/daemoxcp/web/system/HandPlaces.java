package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.HandEdits.Place;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Everything in the server's configuration that the panel looks after by itself, for the "Changed by hand" card of the Server page
 * (29/12/2026). Each class says its own places; at a start it goes through them with {@link HandEdits#tend} or
 * {@link Redrawn#tend}: what an administrator changed by hand stays, and the page shows it.
 */
public final class HandPlaces {

    private static final Logger LOGGER = Logger.getLogger(HandPlaces.class.getName());

    /** The updates of the panel keep the one of before beside its folder: the start of the name the update program gives them. */
    static final String UPDATES = "daemoxcp-web-update-";

    private HandPlaces() {}

    /** The places of one class, looked at now. */
    @FunctionalInterface
    interface Of { Collection<Place> get() throws Exception; }

    static final Map<String, Of> OF = new java.util.LinkedHashMap<>();

    static {
        OF.put("sites", SiteConfig::places);
        OF.put("pools", SiteUser::pools);
        OF.put("nginx", () -> !java.nio.file.Files.isRegularFile(HttpRedirect.nginxConf) ? List.of() : List.of(NginxRealIp.include(), Redrawn.place(NginxRealIp.file()), Redrawn.place(DefaultTlsServer.file()), HttpRedirect.place()));
        OF.put("site logs", SiteLogs::places);
        OF.put("service logs", () -> List.of(Redrawn.place(ServiceLogs.rotationFile()), Redrawn.place(AcmeLog.file())));
        OF.put("limits", SiteLimits::places);
        OF.put("cron", () -> CronAllow.place() == null ? List.of() : List.of(CronAllow.place()));
        OF.put("php", () -> SitesToJails.theirPhp() ? List.of() : List.of(PhpFpmGraceful.place(), Redrawn.place(PhpIsolation.file())));
        OF.put("jails", HandPlaces::jails);
        OF.put("mysql", () -> MysqlCrl.conf() == null ? List.of(MysqlListen.place()) : List.of(MysqlListen.place(), MysqlCrl.place(MysqlCrl.conf())));
        OF.put("kafka", () -> List.of(KafkaLogsCron.place(), KafkaAuth.place()));
        OF.put("bans", () -> {
            List<Place> out = new ArrayList<>(Fail2ban.places());
            out.add(SiteBans.place());
            return out;
        });
        OF.put("ftp", FtpServer::places);
        OF.put("kernel", () -> List.of(HardLinks.place(), ProcessVisibility.place()));
    }

    private static Collection<Place> jails() {
        List<Place> out = new ArrayList<>();
        for (String v : PhpJails.present()) {
            out.add(PhpJails.place(v));
            out.add(PhpFpmGraceful.place(v));
            if (PhpJails.running(v)) out.addAll(JailCron.places(v));
        }
        return out;
    }

    /** At a start, before any of them is looked at: which panel ran here before, and from now on a page's changes are noted. */
    public static void start() {
        Path updates = Path.of("").toAbsolutePath().getParent();
        if (updates != null) HandEdits.updatesIn(updates, UPDATES);
        org.daemoxcp.web.webserver.Access.afterChange = HandPlaces::soon;
        StartWork.last = () -> {    // the jails run by then: what the start and the installation wrote is noted
            HandEdits.started(all());
            forget();
        };
    }

    /** Every place, as it is to be looked at now. */
    static List<Place> all() {
        List<Place> out = new ArrayList<>();
        OF.forEach((name, of) -> {
            try {
                out.addAll(of.get());
            } catch (Exception e) {
                LOGGER.info("[HandPlaces] " + name + ": not looked at: " + e.getMessage());
            }
        });
        return out;
    }

    /** A program was just installed: what of the panel's its files lack is put there, what somebody changed in the others stays. */
    public static void installed(String... of) {
        for (String name : of) {
            try {
                OF.get(name).get().forEach(HandEdits::anew);
            } catch (Exception e) {
                LOGGER.info("[HandPlaces] " + name + ": not looked at: " + e.getMessage());
            }
        }
        forget();
    }

    // ===================== the page =====================

    private static JSONArray shown;
    private static long shownAt;
    private static String shownIn;

    /** For the pages: what is not as the panel writes it. Looked at again after a minute, or after a change. */
    public static synchronized JSONArray shown(boolean now) {
        String lang = I18n.current();
        if (now || shown == null || System.nanoTime() - shownAt > 60_000_000_000L || !lang.equals(shownIn)) {
            shown = HandEdits.shown(all());
            shownAt = System.nanoTime();
            shownIn = lang;
        }
        return shown;
    }

    private static synchronized void forget() { shown = null; }

    /** "Leave mine" (use false) or "use the panel's": what the page's answer says. */
    public static JSONObject choose(String id, boolean use) {
        Place p = all().stream().filter(x -> x.id.equals(id)).findFirst().orElse(null);
        if (p == null) return new JSONObject().put("success", false).put("error", I18n.tr("server.hand.unknown"));
        try {
            String copy = "";
            if (use) copy = HandEdits.use(p);
            else HandEdits.keep(p);
            return new JSONObject().put("success", true).put("copy", copy);
        } catch (Exception e) {
            LOGGER.warning("[HandPlaces] " + p.where() + " (" + id + "): " + e.getMessage());
            return new JSONObject().put("success", false).put("error", I18n.tr("server.hand.notWritten", Map.of("where", p.where())));
        } finally {
            forget();
        }
    }

    private static boolean waiting;

    /** A little after a change made on a page: what is as the panel wants it is noted as the panel's. */
    static void soon() {
        forget();
        synchronized (HandPlaces.class) {
            if (waiting) return;
            waiting = true;
        }
        Thread.ofVirtual().name("hand-places").start(() -> {
            try {
                Thread.sleep(Duration.ofSeconds(20));
            } catch (InterruptedException e) {
                return;
            } finally {
                synchronized (HandPlaces.class) { waiting = false; }
            }
            settle();
        });
    }

    /** What is as the panel wants it is noted as the panel's: at the end of a start, and after a change. */
    public static void settle() {
        HandEdits.settle(all());
        forget();
    }
}
