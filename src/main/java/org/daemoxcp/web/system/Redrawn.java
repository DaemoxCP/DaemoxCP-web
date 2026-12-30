package org.daemoxcp.web.system;

import org.daemoxcp.web.util.ThreeWay;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Logger;

/**
 * A file the panel draws whole from what there is (the sites, Cloudflare's addresses, the services that are on) and draws again
 * when that changes. Until 29/12/2026 it wrote it over whatever an administrator had changed in it. Now the panel keeps the text
 * it drew last: a file that is no longer that one is somebody's (HandEdits), and it only gets what the panel itself adds or takes
 * away since, a new site's line for example, each line where it has a place (ThreeWay).
 */
final class Redrawn {

    private static final Logger LOGGER = Logger.getLogger(Redrawn.class.getName());

    /** The last version that drew these again at every start, the same as today, and kept no text. */
    static final String BEFORE = "1.0.6";

    private Redrawn() {}

    /** Puts a text in its place, or takes the file away (null); false when what reads it refused it, and it is as it was. */
    @FunctionalInterface
    interface Put { boolean to(String text) throws Exception; }

    /**
     * What there is, what the panel would draw (null: nothing), and how it is put there. {@code path} is null for one in a jail.
     * {@code older} is what the versions up to {@link #BEFORE} drew, where that is another text (null: the same).
     */
    record File(String id, String where, Path path, HandEdits.Text now, HandEdits.Text wanted, Put put, HandEdits.Text older) {
        File(String id, String where, Path path, HandEdits.Text now, HandEdits.Text wanted, Put put) { this(id, where, path, now, wanted, put, null); }
        File(String id, Path path, HandEdits.Text wanted, Put put) { this(id, path.toString(), path, () -> HandEdits.text(path), wanted, put); }
        File older(HandEdits.Text text) { return new File(id, where, path, now, wanted, put, text); }
    }

    /** The way of a file nothing needs to check first: whole, root's, readable by all. */
    static Put plain(Path path) {
        return text -> {
            if (text == null) return Files.deleteIfExists(path);
            if (!Files.isDirectory(path.getParent())) Files.createDirectories(path.getParent());
            AtomicReplace.textKeepingRights(path, text, "rw-r--r--");
            return true;
        };
    }

    /** For the page and for the start: whose it is, and the panel's drawing of all of it. */
    static HandEdits.Place place(File f) {
        Runnable draw = () -> {
            try {
                String want = f.wanted.get(), now = f.now.get();
                if (want == null ? now == null : now != null && same(want, now) || f.put.to(want)) keep(f.id, want);
                else if (want == null && f.put.to(null)) keep(f.id, null);
            } catch (Exception e) {
                LOGGER.log(org.daemoxcp.web.util.LinkTarget.level(e), "[Redrawn] " + f.where + " not written: " + e.getMessage());
            }
        };
        HandEdits.Place p = f.path != null ? HandEdits.Place.part(f.id, f.path, f.now, f.wanted, draw) : HandEdits.Place.elsewhere(f.id, f.where, f.now, f.wanted, draw);
        return p.mine(text -> {
            try {
                return !byHand(f, text);
            } catch (Exception e) {
                throw new IllegalStateException(e.getMessage());
            }
        });
    }

    /** The file as the panel wants it now, unless somebody changed it: then only the panel's own news. True when it was written. */
    static boolean tend(File f) {
        boolean added = false;
        try {
            added = news(f);
        } catch (Exception e) {
            LOGGER.info("[Redrawn] " + f.where + " could not be compared, and is left as it is: " + e.getMessage());
        }
        return HandEdits.tend(place(f)) || added;
    }

    private static boolean news(File f) throws Exception {
        String now = f.now.get();
        if (!byHand(f, now)) return false;
        String want = f.wanted.get(), drawn = drawn(f.id);
        if (now == null || drawn == null || same(drawn, or(want))) {
            if (drawn == null) keep(f.id, want);   // a panel that kept nothing: what changes from today on
            return false;
        }
        ThreeWay.Merged m = ThreeWay.merge(drawn, or(want), now);
        if (link(f)) {
            LOGGER.info("[Redrawn] " + f.where + " is a link somebody put there: the panel writes nothing in it, and something of its own changed");
            keep(f.id, want);
            return false;
        }
        if (m.text() == null) LOGGER.info("[Redrawn] " + f.where + " was changed by hand, and there is no place in it for: " + String.join(" | ", m.stuck()));
        else if (!same(m.text(), now) && !f.put.to(m.text().isBlank() ? null : m.text())) return false;
        keep(f.id, want);
        return m.text() != null && !same(m.text(), now);
    }

    /** What the file will say when whoever keeps it in a folder of its own makes that folder anew: with what was changed by hand. */
    static String next(File f) throws Exception {
        String now = f.now.get(), want = f.wanted.get(), drawn = drawn(f.id);
        if (now == null || want == null || !byHand(f, now)) return want;
        ThreeWay.Merged m = drawn == null ? new ThreeWay.Merged(now, List.of()) : ThreeWay.merge(drawn, want, now);
        return m.text() == null ? now : m.text();
    }

    /** The file is now what {@link #next} said. */
    static void made(File f) throws Exception { keep(f.id, f.wanted.get()); }

    private static boolean link(File f) { return f.path != null && org.daemoxcp.web.util.LinkTarget.link(f.path) != null; }

    static boolean byHand(File f, String text) throws Exception {
        if (link(f)) return true;
        String drawn = drawn(f.id);
        if (drawn == null) {
            if (text == null || !HandEdits.reaches(HandEdits.previous.get(), BEFORE)) return false;
            return another(text, f.wanted.get()) && (f.older == null || another(text, f.older.get()));
        }
        return text == null ? !drawn.isEmpty() : !same(drawn, text);
    }

    private static boolean another(String text, String drawn) throws Exception { return !HandEdits.said(text).equals(HandEdits.said(drawn)) || HandEdits.commented(text, drawn); }

    /** The same lines, but for the spaces at their ends. */
    static boolean same(String a, String b) { return HandEdits.lines(a).equals(HandEdits.lines(b)); }

    private static String or(String text) { return text == null ? "" : text; }

    /** The copy of the last text drawn: beside the notes of HandEdits, which a boot environment takes back together with the files. */
    private static Path copy(String id) { return HandEdits.folder().resolve("drawn").resolve(id.replace(':', '@')); }

    /** The last text the panel drew: "" when it wanted none, null when it never kept one. */
    static String drawn(String id) throws IOException { return HandEdits.text(copy(id)); }

    static void keep(String id, String text) throws IOException {
        if (or(text).equals(drawn(id))) return;
        Path at = copy(id);
        Files.createDirectories(at.getParent());
        Files.setPosixFilePermissions(at.getParent(), java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        AtomicReplace.text(at, or(text), "rw-------");
    }

    /** What the file was about is gone: a file of that name later is a new one. */
    static void forget(String id) {
        try {
            Files.deleteIfExists(copy(id));
        } catch (IOException e) {
            LOGGER.info("[Redrawn] " + copy(id) + " not taken away: " + e.getMessage());
        }
    }
}
