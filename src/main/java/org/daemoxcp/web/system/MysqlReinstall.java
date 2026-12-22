package org.daemoxcp.web.system;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * What the panel wrote for the MySQL of before, set aside when the terminal menu installs MySQL again (option 4, which
 * empties the data folder; MysqlScript then makes a new CA and a new server certificate). Found by the release round of
 * 1.0.0 (22/12/2026), installing MySQL a second time on the test VM.
 *
 * <p>Renamed in their own folders with the time (UTC), nothing deleted:
 * <ul>
 *   <li>the TLS configuration of the MySQL page ({@code conf.d/panel-ssl.cnf}): it names the list of revoked
 *       certificates of the CA of before, and a list of another CA at a restart turns TLS off (measured, MysqlCrl).
 *       Its {@code require_secure_transport} was set for the users of before, which go with the data. The new name
 *       does not end in {@code .cnf}, and MySQL's {@code !includedir} reads only those;</li>
 *   <li>the certificates' folder: the CA and its key, its list of revoked certificates with OpenSSL's database, the
 *       client certificates, all of the CA of before. MysqlScript makes the folder again.</li>
 * </ul>
 * The socket's file ({@code conf.d/panel-socket.cnf}) stays: once MysqlScript has written my.cnf again, MysqlSocket
 * puts its {@code !includedir} line back and MySQL answers on its own socket again (SitePhp.mysqlToJails). So the new
 * MySQL starts as on a first installation: only from this machine, TLS offered and not required.
 *
 * <p>Everything is checked before anything is renamed (a link in place of a file or of the folder is refused), and if
 * the second rename fails the first is put back: either both are set aside or nothing is.
 */
public final class MysqlReinstall {

    private static final Logger LOGGER = Logger.getLogger(MysqlReinstall.class.getName());

    private MysqlReinstall() {}

    /** Where things are, and the rename; tests point them elsewhere. */
    static List<String> tlsConfs = MysqlCrl.CONF_PATHS;
    interface Mover { void move(Path from, Path to) throws IOException; }
    // A rename in the same folder: atomic, and a link is moved as a link, never followed.
    static Mover mover = (from, to) -> Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
    static Path sslDir() { return MysqlSslDir.dir; }
    static Clock clock = Clock.systemUTC();

    /** The suffix of what is set aside: {@code .before-reinstall-20261222T031400Z}. Pure. */
    static String suffix(Clock c) {
        return ".before-reinstall-" + DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").format(c.instant().atZone(ZoneOffset.UTC));
    }

    /**
     * The TLS configuration and the certificates' folder of before set aside. Returns one line per thing renamed
     * ("old -> new"), none when there was nothing (a first installation). Throws when something is not as expected:
     * then nothing has been renamed.
     */
    public static synchronized List<String> setAside() throws IOException {
        String suffix = suffix(clock);
        List<Path[]> moves = new ArrayList<>();
        for (String c : tlsConfs) {
            Path p = Path.of(c);
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) continue;
            if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) throw new IOException(p + " is not a regular file");
            moves.add(new Path[] {p, p.resolveSibling(p.getFileName() + suffix)});
        }
        Path ssl = sslDir();
        if (Files.exists(ssl, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(ssl, LinkOption.NOFOLLOW_LINKS)) throw new IOException(ssl + " is not a folder");
            moves.add(new Path[] {ssl, ssl.resolveSibling(ssl.getFileName() + suffix)});
        }
        for (Path[] m : moves)
            if (Files.exists(m[1], LinkOption.NOFOLLOW_LINKS)) throw new IOException(m[1] + " is there already");
        List<Path[]> done = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        try {
            for (Path[] m : moves) {
                mover.move(m[0], m[1]);
                done.add(m);
                lines.add(m[0] + " -> " + m[1]);
            }
        } catch (IOException e) {
            for (int i = done.size() - 1; i >= 0; i--) {
                try {
                    mover.move(done.get(i)[1], done.get(i)[0]);
                } catch (IOException back) {
                    LOGGER.severe("[MysqlReinstall] " + done.get(i)[1] + " NOT put back as " + done.get(i)[0] + ": " + back.getMessage());
                }
            }
            throw e;
        }
        for (String l : lines) LOGGER.info("[MysqlReinstall] DONE: set aside before MySQL is installed again: " + l);
        return lines;
    }
}
