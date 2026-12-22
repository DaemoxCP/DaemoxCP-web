package org.daemoxcp.web.system;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Properties;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The running jar: version, build number, commit and when it was built, as Maven wrote them
 * (src/main/build-info/build-info.properties, tools/build-jar.sh). The same as in the mail panel (PanelInfo, finding 183
 * of that project): whoever reports a problem can say what it is running, and the release check knows whether there is
 * a newer one.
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
}
