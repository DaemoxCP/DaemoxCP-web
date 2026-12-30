package org.daemoxcp.web.system;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The work of a start done in threads of their own, after the line that says the panel has started: the PHP jails' (the
 * sites still mounted whole moved to their three mounts, the jails' cron), the sites' MySQL users once the work part
 * answers, Kafka's and Debezium's. Counted, and the end of the last one said in one line, {@link #OVER}, which the
 * update program (daemoxcp-web-update) waits for before it reads a start's migrations and compares the state.
 *
 * <p>Found on the bench of before (VHOST-OVERHAUL.md stage 7, 12/12/2026): the sites' three mounts in the PHP jail came
 * 90 seconds after the start line, so after the upgrade had read the first start's migrations, compared the state and
 * said that the second start had nothing to do: they ran unseen, at the next start that lived long enough.
 */
public final class StartWork {

    private StartWork() {}

    /** The line that says the start's work is over, printed like the line of the start itself (the panel's log). */
    public static final String OVER = Product.NAME + ": the work at start is over";

    /** Done once, when everything else of the start is over and before the line that says so; null: nothing. */
    static volatile Runnable last;

    private static final AtomicInteger running = new AtomicInteger();
    private static final AtomicBoolean started = new AtomicBoolean(), said = new AtomicBoolean();

    /** A thread of the start's work, counted from now until it ends, however it ends; started, daemon. */
    public static Thread start(String name, Runnable work) {
        running.incrementAndGet();
        Thread t = new Thread(() -> {
            try {
                work.run();
            } finally {
                running.decrementAndGet();
                sayIfOver();
            }
        }, name);
        t.setDaemon(true);
        try {
            t.start();
        } catch (Throwable e) {
            // Not started, never ending: not counted.
            running.decrementAndGet();
            throw e;
        }
        return t;
    }

    /** Called once the line of the start is printed: from then on the end of the last thread is said, now if none runs. */
    public static void started() {
        started.set(true);
        sayIfOver();
    }

    private static void sayIfOver() {
        if (!started.get() || running.get() != 0 || !said.compareAndSet(false, true)) return;
        Runnable work = last;
        if (work == null) say();
        else Thread.ofPlatform().daemon().name("start-last").start(() -> {
            try {
                work.run();
            } finally {
                say();
            }
        });
    }

    private static void say() {
        System.out.println(OVER);
        System.out.flush();
    }

    /** Whether the line was said (the tests). */
    static boolean said() {
        return said.get();
    }

    /** Back to before any start (the tests only). */
    static void reset() {
        running.set(0);
        started.set(false);
        said.set(false);
        last = null;
    }
}
