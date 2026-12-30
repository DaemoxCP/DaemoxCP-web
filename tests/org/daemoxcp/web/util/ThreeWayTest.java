package org.daemoxcp.web.util;

import java.util.List;
import java.util.Random;

/**
 * A change of the panel's carried into a text somebody changed by hand (ThreeWay): what the administrator wrote stays, only the
 * panel's lines change, and where both changed the same ones nothing is guessed.
 */
public class ThreeWayTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static final String BASE = "server {\n    listen 443 ssl;\n    server_name a www.a;\n\n    location / {\n        try_files $uri =404;\n    }\n\n    error_log /a;\n}\n";

    static ThreeWay.Merged merge(String after, String theirs) { return ThreeWay.merge(BASE, after, theirs); }

    public static void main(String[] args) {
        String days = BASE.replace("=404;\n", "=404;\n        expires 30d;\n"), names = BASE.replace("a www.a", "a www.a shop.a");
        String own = BASE.replace("    location / {", "    client_max_body_size 200m;\n\n    location /api/ {\n        proxy_pass http://127.0.0.1:8080;\n    }\n\n    location / {");

        check("nobody changed it: the panel's new text", days.equals(merge(days, BASE).text()));
        check("the panel changes nothing: theirs as it is", own.equals(merge(BASE, own).text()));
        check("lines added by the panel, others by them: both", own.replace("=404;\n", "=404;\n        expires 30d;\n").equals(merge(days, own).text()));
        check("a line changed by the panel, others by them: both", own.replace("a www.a", "a www.a shop.a").equals(merge(names, own).text()));
        check("  and taken away again: theirs as it was", own.equals(ThreeWay.merge(names, BASE, own.replace("a www.a", "a www.a shop.a")).text()));

        ThreeWay.Merged m = merge(names, own.replace("a www.a", "a www.a *.a"));
        check("the same line changed by both: nothing done, the line said " + m.stuck(), m.text() == null && m.stuck().equals(List.of("server_name a www.a shop.a;")));
        check("  and the same change by both: nothing to do", names.equals(merge(names, names).text()));
        m = merge(BASE.replace("    error_log /a;\n", ""), own.replace("error_log /a;", "error_log /b;"));
        check("a line the panel takes away, which they changed: said " + m.stuck(), m.text() == null && m.stuck().equals(List.of("error_log /a;")));
        m = merge(days, BASE.replace("    location / {\n        try_files $uri =404;\n    }\n", ""));
        check("the panel's lines in a block they took away: said " + m.stuck(), m.text() == null && m.stuck().equals(List.of("expires 30d;")));

        String tabs = own.replace("    ", "\t").replace("server_name a www.a;", "server_name   a  www.a;   # mine");
        check("another indentation is no change, and stays theirs", tabs.replace("   # mine", "").replace("=404;\n", "=404;\n        expires 30d;\n")
                .equals(merge(days, tabs.replace("   # mine", "")).text()));
        check("both add lines at one point: both there", merge(days, BASE.replace("=404;\n", "=404;\n        autoindex on;\n")).text()
                .equals(BASE.replace("=404;\n", "=404;\n        autoindex on;\n        expires 30d;\n"))
                || merge(days, BASE.replace("=404;\n", "=404;\n        autoindex on;\n")).text().equals(BASE.replace("=404;\n", "=404;\n        expires 30d;\n        autoindex on;\n")));
        check("their lines at the very top and the very end", ("# mine\n" + days + "# end\n").equals(merge(days, "# mine\n" + BASE + "# end\n").text()));
        check("the panel's at the very top and the very end", ("# p\n" + own + "# q\n").equals(merge("# p\n" + BASE + "# q\n", own).text()));
        check("an empty text of theirs: said, never filled", merge(days, "").text() == null);

        // Any two changes in different places: the order in which they are made does not matter
        Random r = new Random(29);
        int same = 0, stuck = 0, tries = 4000;
        for (int n = 0; n < tries; n++) {
            List<String> base = new java.util.ArrayList<>();
            for (int i = 0; i < 14; i++) base.add("line " + (r.nextInt(4) == 0 ? r.nextInt(4) : 100 + i));
            int cut = 5 + r.nextInt(4);
            List<String> panel = new java.util.ArrayList<>(base), hand = new java.util.ArrayList<>(base), both = new java.util.ArrayList<>(base);
            int p = r.nextInt(cut - 3), h = cut + r.nextInt(14 - cut);
            String a = "panel " + n, b = "hand " + n;
            boolean set = r.nextBoolean();
            if (set) { hand.set(h, b); both.set(h, b); } else { hand.add(h, b); both.add(h, b); }
            if (r.nextBoolean()) { panel.set(p, a); both.set(p, a); } else { panel.add(p, a); both.add(p, a); }
            ThreeWay.Merged x = ThreeWay.merge(String.join("\n", base) + "\n", String.join("\n", panel) + "\n", String.join("\n", hand) + "\n");
            if (x.text() == null) stuck++;
            else if (x.text().equals(String.join("\n", both) + "\n")) same++;
        }
        check("two changes in different places of " + tries + " texts: both there, each where it was (" + same + ", refused " + stuck + ")", same == tries);

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
