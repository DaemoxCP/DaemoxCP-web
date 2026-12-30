package org.daemoxcp.web.content;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

/**
 * DaemoxCP Web's logo in the panel (MAIL-PARITY.md stage 10, as DaemoxCP Mail's of 16/12/2026): the browser tab's icon,
 * the home screen icon of an iPhone or iPad, the mark in the menu and on the sign-in page, and the README's title.
 *
 *  1. The jar carries vendor/favicon.svg, vendor/mark.svg and vendor/apple-touch-icon.png (a PNG of 180 x 180).
 *  2. The SVGs are drawings only: no script, no event handler, no link or image from elsewhere, no style sheet
 *     (they are public and served from the panel's own origin).
 *  3. StaticFiles serves them with their types (image/svg+xml, image/png), and only from vendor/ itself.
 *  4. Every page's head (Pages.head, and the sign-in page, which has its own) links both icons; the menu (Layout,
 *     both places) and the sign-in page show the mark as a decorative image (alt="", the name follows it); the server
 *     icon of before is gone from those places.
 *  5. The README's title is the logo, light and dark, from files in the repository, with the product's name as alt.
 *
 * Anywhere (it reads the jar and the sources), from the project root:
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.content.BrandIconsTest
 */
public class BrandIconsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static byte[] resource(String name) throws Exception {
        try (InputStream in = BrandIconsTest.class.getResourceAsStream(name)) {
            return in == null ? null : in.readAllBytes();
        }
    }

    /**
     * The horns stop where the card begins: their mask hides the whole card, not its outline alone. Until 28/12/2026 it
     * hid the outline only, and the horns' feet, inside the card, showed through the lines cut in it (the first of the three dots was cut).
     */
    static final Pattern HORNS_BEHIND = Pattern.compile("<mask id=\"hweb\"[^>]*><rect width=\"64\" height=\"64\" fill=\"#fff\"/>"
            + "<rect x=\"10\" y=\"22\" width=\"44\" height=\"31\" rx=\"4.5\" fill=\"#000\" stroke=\"#000\" stroke-width=\"2.6\"/></mask>");

    /** What a drawing must not have: anything that runs, links elsewhere or brings a style sheet. */
    static final Pattern NOT_A_DRAWING = Pattern.compile(
            "(?i)<script|\\son[a-z]+\\s*=|href\\s*=|<image|<foreignObject|<style|@import|url\\((?!#)|javascript:|<!ENTITY|<!DOCTYPE");

    static final String ICON = "<link rel=\"icon\" type=\"image/svg+xml\" href=\"/vendor/favicon.svg\">";
    static final String TOUCH = "<link rel=\"apple-touch-icon\" href=\"/vendor/apple-touch-icon.png\">";

    public static void main(String[] args) throws Exception {
        System.out.println("== 1. The files in the jar ==");
        byte[] favicon = resource("/vendor/favicon.svg"), mark = resource("/vendor/mark.svg"), touch = resource("/vendor/apple-touch-icon.png");
        check("vendor/favicon.svg, vendor/mark.svg, vendor/apple-touch-icon.png", favicon != null && mark != null && touch != null);
        if (touch != null) {
            boolean png = touch.length > 24 && (touch[0] & 0xff) == 0x89 && touch[1] == 'P' && touch[2] == 'N' && touch[3] == 'G';
            int w = png ? ((touch[16] & 0xff) << 24) | ((touch[17] & 0xff) << 16) | ((touch[18] & 0xff) << 8) | (touch[19] & 0xff) : -1;
            int h = png ? ((touch[20] & 0xff) << 24) | ((touch[21] & 0xff) << 16) | ((touch[22] & 0xff) << 8) | (touch[23] & 0xff) : -1;
            check("the home screen icon is a PNG of 180 x 180 (" + w + " x " + h + ")", png && w == 180 && h == 180);
        }

        System.out.println("== 2. Drawings only ==");
        for (String name : List.of("favicon.svg", "mark.svg")) {
            byte[] bytes = resource("/vendor/" + name);
            String svg = bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
            check(name + ": an SVG, nothing but shapes (no script, handler, link, image or style)",
                    svg.startsWith("<svg xmlns=\"http://www.w3.org/2000/svg\"") && !NOT_A_DRAWING.matcher(svg).find());
            check(name + ": the horns wholly behind the card", HORNS_BEHIND.matcher(svg).find());
        }
        String markSvg = mark == null ? "" : new String(mark, StandardCharsets.UTF_8);
        check("the mark is DaemoxCP Web's (the browser window with </>), not the mail's envelope",
                markSvg.contains("id=\"hweb\"") && !markSvg.contains("hmail"));

        System.out.println("== 3. Served with their types, from vendor/ only ==");
        Class<?> files = Class.forName("org.daemoxcp.web.webserver.StaticFiles");
        Method typeOf = files.getDeclaredMethod("typeOf", String.class);
        typeOf.setAccessible(true);
        Method resourceFor = files.getDeclaredMethod("resourceFor", String.class);
        resourceFor.setAccessible(true);
        check("favicon.svg and mark.svg as image/svg+xml, apple-touch-icon.png as image/png",
                "image/svg+xml".equals(typeOf.invoke(null, "/vendor/favicon.svg"))
                        && "image/svg+xml".equals(typeOf.invoke(null, "/vendor/mark.svg"))
                        && "image/png".equals(typeOf.invoke(null, "/vendor/apple-touch-icon.png")));
        check("the other types as before (css, js, woff2, anything else)",
                "text/css; charset=UTF-8".equals(typeOf.invoke(null, "/vendor/bootstrap.min.css"))
                        && "application/javascript; charset=UTF-8".equals(typeOf.invoke(null, "/vendor/bootstrap.bundle.min.js"))
                        && "font/woff2".equals(typeOf.invoke(null, "/fa/webfonts/fa-solid-900.woff2"))
                        && "application/octet-stream".equals(typeOf.invoke(null, "/vendor/x.properties")));
        check("the three icons are files of vendor/", "/vendor/mark.svg".equals(resourceFor.invoke(null, "/vendor/mark.svg"))
                && "/vendor/favicon.svg".equals(resourceFor.invoke(null, "/vendor/favicon.svg"))
                && "/vendor/apple-touch-icon.png".equals(resourceFor.invoke(null, "/vendor/apple-touch-icon.png")));
        boolean outside = true;
        for (String path : List.of("/vendor/../vendor/mark.svg", "/vendor/sub/mark.svg", "/mark.svg", "/vendor/.mark.svg",
                "/build-info.properties", "/vendor/..", "/pages/../vendor/mark.svg"))
            if (resourceFor.invoke(null, path) != null) { outside = false; System.out.println("    served: " + path); }
        check("a name with a folder, outside vendor/ or with dots of its own: not a file", outside);

        System.out.println("== 4. The pages ==");
        String head = (String) invoke(Pages.class, "head", "home");
        check("Pages.head: the tab's icon and the home screen icon", head.contains(ICON) && head.contains(TOUCH));
        String signIn = Files.readString(Path.of("src/main/resources/pages/sign-in.html"));
        check("the sign-in page (its own head): the tab's icon and the home screen icon", signIn.contains(ICON) && signIn.contains(TOUCH));
        int heads = 0, own = 0;
        try (var s = Files.list(Path.of("src/main/resources/pages"))) {
            for (Path p : (Iterable<Path>) s.filter(f -> f.toString().endsWith(".html"))::iterator) {
                String html = Files.readString(p);
                if (!html.contains("<head>")) continue;
                if (html.contains("{{HEAD:")) heads++;
                else if (html.contains(ICON) && html.contains(TOUCH)) own++;
                else System.out.println("    without the icons: " + p.getFileName());
            }
        }
        check("every page with a head has the icons (" + heads + " through Pages.head, " + own + " with its own)", heads > 20 && own >= 1
                && heads + own == countHeads());
        String layout = Files.readString(Path.of("src/main/java/org/daemoxcp/web/content/Layout.java"));
        String markInMenu = "<img src=\"/vendor/mark.svg\" alt=\"\" class=\"sidebar-mark\" width=\"28\" height=\"28\">{{t:brand.name}}";
        check("the menu, in both places (the narrow screen's and the wide one's), the mark before the name, decorative",
                layout.split(Pattern.quote(markInMenu), -1).length == 3);
        check("the server icon of before is gone from the menu", !layout.contains("<i class=\"fas fa-server\" aria-hidden=\"true\"></i>{{t:brand.name}}"));
        check("the sign-in page: the mark above the name, decorative",
                signIn.contains("<div class=\"login-logo\"><img src=\"/vendor/mark.svg\" alt=\"\" class=\"brand-mark\" width=\"72\" height=\"72\"></div>"));
        check("the sign-in page: no icon font left in the logo", !signIn.contains("login-logo\"><i "));
        String css = Files.readString(Path.of("src/main/resources/assets/panel.css"));
        String frameCss = Files.readString(Path.of("src/main/resources/assets/frame.css"));
        check("the marks' sizes in the shared styles (.sidebar-mark, .brand-mark)",
                css.contains(".sidebar-mark {") && frameCss.contains(".brand-mark {"));

        System.out.println("== 5. The README ==");
        for (String readme : List.of("README.md", "README.it.md")) {
            String text = Files.readString(Path.of(readme));
            check(readme + ": the title is the logo, light and dark, with the name as alt",
                    text.contains("srcset=\"docs/images/daemoxcp-web-logo-dark.svg\"")
                            && text.contains("src=\"docs/images/daemoxcp-web-logo-light.svg\" alt=\"DaemoxCP Web\""));
        }
        for (String logo : List.of("docs/images/daemoxcp-web-logo-light.svg", "docs/images/daemoxcp-web-logo-dark.svg")) {
            Path p = Path.of(logo);
            String svg = Files.exists(p) ? Files.readString(p) : "";
            check(logo + ": there, a drawing and its name only", !svg.isEmpty() && !NOT_A_DRAWING.matcher(svg).find()
                    && svg.contains(">Daemox<") && svg.contains(">Web<"));
            check(logo + ": the horns wholly behind the card", HORNS_BEHIND.matcher(svg).find());
        }

        System.out.println(failed == 0 ? "\nALL PASSED" : "\nFAILED: " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    /** The pages of src/main/resources/pages that have a head of their own. */
    static int countHeads() throws Exception {
        try (var s = Files.list(Path.of("src/main/resources/pages"))) {
            int n = 0;
            for (Path p : (Iterable<Path>) s.filter(f -> f.toString().endsWith(".html"))::iterator)
                if (Files.readString(p).contains("<head>")) n++;
            return n;
        }
    }

    static Object invoke(Class<?> c, String name, String arg) throws Exception {
        Method m = c.getDeclaredMethod(name, String.class);
        m.setAccessible(true);
        return m.invoke(null, arg);
    }
}
