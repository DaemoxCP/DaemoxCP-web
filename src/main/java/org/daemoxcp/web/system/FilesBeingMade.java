package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import org.json.JSONObject;

/**
 * What the sites' copies and archives are being made as (SiteFilesWorker.MAKING), each with its site and the folder it is
 * in: root's own list, because the name alone says nothing (a site could give it to anything). In memory for the pages,
 * which do not show them, and on the disk for the next start: with the panel stopped or the power gone half a copy stayed
 * in the site's folder for a day, in sight (measured on 23/12/2026).
 */
final class FilesBeingMade {

    private static final Logger LOGGER = Logger.getLogger(FilesBeingMade.class.getName());

    /** One file for each, by its name; root's alone. */
    static Path folder = Path.of("/var/db/daemoxcp-web/files-being-made");

    private static final Map<String, String> NOW = new ConcurrentHashMap<>();

    /** One written down by the panel of before, found at a start. */
    private record Left(String making, String site, String to) {}

    private FilesBeingMade() {}

    /** Before the worker starts. Without a disk to write on it is begun all the same: then nobody removes it by itself. */
    static void begins(String making, String site, String to) {
        try {
            Files.createDirectories(folder.getParent());
            if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS))
                Files.createDirectory(folder, PosixFilePermissions.asFileAttribute(SiteFiles.FOLDER_0700));
            try (FileChannel c = FileChannel.open(folder.resolve(making), Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                    PosixFilePermissions.asFileAttribute(SiteFiles.FILE_0600))) {
                c.write(ByteBuffer.wrap(new JSONObject().put("site", site).put("to", to).toString().getBytes(StandardCharsets.UTF_8)));
                c.force(true);
            }
        } catch (IOException e) {
            LOGGER.warning("[FilesBeingMade] what is being made on " + site + " is not written down: " + e.getClass().getSimpleName());
        }
        NOW.put(making, site);
    }

    /** At its place, or removed, or left to the person who sees it. */
    static void over(String making) {
        try {
            Files.deleteIfExists(folder.resolve(making));
        } catch (IOException e) {
            LOGGER.warning("[FilesBeingMade] " + making + " is still written down: " + e.getClass().getSimpleName());
        }
        NOW.remove(making);
    }

    /** Those of a site now. */
    static Set<String> of(String site) {
        Set<String> names = new HashSet<>();
        NOW.forEach((name, its) -> { if (its.equalsIgnoreCase(site)) names.add(name); });
        return names;
    }

    /**
     * At the service's start, when nothing is being made yet: what is written down was cut by the stop of before. Hidden at
     * once, then removed in the background, each as its site's user and as a work on its files (nothing else is done there
     * meanwhile, and the site is not deleted under it). One that cannot be removed is on the page, to delete.
     */
    static void atBoot() {
        List<Left> all = new ArrayList<>();
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) return;
        try (DirectoryStream<Path> d = Files.newDirectoryStream(folder)) {
            for (Path p : d) {
                Left l = read(p);
                if (l != null && VirtualHost.exists(l.site)) all.add(l);
                else Files.deleteIfExists(p);
            }
        } catch (IOException | DirectoryIteratorException e) {
            LOGGER.warning("[FilesBeingMade] " + folder + " not read: " + e.getClass().getSimpleName());
        }
        if (all.isEmpty()) return;
        Map<String, List<Left>> bySite = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Left l : all) {
            NOW.put(l.making, l.site);
            bySite.computeIfAbsent(l.site, k -> new ArrayList<>()).add(l);
        }
        StartWork.start("site-files-left", () -> bySite.forEach(FilesBeingMade::removeAll));
    }

    /** How long a site busy with something else is waited for, a try every {@link #pause}. */
    static int tries = 60;
    static Duration pause = Duration.ofSeconds(5);

    /** All of a site's in one work: a second one would be refused while the first goes. */
    private static void removeAll(String site, List<Left> its) {
        for (int i = 0; i < tries && !FileJobs.stopping(); i++) {
            JSONObject r = FileJobs.run(site, "", "cleanup", () -> {
                boolean all = true;
                for (Left l : its) all &= remove(l);
                return new JSONObject().put("success", all);
            });
            if (!"busy".equals(r.optString("code"))) return;
            try {
                Thread.sleep(pause.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        // Still written down for the next start; in sight meanwhile.
        for (Left l : its) NOW.remove(l.making);
        if (!FileJobs.stopping()) LOGGER.warning("[FilesBeingMade] " + site + " is busy: what the stop of before had cut there is removed at the next start");
    }

    private static boolean remove(Left l) {
        boolean gone = SiteFiles.dropMaking(l.site, l.to, l.making);
        // The panel stopped again: at the next start.
        if (!gone && FileJobs.stopping()) return false;
        over(l.making);
        if (gone) LOGGER.info("[FilesBeingMade] what the stop of before had cut on " + l.site + " is removed: " + l.making);
        else LOGGER.warning("[FilesBeingMade] what the stop of before had cut on " + l.site + " could not be removed, it is in the file manager, to delete: " + l.making);
        return gone;
    }

    private static Left read(Path p) {
        String name = p.getFileName().toString();
        if (!SiteFilesWorker.MAKING.matcher(name).matches()) return null;
        try {
            JSONObject o = new JSONObject(Files.readString(p));
            return new Left(name, o.getString("site"), o.optString("to", ""));
        } catch (IOException | RuntimeException e) {
            return null; // cut while it was written: the worker had not started
        }
    }
}
