package org.daemoxcp.web.system;

import org.daemoxcp.web.util.Shell;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.Properties;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The running jar: version, build number, commit and when it was built, as Maven wrote them
 * (src/main/build-info/build-info.properties, tools/build-jar.sh). The same as in the mail panel (PanelInfo, finding 183
 * of that project): whoever reports a problem can say what it is running, and the release check knows whether there is
 * a newer one.
 *
 * <p>And, for the Home's card (23/12/2026, the same as DaemoxCP Mail's): since when the panel has been running
 * ({@link #uptime}, whoever sees the Home) and what it runs with ({@link #details}, with system.view). The instants are
 * in UTC, ISO 8601: the page converts them where it shows them.
 */
public final class PanelInfo {

    private static final Logger LOGGER = Logger.getLogger(PanelInfo.class.getName());

    private PanelInfo() {}

    /**
     * What Maven wrote into the jar. An entry that whoever built it did not pass is empty: version and builtAt are
     * always there in a jar made by Maven, build and commit only with tools/build-jar.sh.
     *
     * @param modified true if the sources had changes outside that commit
     */
    public record Build(String version, String number, String commit, boolean modified, String builtAt) {
        static final Build UNKNOWN = new Build("", "", "", false, "");

        static Build read(InputStream in) throws IOException {
            Properties p = new Properties();
            p.load(in);
            return new Build(value(p, "version"), value(p, "build"), value(p, "commit"),
                    "true".equals(value(p, "modified")), instant(value(p, "builtAt")));
        }

        /** A value that the filter did not substitute stays "${...}" (test classes, jar without Maven): empty. */
        private static String value(Properties p, String key) {
            String v = p.getProperty(key, "").trim();
            return v.contains("${") ? "" : v;
        }

        private static String instant(String v) {
            try {
                return v.isEmpty() ? "" : Instant.parse(v).toString();
            } catch (DateTimeParseException e) {
                return "";
            }
        }

        /** "0.9.0, build 120 (commit 1a2b3c4d)", in English like the logs; empty if the jar does not know it. */
        public String label() {
            if (version.isEmpty()) return "";
            StringBuilder s = new StringBuilder(version);
            if (!number.isEmpty()) s.append(", build ").append(number);
            if (!commit.isEmpty()) s.append(" (commit ").append(commit, 0, Math.min(8, commit.length()))
                    .append(modified ? ", with uncommitted changes" : "").append(')');
            return s.toString();
        }
    }

    /** The product and the version that runs, "DaemoxCP Web 1.1.0"; the name alone when the jar does not know its version. */
    public static String named() {
        return (Product.NAME + " " + build().version()).trim();
    }

    private static volatile Build build;

    /** The running jar. It is read once: it is inside the jar, it does not change while the process lives. */
    public static Build build() {
        Build b = build;
        if (b != null) return b;
        try (InputStream in = PanelInfo.class.getResourceAsStream("/build-info.properties")) {
            b = in == null ? Build.UNKNOWN : Build.read(in);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Cannot read build-info.properties", e);
            b = Build.UNKNOWN;
        }
        build = b;
        return b;
    }

    /**
     * When this process started, counted back from now: how long the JVM has been up does not move with the clock, so an
     * ntpd that sets the clock right after the boot does not leave a start that never was.
     */
    static Instant startedAt(Instant now) {
        return now.minusMillis(ManagementFactory.getRuntimeMXBean().getUptime());
    }

    /**
     * Since when the panel has been running. The server's time goes with the answer: the page counts from there, and a
     * browser clock ahead or behind does not change it.
     *
     * @param details true if whoever asks can see the details too (the page shows the button)
     */
    public static JSONObject uptime(Instant now, boolean details) {
        Instant start = startedAt(now);
        return new JSONObject()
                .put("success", true)
                .put("startedAt", start.toString())
                .put("now", now.toString())
                .put("uptimeSeconds", Math.max(0, Duration.between(start, now).toSeconds()))
                .put("details", details)
                // Whoever sees the details sees this too, without opening them: its clock's zone and whom it asks for names.
                .put("zone", details ? SystemTimeZone.current() : null).put("dns", details ? DnsSetup.line(DnsSetup.now()) : null);
    }

    /**
     * What the panel runs with. What cannot be read stays empty (the page says "not available"), never invented: a
     * command that does not answer does not stop the others.
     *
     * @param port the port the panel answers on
     */
    public static JSONObject details(String port) {
        Build b = build();
        String jar = PanelSeparation.jarPath();
        Runtime.Version v = Runtime.version();
        Runtime rt = Runtime.getRuntime();
        Instant boot = bootTime(read("/sbin/sysctl", "-n", "kern.boottime"));
        return new JSONObject().put("success", true)
                .put("version", b.version())
                .put("build", b.number())
                .put("commit", b.commit())
                .put("modified", b.modified())
                .put("builtAt", b.builtAt())
                .put("jarPath", jar == null ? "" : jar)
                .put("jarSha256", jarSha256())
                .put("java", new JSONObject()
                        .put("version", v.toString())
                        .put("vendor", System.getProperty("java.vendor", ""))
                        .put("vm", System.getProperty("java.vm.name", ""))
                        .put("home", System.getProperty("java.home", "")))
                .put("os", new JSONObject()
                        .put("userland", read("/bin/freebsd-version", "-u"))
                        .put("kernel", read("/usr/bin/uname", "-r"))
                        .put("arch", read("/usr/bin/uname", "-m")))
                .put("hostname", read("/bin/hostname"))
                .put("bootedAt", boot == null ? "" : boot.toString())
                .put("pid", ProcessHandle.current().pid())
                .put("user", System.getProperty("user.name", ""))
                .put("heapUsed", rt.totalMemory() - rt.freeMemory())
                .put("heapMax", rt.maxMemory())
                .put("processors", rt.availableProcessors())
                .put("port", port == null ? "" : port);
    }

    private static volatile String jarSha;

    /**
     * The sha256 of the jar this process started from, "" if it did not start from one (the tests). Taken once, at the
     * start (RootPartStart): an update puts another jar in its place while the old one is still running.
     */
    public static String jarSha256() {
        String s = jarSha;
        if (s != null) return s;
        s = "";
        String jar = PanelSeparation.jarPath();
        if (jar != null && jar.endsWith(".jar")) {
            try (InputStream in = Files.newInputStream(Path.of(jar))) {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] block = new byte[1 << 16];
                for (int n; (n = in.read(block)) > 0; ) md.update(block, 0, n);
                s = HexFormat.of().formatHex(md.digest());
            } catch (IOException | java.security.NoSuchAlgorithmException e) {
                LOGGER.log(Level.WARNING, "Cannot take the fingerprint of the panel's jar", e);
            }
        }
        jarSha = s;
        return s;
    }

    /** A short command's output on one line, "" if it is missing or does not answer. */
    private static String read(String... command) {
        Shell.Result r = Shell.run(Duration.ofSeconds(5), command);
        return r.success() ? r.outputTrim() : "";
    }

    private static final Pattern BOOT_SECONDS = Pattern.compile("\\{\\s*sec\\s*=\\s*(\\d{1,12})\\s*,");

    /**
     * The machine's start, from "sysctl -n kern.boottime" ("{ sec = 1794062163, usec = 48178 } Sat Nov  7 ..."): the
     * seconds, not the date after them, which is in the server's local time. Null if the line is not that one.
     */
    static Instant bootTime(String sysctl) {
        if (sysctl == null) return null;
        Matcher m = BOOT_SECONDS.matcher(sysctl);
        return m.find() ? Instant.ofEpochSecond(Long.parseLong(m.group(1))) : null;
    }
}
