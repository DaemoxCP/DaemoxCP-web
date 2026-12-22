package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * The files of a release of the panel, downloaded for its update by the work part (ONE-CLICK-UPDATE.md, decision 1).
 *
 * <p>Root never downloads what comes from GitHub (ROOT-REDUCTION.md, 7a): when the Updates page asks for a release,
 * root asks the work part ({@link #CALL}), which downloads the four files of the release page into its hand-off
 * folder, {@code /var/db/daemoxcp-web/update-files} (daemoxcp_work's, 0700, prepared by root at every start of the
 * work part: WorkPart). The update program (daemoxcp-web-update) then copies them as root into a folder of root's
 * alone, each a regular file within its size, and checks the signature there. The jar does not go through the internal
 * channel: its answers stop at 16 MiB, the jar is about 32 MB.
 *
 * <p>How each file comes: HTTPS only, from {@code https://github.com/DaemoxCP/DaemoxCP-web/releases/download/v<V>/};
 * a redirect (GitHub sends the files from another host) is followed only to an https address, five at most; each file
 * within its size (the same limits as the program's), written under a temporary name in the folder and renamed into
 * place once whole; the files of an earlier download removed first, and everything removed again when one file fails,
 * so the folder never holds half a release. The whole download within {@link #LIMIT}. The transport does not decide
 * the integrity: a file changed on the way, or in the folder, is refused by the program's signature check.
 *
 * <p>For a test server only, another address for the releases (PanelUpdate.testRelease: root's two test options,
 * which the work part's command line carries too, WorkPart.command): https, or plain http to this machine's own
 * loopback address, where a test serves a release signed with a test key that only that server's program trusts.
 */
public final class ReleaseDownload {

    private static final Logger LOGGER = Logger.getLogger(ReleaseDownload.class.getName());

    private ReleaseDownload() {}

    /** The work part's internal call (WorkPartMain): its one argument is the version. */
    public static final String CALL = "release_download";

    /** Where GitHub serves the files of a release: v{version}/{file} follows. */
    static final String RELEASES = "https://github.com/" + ReleaseCheck.REPOSITORY + "/releases/download/";

    /** The hand-off folder: the work part's, the update program reads it. The tests move it. */
    static Path folder = Path.of(RcService.DATA_DIR, "update-files");

    /** The hand-off folder, as the update program receives it (--source). */
    public static Path folder() { return folder; }

    /** A file of the release, with the smallest and the largest size it may have (the update program's limits). */
    record Wanted(String name, long min, long max) {}

    /** The four files of a release page (tools/release-files.sh), the jar last. */
    static final List<Wanted> FILES = List.of(
            new Wanted("daemoxcp-web-release.txt", 1, 4096),
            new Wanted("daemoxcp-web-release.txt.sig", 64, 64),
            new Wanted("daemoxcp-web-update.sh", 1, 1024 * 1024),
            new Wanted("daemoxcp-web.jar", 1, 256L * 1024 * 1024));

    /** The whole download, the four files: past it nothing is kept. */
    public static final Duration LIMIT = Duration.ofMinutes(20);
    static final int MAX_REDIRECTS = 5;

    /** The reasons a download gives, a closed list: root takes nothing else from the answer. */
    public static final Pattern ERROR = Pattern.compile("network|no_ipv4|not_found|http_\\d{3}|too_large|wrong_size|redirect"
            + "|timeout|busy|no_folder|write");

    /** One download at a time. */
    private static final ReentrantLock ONE = new ReentrantLock();

    /** The names of the files, for root's check of an answer. */
    public static Set<String> names() {
        return Set.copyOf(FILES.stream().map(Wanted::name).toList());
    }

    /**
     * The work part's side of {@link #CALL}: the release {@code version} downloaded into the hand-off folder. Answers
     * {@code ok: true}, or {@code ok: false} with an {@code error} from {@link #ERROR} and the {@code file} it failed
     * on. Arguments of another shape (root checks them before asking) are refused with an exception.
     */
    public static JSONObject downloadFor(JSONObject args) {
        String version = args == null ? "" : args.optString("version", "");
        if (!PanelUpdate.VERSION.matcher(version).matches()) throw new IllegalArgumentException("not a version");
        PanelUpdate.TestRelease test = PanelUpdate.testRelease();
        URI base = base(test == null ? "" : test.releases());
        if (base == null) throw new IllegalArgumentException("not an address for the releases");
        return download(base.resolve("v" + version + "/"), folder, LIMIT);
    }

    /**
     * The address the releases are taken from: GitHub's, or for a test server the one of its options, which must be
     * https, or http to 127.0.0.1 or [::1], without a user, a query or a fragment. Null when it is none of those. Pure.
     */
    static URI base(String given) {
        if (given == null || given.isEmpty()) return URI.create(RELEASES);
        if (given.length() > 300 || !given.matches("[\\x21-\\x7E]+")) return null;
        URI u;
        try {
            u = new URI(given.endsWith("/") ? given : given + "/");
        } catch (URISyntaxException e) {
            return null;
        }
        if (u.getHost() == null || u.getRawUserInfo() != null || u.getRawQuery() != null || u.getRawFragment() != null) return null;
        if ("https".equals(u.getScheme())) return u;
        boolean loopback = "127.0.0.1".equals(u.getHost()) || "[::1]".equals(u.getHost());
        return "http".equals(u.getScheme()) && loopback ? u : null;
    }

    /**
     * The four files from {@code dir} into {@code into}, within {@code limit}; the answer of {@link #downloadFor}. The
     * download runs in a thread of its own, stopped at the limit: a connection that sends nothing more never holds it.
     */
    static JSONObject download(URI dir, Path into, Duration limit) {
        if (!ONE.tryLock()) return failed("busy", "");
        try {
            if (!Files.isDirectory(into, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(into)) return failed("no_folder", "");
            if (!clear(into)) return failed("write", "");
            Instant deadline = Instant.now().plus(limit);
            FutureTask<JSONObject> task = new FutureTask<>(() -> downloadAll(dir, into, deadline));
            Thread worker = new Thread(task, "release-download");
            worker.setDaemon(true);
            worker.start();
            try {
                return task.get(limit.toMillis() + 5000, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                task.cancel(true);
                stopped(worker);
                clear(into);
                return failed("timeout", "");
            } catch (ExecutionException e) {
                // Something the HTTP client threw that is not an IOException: no file is kept, and the answer is
                // the network's, the only place it can come from.
                clear(into);
                return failed("network", "");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                task.cancel(true);
                clear(into);
                return failed("timeout", "");
            }
        } finally {
            ONE.unlock();
        }
    }

    /** The download's thread, stopped at the limit: given ten seconds to remove what it was writing. */
    private static void stopped(Thread worker) {
        try {
            worker.join(10_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static JSONObject failed(String error, String file) {
        return new JSONObject().put("ok", false).put("error", error).put("file", file);
    }

    private static JSONObject downloadAll(URI dir, Path into, Instant deadline) {
        HttpClient http = HttpClient.newBuilder()
                // HTTP/1.1: no h2c upgrade asked of a test server's plain http, the same requests everywhere.
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                // Followed here, one by one: only to https (HttpClient's own NORMAL would follow http to http too).
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        try {
            for (Wanted w : FILES) {
                String error = fetch(http, dir.resolve(w.name()), w, into, deadline);
                if (error != null) {
                    clear(into);
                    return failed(error, w.name());
                }
            }
            return new JSONObject().put("ok", true);
        } catch (InterruptedException e) {
            clear(into);
            return failed("timeout", "");
        } finally {
            http.shutdownNow();
        }
    }

    /** One file: its answer, its redirects, its size. Null when it is in place, otherwise the reason. */
    static String fetch(HttpClient http, URI uri, Wanted w, Path into, Instant deadline) throws InterruptedException {
        URI at = uri;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            Duration left = Duration.between(Instant.now(), deadline);
            if (left.isNegative() || left.isZero()) return "timeout";
            HttpRequest req = HttpRequest.newBuilder(at)
                    .header("User-Agent", Product.SLUG)
                    .header("Accept", "application/octet-stream")
                    .timeout(left.compareTo(Duration.ofSeconds(60)) < 0 ? left : Duration.ofSeconds(60))
                    .GET().build();
            HttpResponse<InputStream> res;
            try {
                res = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            } catch (HttpTimeoutException e) {
                return "timeout";
            } catch (IOException e) {
                // GitHub has no IPv6 (measured 18/11/2026): a server without IPv4 cannot reach it.
                return ReleaseCheck.hasIpv4() ? "network" : "no_ipv4";
            }
            try (InputStream in = res.body()) {
                int status = res.statusCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    at = redirect(at, res.headers().firstValue("location").orElse(""));
                    if (at == null) return "redirect";
                    continue;
                }
                if (status == 404) return "not_found";
                if (status != 200) return status >= 100 && status <= 999 ? "http_" + status : "network";
                OptionalLong length = res.headers().firstValueAsLong("content-length");
                if (length.isPresent() && length.getAsLong() > w.max()) return "too_large";
                if (length.isPresent() && length.getAsLong() < w.min()) return "wrong_size";
                return save(in, w, into, deadline);
            } catch (IOException e) {
                return "network";
            }
        }
        return "redirect";
    }

    /** Where a redirect leads, resolved against the address that sent it: only an https address, otherwise null. Pure. */
    static URI redirect(URI from, String location) {
        if (location == null || location.isEmpty() || location.length() > 4096 || !location.matches("[\\x21-\\x7E]+")) return null;
        try {
            URI to = from.resolve(new URI(location));
            return "https".equals(to.getScheme()) && to.getHost() != null && to.getRawUserInfo() == null ? to : null;
        } catch (URISyntaxException | IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * The body into a temporary file of the folder (0600), within its size and the deadline, then renamed to its name.
     * Null when done, otherwise the reason; the temporary file never stays.
     */
    private static String save(InputStream in, Wanted w, Path into, Instant deadline) throws InterruptedException {
        Path tmp;
        try {
            removeLeftoverParts(into);
            tmp = Files.createTempFile(into, "." + w.name() + ".", ".part",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (IOException e) {
            return "write";
        }
        try {
            long n = 0;
            byte[] buffer = new byte[64 * 1024];
            try (OutputStream out = Files.newOutputStream(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                while (true) {
                    int r;
                    try {
                        r = in.read(buffer);
                    } catch (IOException e) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("stopped at the limit");
                        return "network";
                    }
                    if (r < 0) break;
                    n += r;
                    if (n > w.max()) return "too_large";
                    out.write(buffer, 0, r);
                    if (Thread.currentThread().isInterrupted() || Instant.now().isAfter(deadline)) return "timeout";
                }
            }
            if (n < w.min()) return "wrong_size";
            Files.move(tmp, into.resolve(w.name()), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return null;
        } catch (IOException e) {
            return "write";
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // removed with the folder's other leftovers at the next download (clear)
            }
        }
    }

    /**
     * At the work part's start (WorkPartMain): the files of an earlier download taken out of the hand-off folder. A
     * download lives only in the process that makes it, and the update program copies the files into a folder of its
     * own before it stops the panel, so what a start finds there is not needed any more (some 32 MB, in a folder of the
     * boot environment). Said only when there was something: the second start of an update stays silent. Only the
     * names of {@link #clear}, nothing else of the folder; a folder that is missing or a link is left alone.
     */
    public static void clearAtStart() {
        clearAtStart(folder);
    }

    /** {@link #clearAtStart()} on {@code into}. Returns how many files were taken out. */
    static int clearAtStart(Path into) {
        if (!Files.isDirectory(into, LinkOption.NOFOLLOW_LINKS)) return 0;
        Set<String> names = names();
        List<String> found = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(into)) {
            for (Path p : entries) {
                String n = p.getFileName().toString();
                if (names.contains(n) || PART.matcher(n).matches()) found.add(n);
            }
        } catch (IOException e) {
            LOGGER.info("[ReleaseDownload] The hand-off folder " + into + " could not be read at the start: " + e.getMessage());
            return 0;
        }
        if (found.isEmpty()) return 0;
        if (!clear(into)) {
            // Not a warning: a start of an update stops at any warning, and a file left here harms nothing.
            LOGGER.info("[ReleaseDownload] Files of an earlier download left in " + into + ": not all could be removed");
            return 0;
        }
        LOGGER.info("[ReleaseDownload] DONE: " + found.size() + " file" + (found.size() == 1 ? "" : "s")
                + " of an earlier download removed from " + into + " (the update program had copied them)");
        return found.size();
    }

    /**
     * The files of a release and the temporary files of a download taken out of the folder: nothing else is touched.
     * False if one could not be removed.
     */
    static boolean clear(Path into) {
        Set<String> names = names();
        return remove(into, n -> names.contains(n) || PART.matcher(n).matches());
    }

    /** The name of a file being downloaded: "." its name "." the digits Files.createTempFile puts ".part". */
    static final Pattern PART = Pattern.compile("\\.[a-z.-]{1,40}\\.[0-9]{1,20}\\.part");

    /**
     * What a download cut half way left (a kill, the limit): removed whatever its age, since a download holds the folder
     * alone ({@link #ONE}). False if one could not be removed.
     */
    static boolean removeLeftoverParts(Path into) {
        return remove(into, n -> PART.matcher(n).matches());
    }

    private static boolean remove(Path into, java.util.function.Predicate<String> which) {
        boolean ok = true;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(into)) {
            for (Path p : entries) {
                if (!which.test(p.getFileName().toString())) continue;
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    ok = false;
                }
            }
        } catch (IOException e) {
            return false;
        }
        return ok;
    }
}
