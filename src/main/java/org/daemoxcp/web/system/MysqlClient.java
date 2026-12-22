package org.daemoxcp.web.system;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The mysql client's command lines of the SQL import (29/11/2026, ROOT-REDUCTION.md stage 5): absolute programs, one
 * argument per option, no shell. Until then the import ran {@code /bin/sh -c "mysql ... -u <user> <db> < <file>"}; in
 * the work part a shell would have been a way to run anything, so the work part may start only these programs (Shell).
 *
 * <p>The connection: as the database's own user over TCP to 127.0.0.1 with TLS, presenting the client certificate and
 * checking the server's against the panel's CA (VERIFY_CA): so a REQUIRE X509 or REQUIRE SSL account authenticates and
 * the import stays confined to its database. The password is in an option file (MysqlOptionFile), first, as the client
 * wants it.
 */
public final class MysqlClient {

    private MysqlClient() {}

    public static final String MYSQL = "/usr/local/bin/mysql";
    public static final String MYSQLDUMP = "/usr/local/bin/mysqldump";
    public static final String PV = "/usr/local/bin/pv";

    /** A MySQL user or database as the panel makes them: checked again here, where they become arguments. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_$]{1,64}");

    static String checked(String name) {
        if (name == null || !NAME.matcher(name).matches()) throw new IllegalArgumentException("not a MySQL name: " + name);
        return name;
    }

    /**
     * The connection's part of every command: the option file, TCP and TLS, the user. With the account's own certificate
     * when it has one (MysqlAccountCert: the certificate and its key in one file, given as both; MYSQL-ACCOUNT-CERTS.md),
     * the server checked against the CA's copy beside it; without one (an open account while the switch is off, or no CA
     * of the panel's), TLS checked against the CA in the folder, no certificate.
     */
    static List<String> connection(String optionFileOption, String user) {
        String u = checked(user);
        java.nio.file.Path own = MysqlAccountCert.client(u);
        List<String> a = new ArrayList<>(List.of(MYSQL, optionFileOption, "-h", "127.0.0.1", "-P", "3306", "--protocol=TCP", "--ssl-mode=VERIFY_CA"));
        if (java.nio.file.Files.isRegularFile(own, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            a.addAll(List.of("--ssl-ca=" + MysqlAccountCert.ca(u), "--ssl-cert=" + own, "--ssl-key=" + own));
        else
            a.add("--ssl-ca=" + MysqlSslDir.path().resolve("ca-cert.pem"));
        a.addAll(List.of("-u", u));
        return a;
    }

    /** {@code SELECT 1} in the database: does the user authenticate with the certificate? */
    public static List<String> probe(String optionFileOption, String user, String database) {
        List<String> a = connection(optionFileOption, user);
        a.addAll(List.of(checked(database), "-e", "SELECT 1"));
        return a;
    }

    /** The import itself, the SQL on its standard input: binary data, utf8mb4, going on after an error. */
    public static List<String> importInto(String optionFileOption, String user, String database) {
        List<String> a = connection(optionFileOption, user);
        a.addAll(List.of("--binary-mode=1", "--default-character-set=utf8mb4", "--force", checked(database)));
        return a;
    }

    /** The database's size while it is imported, for the progress when pv cannot be used. */
    public static List<String> size(String optionFileOption, String user, String database) {
        List<String> a = connection(optionFileOption, user);
        a.addAll(List.of("-N", "-e", "SELECT IFNULL(SUM(data_length + index_length), 0) FROM information_schema.TABLES WHERE table_schema = '"
                + checked(database) + "'"));
        return a;
    }

    /** pv on the file: the percentage on its standard error, the bytes on its standard output. */
    public static List<String> pv(Path file) {
        return List.of(PV, "-f", "-n", file.toString());
    }

    /** True if a line of the file starts with DELIMITER (stored routines: then no pv, as before). */
    public static boolean hasDelimiterLine(Path file) throws IOException {
        try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.ISO_8859_1)) {
            String line;
            while ((line = r.readLine()) != null) if (line.startsWith("DELIMITER")) return true;
        }
        return false;
    }

    /** Whether a program of these is there to run. */
    public static boolean available(String program) {
        return Files.isExecutable(Path.of(program));
    }
}
