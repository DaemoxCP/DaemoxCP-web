package org.daemoxcp.web.system;

import org.daemoxcp.web.i18n.I18n;

import java.util.Map;

/**
 * A PHP version's jail updated as a step of a job (UPDATES-LIKE-MAIL.md, stage 3): its FreeBSD brought to the server's
 * patch level and its packages upgraded, with a ZFS snapshot first and the jail put back to it when PHP-FPM or a site
 * does not answer after (JailUpdates.update, which the jail's own action runs too). "Update everything" runs one such
 * step per jail, after the server's FreeBSD: a jail is never patched beyond the server. The step does not close the
 * job; the caller holds the package turn.
 */
public final class JailSteps {

    private JailSteps() {}

    /** The jail of this PHP version updated, as a step: its status set, its end not written. */
    public static void step(UpdateJob j, String version) {
        j.status = "running";
        j.write("=== " + I18n.tr("server.jailStep.title", Map.of("v", version)) + " ===");
        Map<String, Boolean> before = JobSnapshot.servicesState();
        String why = JailUpdates.update(version, j::write);
        if (why != null) {
            j.fail(I18n.tr("server.jailUpdates.notDone", Map.of("why", why)));
            return;
        }
        // The server's services as before: a jail's update touches none of them, and the step says it
        j.write(I18n.tr("server.packageJobs.servicesAfter"));
        if (PackageJobs.fallenServices(j, before)) {
            j.fail(I18n.tr("server.packageJobs.serviceFell"));
            return;
        }
        j.complete(I18n.tr("server.jailUpdates.updated", Map.of("v", version)));
        j.write(j.outcome);
    }

    /**
     * The catalogue of each running PHP jail downloaded, as part of the updates search, by the job that holds the
     * package turn (CatalogRefresh would ask for the turn again). The versions whose catalogue could not be downloaded.
     */
    public static java.util.List<String> refreshCatalogues(UpdateJob j) {
        java.util.List<String> left = new java.util.ArrayList<>();
        for (String v : PhpJails.present()) {
            if (PhpJails.pkgName(v) == null || !PhpJails.running(v)) continue;
            j.write("    " + I18n.tr("server.jailStep.title", Map.of("v", v)));
            if (j.run("pkg -j \"$1\" update 2>&1", CatalogRefresh.LIMIT_SECONDS, null, PhpJails.jailName(v)) != 0) left.add(v);
        }
        return left;
    }
}
