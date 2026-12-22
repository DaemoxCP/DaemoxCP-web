package org.daemoxcp.web.system;

/**
 * The product name, in one place only, in the three forms needed on the server.
 *
 * <p>The panel has been called DaemoxCP Web since 17/11/2026 (before, FreeBSD Web Panel, "webpanel" on disk).
 * The name seen by whoever uses the panel is in the language files (brand.name); here are the technical ones, not translated:
 * <ul>
 *   <li>{@link #NAME}: in the log lines, in the signatures of the files written by the panel, in the User-Agents;</li>
 *   <li>{@link #SLUG}: where the hyphen can be used, that is folders, files, the jar, the logs;</li>
 *   <li>{@link #ID}: where the hyphen cannot be used, that is the rc.d service and its variables.</li>
 * </ul>
 */
public final class Product {

    public static final String NAME = "DaemoxCP Web";
    public static final String SLUG = "daemoxcp-web";
    public static final String ID = "daemoxcp_web";
    /** The signature of the files that the panel writes in full. */
    public static final String WRITTEN = "Written by " + NAME;

    private Product() {}
}
