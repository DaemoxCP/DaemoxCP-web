package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Owner and rights given by root to a folder another user writes in (a site's public_html, the work part's folders,
 * MySQL's data), never through a link and never to a file with another name somewhere.
 *
 * <p>28/11/2026 (security review, group B): chown -R and chmod -R act on every hard link, and a site's user had
 * hard-linked a file of root's into public_html; they became find(1) with {@code -links 1} and {@code chown -h}.
 * 01/12/2026 (security review, F1, F3, F4, F33): find hands chown and chmod full paths, which the kernel resolves again
 * at chown's turn: the site's user swapped a folder of the path for a link to /etc in between, and root's chown landed
 * there. Now nothing is resolved by path below the anchor: every entry is opened by its name inside the folder already
 * open, without following it, and checked and changed through that very descriptor ({@link NativeFiles}). A link is
 * the link itself, a swapped folder is simply another entry, and a file with more than one name is left as it is and
 * listed.
 *
 * <p>The anchor is a folder only root can change (/home/panel, /var/db): it is made real once (a link of the system's
 * own on the way, such as /home to /usr/home, is fine there) and every folder on its path must be root's and closed to
 * the others, or nothing is done. Below it, the names are walked one at a time and a link among them is refused.
 */
public final class SafeTree {

    private SafeTree() {}

    /** Deeper than this a folder is left as it is and said: the walk keeps one descriptor open per level. */
    static final int MAX_DEPTH = 200;
    /**
     * The entries of one folder looked at: all their names are in memory at once, 200 megabytes at the longest. Many hard
     * links of one file cost their user no disk.
     */
    static final int MAX_NAMES = 500_000;

    /**
     * What a walk did: folders and files seen, entries changed, how many of them could be written by more than their
     * owner before, what changed (at most 200, "path: before -> after"), files with another name (at most 200, and how many
     * there are), entries of another user than the one {@link #close} was told, errors (path: reason).
     */
    public record Result(int folders, int files, int changed, int writable, List<String> changes, List<String> otherNames, int otherNamesCount,
                         int notTheirs, List<String> errors) {
        public Result(int folders, int files, int changed, int writable, List<String> changes, List<String> otherNames, List<String> errors) {
            this(folders, files, changed, writable, changes, otherNames, otherNames.size(), 0, errors);
        }

        public boolean ok() { return errors.isEmpty(); }

        /** The files with another name in one line: the first ones, and how many more. */
        public String otherNamesText() {
            return String.join(", ", otherNames) + (otherNamesCount > otherNames.size() ? " and " + (otherNamesCount - otherNames.size()) + " more" : "");
        }

        /** The errors in one line, at most a few, for a message. */
        public String errorText() {
            if (errors.isEmpty()) return "";
            List<String> some = errors.subList(0, Math.min(5, errors.size()));
            return String.join("; ", some) + (errors.size() > some.size() ? "; " + (errors.size() - some.size()) + " more" : "");
        }
    }

    // ===================== what callers ask =====================

    /**
     * Owner ("user:group", "user" or null) and mode (symbolic as chmod takes it, octal, or null) given to the folder
     * {@code anchor/names...} and to everything inside it: folders, files with one name, and links (the owner only, of
     * the link itself). Other kinds of entries (FIFOs, sockets, devices) are left as they are.
     */
    public static Result tree(Path anchor, List<String> names, String owner, String mode) {
        return run(anchor, names, Ids.of(owner), Mode.of(mode), true);
    }

    /** {@link #tree(Path, List, String, String)} with the folder's parent as anchor. */
    public static Result tree(Path folder, String owner, String mode) {
        return tree(folder.getParent(), List.of(folder.getFileName().toString()), owner, mode);
    }

    /**
     * Rights only taken away: in the folder and in everything inside it each entry keeps, of its own mode, the bits of
     * {@code most} (octal) and no other. What is already closer stays closer, the owners stay (SitePermissionCheck).
     */
    public static Result close(Path anchor, List<String> names, int most) {
        return run(anchor, names, Ids.of(null), Mode.atMost(most), true);
    }

    /**
     * The same for the folder a site's programs and its web server read: nobody loses what it reads through "others".
     * An entry of {@code uid} in another group than {@code group} (the web server's) goes to that group, with what others
     * could read of it. One that is another user's (root's, a person's) loses only what others and its group could write and
     * the set-id bits: the site reads it as one of the others, and whose it is is not for this to change. They are counted
     * ({@code notTheirs}).
     */
    public static Result close(Path anchor, List<String> names, int most, int uid, int group) {
        if (uid <= 0 || group <= 0) throw new IllegalArgumentException("not a site's user and the web server's group: " + uid + ":" + group);
        return run(anchor, names, new Ids(-1, -1), Mode.readBy(most, uid, group), true);
    }

    /** Owner and mode given to the one entry {@code anchor/names...} (not what is inside it), never through a link. */
    public static Result entry(Path anchor, List<String> names, String owner, String mode) {
        return run(anchor, names, Ids.of(owner), Mode.of(mode), false);
    }

    /** The folder {@code anchor/names...} made (0700) if it is not there; an error if something else has that name. */
    public static Result folder(Path anchor, List<String> names) {
        return make(anchor, names, true);
    }

    /** The empty file {@code anchor/names...} made (0600) if it is not there; an error if it is not a file. */
    public static Result file(Path anchor, List<String> names) {
        return make(anchor, names, false);
    }

    // ===================== the walk =====================

    private static final class Count {
        int folders, files, changed, writable, otherNamesCount, notTheirs;
        final List<String> changes = new ArrayList<>(), otherNames = new ArrayList<>(), errors = new ArrayList<>();
        Result result() {
            return new Result(folders, files, changed, writable, List.copyOf(changes), List.copyOf(otherNames), otherNamesCount, notTheirs, List.copyOf(errors));
        }
        void error(String path, String why) { if (errors.size() < 200) errors.add(cut(path) + ": " + why); }
        void otherName(String path) { otherNamesCount++; if (otherNames.size() < 200) otherNames.add(cut(path)); }
        /** A path of 200 folders of 255 bytes is fifty thousand characters, two hundred times over. */
        static String cut(String path) { return path.length() <= 600 ? path : path.substring(0, 400) + "..." + path.substring(path.length() - 190); }
    }

    private static Result run(Path anchor, List<String> names, Ids ids, Mode mode, boolean inside) {
        Count n = new Count();
        if (names.isEmpty()) throw new IllegalArgumentException("no name below the anchor");
        String shown = anchor + "/" + String.join("/", names);
        try (NativeFiles.Fd parent = parentOf(anchor, names, n)) {
            if (parent == null) return n.result();
            byte[] last = bytes(names.get(names.size() - 1));
            try (NativeFiles.Fd entry = parent.entry(last)) {
                if (entry == null) { n.error(shown, "not there"); return n.result(); }
                NativeFiles.Stat st = entry.stat();
                if (inside && !st.folder()) { n.error(shown, "not a folder"); return n.result(); }
                change(entry, st, ids, mode, n, shown);
                if (inside) {
                    n.folders++;
                    try (NativeFiles.Fd open = entry.openFolder()) {
                        walk(open, shown, st.dev(), 1, ids, mode, n);
                    }
                } else if (st.file()) {
                    n.files++;
                } else if (st.folder()) {
                    n.folders++;
                }
            }
        } catch (NativeFiles.Failure f) {
            n.error(shown, f.getMessage());
        }
        return n.result();
    }

    /** Every entry of an open folder, by name inside it, never through a link; folders entered through the descriptor. */
    private static void walk(NativeFiles.Fd dir, String path, long dev, int depth, Ids ids, Mode mode, Count n) {
        List<byte[]> names;
        try {
            names = dir.names(MAX_NAMES);
        } catch (NativeFiles.Failure f) {
            n.error(path, f.getMessage());
            return;
        }
        if (names.size() == MAX_NAMES) n.error(path, "more than " + MAX_NAMES + " entries, the rest left as it is");
        for (byte[] name : names) {
            String shown = path + "/" + NativeFiles.show(name);
            try (NativeFiles.Fd entry = dir.entry(name)) {
                if (entry == null) continue; // gone in between: nothing to give
                NativeFiles.Stat st = entry.stat();
                if (st.folder()) {
                    n.folders++;
                    // Another filesystem mounted inside (find -x): not this tree's.
                    if (st.dev() != dev) { n.error(shown, "another filesystem, left as it is"); continue; }
                    if (depth >= MAX_DEPTH) { n.error(shown, "more than " + MAX_DEPTH + " folders deep, left as it is"); continue; }
                    change(entry, st, ids, mode, n, shown);
                    try (NativeFiles.Fd open = entry.openFolder()) {
                        walk(open, shown, dev, depth + 1, ids, mode, n);
                    }
                } else if (st.file()) {
                    n.files++;
                    // A file with more than one name is another file somewhere too: never given away from here.
                    if (st.links() != 1) { n.otherName(shown); continue; }
                    change(entry, st, ids, mode, n, shown);
                } else if (st.link()) {
                    // The link itself, as chown -h: its owner says, to nginx (disable_symlinks if_not_owner), whose it is.
                    if (ids.uid >= 0 || ids.gid >= 0) change(entry, st, ids, Mode.NONE, n, shown);
                }
                // FIFOs, sockets, devices: left as they are.
            } catch (NativeFiles.Failure f) {
                n.error(shown, f.getMessage());
            }
        }
    }

    /** Owner and mode on the descriptor itself, only when they differ. */
    private static void change(NativeFiles.Fd entry, NativeFiles.Stat st, Ids ids, Mode mode, Count n, String shown)
            throws NativeFiles.Failure {
        int uid = ids.uid >= 0 && ids.uid != st.uid() ? ids.uid : -1;
        int gid = ids.gid >= 0 && ids.gid != st.gid() ? ids.gid : -1;
        int now = mode != Mode.NONE && !st.link() ? mode.apply(st.permissions(), st.folder()) : st.permissions();
        if (mode.uid > 0 && !st.link()) {
            if (st.uid() != mode.uid) {
                n.notTheirs++;
                now = st.permissions() & 0755;
            } else if (st.gid() != mode.group && (st.permissions() & 05) != 0) {
                gid = mode.group;
                // What the group it leaves could do is gone with it, and the web server gets what everybody had.
                now = st.permissions() & mode.most & 0700 | (st.permissions() & 05) << 3 & mode.most;
            }
        }
        if (uid >= 0 || gid >= 0) entry.chown(uid, gid);
        if (now != st.permissions()) entry.chmod(now);
        if (uid >= 0 || gid >= 0 || now != st.permissions()) {
            n.changed++;
            if ((st.permissions() & ~now & 0022) != 0) n.writable++;
            if (n.changes.size() < 200)
                n.changes.add(shown + ": " + st.uid() + ":" + st.gid() + " " + Integer.toOctalString(st.permissions()) + " -> "
                        + (uid >= 0 ? uid : st.uid()) + ":" + (gid >= 0 ? gid : st.gid()) + " " + Integer.toOctalString(now));
        }
    }

    /**
     * A folder that only root writes (a site's ssl/): the folder itself and each file in it (not below) given owner
     * and the mode {@code fileMode} says for its name, every link in it removed. By name inside the folder already open,
     * never through a link: a jail's root could swap the folder for a link to a host folder (security review
     * 01/12/2026, F22). Nothing done if the folder is not there.
     */
    public static Result flat(Path anchor, List<String> names, String owner, String folderMode,
                              java.util.function.Function<String, String> fileMode) {
        Count n = new Count();
        Ids ids = Ids.of(owner);
        Mode dirMode = Mode.of(folderMode);
        String shown = anchor + "/" + String.join("/", names);
        try (NativeFiles.Fd parent = parentOf(anchor, names, n)) {
            if (parent == null) return n.result();
            try (NativeFiles.Fd folder = parent.entry(bytes(names.get(names.size() - 1)))) {
                if (folder == null) return n.result();
                NativeFiles.Stat st = folder.stat();
                if (!st.folder()) { n.error(shown, "not a folder (" + kind(st) + ")"); return n.result(); }
                n.folders++;
                change(folder, st, ids, dirMode, n, shown);
                try (NativeFiles.Fd open = folder.openFolder()) {
                    for (byte[] name : open.names()) {
                        String one = shown + "/" + NativeFiles.show(name);
                        try (NativeFiles.Fd entry = open.entry(name)) {
                            if (entry == null) continue;
                            NativeFiles.Stat e = entry.stat();
                            if (e.link()) {
                                open.remove(name);
                                n.changed++;
                                n.changes.add(one + ": link removed");
                            } else if (e.file()) {
                                n.files++;
                                if (e.links() != 1) { n.otherName(one); continue; }
                                change(entry, e, ids, Mode.of(fileMode.apply(NativeFiles.show(name))), n, one);
                            }
                        } catch (NativeFiles.Failure f) {
                            n.error(one, f.getMessage());
                        }
                    }
                }
            }
        } catch (NativeFiles.Failure f) {
            n.error(shown, f.getMessage());
        }
        return n.result();
    }

    /**
     * A folder only root writes (a site's own folder, its logs/ and ssl/): every link in it (but those {@code kept}
     * names with exactly their text), FIFO, socket or device removed, by name inside the folder already open; folders
     * and files are left as they are; with {@code only}, only the entries of those names are looked at (the site's own
     * folder: its folders' names, the rest is the administrator's). Until 01/12/2026 a site's whole folder was mounted read-write in its PHP's jail,
     * whose root may write anywhere in it: a link left in logs/ sent nginx's master and newsyslog, both root, onto a host
     * file (security review, F16, F46); one in ssl/ the certificate checks (F68). Nothing done if the folder is not there.
     */
    public static Result guard(Path anchor, List<String> names, java.util.Collection<String> only, java.util.Map<String, String> kept) {
        Count n = new Count();
        String shown = anchor + "/" + String.join("/", names);
        try (NativeFiles.Fd parent = parentOf(anchor, names, n)) {
            if (parent == null) return n.result();
            try (NativeFiles.Fd folder = parent.entry(bytes(names.get(names.size() - 1)))) {
                if (folder == null) return n.result();
                NativeFiles.Stat st = folder.stat();
                if (!st.folder()) { n.error(shown, "not a folder (" + kind(st) + ")"); return n.result(); }
                n.folders++;
                try (NativeFiles.Fd open = folder.openFolder()) {
                    for (byte[] name : open.names()) {
                        if (only != null && !only.contains(NativeFiles.show(name))) continue;
                        String one = shown + "/" + NativeFiles.show(name);
                        try (NativeFiles.Fd entry = open.entry(name)) {
                            if (entry == null) continue;
                            NativeFiles.Stat e = entry.stat();
                            if (e.folder()) { n.folders++; continue; }
                            if (e.file()) { n.files++; continue; }
                            if (e.link()) {
                                String want = kept.get(NativeFiles.show(name));
                                byte[] text = open.linkText(name);
                                if (want != null && text != null && java.util.Arrays.equals(text, bytes(want))) continue;
                            }
                            open.remove(name);
                            n.changed++;
                            n.changes.add(one + ": " + kind(e) + " removed");
                        } catch (NativeFiles.Failure f) {
                            n.error(one, f.getMessage());
                        }
                    }
                }
            }
        } catch (NativeFiles.Failure f) {
            n.error(shown, f.getMessage());
        }
        return n.result();
    }

    /**
     * The link {@code anchor/names...} with exactly the text {@code target}, made by name inside its folder already open:
     * a link with another text, a FIFO, a socket or a device in its place removed first; a file renamed to its name with
     * {@code aside} added and kept (an error if that name is taken); a folder in its place: an error, nothing changed.
     */
    public static Result link(Path anchor, List<String> names, String target, String aside) {
        Count n = new Count();
        String shown = anchor + "/" + String.join("/", names);
        byte[] want = bytes(target);
        try (NativeFiles.Fd parent = parentOf(anchor, names, n)) {
            if (parent == null) return n.result();
            byte[] last = bytes(names.get(names.size() - 1));
            try (NativeFiles.Fd entry = parent.entry(last)) {
                if (entry != null) {
                    NativeFiles.Stat st = entry.stat();
                    if (st.folder()) { n.error(shown, "a folder is there"); return n.result(); }
                    if (st.link() && java.util.Arrays.equals(parent.linkText(last), want)) return n.result();
                    if (st.file()) {
                        byte[] other = bytes(names.get(names.size() - 1) + aside);
                        if (!parent.rename(last, other)) { n.error(shown, "a file is there, and " + NativeFiles.show(other) + " is taken"); return n.result(); }
                        n.changes.add(shown + ": the file of before kept as " + NativeFiles.show(other));
                    } else {
                        parent.remove(last);
                        n.changes.add(shown + ": " + kind(st) + " removed");
                    }
                }
            }
            if (!parent.makeLink(last, want)) { n.error(shown, "something else took the name meanwhile"); return n.result(); }
            n.changed++;
            n.changes.add(shown + " -> " + target);
        } catch (NativeFiles.Failure f) {
            n.error(shown, f.getMessage());
        }
        return n.result();
    }

    private static Result make(Path anchor, List<String> names, boolean folder) {
        Count n = new Count();
        String shown = anchor + "/" + String.join("/", names);
        try (NativeFiles.Fd parent = parentOf(anchor, names, n)) {
            if (parent == null) return n.result();
            byte[] last = bytes(names.get(names.size() - 1));
            boolean made = folder ? parent.makeFolder(last, 0700) : parent.makeFile(last, 0600);
            if (made) n.changed++;
            try (NativeFiles.Fd entry = parent.entry(last)) {
                NativeFiles.Stat st = entry == null ? null : entry.stat();
                if (st == null || (folder ? !st.folder() : !st.file()))
                    n.error(shown, "there is something else with this name (" + (st == null ? "gone" : kind(st)) + ")");
            }
        } catch (NativeFiles.Failure f) {
            n.error(shown, f.getMessage());
        }
        return n.result();
    }

    /**
     * The folder holding the last name, open: the anchor made real and checked (root's and closed to others all the
     * way), then every name but the last opened inside the previous one as a folder, never through a link. Null (and
     * the error said) when one of them is missing, is not a folder or is a link.
     */
    private static NativeFiles.Fd parentOf(Path anchor, List<String> names, Count n) throws NativeFiles.Failure {
        for (String name : names)
            if (name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('/') >= 0 || name.indexOf('\0') >= 0)
                throw new IllegalArgumentException("not a name: " + name);
        Path real;
        try {
            real = anchor.toRealPath();
        } catch (IOException e) {
            n.error(anchor.toString(), "cannot be read: " + e.getMessage());
            return null;
        }
        NativeFiles.Fd at = trusted(real, n);
        if (at == null) return null;
        String shown = real.toString();
        for (int i = 0; i < names.size() - 1; i++) {
            shown += "/" + names.get(i);
            NativeFiles.Fd entry = at.entry(bytes(names.get(i)));
            try {
                NativeFiles.Stat st = entry == null ? null : entry.stat();
                if (st == null || !st.folder()) {
                    n.error(shown, st == null ? "not there" : "not a folder (" + kind(st) + ")");
                    at.close();
                    return null;
                }
                NativeFiles.Fd next = entry.openFolder();
                at.close();
                at = next;
            } finally {
                if (entry != null) entry.close();
            }
        }
        return at;
    }

    /** "/" down to {@code real}, each folder root's and not writable by others (a sticky folder such as /var/tmp is fine). */
    private static NativeFiles.Fd trusted(Path real, Count n) throws NativeFiles.Failure {
        NativeFiles.Fd at = NativeFiles.openTrusted(Path.of("/"));
        String shown = "";
        List<Path> parts = new ArrayList<>();
        real.forEach(parts::add);
        for (int i = -1; i < parts.size(); i++) {
            if (i >= 0) {
                shown += "/" + parts.get(i);
                NativeFiles.Fd entry = at.entry(bytes(parts.get(i).toString()));
                try {
                    NativeFiles.Stat st = entry == null ? null : entry.stat();
                    if (st == null || !st.folder()) {
                        n.error(shown, "not a folder");
                        at.close();
                        return null;
                    }
                    NativeFiles.Fd next = entry.openFolder();
                    at.close();
                    at = next;
                } finally {
                    if (entry != null) entry.close();
                }
            }
            NativeFiles.Stat self = at.stat();
            boolean othersWrite = (self.permissions() & 0022) != 0 && (self.permissions() & 01000) == 0;
            if (self.uid() != 0 || othersWrite) {
                n.error(shown.isEmpty() ? "/" : shown, "not root's alone: the anchor of a walk must be");
                at.close();
                return null;
            }
        }
        return at;
    }

    private static String kind(NativeFiles.Stat st) {
        return st.folder() ? "a folder" : st.file() ? "a file" : st.link() ? "a link" : "a special file";
    }

    private static byte[] bytes(String name) {
        return name.getBytes(StandardCharsets.UTF_8);
    }

    // ===================== owner and mode =====================

    /** uid and gid from "user:group" or "user"; -1 for what is left as it is. */
    record Ids(int uid, int gid) {
        static final Pattern OWNER = Pattern.compile("([a-z_][a-z0-9_-]{0,31})(?::([a-z_][a-z0-9_-]{0,31}))?");
        static Ids of(String owner) {
            if (owner == null) return new Ids(-1, -1);
            Matcher m = OWNER.matcher(owner);
            if (!m.matches()) throw new IllegalArgumentException("not an owner: " + owner);
            int uid = NativeFiles.uid(m.group(1));
            if (uid < 0) throw new IllegalArgumentException("no such user: " + m.group(1));
            int gid = -1;
            if (m.group(2) != null) {
                gid = NativeFiles.gid(m.group(2));
                if (gid < 0) throw new IllegalArgumentException("no such group: " + m.group(2));
            }
            return new Ids(uid, gid);
        }
    }

    /**
     * A mode as chmod takes it: octal ("750"), or symbolic clauses "[ugoa]*[-+=][rwxX]*" separated by commas. X is x
     * for a folder or for a file someone may already run. "=" also clears the set-user (u) and set-group (g) bits.
     */
    static final class Mode {
        static final Mode NONE = new Mode(null, -1, -1, 0, 0);
        private static final Pattern SYMBOLIC = Pattern.compile("[ugoa]*[-+=][rwxX]*(,[ugoa]*[-+=][rwxX]*)*");
        private final String clauses;
        private final int octal, most, uid, group;

        private Mode(String clauses, int octal, int most, int uid, int group) {
            this.clauses = clauses;
            this.octal = octal;
            this.most = most;
            this.uid = uid;
            this.group = group;
        }

        /** Of a mode, only these bits. */
        static Mode atMost(int bits) {
            if (bits < 0 || bits > 07777) throw new IllegalArgumentException("not a mode: " + bits);
            return new Mode(null, -1, bits, 0, 0);
        }

        /** The same, for entries of this user that this group reads (SafeTree.close). */
        static Mode readBy(int bits, int uid, int group) {
            Mode m = atMost(bits);
            return new Mode(null, -1, m.most, uid, group);
        }

        static Mode of(String mode) {
            if (mode == null) return NONE;
            if (mode.matches("[0-7]{3,4}")) return new Mode(null, Integer.parseInt(mode, 8), -1, 0, 0);
            if (!SYMBOLIC.matcher(mode).matches()) throw new IllegalArgumentException("not a mode: " + mode);
            return new Mode(mode, -1, -1, 0, 0);
        }

        int apply(int mode, boolean folder) {
            if (most >= 0) return mode & most;
            if (clauses == null) return octal;
            int m = mode;
            for (String clause : clauses.split(",")) {
                int op = 0;
                while ("ugoa".indexOf(clause.charAt(op)) >= 0) op++;
                String who = clause.substring(0, op);
                if (who.isEmpty() || who.contains("a")) who = "ugo";
                char how = clause.charAt(op);
                String what = clause.substring(op + 1);
                int bits = 0;
                boolean x = what.indexOf('x') >= 0 || (what.indexOf('X') >= 0 && (folder || (m & 0111) != 0));
                int perm = (what.indexOf('r') >= 0 ? 4 : 0) | (what.indexOf('w') >= 0 ? 2 : 0) | (x ? 1 : 0);
                int mask = 0, special = 0;
                if (who.indexOf('u') >= 0) { bits |= perm << 6; mask |= 07 << 6; special |= 04000; }
                if (who.indexOf('g') >= 0) { bits |= perm << 3; mask |= 07 << 3; special |= 02000; }
                if (who.indexOf('o') >= 0) { bits |= perm; mask |= 07; }
                switch (how) {
                    case '+' -> m |= bits;
                    case '-' -> m &= ~bits;
                    default -> m = (m & ~(mask | special)) | bits;
                }
            }
            return m & 07777;
        }
    }
}
