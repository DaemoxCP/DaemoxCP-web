package org.daemoxcp.web.system;

import org.daemoxcp.web.scripts.MysqlScript;

import java.util.List;

/**
 * MySQL only from this machine, without the X protocol (MysqlListen).
 *
 *  1. the my.cnf the installer wrote until 24/11/2026 (bind-address = 0.0.0.0 under "# Network") becomes 127.0.0.1,
 *     mysqlx = OFF is added inside [mysqld], every other line stays as it was, and a second pass changes nothing;
 *  2. a choice stays: bind-address = 0.0.0.0 written otherwise (by hand, or by the Remote connections switch after
 *     the move) is not touched, and neither is an X protocol option already there (mysqlx, skip-mysqlx, loose-...);
 *  3. a my.cnf without bind-address gets 127.0.0.1, one without [mysqld] gets the section, no my.cnf gets a new one;
 *  3b. secure-file-priv = NULL (29/11/2026, L4): added when [mysqld] says nothing of it, a value written stays;
 *  4. the installer and this class agree: the my.cnf MysqlScript writes now needs no change, and it is local only;
 *  5. what PfPolicy reads: bind-address, port, and whether the address keeps MySQL on this machine.
 *
 * It can be run from anywhere:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.MysqlListenTest
 */
public class MysqlListenTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** The VM's my.cnf on 24/11/2026, written by the installer of build 121. */
    static final String OLD_INSTALLER = """
            [mysqld]
            # Network
            bind-address = 0.0.0.0
            port = 3306

            # SSL Configuration
            ssl-ca=/home/panel/configurations_files/mysql/ssl/ca-cert.pem
            require_secure_transport = OFF

            # Connection optimizations
            max_connections = 500
            log_error = /var/log/mysql/error.log
            character-set-server = utf8mb4

            [client]
            default-character-set = utf8mb4
            """;

    public static void main(String[] args) {
        System.out.println("1. the installer's old default");
        String moved = MysqlListen.harden(OLD_INSTALLER);
        check("it changes", moved != null);
        List<String> before = List.of(OLD_INSTALLER.split("\n", -1));
        List<String> after = List.of(moved.split("\n", -1));
        check("bind-address is 127.0.0.1", MysqlListen.bindAddress(moved).equals("127.0.0.1"));
        check("the comment above it is the new one", after.get(1).equals(MysqlListen.NETWORK_COMMENT)
                && after.get(2).equals("bind-address = 127.0.0.1"));
        int mysqlx = after.indexOf("mysqlx = OFF");
        int client = after.indexOf("[client]");
        check("mysqlx = OFF inside [mysqld], before [client]", mysqlx > 0 && mysqlx < client);
        int filePriv = after.indexOf("secure-file-priv = NULL");
        check("secure-file-priv = NULL inside [mysqld], under its comment, before [client]", filePriv > 0 && filePriv < client
                && after.get(filePriv - 1).equals(MysqlListen.SECURE_FILE_PRIV_COMMENT));
        check("four lines more, nothing else", after.size() == before.size() + 4);
        boolean others = true;
        for (String l : before)
            if (!l.equals("# Network") && !l.equals("bind-address = 0.0.0.0") && !after.contains(l)) others = false;
        check("every other line is still there", others);
        check("the [client] section is untouched", moved.endsWith("[client]\ndefault-character-set = utf8mb4\n"));
        check("a second pass changes nothing", MysqlListen.harden(moved) == null);

        System.out.println("2. a choice stays");
        String byHand = "[mysqld]\nbind-address = 0.0.0.0\nport = 3306\n";
        String r = MysqlListen.harden(byHand);
        check("0.0.0.0 without the installer's comment stays", r != null && MysqlListen.bindAddress(r).equals("0.0.0.0"));
        check("only mysqlx and secure-file-priv are added", r != null && r.contains("mysqlx = OFF") && r.contains("\nsecure-file-priv = NULL")
                && r.split("\n").length == byHand.split("\n").length + 4);
        String switched = moved.replace("bind-address = 127.0.0.1", "bind-address = 0.0.0.0");
        check("the switch turned on after the move: left alone", MysqlListen.harden(switched) == null);
        check("0.0.0.0 under another comment stays", MysqlListen.harden("[mysqld]\n# Network for the replicas\nbind-address = 0.0.0.0\nmysqlx = OFF\n"
                + "secure-file-priv = NULL\n") == null);
        check("the old comment with another address stays", MysqlListen.harden("[mysqld]\n# Network\nbind-address = 10.0.0.5\nmysqlx = OFF\n"
                + "secure-file-priv = NULL\n") == null);
        for (String x : List.of("mysqlx = ON", "skip-mysqlx", "loose_mysqlx = 0", "mysqlx_bind_address = 127.0.0.1"))
            check("'" + x + "' counts as a choice on the X protocol",
                    MysqlListen.harden("[mysqld]\nbind-address = 127.0.0.1\n" + x + "\nsecure-file-priv = NULL\n") == null);
        check("an option in another section does not count",
                MysqlListen.harden("[client]\nbind-address = 127.0.0.1\n[mysqld]\nport = 3306\n") != null);
        check("a commented option does not count",
                MysqlListen.harden("[mysqld]\n# bind-address = 127.0.0.1\nmysqlx = OFF\n").contains("\nbind-address = 127.0.0.1"));

        System.out.println("3. what is missing is added");
        String noBind = MysqlListen.harden("[mysqld]\nport = 3306\nmysqlx = OFF\n");
        check("no bind-address: 127.0.0.1 added", noBind != null && MysqlListen.bindAddress(noBind).equals("127.0.0.1"));
        String noSection = MysqlListen.harden("[client]\nport = 3306\n");
        check("no [mysqld]: the section is added at the end", noSection != null
                && noSection.startsWith("[client]\nport = 3306\n\n[mysqld]\n") && MysqlListen.bindAddress(noSection).equals("127.0.0.1"));
        String none = MysqlListen.harden(null);
        check("no my.cnf: a new one, local, without X protocol, without SQL files", none != null && none.startsWith("[mysqld]\n")
                && MysqlListen.bindAddress(none).equals("127.0.0.1") && none.contains("mysqlx = OFF")
                && none.contains("\nsecure-file-priv = NULL\n") && MysqlListen.harden(none) == null);

        System.out.println("3b. secure-file-priv");
        String local = "[mysqld]\nbind-address = 127.0.0.1\nmysqlx = OFF\n";
        String added = MysqlListen.harden(local);
        check("[mysqld] says nothing of it: NULL added under its comment, and only that", added != null
                && added.equals(local + MysqlListen.SECURE_FILE_PRIV_COMMENT + "\nsecure-file-priv = NULL\n"));
        check("  then nothing more to do", MysqlListen.harden(added) == null);
        for (String x : List.of("secure-file-priv = /var/db/mysql_secure", "secure_file_priv = \"\"", "loose-secure-file-priv = NULL"))
            check("'" + x + "' written by hand stays", MysqlListen.harden(local + x + "\n") == null);
        check("in [client] it does not count", MysqlListen.harden(local + "[client]\nsecure-file-priv = NULL\n") != null);
        check("commented it does not count", MysqlListen.harden(local + "# secure-file-priv = /tmp\n") != null);

        System.out.println("4. the installer and MysqlListen agree");
        String script = new MysqlScript().getScriptContent();
        int a = script.indexOf("<<'MYCNF'\n"), b = script.indexOf("\nMYCNF\n");
        String written = a < 0 || b < 0 ? null : script.substring(a + "<<'MYCNF'\n".length(), b + 1);
        check("the installer writes a my.cnf", written != null && written.startsWith("[mysqld]\n"));
        check("it is local only", written != null && MysqlListen.isLocal(MysqlListen.bindAddress(written)));
        check("it needs no change at the first start", written != null && MysqlListen.harden(written) == null);
        check("no bind-address = 0.0.0.0 in the installer", !script.contains("bind-address = 0.0.0.0"));

        String chosen = "[mysqld]\nbind-address = 192.0.2.5\nmysqlx = ON\nsecure-file-priv = /tmp\n[client]\nbind-address = 192.0.2.5\n";
        check("values written by hand are shown beside the panel's, and stay until asked otherwise", MysqlListen.harden(chosen) == null && MysqlListen.panels(chosen)
                .equals("[mysqld]\nbind-address = 127.0.0.1\nmysqlx = OFF\nsecure-file-priv = NULL\n[client]\nbind-address = 192.0.2.5\n"));
        String page = chosen.replace("[mysqld]\nbind-address = 192.0.2.5", "[mysqld]\nbind-address = 0.0.0.0").replace("= ON", "= OFF").replace("/tmp", "\"/var/db/mysql_secure\"");
        check("  the page's own opening and the package's folder are nobody's by hand", MysqlListen.panels(page).equals(page) && MysqlListen.panels(written).equals(written)
                && MysqlListen.panels(page.replace("0.0.0.0", MysqlListen.bindFor(true))).equals(page.replace("0.0.0.0", MysqlListen.bindFor(true))));

        System.out.println("5. what PfPolicy reads");
        check("port 3306 when not written", MysqlListen.port("[mysqld]\nbind-address = 0.0.0.0\n") == 3306);
        check("port 3307 when written", MysqlListen.port("[mysqld]\nport = 3307\n") == 3307);
        check("a port out of range is 3306", MysqlListen.port("[mysqld]\nport = 99999\n") == 3306);
        check("127.0.0.1, ::1, localhost are local", MysqlListen.isLocal("127.0.0.1") && MysqlListen.isLocal("::1")
                && MysqlListen.isLocal("localhost"));
        check("0.0.0.0, *, :: and an address are not", !MysqlListen.isLocal("0.0.0.0") && !MysqlListen.isLocal("*")
                && !MysqlListen.isLocal("::") && !MysqlListen.isLocal("192.0.2.10") && !MysqlListen.isLocal(""));
        check("the last bind-address of [mysqld] counts, as for MySQL",
                MysqlListen.bindAddress("[mysqld]\nbind-address = 127.0.0.1\nbind-address = 0.0.0.0\n").equals("0.0.0.0"));

        System.out.println(failed == 0 ? "ALL OK" : "FAILED: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }
}
