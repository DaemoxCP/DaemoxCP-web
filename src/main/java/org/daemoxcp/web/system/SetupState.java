package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * How far an installation from the terminal menu is (28/12/2026): its parts one after the other, each waiting, at work,
 * done or failed with the reason. The job writes it, the menu reads it: whoever opens the menu again after a connection
 * that dropped finds the installation where it is.
 *
 * <p>The job is at work while it holds the lock on {@link #lock}: the system takes it away with the process, however it
 * ends. An installation that is neither over nor at work was cut, and is said so.
 */
public final class SetupState {

    private static final Logger LOGGER = Logger.getLogger(SetupState.class.getName());

    private SetupState() {}

    public enum State { WAITING, RUNNING, DONE, FAILED }

    /** A part: since when it is at work (or was), and, when it failed, what happened and what to do. */
    public record Part(String id, State state, long since, String why, String fix) {
        public Part { why = why == null ? "" : why; fix = fix == null ? "" : fix; }
        static Part waiting(String id) { return new Part(id, State.WAITING, 0, "", ""); }
    }

    /** The parts in their order, and when the installation began. */
    public record Run(long started, List<Part> parts) {
        public Run { parts = List.copyOf(parts); }
        public boolean done() { return parts.stream().allMatch(p -> p.state() == State.DONE); }
        public Part failed() { return parts.stream().filter(p -> p.state() == State.FAILED).findFirst().orElse(null); }
        /** What is still to do, the part that failed first. */
        public List<String> left() { return parts.stream().filter(p -> p.state() != State.DONE).map(Part::id).toList(); }

        Run with(Part now) {
            return new Run(started, parts.stream().map(p -> p.id().equals(now.id()) ? now : p).toList());
        }
    }

    /** The files; the tests put them elsewhere. */
    static Path file = Path.of(RcService.DATA_DIR, "install.json");
    static Path lock = Path.of(RcService.DATA_DIR, "install.lock");

    /** The lock of the job, in the job's own process: the file is opened there once, and never by anything else. */
    private static FileChannel held;

    /**
     * In the job: the lock taken, or false when another installation is at work. Tried for two seconds: a menu that looks
     * whether one is at work holds it for an instant.
     */
    public static synchronized boolean take() throws IOException {
        for (int i = 0; i < 20; i++) {
            if (taken()) return true;
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private static boolean taken() throws IOException {
        if (held != null) return false;
        FileChannel c = open();
        FileLock l = null;
        try {
            l = c.tryLock();
        } catch (OverlappingFileLockException e) {
            // of this same process
        }
        if (l == null) {
            c.close();
            return false;
        }
        held = c;
        return true;
    }

    /** The lock given back before the process ends: for the tests. */
    static synchronized void letGo() throws IOException {
        if (held != null) held.close();
        held = null;
    }

    /** Is an installation at work, in this process or in another? */
    public static synchronized boolean running() {
        if (held != null) return true;
        if (!Files.exists(lock)) return false;
        try (FileChannel c = open(); FileLock l = c.tryLock()) {
            return l == null;
        } catch (IOException | OverlappingFileLockException e) {
            LOGGER.log(Level.WARNING, "Whether an installation is at work is not known", e);
            return false;
        }
    }

    private static FileChannel open() throws IOException {
        return FileChannel.open(lock, java.util.Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    }

    /** Has the installation written by {@link #begin} been taken up: at work, or over already? */
    public static boolean takenUp() {
        try {
            return running() || !new JSONObject(Files.readString(file)).getJSONArray("parts").toList().stream()
                    .allMatch(p -> p instanceof java.util.Map<?, ?> m && "waiting".equals(m.get("state")));
        } catch (IOException | JSONException e) {
            return false;
        }
    }

    /** The last installation, or null when there was none. One that was cut has its part at work as failed. */
    public static Run read() {
        boolean atWork = running();
        String text;
        try {
            text = Files.readString(file);
        } catch (IOException e) {
            return null;
        }
        try {
            JSONObject o = new JSONObject(text);
            JSONArray a = o.getJSONArray("parts");
            List<Part> parts = new ArrayList<>();
            boolean cut = !atWork;
            for (int i = 0; i < a.length(); i++) {
                JSONObject p = a.getJSONObject(i);
                State s = State.valueOf(p.getString("state").toUpperCase(Locale.ROOT));
                // It ended by itself with a reason, or it was all done: not cut.
                if (s == State.FAILED) cut = false;
                parts.add(new Part(p.getString("id"), s, p.optLong("since"), p.optString("why"), p.optString("fix")));
            }
            Run r = new Run(o.optLong("started"), parts);
            if (!cut || r.done() || parts.isEmpty()) return r;
            // At work when it was cut, or the first one it had not begun yet.
            Part at = parts.stream().filter(p -> p.state() == State.RUNNING).findFirst()
                    .or(() -> parts.stream().filter(p -> p.state() == State.WAITING).findFirst()).orElseThrow();
            return r.with(new Part(at.id(), State.FAILED, at.since(), I18n.tr("console.setup.cut"), I18n.tr("console.setup.cut.fix")));
        } catch (JSONException | IllegalArgumentException e) {
            LOGGER.log(Level.WARNING, file + " cannot be read: the last installation is not known", e);
            return null;
        }
    }

    /** A new installation, all of it to do. By the menu, before it starts the job. */
    public static Run begin(List<String> ids) throws IOException {
        Run r = new Run(Instant.now().getEpochSecond(), ids.stream().map(Part::waiting).toList());
        write(r);
        return r;
    }

    /** The part as it is now, written at once. */
    static Run now(Run r, String id, State state, String why, String fix) throws IOException {
        Part was = r.parts().stream().filter(p -> p.id().equals(id)).findFirst().orElseThrow();
        Run next = r.with(new Part(id, state, state == State.RUNNING ? Instant.now().getEpochSecond() : was.since(), why, fix));
        write(next);
        return next;
    }

    private static void write(Run r) throws IOException {
        JSONArray a = new JSONArray();
        for (Part p : r.parts())
            a.put(new JSONObject().put("id", p.id()).put("state", p.state().name().toLowerCase(Locale.ROOT)).put("since", p.since())
                    .put("why", p.why()).put("fix", p.fix()));
        Files.createDirectories(file.getParent());
        AtomicReplace.text(file, new JSONObject().put("started", r.started()).put("parts", a).toString(1) + "\n", "rw-------");
    }

    /**
     * The parts done one after the other, each written as it goes; the first that fails stops the rest. {@code work} does
     * one and gives null, or why not and what to do.
     */
    public static boolean go(Run r, java.util.function.Function<String, String[]> work) throws IOException {
        for (String id : r.left()) {
            r = now(r, id, State.RUNNING, "", "");
            String[] not;
            try {
                not = work.apply(id);
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "The installation of " + id + " stopped", e);
                not = new String[]{String.valueOf(e), ""};
            }
            r = now(r, id, not == null ? State.DONE : State.FAILED, not == null ? "" : not[0], not == null ? "" : not[1]);
            if (not != null) return false;
        }
        return true;
    }
}
