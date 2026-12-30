package org.daemoxcp.web.system;

import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The certificates the sites' MySQL accounts log in with, renewed while the panel runs (27/12/2026).
 *
 * <p>Each lasts a year and is made again when less than {@link MysqlAccountCert#RENEW_BEFORE} remains, but until now only
 * at the panel's start ({@link MysqlAccounts#atBoot}): a panel left running for more than ten months let them end, and
 * MySQL refuses an account whose certificate has ended, so its site stopped with no change made by anyone.
 *
 * <p>Once a day, in the panel the service starts: when one of them is due, every account is looked at as at the start
 * ({@link MysqlAccounts#applyAll(String, boolean)}: the new certificate, the site's copy, the old one revoked). When the start
 * could not know the accounts a connector logs in with, they are asked for again first (SiteUserGrants.again); not while a
 * package job has its turn or a restart is scheduled: the next day is early enough, there are sixty.
 */
public final class MysqlAccountRenewal {

    private static final Logger LOGGER = Logger.getLogger(MysqlAccountRenewal.class.getName());

    private MysqlAccountRenewal() {}

    static final Duration FIRST = Duration.ofHours(1), EVERY = Duration.ofHours(24);

    /** The system as this class sees it; a test answers for it. */
    static BooleanSupplier startLooked = () -> MysqlAccounts.lookedAtStart, usersKnown = () -> MysqlAccounts.usersKnown;
    static Runnable learn = SiteUserGrants::again;
    static BooleanSupplier busy = () -> PackageQueue.holder() != null || RestartLock.ahead();
    static BooleanSupplier mysqlRuns = () -> org.daemoxcp.web.util.Shell.run(Duration.ofSeconds(15), "service", "mysql-server", "status").success();
    /** Every account as at the start: how many left as they were, -1 when not run. */
    static java.util.function.IntSupplier renew = () -> MysqlAccounts.applyAll(org.daemoxcp.web.security.PanelSecrets.mysqlRootPassword(),
            org.daemoxcp.web.Main.dbManager.getMysqlSslConfigDb().optInt("requireClient", 0) == 1);
    static Supplier<Instant> clock = Instant::now;

    private static ScheduledExecutorService scheduler;

    public static synchronized void start() {
        if (scheduler != null) return;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "mysql-account-renewal");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                look();
            } catch (Throwable e) {
                // Throwable: what leaves a periodic task stops all its later runs (PeriodicTasksTest).
                LOGGER.log(Level.WARNING, "[MysqlAccountRenewal] the certificates not looked at: " + e.getClass().getSimpleName(), e);
            }
        }, FIRST.toSeconds(), EVERY.toSeconds(), TimeUnit.SECONDS);
    }

    /** The accounts whose certificate ends within RENEW_BEFORE, or cannot be read: made again when looked at. */
    static List<String> due() {
        List<String> due = new ArrayList<>();
        Instant from = clock.get().plus(MysqlAccountCert.RENEW_BEFORE);
        for (String user : MysqlAccountCert.stored()) {
            X509Certificate c = MysqlAccountCert.certificate(MysqlAccountCert.client(user));
            if (c == null || c.getNotAfter().toInstant().isBefore(from)) due.add(user);
        }
        return due;
    }

    /** One look: true when the accounts were gone through. */
    static boolean look() {
        List<String> due = due();
        if (due.isEmpty()) return false;
        if (busy.getAsBoolean() || !mysqlRuns.getAsBoolean()) {
            LOGGER.info("[MysqlAccountRenewal] " + due.size() + " certificates to renew, not now (a package job, a restart ahead, or MySQL is stopped): at the next look");
            return false;
        }
        if (!usersKnown.getAsBoolean()) learn.run();
        if (!startLooked.getAsBoolean()) {
            LOGGER.warning("[MysqlAccountRenewal] " + due.size() + " certificates to renew, and not renewed: which accounts the connectors log in with could not be read. Tried again at the next look");
            return false;
        }
        int left = renew.getAsInt();
        List<String> still = due();
        if (left < 0 || !still.isEmpty())
            LOGGER.warning("[MysqlAccountRenewal] " + due.size() + " certificates to renew, " + still.size() + " still to renew (see the lines above): tried again at the next look");
        else LOGGER.info("[MysqlAccountRenewal] DONE: " + due.size() + " certificates of MySQL's accounts renewed: " + String.join(", ", due));
        return true;
    }
}
