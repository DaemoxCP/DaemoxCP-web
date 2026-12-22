package org.daemoxcp.web.system;

import org.json.JSONObject;

import java.nio.file.Path;

/**
 * A second process for UpdateJobTest: it takes the package turn in a test folder, says so, and holds it until it is
 * killed or two minutes pass. Without its folder it does nothing (a suite that runs every class with a main must not
 * take a turn).
 *
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.PackageTurnHolder <test folder>
 */
public final class PackageTurnHolder {

    private PackageTurnHolder() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.out.println("Usage: PackageTurnHolder <test folder>   (a helper of UpdateJobTest; nothing done)");
            return;
        }
        Path d = Path.of(args[0]);
        PackageQueue.list = d.resolve("panel-maintenance-locks");
        PackageQueue.turnLock = d.resolve("package-turn.lock");
        PackageQueue.snapshot = () -> new JSONObject().put("inventory", new JSONObject().put("nginx", "1.28.0"));
        String busy = PackageQueue.take("holder-1", "held by the second process");
        System.out.println(busy == null ? "HELD" : "NOT HELD: " + busy);
        System.out.flush();
        if (busy == null) Thread.sleep(120_000);
    }
}
