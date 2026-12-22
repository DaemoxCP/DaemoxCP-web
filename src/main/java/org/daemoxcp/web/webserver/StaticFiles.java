package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.regex.Pattern;

/**
 * Serves the interface resources from inside the jar: Bootstrap and its bundle, and DaemoxCP Web's icons
 * ({@code /vendor/}), Font Awesome with its webfonts ({@code /fa/}) and CodeMirror
 * ({@code /cm/}), and the panel's own scripts and styles ({@code /assets/}, Assets). The first three used to come
 * from cdn.jsdelivr.net and cdnjs.cloudflare.com: it was
 * enough for the server not to reach the network for the panel to show up without styles
 * and without icons, and the CSP had to stay open towards two external domains.
 * <p>
 * No authentication is needed: they are the same files that the login page must be able
 * to load before anyone has logged in.
 */
public class StaticFiles implements HttpHandler {
    /** A path segment: no "/", no "." or ".." on their own. */
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]{0,63}");

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String resource = resourceFor(path);
        if (resource == null) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
        }

        byte[] data;
        try (InputStream in = StaticFiles.class.getResourceAsStream(resource)) {
            if (in == null) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            data = in.readAllBytes();
        }

        exchange.getResponseHeaders().set("Content-Type", typeOf(resource));
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        // The content changes only when the jar changes: it can be cached for a long time. The panel's own files carry
        // the fingerprint of their content in the address (?v=, Assets.url): with it they never change, without it
        // the browser asks again every time.
        boolean asset = path.startsWith("/assets/");
        String query = exchange.getRequestURI().getRawQuery();
        exchange.getResponseHeaders().set("Cache-Control", !asset ? "public, max-age=604800"
                : query != null && query.startsWith("v=") ? "public, max-age=31536000, immutable" : "no-cache");
        exchange.sendResponseHeaders(200, data.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(data);
        }
    }

    /**
     * Translates the requested path into the name of the resource inside the jar, or
     * returns null if it is not one of the resources we want to serve. It is a list
     * of what may be requested, not of what is forbidden: whatever does not appear
     * here does not exist.
     */
    static String resourceFor(String path) {
        if (path == null) return null;
        String[] parts = path.split("/", -1);
        // `parts[0]` is empty because the path starts with "/"
        if (parts.length < 3 || !parts[0].isEmpty()) return null;
        for (int i = 1; i < parts.length; i++) {
            if (!SEGMENT.matcher(parts[i]).matches()) return null;
        }
        String root = parts[1];
        int levels = parts.length - 2;   // how many segments after the root
        boolean allowed = switch (root) {
            case "vendor" -> levels == 1;
            case "fa"     -> levels == 2 && (parts[2].equals("css") || parts[2].equals("webfonts"));
            case "cm"     -> (levels == 2 || levels == 3)
                             && (parts[2].equals("lib") || parts[2].equals("mode")
                                 || parts[2].equals("addon") || parts[2].equals("theme"));
            // The panel's own files: a name of Assets (a file, or a file in pages/), nothing else.
            case "assets" -> org.daemoxcp.web.content.Assets.NAME.matcher(path.substring("/assets/".length())).matches();
            default       -> false;
        };
        return allowed ? path : null;
    }

    private static String typeOf(String resource) {
        if (resource.endsWith(".css"))   return "text/css; charset=UTF-8";
        if (resource.endsWith(".js"))    return "application/javascript; charset=UTF-8";
        if (resource.endsWith(".woff2")) return "font/woff2";
        if (resource.endsWith(".woff"))  return "font/woff";
        if (resource.endsWith(".ttf"))   return "font/ttf";
        // The pages' icon and the mark (vendor/favicon.svg, vendor/mark.svg): files of our own, drawings without scripts
        // (BrandIconsTest).
        if (resource.endsWith(".svg"))   return "image/svg+xml";
        // The icon of a panel added to an iPhone's or iPad's home screen (vendor/apple-touch-icon.png).
        if (resource.endsWith(".png"))   return "image/png";
        return "application/octet-stream";
    }
}
