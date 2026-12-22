package org.daemoxcp.web.handlers.php;

import org.daemoxcp.web.system.PhpTarget;
import org.daemoxcp.web.util.Shell;

import java.time.Duration;

/**
 * The php command the PHP page asks (php -v, -m, -i, -r for OPcache), as the user nobody (28/11/2026), of the PHP the
 * page shows (PHP-JAILS.md stage 4): the server's nobody through RunAs, a jail's nobody in a clean environment
 * (PhpTarget.php).
 *
 * <p>php reads php.ini and the files of its scan folder, and loads every extension they name, before it does anything
 * else. Run as root, a line that got into php.ini ran a site's library as root at every view of the PHP page (measured
 * on the VM: three loads as uid 0 for one save, one of them this page's {@code php -v}). None of these questions needs
 * root: php.ini and the extensions are readable by everyone, and the answers are about PHP itself.
 */
final class PhpCli {

    private PhpCli() {}

    /** {@code php <args>} of that PHP, as nobody: its output (stdout and stderr). */
    static Shell.Result run(PhpTarget t, Duration timeout, String... args) {
        return t.php(timeout, args);
    }
}
