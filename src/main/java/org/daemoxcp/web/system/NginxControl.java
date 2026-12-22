package org.daemoxcp.web.system;

import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * nginx's test and graceful reload as the site code outside this package runs them (VHOST-OVERHAUL.md stage 1): the
 * handlers keep no state a request could write (HandlerStateTest), so their tests replace these. Both go through
 * VirtualHost's nginx, the one place that runs the commands.
 */
public final class NginxControl {

    private NginxControl() {}

    /** {@code nginx -t} on the server's configuration: null when nginx takes it, otherwise what nginx said. */
    public static volatile Supplier<String> test = () -> {
        VirtualHost.Outcome o = VirtualHost.nginx.probe();
        if (o.ok()) return null;
        String out = o.output() == null ? "" : o.output().strip();
        return out.isEmpty() ? "nginx -t failed" : out.length() > 600 ? out.substring(out.length() - 600) : out;
    };

    /** A graceful reload ({@code service nginx reload}): true when it went. */
    public static volatile BooleanSupplier reload = () -> VirtualHost.nginx.reload().ok();
}
