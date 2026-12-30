package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

/**
 * State files saved whole or not at all, and one that cannot be read put aside instead of written over (MAIL-PARITY.md
 * stage 3, as DaemoxCP Mail #336 did for its firewall's state). Until 18/12/2026 the FreeBSD version jump wrote its
 * state in place and read an unreadable one as "no jump"; the MySQL clients, the addresses added to rc.conf and
 * Cloudflare's ranges read an unreadable file as none, and the next save wrote over it; the rc.d script, nginx.conf,
 * fail2ban's files and Kafka's were written in place, jail.local appended to.
 *
 * <ol>
 *   <li>StateFiles.read: no file, a good object; a file cut half way, empty, not UTF-8, an array, text after the
 *       object, a link, a folder: put aside with the same bytes (the link as a link, what it points to the same), and
 *       read as none; two in the same second get two names.</li>
 *   <li>StateFiles.write: 0600, the whole object, a new file (another inode), nothing else left.</li>
 *   <li>AtomicReplace: the owner, group and permissions kept; a link in place of the file left, and the file it leads to written; a new file
 *       with the permissions asked; a group set before the move; a group that does not exist: refused, the file as it
 *       was, no new file left.</li>
 *   <li>The four state files of the panel, each in a folder of the test's own: the version jump (the card names the file
 *       put aside, the state written 0600 and read back), the MySQL clients (nobody from outside, the file kept),
 *       the addresses added to rc.conf, Cloudflare's ranges (the ranges built in).</li>
 *   <li>The sources: none of these files written in place any more, jail.local not appended to, the new file synced
 *       before its move, no fixed name for a new file, no Italian in the jump's log.</li>
 * </ol>
 *
 * As root on the VM (it sets a file's owner and group); it writes only in its own folder under java.io.tmpdir and runs
 * no command that changes the system. Created by Pietro Giuseppe D'Amico.
 */
public class StateFilesTest {

    private static int failed = 0;

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("state-files-test");
        // The version jump's folder is read once, when its class is loaded: set before anything touches it.
        Path backup = Files.createDirectory(base.resolve("system"));
        System.setProperty("daemoxcp.web.backupFolder", backup.toString());
        try {
            reads(Files.createDirectory(base.resolve("reads")));
            writes(Files.createDirectory(base.resolve("writes")));
            rights(Files.createDirectory(base.resolve("rights")));
            panelFiles(base, backup);
            sources();
        } finally {
            try (Stream<Path> w = Files.walk(base)) {
                w.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    /** The files in dir whose name starts with prefix. */
    static List<Path> named(Path dir, String prefix) throws Exception {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().startsWith(prefix)).sorted().toList();
        }
    }

    /** A bad state put aside: read as none, the name free, one file aside with these bytes. */
    static void putAside(Path dir, String what, byte[] bytes) throws Exception {
        Path f = dir.resolve("state.json");
        Files.write(f, bytes);
        StateFiles.Read r = StateFiles.read(f);
        List<Path> aside = named(dir, "state.json.unreadable-");
        boolean same = aside.size() == 1 && Arrays.equals(Files.readAllBytes(aside.get(0)), bytes);
        check(what + ": read as none, put aside with the same bytes as " + (aside.isEmpty() ? "-" : aside.get(0).getFileName()),
                !r.found() && r.setAside() != null && r.setAside().equals(aside.isEmpty() ? null : aside.get(0))
                        && !Files.exists(f, LinkOption.NOFOLLOW_LINKS) && same);
        for (Path p : aside) Files.delete(p);
    }

    static void reads(Path dir) throws Exception {
        System.out.println("== 1. StateFiles.read ==");
        Path f = dir.resolve("state.json");
        StateFiles.Read none = StateFiles.read(f);
        check("no file: none, nothing put aside", !none.found() && none.setAside() == null);
        Files.writeString(f, "{\"phase\": \"awaiting-reboot\", \"steps\": [1, 2]}\n");
        StateFiles.Read good = StateFiles.read(f);
        check("a good object: read, the file where it is", good.found() && "awaiting-reboot".equals(good.state().optString("phase"))
                && good.setAside() == null && Files.isRegularFile(f));
        Files.delete(f);
        putAside(dir, "cut half way", "{\"phase\": \"awaiting-reboot\", \"ste".getBytes(StandardCharsets.UTF_8));
        putAside(dir, "empty (a write cut before its first byte)", new byte[0]);
        putAside(dir, "bytes that are not UTF-8", new byte[] {'{', '"', 'a', '"', ':', '"', (byte) 0xC3, (byte) 0x28, '"', '}'});
        putAside(dir, "an array", "[1, 2]".getBytes(StandardCharsets.UTF_8));
        putAside(dir, "text after the object", "{\"a\": 1} {\"b\": 2}".getBytes(StandardCharsets.UTF_8));
        putAside(dir, "a value after the object without a space", "{\"a\": 1}x".getBytes(StandardCharsets.UTF_8));

        Path target = dir.resolve("elsewhere.json");
        Files.writeString(target, "{\"keep\": true}");
        Files.createSymbolicLink(f, target);
        StateFiles.Read link = StateFiles.read(f);
        List<Path> aside = named(dir, "state.json.unreadable-");
        check("a link in its place: not followed, the link put aside as a link, what it points to the same",
                !link.found() && aside.size() == 1 && Files.isSymbolicLink(aside.get(0))
                        && "{\"keep\": true}".equals(Files.readString(target)) && !Files.exists(f, LinkOption.NOFOLLOW_LINKS));
        for (Path p : aside) Files.delete(p);
        Files.createDirectory(f);
        StateFiles.Read folder = StateFiles.read(f);
        aside = named(dir, "state.json.unreadable-");
        check("a folder in its place: put aside", !folder.found() && aside.size() == 1 && Files.isDirectory(aside.get(0)));
        for (Path p : aside) Files.delete(p);

        Files.writeString(f, "{");
        StateFiles.read(f);
        Files.writeString(f, "{{");
        StateFiles.read(f);
        aside = named(dir, "state.json.unreadable-");
        check("two put aside in the same second: two names, both kept (" + aside.size() + ")", aside.size() == 2
                && aside.stream().map(p -> {
                    try { return Files.readString(p); } catch (Exception e) { return ""; }
                }).sorted().toList().equals(List.of("{", "{{")));
        check("  the time in the name is UTC, sortable, without a colon", aside.get(0).getFileName().toString()
                .matches("state\\.json\\.unreadable-[0-9]{8}T[0-9]{6}Z(-[2-9])?"));
        for (Path p : aside) Files.delete(p);
    }

    static Object inode(Path p) throws Exception {
        return Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
    }

    static void writes(Path dir) throws Exception {
        System.out.println("\n== 2. StateFiles.write ==");
        Path f = dir.resolve("state.json");
        StateFiles.write(f, new JSONObject().put("clients", List.of("192.0.2.1")), "rw-------");
        Object first = inode(f);
        check("written: 0600, the whole object read back", "rw-------".equals(PosixFilePermissions.toString(Files.getPosixFilePermissions(f)))
                && StateFiles.read(f).state().getJSONArray("clients").getString(0).equals("192.0.2.1"));
        StateFiles.write(f, new JSONObject().put("clients", List.of("192.0.2.2")), "rw-------");
        check("  written again: a new file (another inode), never the old one rewritten", !first.equals(inode(f))
                && StateFiles.read(f).state().getJSONArray("clients").getString(0).equals("192.0.2.2"));
        check("  nothing else left in the folder", named(dir, "").equals(List.of(f)));
    }

    static PosixFileAttributes attrs(Path p) throws Exception {
        return Files.readAttributes(p, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    static void rights(Path dir) throws Exception {
        System.out.println("\n== 3. AtomicReplace: rights ==");
        var lookup = dir.getFileSystem().getUserPrincipalLookupService();
        Path conf = dir.resolve("nginx.conf");
        Files.writeString(conf, "old\n");
        PosixFileAttributeView v = Files.getFileAttributeView(conf, PosixFileAttributeView.class);
        v.setGroup(lookup.lookupPrincipalByGroupName("operator"));
        v.setPermissions(PosixFilePermissions.fromString("rw-r-----"));
        Object before = inode(conf);
        AtomicReplace.textKeepingRights(conf, "new\n", "rw-r--r--");
        PosixFileAttributes a = attrs(conf);
        check("textKeepingRights: the text replaced, owner " + a.owner().getName() + ", group " + a.group().getName() + ", "
                        + PosixFilePermissions.toString(a.permissions()) + " kept, a new file",
                "new\n".equals(Files.readString(conf)) && a.group().getName().equals("operator")
                        && "rw-r-----".equals(PosixFilePermissions.toString(a.permissions())) && !before.equals(inode(conf)));
        Path fresh = dir.resolve("fresh.conf");
        AtomicReplace.textKeepingRights(fresh, "x\n", "rw-r--r--");
        check("  a file not there yet: the permissions asked", "rw-r--r--".equals(PosixFilePermissions.toString(attrs(fresh).permissions())));
        Path real = dir.resolve("real.conf");
        Files.writeString(real, "real\n");
        Path link = dir.resolve("link.conf");
        Files.createSymbolicLink(link, real);
        AtomicReplace.textKeepingRights(link, "through the link\n", "rw-r--r--");
        check("  a link in place of the file: the link stays, what it leads to is written",
                Files.isSymbolicLink(link) && "through the link\n".equals(Files.readString(real)));
        Files.delete(link);
        Files.createSymbolicLink(link, dir.resolve("nothing.conf"));
        boolean refused = false;
        try {
            AtomicReplace.textKeepingRights(link, "x\n", "rw-r--r--");
        } catch (java.io.IOException e) {
            refused = true;
        }
        check("  one that leads nowhere: " + (refused ? "refused" : "the file made there") + ", the link stays", Files.isSymbolicLink(link) && (refused || Files.exists(link)));

        Path kafka = dir.resolve("server.properties");
        AtomicReplace.text(kafka, "listeners=x\n", "rw-r-----", "operator");
        PosixFileAttributes k = attrs(kafka);
        check("text with a group: group " + k.group().getName() + ", " + PosixFilePermissions.toString(k.permissions()),
                k.group().getName().equals("operator") && "rw-r-----".equals(PosixFilePermissions.toString(k.permissions())));
        boolean noGroup = false;
        try {
            AtomicReplace.text(kafka, "other\n", "rw-r-----", "no-such-group-here");
        } catch (java.io.IOException e) {
            noGroup = true;
        }
        check("  a group that does not exist: refused, the file as it was, no new file left", noGroup
                && "listeners=x\n".equals(Files.readString(kafka)) && named(dir, ".server.properties.").isEmpty());
        java.nio.file.attribute.FileTime old = java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2026-01-01T00:00:00Z"));
        Files.setLastModifiedTime(kafka, old);
        AtomicReplace.textIfOther(kafka, Files.readString(kafka), "rw-r-----", "operator");
        boolean left = Files.getLastModifiedTime(kafka).equals(old);
        AtomicReplace.textIfOther(kafka, "listeners=y\n", "rw-r-----", "operator");
        boolean text = Files.readString(kafka).equals("listeners=y\n") && !Files.getLastModifiedTime(kafka).equals(old);
        Files.setPosixFilePermissions(kafka, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
        AtomicReplace.textIfOther(kafka, "listeners=y\n", "rw-r-----", "operator");
        boolean rights = java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(kafka)).equals("rw-r-----");
        AtomicReplace.textIfOther(kafka, "listeners=y\n", "rw-r-----", "wheel");
        check("a file already as it should be is not written again; another text, other permissions, another group: it is", left && text && rights
                && Files.readAttributes(kafka, java.nio.file.attribute.PosixFileAttributes.class).group().getName().equals("wheel"));
        check("  nothing left of any write in the folder", named(dir, ".").isEmpty());
    }

    static void panelFiles(Path base, Path backup) throws Exception {
        System.out.println("\n== 4. The panel's state files ==");
        Path jump = backup.resolve("version-jump.json");
        byte[] cut = "{\"phase\": \"awaiting-reboot\", \"target\": \"15.1-RELEASE\", \"st".getBytes(StandardCharsets.UTF_8);
        Files.write(jump, cut);
        JSONObject status = VersionJump.versionJumpStatus();
        List<Path> aside = named(backup, "version-jump.json.unreadable-");
        check("the version jump, its state cut half way: no phase, the file put aside with the same bytes, named on the card ("
                        + status.optString("setAside") + ")",
                !status.optBoolean("started") && aside.size() == 1 && Arrays.equals(Files.readAllBytes(aside.get(0)), cut)
                        && status.optString("setAside").equals(aside.get(0).toString()) && !Files.exists(jump));
        Method write = VersionJump.class.getDeclaredMethod("writeJumpState", JSONObject.class);
        write.setAccessible(true);
        write.invoke(null, new JSONObject().put("phase", "awaiting-reboot").put("target", "15.1-RELEASE"));
        JSONObject again = VersionJump.versionJumpStatus();
        check("  a state written: 0600, read back, and the card no longer names the old file while a jump is recorded",
                "rw-------".equals(PosixFilePermissions.toString(Files.getPosixFilePermissions(jump)))
                        && "awaiting-reboot".equals(again.optString("phase")) && again.optString("setAside").isEmpty());
        check("  only the state and the file put aside in the folder", named(backup, "").size() == 2);

        Path clients = Files.createDirectory(base.resolve("clients"));
        Path savedState = MysqlClients.state, savedTable = MysqlClients.tableFile;
        boolean savedPf = MysqlClients.touchPf;
        try {
            MysqlClients.state = clients.resolve("mysql-clients.json");
            MysqlClients.tableFile = clients.resolve("mysql-clients.list");
            MysqlClients.touchPf = false;
            byte[] half = "{\"clients\": [{\"address\": \"192.0.2.10\", \"label\": \"office\"}, {\"addr".getBytes(StandardCharsets.UTF_8);
            Files.write(MysqlClients.state, half);
            List<MysqlClients.Entry> list = MysqlClients.list();
            List<Path> kept = named(clients, "mysql-clients.json.unreadable-");
            check("the MySQL clients, their file cut half way: nobody from outside (never everyone), the file kept with the same bytes",
                    list.isEmpty() && !MysqlClients.everyone() && kept.size() == 1 && Arrays.equals(Files.readAllBytes(kept.get(0)), half));
            MysqlClients.save(List.of(), false);
            check("  a save after that writes a new file and leaves the one kept",
                    Files.isRegularFile(MysqlClients.state) && Arrays.equals(Files.readAllBytes(kept.get(0)), half));
        } finally {
            MysqlClients.state = savedState;
            MysqlClients.tableFile = savedTable;
            MysqlClients.touchPf = savedPf;
        }

        Path addresses = Files.createDirectory(base.resolve("addresses"));
        Path savedFile = ServerAddresses.stateFile;
        try {
            ServerAddresses.stateFile = addresses.resolve("server-addresses.json");
            byte[] half = "{\"iface\": \"vtnet0\", \"address\": \"2001:db8::1\", \"rcBef".getBytes(StandardCharsets.UTF_8);
            Files.write(ServerAddresses.stateFile, half);
            JSONObject read = ServerAddresses.readState();
            List<Path> kept = named(addresses, "server-addresses.json.unreadable-");
            check("the addresses added to rc.conf, their record cut half way: none, the record kept with the same bytes",
                    read == null && kept.size() == 1 && Arrays.equals(Files.readAllBytes(kept.get(0)), half));
        } finally {
            ServerAddresses.stateFile = savedFile;
        }

        Path ranges = Files.createDirectory(base.resolve("ranges"));
        Path savedRanges = CloudflareRanges.STATE;
        try {
            CloudflareRanges.STATE = ranges.resolve("cloudflare-ranges.json");
            byte[] half = "{\"v4\": [\"173.245.48.0/20\", \"103.21.2".getBytes(StandardCharsets.UTF_8);
            Files.write(CloudflareRanges.STATE, half);
            CloudflareRanges.reload();
            List<Path> kept = named(ranges, "cloudflare-ranges.json.unreadable-");
            check("Cloudflare's ranges, their file cut half way: kept with the same bytes, the ranges built in in use",
                    kept.size() == 1 && Arrays.equals(Files.readAllBytes(kept.get(0)), half));
        } finally {
            CloudflareRanges.STATE = savedRanges;
            CloudflareRanges.reload();
        }
    }

    static void sources() throws Exception {
        System.out.println("\n== 5. The sources ==");
        Path src = Path.of("src/main/java/org/daemoxcp/web/system");
        if (!Files.isDirectory(src)) {
            System.out.println("  (no sources here: skipped)");
            return;
        }
        String jump = Files.readString(src.resolve("VersionJump.java"));
        String rc = Files.readString(src.resolve("RcService.java"));
        String http = Files.readString(src.resolve("HttpRedirect.java"));
        String f2b = Files.readString(src.resolve("Fail2ban.java"));
        String kafka = Files.readString(src.resolve("KafkaAuth.java"));
        String clients = Files.readString(src.resolve("MysqlClients.java"));
        String addresses = Files.readString(src.resolve("ServerAddresses.java"));
        String ranges = Files.readString(src.resolve("CloudflareRanges.java"));
        String atomic = Files.readString(src.resolve("AtomicReplace.java"));
        check("the jump's state through StateFiles, never written in place",
                jump.contains("StateFiles.write(jumpState, st, \"rw-------\");")
                        && jump.contains("StateFiles.read(jumpState)") && !jump.contains("Files.writeString("));
        check("  no Italian in its log (until 18/12/2026 \"(rieseguo)\")", !jump.contains("rieseguo"));
        check("the rc.d script whole", rc.contains("AtomicReplace.text(Paths.get(SCRIPT_PATH), text, \"rwxr-xr-x\");")
                && !rc.contains("Files.writeString(Paths.get(SCRIPT_PATH)"));
        check("nginx.conf and the port 80 file whole, nginx.conf with its rights, the way back too",
                http.split("AtomicReplace.textKeepingRights\\(nginxConf, ", -1).length == 3 && !http.contains("Files.writeString("));
        check("fail2ban's filter, action, jail.local and newsyslog whole; jail.local never appended to",
                f2b.split("AtomicReplace.textKeepingRights\\(filter, ", -1).length == 2
                        && f2b.split("AtomicReplace.textKeepingRights\\(action, ", -1).length == 2
                        && f2b.split("AtomicReplace.textKeepingRights\\(jailLocal, ", -1).length == 2
                        && f2b.contains("AtomicReplace.textKeepingRights(file, text, ")
                        && f2b.contains("AtomicReplace.text(newsyslog,") && !f2b.contains("StandardOpenOption.APPEND")
                        && !f2b.matches("(?s).*Files\\.writeString\\((filter|action|jailLocal|newsyslog),.*"));
        check("Kafka's files whole with their group set before the move, no chown of a new file",
                kafka.contains("AtomicReplace.textIfOther(f, content, perms, kafkaGroup ? group : null);") && !kafka.contains("chown(tmp")
                        && !kafka.contains("Files.writeString(server") && !kafka.contains("Files.writeString(connect"));
        check("the MySQL clients, the addresses and Cloudflare's ranges read through StateFiles",
                clients.contains("StateFiles.read(state)") && addresses.contains("StateFiles.read(stateFile)")
                        && ranges.contains("StateFiles.read(STATE)"));
        check("  no fixed name for a new file any more (the old ones only removed)",
                !addresses.contains("Path tmp = stateFile.resolveSibling") && !ranges.contains("Path tmp = file.resolveSibling")
                        && !kafka.contains("Path tmp = f.resolveSibling"));
        int force = atomic.indexOf("c.force(true);"), move = atomic.indexOf("Files.move(tmp, target");
        check("AtomicReplace syncs the new file before it moves it", force > 0 && move > force);
    }
}
