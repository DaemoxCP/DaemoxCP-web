package org.daemoxcp.web.handlers.system;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The options of my.cnf that MySQL 8.4 no longer knows, as the Updates page's MySQL row reads them
 * (SystemApi.directiveActive; UPDATES-LIKE-MAIL.md stage 5). On 21/12/2026, on a clone right after a restart, the row
 * once said that my.cnf had old_style_user_limits, which it never had; the check now decides by the number of lines
 * grep prints, not by its exit code alone.
 *
 * <ol>
 *   <li>an active option is found, written with '_' or '-', with '=' or as a switch, indented or not;</li>
 *   <li>a comment, a longer name that starts with it, a value that contains it: not an option;</li>
 *   <li>a missing file, or a folder in its place, is "not there", never an error that says "there".</li>
 * </ol>
 *
 * Run it on the VM (it runs grep):
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.system.MycnfOptionsTest
 */
public class MycnfOptionsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("mycnf-options");
        Path cnf = dir.resolve("my.cnf");
        Files.writeString(cnf, String.join("\n",
                "[mysqld]",
                "old_style_user_limits = 1",
                "  skip-host-cache",
                "expire_logs_days=3",
                "# show_old_temporals = ON",
                "language_extra = 1",
                "log_error = /var/log/avoid_temporal_upgrade.log",
                "default-authentication-plugin\t= mysql_native_password",
                ""));

        System.out.println("== 1. Active options");
        check("old_style_user_limits = 1", SystemApi.directiveActive("old_style_user_limits", cnf.toString()));
        check("skip-host-cache, indented, as a switch, asked as skip_host_cache", SystemApi.directiveActive("skip_host_cache", cnf.toString()));
        check("expire_logs_days=3, no spaces", SystemApi.directiveActive("expire_logs_days", cnf.toString()));
        check("default-authentication-plugin with a tab before '='", SystemApi.directiveActive("default_authentication_plugin", cnf.toString()));

        System.out.println("== 2. Not options");
        check("a comment", !SystemApi.directiveActive("show_old_temporals", cnf.toString()));
        check("a longer name that starts with it (language_extra)", !SystemApi.directiveActive("language", cnf.toString()));
        check("inside another option's value", !SystemApi.directiveActive("avoid_temporal_upgrade", cnf.toString()));
        check("not written at all", !SystemApi.directiveActive("keyring_file_data", cnf.toString()));

        System.out.println("== 3. Nothing to read");
        check("a missing file", !SystemApi.directiveActive("old_style_user_limits", dir.resolve("missing.cnf").toString()));
        check("a folder in place of the file", !SystemApi.directiveActive("old_style_user_limits", dir.toString()));

        Files.delete(cnf);
        Files.delete(dir);
        System.out.println(failed == 0 ? "ALL OK" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
