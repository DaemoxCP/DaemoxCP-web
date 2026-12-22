package org.daemoxcp.web.system;

import java.time.Duration;
import java.util.function.BooleanSupplier;

/**
 * Whether the kernel has IPv6 (26/11/2026): the sites' files listen on {@code [::]:443} too when it has (SiteConfig's
 * template; until then every file said {@code listen 443 ssl;} alone, IPv4 only, and a visitor or Cloudflare reaching
 * a site over IPv6 got "connection refused", Cloudflare's error 521). The files on the server got the line at the start;
 * since VHOST-OVERHAUL.md stage 2 the start draws them from the template (SiteConfig.ensureAtBoot).
 */
public final class VhostIpv6 {

    // A variable only so that the tests can use a fake kernel.
    static BooleanSupplier kernelHasIpv6 = VhostIpv6::inet6;

    private VhostIpv6() {}

    /** True when the kernel has IPv6 (FreeBSD's GENERIC kernel does). */
    public static boolean available() {
        return kernelHasIpv6.getAsBoolean();
    }

    private static boolean inet6() {
        return "1".equals(org.daemoxcp.web.util.Shell.run(Duration.ofSeconds(5), "/sbin/sysctl", "-n", "kern.features.inet6").outputTrim());
    }
}
