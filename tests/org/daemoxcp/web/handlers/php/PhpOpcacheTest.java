package org.daemoxcp.web.handlers.php;

import java.nio.file.Files;
import java.nio.file.Path;
import org.json.JSONObject;

/**
 * OPcache's card (DaemoxCP Mail's pull request 354, MAIL-PARITY.md stage 6): php.ini's settings out of
 * opcache_get_configuration()'s directives, each a number, a yes or no or a short word, or left out; and no statistics.
 * Until 18/12/2026 the card showed the statistics of the panel's own php command, a cache born and gone with it
 * (0 scripts, 0 hits, started that very second: measured in a jail of the VM), as if they were PHP-FPM's.
 *
 * Runs anywhere: pure, and the sources.
 */
public class PhpOpcacheTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. The settings, as a jail's PHP 8.4 gives them (measured on the VM) ==");
        JSONObject measured = new JSONObject("{\"opcache.enable\":true,\"opcache.memory_consumption\":134217728,"
                + "\"opcache.interned_strings_buffer\":8,\"opcache.max_accelerated_files\":10000,\"opcache.validate_timestamps\":true,"
                + "\"opcache.revalidate_freq\":2,\"opcache.jit\":\"disable\",\"opcache.jit_buffer_size\":67108864,\"opcache.enable_cli\":true}");
        JSONObject s = PhpOpcache.settings(measured);
        check("memory 128 MB, strings 8 MB, 10000 scripts, timestamps checked every 2 s, JIT disable with 64 MB: " + s,
                s.getLong("memoryMb") == 128 && s.getLong("internedStringsMb") == 8 && s.getLong("maxFiles") == 10000
                        && s.getBoolean("validateTimestamps") && s.getLong("revalidateSeconds") == 2 && s.getString("jit").equals("disable")
                        && s.getLong("jitBufferMb") == 64 && s.length() == 7);

        System.out.println("\n== 2. A jail's php is the jail's root's: only numbers, yes or no, a short word ==");
        JSONObject odd = new JSONObject().put("opcache.memory_consumption", "128<b>").put("opcache.interned_strings_buffer", -8)
                .put("opcache.max_accelerated_files", 1.5).put("opcache.validate_timestamps", "1").put("opcache.revalidate_freq", JSONObject.NULL)
                .put("opcache.jit", "<img src=x>").put("opcache.jit_buffer_size", new JSONObject());
        check("none of them kept, each left out (the page shows -): " + PhpOpcache.settings(odd), PhpOpcache.settings(odd).isEmpty());
        check("  a number written as text left out too (\"134217728\"), never taken as 128 MB",
                PhpOpcache.settings(new JSONObject().put("opcache.memory_consumption", "134217728").put("opcache.max_accelerated_files", "10000")).isEmpty());
        check("  a JIT word longer than 16 letters left out", !PhpOpcache.settings(new JSONObject().put("opcache.jit", "a".repeat(17))).has("jit"));
        check("  no directives at all: nothing", PhpOpcache.settings(null).isEmpty() && PhpOpcache.settings(new JSONObject()).isEmpty());

        System.out.println("\n== 3. In the sources: no statistics asked or shown ==");
        String java = Files.readString(Path.of("src/main/java/org/daemoxcp/web/handlers/php/PhpOpcache.java"));
        String page = Files.readString(Path.of("src/main/resources/assets/pages/php-config.js"));
        check("PHP asked for the status only to know it is on, never for its memory or statistics",
                !java.contains("memory_usage") && !java.contains("opcache_statistics") && java.contains("opcache_get_configuration()['directives']"));
        check("the page shows none (hit rate, hits, cached scripts)",
                !page.contains("opcache_hit_rate") && !page.contains("num_cached_scripts") && !page.contains("Hit Rate"));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
