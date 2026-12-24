package org.daemoxcp.web.system;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

/**
 * FreeBSD's own file calls relative to an open descriptor, through Java's foreign function interface: what root needs
 * to act inside a folder another user writes in without ever resolving a path again (security review 01/12/2026, F1,
 * F3, F4: a folder swapped for a link between find's listing and chown's turn redirected chown to any file).
 *
 * <p>Every entry is opened with {@code O_PATH | O_NOFOLLOW}: the descriptor is the entry itself, a link included, and
 * opening it never blocks (a FIFO is not opened for reading) nor touches a device. Its type and link count are read
 * from that descriptor ({@code fstat}), and owner and mode are changed on that same descriptor ({@code fchownat} and
 * {@code fchmodat} with {@code AT_EMPTY_PATH}): what is checked is what is changed. A folder is entered by turning the
 * same descriptor into a readable one ({@code O_EMPTY_PATH}), never by name. Measured on the VM 05/12/2026 (FreeBSD
 * 15.1 arm64): a link opened so is the link (chown changes the link, not its target), a FIFO opens at once.
 *
 * <p>The numbers are FreeBSD 15's {@code <sys/fcntl.h>}, {@code <sys/stat.h>} and {@code <sys/dirent.h>}, read on the
 * VM; the same on amd64 and arm64 (only i386 pads struct stat differently, and the panel does not run there).
 */
final class NativeFiles {

    private NativeFiles() {}

    static final int O_RDONLY = 0x0, O_WRONLY = 0x1, O_NONBLOCK = 0x4, O_NOFOLLOW = 0x100, O_CREAT = 0x200,
            O_EXCL = 0x800, O_DIRECTORY = 0x20000, O_CLOEXEC = 0x100000, O_PATH = 0x400000, O_EMPTY_PATH = 0x2000000;
    static final int AT_FDCWD = -100, AT_EMPTY_PATH = 0x4000, AT_SYMLINK_NOFOLLOW = 0x200;
    /** The system's "cannot be removed nor renamed" flag (chflags sunlnk), which only the host's root sets or clears. */
    static final int SF_NOUNLINK = 0x100000;
    static final int S_IFMT = 0170000, S_IFDIR = 0040000, S_IFREG = 0100000, S_IFLNK = 0120000;
    static final int ENOENT = 2, EEXIST = 17, EINVAL = 22;

    /**
     * struct stat: st_dev 0, st_ino 8, st_nlink 16, st_mode 24 (16 bits), st_uid 28, st_gid 32, st_flags 132 (32 bits);
     * 224 bytes in all (measured with offsetof on FreeBSD 15.1, arm64).
     */
    private static final long STAT_BYTES = 512;
    /** struct dirent: d_fileno 0, d_reclen 16 (16 bits), d_namlen 20 (16 bits), d_name 24. */
    private static final long DIRENT_RECLEN = 16, DIRENT_NAMLEN = 20, DIRENT_NAME = 24;

    private static final Linker LINKER = Linker.nativeLinker();
    private static final SymbolLookup LIBC = LINKER.defaultLookup();
    private static final StructLayout CALL_STATE = Linker.Option.captureStateLayout();
    private static final long ERRNO = CALL_STATE.byteOffset(MemoryLayout.PathElement.groupElement("errno"));
    private static final Linker.Option KEEP_ERRNO = Linker.Option.captureCallState("errno");

    private static final MethodHandle OPENAT = handle("openat",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT), KEEP_ERRNO, Linker.Option.firstVariadicArg(3));
    private static final MethodHandle FSTAT = handle("fstat", FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS), KEEP_ERRNO);
    private static final MethodHandle FCHOWNAT = handle("fchownat",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT), KEEP_ERRNO);
    private static final MethodHandle FCHMODAT = handle("fchmodat",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_SHORT, JAVA_INT), KEEP_ERRNO);
    private static final MethodHandle MKDIRAT = handle("mkdirat",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_SHORT), KEEP_ERRNO);
    private static final MethodHandle UNLINKAT = handle("unlinkat",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT), KEEP_ERRNO);
    private static final MethodHandle CHFLAGSAT = handle("chflagsat",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT), KEEP_ERRNO);
    private static final MethodHandle SYMLINKAT = handle("symlinkat",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS), KEEP_ERRNO);
    private static final MethodHandle READLINKAT = handle("readlinkat",
            FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG), KEEP_ERRNO);
    private static final MethodHandle RENAMEAT = handle("renameat",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS), KEEP_ERRNO);
    private static final MethodHandle GETDENTS = handle("getdents",
            FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG), KEEP_ERRNO);
    private static final MethodHandle CLOSE = handle("close", FunctionDescriptor.of(JAVA_INT, JAVA_INT));
    private static final MethodHandle READ = handle("read", FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG), KEEP_ERRNO);
    // getpwnam_r and getgrnam_r, never uid_from_user and gid_from_group: those (pwcache(3)) keep every answer for the
    // life of the process, a name not found too. Measured on the VM 06/12/2026: a site deleted and made again with the
    // same name got its user back with a new uid, the panel still held the old one, and the kept files went to the site
    // that had been given the old uid.
    private static final MethodHandle GETPWNAM_R = handle("getpwnam_r",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS));
    private static final MethodHandle GETGRNAM_R = handle("getgrnam_r",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS));
    /**
     * struct passwd is 80 bytes and struct group 32, the id 16 bytes in, after two pointers, in both (measured with
     * offsetof on FreeBSD 15.1, arm64; the same on amd64).
     */
    private static final long PASSWD_BYTES = 80, GROUP_BYTES = 32, ID_AT = 16;
    static final int ERANGE = 34;
    private static final MethodHandle STRERROR = handle("strerror", FunctionDescriptor.of(ADDRESS, JAVA_INT));

    private static MethodHandle handle(String name, FunctionDescriptor d, Linker.Option... options) {
        return LINKER.downcallHandle(LIBC.find(name).orElseThrow(() -> new IllegalStateException("libc has no " + name)), d, options);
    }

    /** A call that failed: the call, and errno with the system's own words. */
    static final class Failure extends Exception {
        final int errno;
        Failure(String call, int errno) {
            super(call + ": " + describe(errno));
            this.errno = errno;
        }
    }

    /** What fstat says of an entry. */
    record Stat(long dev, long ino, long links, int mode, int uid, int gid, int flags) {
        int type() { return mode & S_IFMT; }
        boolean pinned() { return (flags & SF_NOUNLINK) != 0; }
        boolean folder() { return type() == S_IFDIR; }
        boolean file() { return type() == S_IFREG; }
        boolean link() { return type() == S_IFLNK; }
        int permissions() { return mode & 07777; }
    }

    /**
     * An open descriptor: an entry opened with O_PATH (to look at it and change owner and mode) or a folder opened for
     * reading (to list it). Closed by try-with-resources.
     */
    static final class Fd implements AutoCloseable {
        final int fd;
        private boolean closed;
        private Fd(int fd) { this.fd = fd; }

        @Override public void close() {
            if (closed) return;
            closed = true;
            try { int ignored = (int) CLOSE.invokeExact(fd); } catch (Throwable ignored) { /* nothing more to do */ }
        }

        /** fstat on this descriptor. */
        Stat stat() throws Failure {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment state = a.allocate(CALL_STATE), st = a.allocate(STAT_BYTES, 8);
                int r = (int) FSTAT.invokeExact(state, fd, st);
                if (r != 0) throw new Failure("fstat", state.get(JAVA_INT, ERRNO));
                return new Stat(st.get(JAVA_LONG, 0), st.get(JAVA_LONG, 8), st.get(JAVA_LONG, 16),
                        Short.toUnsignedInt(st.get(JAVA_SHORT, 24)), st.get(JAVA_INT, 28), st.get(JAVA_INT, 32), st.get(JAVA_INT, 132));
            } catch (Failure f) {
                throw f;
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        }

        /** The entry {@code name} of this folder itself, never through a link: O_PATH | O_NOFOLLOW. Null if gone. */
        Fd entry(byte[] name) throws Failure {
            return openAt(fd, name, O_PATH | O_NOFOLLOW | O_CLOEXEC, 0, true);
        }

        /** This entry, a folder, opened for reading through the descriptor itself (O_EMPTY_PATH): never by name. */
        Fd openFolder() throws Failure {
            return openAt(fd, new byte[0], O_EMPTY_PATH | O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0, false);
        }

        /** Owner of this very entry (a link: the link itself). -1 leaves one as it is. */
        void chown(int uid, int gid) throws Failure {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment state = a.allocate(CALL_STATE);
                int r = (int) FCHOWNAT.invokeExact(state, fd, a.allocateFrom(""), uid, gid, AT_EMPTY_PATH);
                if (r != 0) throw new Failure("chown", state.get(JAVA_INT, ERRNO));
            } catch (Failure f) {
                throw f;
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        }

        /** Mode of this very entry. */
        void chmod(int mode) throws Failure {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment state = a.allocate(CALL_STATE);
                int r = (int) FCHMODAT.invokeExact(state, fd, a.allocateFrom(""), (short) (mode & 07777), AT_EMPTY_PATH);
                if (r != 0) throw new Failure("chmod", state.get(JAVA_INT, ERRNO));
            } catch (Failure f) {
                throw f;
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        }

        /** mkdir of {@code name} in this folder (not there before: false if it already exists, of whatever kind). */
        boolean makeFolder(byte[] name, int mode) throws Failure {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment state = a.allocate(CALL_STATE);
                int r = (int) MKDIRAT.invokeExact(state, fd, bytes(a, name), (short) (mode & 0777));
                if (r == 0) return true;
                int e = state.get(JAVA_INT, ERRNO);
                if (e == EEXIST) return false;
                throw new Failure("mkdir", e);
            } catch (Failure f) {
                throw f;
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        }

        /** The entry {@code name} of this folder removed (not a folder): the name in this very folder, nothing resolved. */
        void remove(byte[] name) throws Failure {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment state = a.allocate(CALL_STATE);
                int r = (int) UNLINKAT.invokeExact(state, fd, bytes(a, name), 0);
                if (r != 0) throw new Failure("unlink " + show(name), state.get(JAVA_INT, ERRNO));
            } catch (Failure f) {
                throw f;
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        }

        /**
         * The file flags of the entry {@code name} of this folder set to {@code flags}, on the entry itself (a link: the
         * link, AT_SYMLINK_NOFOLLOW). Only the host's root may set or clear the system's flags (sunlnk).
         */
        void flags(byte[] name, int flags) throws Failure {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment state = a.allocate(CALL_STATE);
                int r = (int) CHFLAGSAT.invokeExact(state, fd, bytes(a, name), Integer.toUnsignedLong(flags), AT_SYMLINK_NOFOLLOW);
                if (r != 0) throw new Failure("chflags " + show(name), state.get(JAVA_INT, ERRNO));
            } catch (Failure f) {
                throw f;
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        }

        /** A link {@code name} to {@code target} made in this folder; false if the name is taken, of whatever kind. */
        boolean makeLink(byte[] name, byte[] target) throws Failure {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment state = a.allocate(CALL_STATE);
                int r = (int) SYMLINKAT.invokeExact(state, bytes(a, target), fd, bytes(a, name));
                if (r == 0) return true;
                int e = state.get(JAVA_INT, ERRNO);
                if (e == EEXIST) return false;
                throw new Failure("symlink " + show(name), e);
            } catch (Failure f) {
                throw f;
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        }

        /** What the link {@code name} of this folder points to (its text, not followed), or null if it is not a link. */
        byte[] linkText(byte[] name) throws Failure {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment state = a.allocate(CALL_STATE), buffer = a.allocate(1024);
                long n = (long) READLINKAT.invokeExact(state, fd, bytes(a, name), buffer, buffer.byteSize());
                if (n >= 0) return buffer.asSlice(0, Math.min(n, buffer.byteSize())).toArray(JAVA_BYTE);
                int e = state.get(JAVA_INT, ERRNO);
                if (e == EINVAL || e == ENOENT) return null;
                throw new Failure("readlink " + show(name), e);
            } catch (Failure f) {
                throw f;
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        }

        /** The entry {@code from} of this folder renamed {@code to} in this same folder; false if {@code to} is taken. */
        boolean rename(byte[] from, byte[] to) throws Failure {
            try (Fd there = entry(to)) {
                if (there != null) return false;
            }
            try (Arena a = Arena.ofConfined()) {
                MemorySegment state = a.allocate(CALL_STATE);
                int r = (int) RENAMEAT.invokeExact(state, fd, bytes(a, from), fd, bytes(a, to));
                if (r != 0) throw new Failure("rename " + show(from), state.get(JAVA_INT, ERRNO));
                return true;
            } catch (Failure f) {
                throw f;
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        }

        /** An empty file {@code name} made in this folder, never through a link (O_CREAT | O_EXCL); false if it exists. */
        boolean makeFile(byte[] name, int mode) throws Failure {
            try (Fd made = openAt(fd, name, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC, mode & 0777, false)) {
                return true;
            } catch (Failure f) {
                if (f.errno == EEXIST) return false;
                throw f;
            }
        }

        /**
         * The names in this folder (opened for reading, and read once), "." and ".." left out; as bytes, as the system
         * has them. getdents(2): its answer says end (0) and error (-1) apart, where readdir's NULL needs errno.
         */
        List<byte[]> names() throws Failure {
            return names(Integer.MAX_VALUE);
        }

        /** The same, {@code most} of them at most: the rest is not read. */
        List<byte[]> names(int most) throws Failure {
            List<byte[]> out = new ArrayList<>();
            try (Arena a = Arena.ofConfined()) {
                MemorySegment state = a.allocate(CALL_STATE), buffer = a.allocate(65536, 8);
                while (true) {
                    long got = (long) GETDENTS.invokeExact(state, fd, buffer, buffer.byteSize());
                    if (got < 0) throw new Failure("getdents", state.get(JAVA_INT, ERRNO));
                    if (got == 0) break;
                    long at = 0;
                    while (at < got) {
                        if (out.size() >= most) return out;
                        int record = Short.toUnsignedInt(buffer.get(JAVA_SHORT, at + DIRENT_RECLEN));
                        if (record <= 0) throw new Failure("getdents (a record of no length)", 0);
                        long inode = buffer.get(JAVA_LONG, at);
                        int length = Math.min(Short.toUnsignedInt(buffer.get(JAVA_SHORT, at + DIRENT_NAMLEN)), 255);
                        byte[] name = buffer.asSlice(at + DIRENT_NAME, length).toArray(JAVA_BYTE);
                        at += record;
                        if (inode == 0 || name.length == 0 || Arrays.equals(name, DOT) || Arrays.equals(name, DOT_DOT)) continue;
                        out.add(name);
                    }
                }
            } catch (Failure f) {
                throw f;
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
            return out;
        }
    }

    private static final byte[] DOT = { '.' }, DOT_DOT = { '.', '.' };

    /**
     * The folder {@code real} opened for reading, walking from "/" one name at a time with O_NOFOLLOW: a link anywhere
     * on the way is refused. Meant for a path already made real (Path.toRealPath) and that only root can change.
     */
    static Fd openTrusted(java.nio.file.Path real) throws Failure {
        if (!real.isAbsolute()) throw new IllegalArgumentException("not an absolute path: " + real);
        Fd at = openAt(AT_FDCWD, "/".getBytes(StandardCharsets.UTF_8), O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0, false);
        try {
            for (java.nio.file.Path part : real) {
                Fd next = openAt(at.fd, part.toString().getBytes(StandardCharsets.UTF_8),
                        O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC, 0, false);
                at.close();
                at = next;
            }
            return at;
        } catch (Failure | RuntimeException e) {
            at.close();
            throw e;
        }
    }

    /**
     * A small regular file of a folder another user writes in, read by root without ever waiting, following a link or
     * reading more than {@code max} bytes (security review 01/12/2026, F56, F66: the pid files of the web and the work
     * part, read with Files.readString, made root wait for ever on a FIFO and run out of memory on /dev/zero or a huge
     * file; a check before the read left the time to swap the file). Opened once, {@code O_NOFOLLOW | O_NONBLOCK}: a
     * link is refused and a FIFO opens at once instead of waiting for a writer; its type is read from that same
     * descriptor, so what is checked is what is read: anything but a regular file is refused. The folders above it are
     * walked from "/" one name at a time without links ({@link #openTrusted}). Null if it is not there, is not a regular
     * file, or holds more than {@code max} bytes.
     */
    static byte[] readSmallFile(java.nio.file.Path file, int max) throws Failure {
        java.nio.file.Path abs = file.toAbsolutePath().normalize();
        java.nio.file.Path parent = abs.getParent(), name = abs.getFileName();
        if (parent == null || name == null || max < 0) return null;
        try (Fd folder = openTrusted(parent)) {
            Fd f = openAt(folder.fd, name.toString().getBytes(StandardCharsets.UTF_8),
                    O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC, 0, true);
            if (f == null) return null;
            try (f; Arena a = Arena.ofConfined()) {
                if (!f.stat().file()) return null;
                MemorySegment state = a.allocate(CALL_STATE), buffer = a.allocate(max + 1L);
                long n = (long) READ.invokeExact(state, f.fd, buffer, max + 1L);
                if (n < 0) throw new Failure("read " + name, state.get(JAVA_INT, ERRNO));
                return n > max ? null : buffer.asSlice(0, n).toArray(JAVA_BYTE);
            } catch (Failure x) {
                throw x;
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        }
    }

    /** openat; null if the name is gone and {@code missingIsNull}. */
    private static Fd openAt(int dirFd, byte[] name, int flags, int mode, boolean missingIsNull) throws Failure {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment state = a.allocate(CALL_STATE);
            int r = (int) OPENAT.invokeExact(state, dirFd, bytes(a, name), flags, mode);
            if (r >= 0) return new Fd(r);
            int e = state.get(JAVA_INT, ERRNO);
            if (missingIsNull && e == ENOENT) return null;
            throw new Failure("open " + show(name), e);
        } catch (Failure f) {
            throw f;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    /** uid of a user by name, -1 if there is none: asked to the system every time, never remembered. */
    static int uid(String user) {
        return lookup(GETPWNAM_R, PASSWD_BYTES, user);
    }

    /** gid of a group by name, -1 if there is none: asked to the system every time, never remembered. */
    static int gid(String group) {
        return lookup(GETGRNAM_R, GROUP_BYTES, group);
    }

    /** The id of a name; the buffer for its strings grown while the system says it is too small (ERANGE). */
    private static int lookup(MethodHandle h, long entryBytes, String name) {
        for (long buffer = 4096; ; buffer *= 4) {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment entry = a.allocate(entryBytes, 8), found = a.allocate(ADDRESS);
                int r = (int) h.invokeExact(a.allocateFrom(name), entry, a.allocate(buffer), buffer, found);
                if (r == ERANGE && buffer < (1L << 24)) continue;
                // An error is not "no such name": said, never taken for a user that is not there.
                if (r != 0) throw new IllegalStateException("looking up " + name + ": " + describe(r));
                return found.get(ADDRESS, 0).equals(MemorySegment.NULL) ? -1 : entry.get(JAVA_INT, ID_AT);
            } catch (IllegalStateException e) {
                throw e;
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        }
    }

    /** A name with its NUL at the end. */
    private static MemorySegment bytes(Arena a, byte[] name) {
        MemorySegment s = a.allocate(name.length + 1L);
        MemorySegment.copy(name, 0, s, JAVA_BYTE, 0, name.length);
        s.set(JAVA_BYTE, name.length, (byte) 0);
        return s;
    }

    /** A name as words, for messages (a byte that is not UTF-8 shows as the replacement character). */
    static String show(byte[] name) {
        return new String(name, StandardCharsets.UTF_8);
    }

    static String describe(int errno) {
        try {
            MemorySegment p = (MemorySegment) STRERROR.invokeExact(errno);
            return p.reinterpret(256).getString(0) + " (errno " + errno + ")";
        } catch (Throwable t) {
            return "errno " + errno;
        }
    }
}
