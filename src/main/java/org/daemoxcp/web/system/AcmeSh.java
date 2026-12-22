package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.Translated;
import org.daemoxcp.web.util.Shell;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * acme.sh, from FreeBSD's package ({@code security/acme.sh}), run as its own user {@code acme} (VHOST-OVERHAUL.md stage
 * 4): requesting a certificate needs no root, and in 2023 an ACME server could make acme.sh run commands (CVE-2023-38198).
 *
 * <p>Started without a shell and without the panel's environment: {@code chroot -u acme -g acme -G acme /} with
 * RunAs's environment, then {@code env -i -C /var/db/acme PATH=... HOME=/var/db/acme} (RunAs.runIn). Its output is
 * read up to a megabyte; more, or a run past its time, stops acme.sh and every process it started. What it prints is a
 * value from outside (AcmeOrder), and its files are read only as acme ({@link #chain}): root never opens a file in a
 * folder acme writes.
 *
 * <p>Only three things are asked of it: sign root's request in DNS manual mode ({@link #order}), finish once the TXT
 * records are in place ({@link #finish}), and forget a site ({@link #forget}). It never sees a key or a token.
 */
public final class AcmeSh {

    private static final Logger LOGGER = Logger.getLogger(AcmeSh.class.getName());

    private AcmeSh() {}

    public static final String USER = "acme";
    public static final String PACKAGE = "acme.sh";
    public static final String PROGRAM = "/usr/local/sbin/acme.sh";
    /** The answer DNS manual mode needs to go on (acme.sh prints the records, someone else writes them). */
    static final String MANUAL = "--yes-I-know-dns-manual-mode-enough-go-ahead-please";

    /** acme's home, made by the package (acme:acme 0755). */
    static Path home = Path.of("/var/db/acme");
    /** Let's Encrypt's production directory; the tests give Pebble's. */
    static String server = "https://acme-v02.api.letsencrypt.org/directory";
    /** The CA bundle for the server's TLS: null, the system's; the tests give Pebble's. */
    static String caBundle = null;

    /** The most acme.sh may print, and the most a chain read as acme may be. */
    static final int MAX_OUTPUT = 1 << 20;

    static Path acmeHome() { return home.resolve(".acme.sh"); }
    static Path certHome() { return home.resolve("certs"); }

    /** acme's folder of a site's certificate (EC keys only: acme.sh calls it {@code <site>_ecc}). */
    static Path folder(String site) {
        if (!VirtualHost.acceptableName(site)) throw new IllegalArgumentException("not a site's name");
        return certHome().resolve(site + "_ecc");
    }

    /** The program the package installs, for {@link #installed}. The tests put a missing one in its place. */
    static Path program = Path.of(PROGRAM);

    /**
     * True when the package is there: its program, and acme's home acme's. Whose program it is does not matter to
     * root: root never runs it, chroot runs it as acme.
     */
    public static boolean installed() {
        try {
            return Files.isRegularFile(program, LinkOption.NOFOLLOW_LINKS)
                    && Files.isDirectory(home, LinkOption.NOFOLLOW_LINKS)
                    && USER.equals(Files.getOwner(home, LinkOption.NOFOLLOW_LINKS).getName());
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** What acme.sh did. */
    public record Run(int exit, String output, boolean timedOut, boolean tooLong) {
        public boolean ok() { return exit == 0 && !timedOut && !tooLong; }
        /** Why it did not end well, in each language (the panel's log: {@code why().english()}). */
        public Translated why() {
            if (timedOut) return Translated.of("server.acme.why.timedOut");
            if (tooLong) return Translated.of("server.acme.why.tooLong");
            return Translated.of("server.acme.why.exit", Map.of("code", exit));
        }
    }

    /** The environment acme.sh gets after the drop: a PATH and its home, nothing of the panel's. */
    static Map<String, String> environment() {
        Map<String, String> env = new TreeMap<>();
        env.put("PATH", RunAs.PATH);
        env.put("HOME", home.toString());
        return env;
    }

    /** The whole command: chroot to acme, env -i, acme.sh with its folders and the server, then {@code args}. Pure. */
    static List<String> command(List<String> args) {
        List<String> acme = new ArrayList<>(List.of(PROGRAM, "--home", acmeHome().toString(), "--cert-home", certHome().toString(),
                "--server", server));
        if (caBundle != null) acme.addAll(List.of("--ca-bundle", caBundle));
        acme.addAll(args);
        return RunAs.argv(USER, USER, RunAs.afterDrop(home.toString(), environment(), acme));
    }

    /** acme.sh with these arguments, as acme, at most {@code timeout}. */
    static Run run(Duration timeout, String... args) {
        return bounded(timeout, command(List.of(args)));
    }

    /**
     * acme.sh's account made known to the server before every new order ({@code --register-account}, no e-mail): acme.sh
     * registers by itself only when it has no account saved, so a server that no longer knows the saved one (its account
     * removed, a test server started again) would refuse every order. The same key: the server answers with the account it
     * has, or makes it again.
     */
    public static Run register() {
        return run(Duration.ofMinutes(2), "--register-account");
    }

    /**
     * The order of a site's certificate for root's request ({@code --signcsr}, DNS manual mode, always: the panel decides
     * when to renew). Exit 3 with the TXT records it needs (AcmeOrder.records), or 0 with the certificate when every name
     * is still validated from an earlier order.
     */
    public static Run order(Path request) {
        return run(Duration.ofMinutes(5), "--signcsr", "--csr", request.toString(), "--dns", MANUAL, "--force");
    }

    /** The order finished once its TXT records are in place: 0 once the certificate is in acme's folder (the chain is then checked against root's key). */
    public static Run finish(String site) {
        return run(Duration.ofMinutes(5), "--renew", "-d", site, "--ecc", MANUAL, "--force");
    }

    /**
     * The site's chain as acme.sh wrote it ({@code fullchain.cer}: the certificate, then its issuers), read as acme with
     * {@code head -c}: null when there is none, or it is over a megabyte. Root never opens a file in acme's folders,
     * where acme could put a link to anything of root's.
     */
    public static String chain(String site) {
        Path f = folder(site).resolve("fullchain.cer");
        List<String> cmd = RunAs.argv(USER, USER, RunAs.afterDrop(home.toString(), environment(),
                List.of("/usr/bin/head", "-c", String.valueOf(MAX_OUTPUT + 1), f.toString())));
        Run r = bounded(Duration.ofSeconds(30), cmd);
        if (!r.ok() || r.output().length() > MAX_OUTPUT || !r.output().contains("-----BEGIN CERTIFICATE-----")) return null;
        return r.output();
    }

    /** A site deleted: acme.sh forgets it, and its folder goes, removed as acme. */
    public static void forget(String site) {
        if (!installed()) return;
        Path f = folder(site);
        Run r = run(Duration.ofMinutes(1), "--remove", "-d", site, "--ecc");
        Run rm = bounded(Duration.ofMinutes(1), RunAs.argv(USER, USER, RunAs.afterDrop(home.toString(), environment(),
                List.of("/bin/rm", "-rf", "--", f.toString()))));
        if (!rm.ok()) LOGGER.warning("[AcmeSh] " + f + " not removed: " + rm.why().english());
        LOGGER.info("[AcmeSh] " + site + " forgotten by acme.sh (" + (r.ok() ? "removed" : r.why().english()) + ")");
    }

    /**
     * A command with its output read up to {@link #MAX_OUTPUT}: past it, or past its time, the process and everything it
     * started are stopped. Started as the panel starts every process (Shell.start), stdin /dev/null, stderr with stdout,
     * the environment RunAs's (chroot reads nothing of the panel's).
     */
    static Run bounded(Duration timeout, List<String> cmd) {
        ProcessBuilder pb = new ProcessBuilder(new ArrayList<>(cmd));
        Shell.applyPath(pb);
        pb.environment().clear();
        pb.environment().putAll(RunAs.environment());
        pb.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
        pb.redirectErrorStream(true);
        Process p;
        try {
            p = Shell.start(pb);
        } catch (IOException e) {
            return new Run(-2, "not started: " + e.getMessage(), false, false);
        }
        CompletableFuture<byte[]> out = CompletableFuture.supplyAsync(() -> read(p.getInputStream()),
                CompletableFuture.delayedExecutor(0, TimeUnit.MILLISECONDS, java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()));
        boolean timedOut = false, tooLong = false;
        byte[] bytes = new byte[0];
        try {
            bytes = out.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            tooLong = bytes.length > MAX_OUTPUT;
        } catch (java.util.concurrent.TimeoutException e) {
            timedOut = true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            timedOut = true;
        } catch (java.util.concurrent.ExecutionException e) {
            bytes = new byte[0];
        }
        if (timedOut || tooLong) {
            stop(p);
        }
        int exit;
        try {
            exit = p.waitFor(timedOut || tooLong ? 5 : 30, TimeUnit.SECONDS) ? p.exitValue() : -1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exit = -3;
        }
        if (exit == -1 && !timedOut && !tooLong) {
            stop(p);
            timedOut = true;
        }
        String text = new String(bytes, 0, Math.min(bytes.length, MAX_OUTPUT), StandardCharsets.UTF_8);
        return new Run(exit, text, timedOut, tooLong);
    }

    /** The process and its descendants stopped (acme.sh starts curl and openssl), the deepest first. */
    static void stop(Process p) {
        List<ProcessHandle> all = new ArrayList<>(p.descendants().toList());
        java.util.Collections.reverse(all);
        for (ProcessHandle h : all) h.destroyForcibly();
        p.destroyForcibly();
    }

    /** At most one byte past MAX_OUTPUT: enough to know it was too much. */
    private static byte[] read(InputStream in) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        try {
            int n;
            while ((n = in.read(buf)) > 0) {
                int room = MAX_OUTPUT + 1 - b.size();
                b.write(buf, 0, Math.min(n, room));
                if (b.size() > MAX_OUTPUT) break;
            }
        } catch (IOException ignored) {
            // the process ended or was stopped: what was read is the output
        }
        return b.toByteArray();
    }
}
