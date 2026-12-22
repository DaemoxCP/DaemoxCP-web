package org.daemoxcp.web.security;

import java.nio.file.Path;

/** What the tests of other packages need from this one's package-private parts. */
public final class TestHooks {
    private TestHooks() {}

    /** The secrets file in that folder instead of the panel's. */
    public static void secretsIn(Path dir) { PanelSecrets.dir = dir; }

    /** The code limits back to zero, as after their windows. */
    public static void resetCodeLimits() { LoginCodes.resetLimits(); }
}
