package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;

import java.util.concurrent.atomic.AtomicReference;

/**
 * One operation that changes Kafka at a time (26/11/2026), as PackageQueue does for the packages.
 *
 * <p>Before, nothing kept them apart. A full reset (it stops Kafka, wipes its data and formats it again) ran in its own
 * thread while a connector was being created in another, or a connector was deleted with its topics while the broker
 * was being restarted for a new heap. Each assumed Kafka was as it had left it.
 *
 * <p>The turn is taken in the request, before any check or change, and released when the operation ends, whatever
 * happens; a job in its own thread receives the turn and releases it itself (start). Whoever finds it taken does not
 * start, and is told which operation holds it and since when. Reading (lists, states, the page) never needs the turn.
 * The wait for a snapshot is not an operation: the creation releases the turn once Connect has the connector.
 */
public final class KafkaOperation {

    /** {@code until}: when a turn kept for a job of the work part's lapses (0: it never does). */
    private record Turn(String id, String description, long start, long until) {
        boolean lapsed(long now) { return until > 0 && now > until; }
    }

    private static final AtomicReference<Turn> CURRENT = new AtomicReference<>();

    private KafkaOperation() {}

    /** Takes the turn for operation {@code id}: null if taken, otherwise the reason it cannot start, as it is shown. */
    public static String take(String id, String description) {
        // In the work part the turn is the root part's, one for both (WorkOps "kafka_turn"): taken for the request in
        // flight, and released by the root part when that request ends (ROOT-REDUCTION.md stage 4).
        if (org.daemoxcp.web.util.Shell.inWorkPart()) {
            try {
                org.json.JSONObject a = WorkOps.call("kafka_turn", new org.json.JSONObject().put("label", description));
                return a.has("busy") ? a.getString("busy") : null;
            } catch (java.io.IOException e) {
                return I18n.tr("server.kafka.unavailable");
            }
        }
        Turn fresh = new Turn(id, description, System.currentTimeMillis(), 0);
        while (!CURRENT.compareAndSet(null, fresh)) {
            Turn held = CURRENT.get();
            if (held == null) continue;   // released between the two steps: try again
            // A job of the work part's that never gave its turn back (stopped, or the work part restarted): free again.
            if (held.lapsed(System.currentTimeMillis())) {
                if (CURRENT.compareAndSet(held, null))
                    java.util.logging.Logger.getLogger(KafkaOperation.class.getName()).warning(
                            "[KafkaOperation] the turn kept for a job of the work part lapsed without being given back: free again");
                continue;
            }
            return I18n.tr("server.kafka.turn.busy", java.util.Map.of("who", described(held)));
        }
        return null;
    }

    /**
     * The turn {@code id} kept until {@code until} at most (a job of the work part's outlives its request: WorkOps
     * "kafka_turn_keep"); then it lapses, and the next operation takes it.
     */
    static void keepUntil(String id, long until) {
        Turn t = CURRENT.get();
        if (t != null && t.id().equals(id)) CURRENT.compareAndSet(t, new Turn(t.id(), t.description(), t.start(), until));
    }

    /** Releases the turn, only if it belongs to {@code id}: an operation cannot free another one's turn. */
    public static void release(String id) {
        // In the work part the turn is root's: given back early (a creation once Connect has the connector, a job at its
        // end); root also gives it back when the request ends, unless a job keeps it.
        if (org.daemoxcp.web.util.Shell.inWorkPart()) {
            try {
                WorkOps.call("kafka_turn_release", null);
            } catch (java.io.IOException e) {
                java.util.logging.Logger.getLogger(KafkaOperation.class.getName()).fine("[KafkaOperation] " + e.getMessage());
            }
            return;
        }
        Turn t = CURRENT.get();
        if (t != null && t.id().equals(id)) CURRENT.compareAndSet(t, null);
    }

    /** Who holds the turn ("a full reset of Kafka, running for 3 minutes"), or null when it is free. */
    public static String holder() {
        Turn t = CURRENT.get();
        return t == null || t.lapsed(System.currentTimeMillis()) ? null : described(t);
    }

    /** A turn as it is shown: what holds it and since when. */
    private static String described(Turn t) {
        long min = (System.currentTimeMillis() - t.start()) / 60000;
        return I18n.forReader(t.description()) + ", " + (min < 1 ? I18n.tr("server.turn.justStarted")
                : min == 1 ? I18n.tr("server.turn.running.one")
                : I18n.tr("server.turn.running.other", java.util.Map.of("n", String.valueOf(min))));
    }

    /**
     * Starts in a thread the operation that has ALREADY taken the turn {@code id}, in the language of whoever asked,
     * and releases the turn when it ends, even with an error. If the thread does not start, the turn is released at once.
     */
    public static void start(String id, String name, Runnable job) {
        Runnable releasing = () -> {
            try {
                job.run();
            } finally {
                release(id);
            }
        };
        // In the work part the job outlives its request: root keeps the turn for it (kafka_turn_keep) until the job gives
        // it back at its end, and the job's thread carries the request's token for its root operations, the release too.
        Runnable work = releasing;
        if (org.daemoxcp.web.util.Shell.inWorkPart()) {
            try {
                WorkOps.call("kafka_turn_keep", null);
            } catch (java.io.IOException e) {
                throw new IllegalStateException("the Kafka turn not kept for the job: " + e.getMessage(), e);
            }
            work = WorkOps.withToken(releasing);
        }
        try {
            new Thread(I18n.withCurrent(work), name).start();
        } catch (RuntimeException | Error e) {
            release(id);
            throw e;
        }
    }

    /**
     * For a job some other mechanism starts (PackageQueue.start): the same job that releases the Kafka turn at its end
     * as well.
     */
    public static Runnable releasing(String id, Runnable job) {
        return () -> {
            try {
                job.run();
            } finally {
                release(id);
            }
        };
    }
}
