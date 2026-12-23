package org.daemoxcp.web.handlers.system;

import org.daemoxcp.web.i18n.I18n;
import org.daemoxcp.web.system.SignedPlans;
import org.daemoxcp.web.system.UpdateJob;
import org.daemoxcp.web.webserver.Routes;
import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * "Update everything" (UPDATES-LIKE-MAIL.md, stage 4; DaemoxCP Mail's EverythingUpdate):
 *
 * <ol>
 *   <li>Which steps run: the fixed order (FreeBSD, the packages nobody protects, the families, the jails), FreeBSD and
 *   the other packages once, a family once (php84 and its extensions are one), a jail once and only one that is here,
 *   valid names, fingerprints and approved changes; the family of a package.</li>
 *   <li>The chain for real, with scripts in place of FreeBSD's programs: the first step that does not go well stops the
 *   job, which names it and the steps not started, and runs nothing after; one that goes well is said with FreeBSD's
 *   outcome kept; the changes shown no longer counted once the job is over.</li>
 *   <li>The actions: no confirmation, more steps or approved changes than allowed, refused before anything; the actions
 *   that only read declared as reading, the others changing.</li>
 * </ol>
 *
 * Usage: java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.handlers.system.UpdateEverythingTest
 */
public class UpdateEverythingTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  ok   " : "  NO   ") + what);
        if (!ok) failed++;
    }

    static final String SIG = "0123456789abcdef";

    static UpdateEverything.Step st(String kind, String name, String signature) {
        return new UpdateEverything.Step(kind, name, signature);
    }

    static boolean ok(List<UpdateEverything.Step> steps) {
        return UpdateEverything.problem(steps, Map.of("nginx", "1.28.1"), List.of("8.3", "8.4")) == null;
    }

    static void set(String field, Object value) throws Exception {
        Field f = Class.forName("org.daemoxcp.web.system.OsPatchSteps").getDeclaredField(field);
        f.setAccessible(true);
        f.set(null, value);
    }

    public static void main(String[] args) throws Exception {
        // The jobs' logs in a folder of the test's own, before the journal's class is loaded
        Path d = Files.createTempDirectory("update-everything");
        System.setProperty("daemoxcp.web.jobs.dir", d.resolve("jobs").toString());
        I18n.setProcessLanguage("en");

        System.out.println("== 1. Which steps run ==");
        check("FreeBSD, the other packages, two families, two jails: in order, accepted", ok(List.of(st("os", "", ""), st("plain", "", SIG),
                st("package", "nginx", SIG), st("package", "php84", SIG), st("jail", "8.3", ""), st("jail", "8.4", ""))));
        check("a family held by an earlier step, without a fingerprint: accepted (checked at its turn)", ok(List.of(st("package", "nginx", SIG),
                st("package", "php84-mbstring", ""))));
        check("one step alone: accepted", ok(List.of(st("jail", "8.4", ""))));
        check("the packages before FreeBSD: refused", !ok(List.of(st("plain", "", SIG), st("os", "", ""))));
        check("a protected package the others need, before them: accepted", ok(List.of(st("os", "", ""), st("package", "sqlite3", SIG),
                st("plain", "", SIG), st("package", "php84", SIG), st("jail", "8.4", ""))));
        check("  the other packages twice, a protected one between: refused", !ok(List.of(st("plain", "", SIG), st("package", "sqlite3", SIG), st("plain", "", SIG))));
        check("  FreeBSD after a protected package: refused", !ok(List.of(st("package", "sqlite3", SIG), st("os", "", ""))));
        check("a jail before the server's packages: refused", !ok(List.of(st("jail", "8.4", ""), st("package", "nginx", SIG))));
        check("FreeBSD twice: refused", !ok(List.of(st("os", "", ""), st("os", "", ""))));
        check("the other packages twice: refused", !ok(List.of(st("plain", "", SIG), st("plain", "", SIG))));
        check("FreeBSD with a name or a fingerprint: refused", !ok(List.of(st("os", "x", ""))) && !ok(List.of(st("os", "", SIG))));
        check("the other packages without a valid fingerprint: refused", !ok(List.of(st("plain", "", ""))) && !ok(List.of(st("plain", "", "abc")))
                && !ok(List.of(st("plain", "nginx", SIG))));
        check("the same family twice (php84 and php84-mbstring): refused", !ok(List.of(st("package", "php84", SIG), st("package", "php84-mbstring", SIG))));
        check("  the MySQL server and its client too", !ok(List.of(st("package", "mysql84-server", SIG), st("package", "mysql84-client", SIG))));
        check("  two different PHP versions are two families", ok(List.of(st("package", "php83", SIG), st("package", "php84", SIG))));
        check("a package name that is not one: refused", !ok(List.of(st("package", "../etc", SIG))) && !ok(List.of(st("package", "nginx; rm", SIG))));
        check("a jail that is not here: refused, and it says so", String.valueOf(UpdateEverything.problem(List.of(st("jail", "8.2", "")), Map.of(), List.of("8.4")))
                .contains("PHP 8.2 has no jail here"));
        check("a jail twice, with a fingerprint, or not a version: refused", !ok(List.of(st("jail", "8.4", ""), st("jail", "8.4", "")))
                && !ok(List.of(st("jail", "8.4", SIG))) && !ok(List.of(st("jail", "8.4; x", ""))));
        check("an unknown kind, a missing step, nothing: refused", !ok(List.of(st("java", "", SIG))) && !ok(new ArrayList<>(java.util.Collections.singletonList(null)))
                && !ok(List.of()) && UpdateEverything.problem(null, Map.of(), List.of()) != null);
        List<UpdateEverything.Step> many = new ArrayList<>();
        for (int i = 0; i <= UpdateEverything.MAX_STEPS; i++) many.add(st("package", "p" + i, SIG));
        check("more than " + UpdateEverything.MAX_STEPS + " steps: refused", !ok(many) && ok(many.subList(0, UpdateEverything.MAX_STEPS)));
        check("approved changes with a bad name or version: refused",
                UpdateEverything.problem(List.of(st("os", "", "")), Map.of("nginx", "1.28 x"), List.of()) != null
                        && UpdateEverything.problem(List.of(st("os", "", "")), Map.of("../x", "1"), List.of()) != null
                        && UpdateEverything.problem(List.of(st("os", "", "")), Map.of("nginx", "1.28.1_1,2"), List.of()) == null);
        check("the families: php84 with its extensions, mysql84 server and client, the rest itself",
                PackageUpgrade.familyOf("php84-mbstring").equals("php84") && PackageUpgrade.familyOf("php84").equals("php84")
                        && PackageUpgrade.familyOf("mysql84-client").equals("mysql84") && PackageUpgrade.familyOf("nginx").equals("nginx")
                        && PackageUpgrade.familyOf("mysql84-client-extra").equals("mysql84-client-extra") && PackageUpgrade.familyOf(null).isEmpty());

        System.out.println("\n== 2. The chain, with scripts in place of FreeBSD's programs ==");
        Path userland = d.resolve("userland");
        Path version = d.resolve("freebsd-version");
        Files.writeString(version, "#!/bin/sh\ncase \"$1\" in -u) cat '" + userland + "' ;; *) echo 15.1-RELEASE-p2 ;; esac\n");
        Files.setPosixFilePermissions(version, PosixFilePermissions.fromString("rwx------"));
        Path pkgCalls = d.resolve("pkg-calls");
        Path pkg = d.resolve("pkg");
        Files.writeString(pkg, "#!/bin/sh\necho \"$*\" >> '" + pkgCalls + "'\n");
        Files.setPosixFilePermissions(pkg, PosixFilePermissions.fromString("rwx------"));
        set("freebsdVersion", version.toString());
        set("uname", version.toString());
        set("pkg", pkg.toString());
        set("state", d.resolve("os-patch.json"));

        Files.writeString(userland, "15.1-STABLE\n");
        UpdateJob stop = UpdateJob.create("all-test-stop", "update_everything", "test");
        Map<String, String> shown = new HashMap<>(Map.of("nginx", "1.28.1"));
        UpdateEverything.run(stop, List.of(st("os", "", ""), st("plain", "", SIG), st("package", "nginx", SIG)), shown);
        stop.finish();
        String log = stop.toJson().getString("consoleLog");
        check("the first step refused: the job in error, naming it and why", "error".equals(stop.status)
                && stop.errorMessage.startsWith("Stopped at step 1 of 3 (FreeBSD's patches)") && stop.errorMessage.contains("is not a release"));
        check("  and the steps not started, by name", stop.errorMessage.contains("Not started: The packages nobody protects, nginx."));
        check("  nothing after it ran (no step 2 in the log)", log.contains("=== Step 1 of 3: FreeBSD's patches ===") && !log.contains("Step 2 of 3"));
        check("the changes shown no longer counted after the job", SignedPlans.APPROVED_CHANGES.get() == null);

        Files.writeString(userland, "15.1-STABLE\n");
        UpdateJob last = UpdateJob.create("all-test-last", "update_everything", "test");
        UpdateEverything.run(last, List.of(st("os", "", "")), shown);
        last.finish();
        check("the last step refused: no \"Not started\"", "error".equals(last.status) && last.errorMessage.startsWith("Stopped at step 1 of 1")
                && !last.errorMessage.contains("Not started"));

        // FreeBSD up to date: the step completes without a boot environment, and the chain says it with its outcome
        Path fu = d.resolve("freebsd-update");
        Files.writeString(fu, "#!/bin/sh\ncase \"$*\" in *fetch*) echo 'No updates needed to update system to 15.1-RELEASE-p2.'; exit 0 ;;"
                + " *updatesready*) echo 'No updates are available to install.'; exit 2 ;; esac\nexit 9\n");
        Files.setPosixFilePermissions(fu, PosixFilePermissions.fromString("rwx------"));
        Path ok = d.resolve("ok");
        Files.writeString(ok, "#!/bin/sh\nexit 0\n");
        Files.setPosixFilePermissions(ok, PosixFilePermissions.fromString("rwx------"));
        Path no = d.resolve("no");
        Files.writeString(no, "#!/bin/sh\nexit 1\n");
        Files.setPosixFilePermissions(no, PosixFilePermissions.fromString("rwx------"));
        Path df = d.resolve("df");
        Files.writeString(df, "#!/bin/sh\necho 'Filesystem 1024-blocks Used Avail Capacity Mounted on'\necho 'zroot/ROOT/default 30000000 5000000 25000000 17% /'\n");
        Files.setPosixFilePermissions(df, PosixFilePermissions.fromString("rwx------"));
        set("freebsdUpdate", fu.toString());
        set("workDir", Files.createDirectories(d.resolve("fu-files")));     // not this server's own, which may be halfway
        set("bectl", ok.toString());
        set("pgrep", no.toString());
        set("df", df.toString());
        Files.writeString(userland, "15.1-RELEASE-p2\n");
        UpdateJob all = UpdateJob.create("all-test-ok", "update_everything", "test");
        UpdateEverything.run(all, List.of(st("os", "", "")), shown);
        all.finish();
        check("every step well: completed, said with FreeBSD's outcome", "completed".equals(all.status)
                && all.outcome.startsWith("Everything updated: 1 step, checked.") && all.outcome.contains("has all its patches"));
        check("  one step said as one, not \"1 steps\"", !all.outcome.contains("1 steps"));

        System.out.println("\n== 3. The actions ==");
        JSONObject none = UpdateEverything.actionUpdateEverything(new SystemCall(null, "s", new JSONObject().put("steps", new JSONArray()).put("approved", new JSONArray())));
        check("no confirmation: refused", !none.optBoolean("success") && none.optString("error").equals("Confirmation missing."));
        JSONArray tooMany = new JSONArray();
        for (int i = 0; i <= UpdateEverything.MAX_STEPS; i++) tooMany.put(new JSONObject().put("kind", "package").put("package", "p" + i).put("signature", SIG));
        JSONObject big = UpdateEverything.actionUpdateEverything(new SystemCall(null, "s", new JSONObject().put("confirm", "UPDATE")
                .put("steps", tooMany).put("approved", new JSONArray())));
        check("more steps than allowed: refused before anything", !big.optBoolean("success") && big.optString("error").contains("not valid"));
        JSONArray approvedTooMany = new JSONArray();
        for (int i = 0; i <= UpdateEverything.MAX_APPROVED; i++) approvedTooMany.put(new JSONObject().put("name", "p" + i).put("to", "1"));
        JSONObject wide = UpdateEverything.actionUpdateEverything(new SystemCall(null, "s", new JSONObject().put("confirm", "UPDATE")
                .put("steps", new JSONArray().put(new JSONObject().put("kind", "os"))).put("approved", approvedTooMany)));
        check("more approved changes than allowed: refused before anything", !wide.optBoolean("success"));
        JSONObject search = UpdateEverything.actionUpdatesSearch(new SystemCall(null, "s", new JSONObject()));
        check("the search without its confirmation: refused", !search.optBoolean("success") && search.optString("error").equals("Confirmation missing."));
        Field f = Routes.class.getDeclaredField("SYSTEM_ACTIONS");
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, String> reads = (Map<String, String>) f.get(null);
        check("package_turn, reboot_state, interruption_status, os_patch_status only read",
                List.of("package_turn", "reboot_state", "interruption_status", "os_patch_status").stream().allMatch(a -> "system.view".equals(reads.get(a))));
        check("update_everything, updates_search, interruption_dismiss change the system (not among the readings)",
                List.of("update_everything", "updates_search", "interruption_dismiss").stream().noneMatch(reads::containsKey));
        check("the changing ones ask a recent confirmation of who you are (system.manage), and none passes a scheduled restart",
                org.daemoxcp.web.webserver.Access.CONFIRMED.contains("system.manage")
                        && List.of("update_everything", "updates_search", "interruption_dismiss").stream()
                                .noneMatch(a -> org.daemoxcp.web.system.RestartLock.exempt("/system_api", a)));
        // The body the page sends passes the closed list the web part and the root part check (RootGate): measured on the
        // VM on 21/12/2026, a jail's "version" was refused there ("version" has the shape of a hash).
        JSONObject body = new JSONObject().put("action", "update_everything").put("confirm", "UPDATE")
                .put("steps", new JSONArray().put(new JSONObject().put("kind", "os"))
                        .put(new JSONObject().put("kind", "plain").put("signature", SIG))
                        .put(new JSONObject().put("kind", "package").put("package", "php84").put("signature", SIG))
                        .put(new JSONObject().put("kind", "package").put("package", "php84-mbstring"))
                        .put(new JSONObject().put("kind", "jail").put("phpVersion", "8.4")))
                .put("approved", new JSONArray().put(new JSONObject().put("name", "php84").put("to", "8.4.16_1"))
                        .put(new JSONObject().put("name", "libxml2").put("to", "2.14.6,1")));
        java.util.function.Function<JSONObject, String> gate = b -> org.daemoxcp.web.webserver.RootGate.check(new org.daemoxcp.web.webserver.RootChannel.Request(
                "/system_api", "POST", "/system_api", null, Map.of(), "203.0.113.10", "en", "Tk".repeat(45),
                b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        check("the body the page sends passes the closed list: " + gate.apply(body), gate.apply(body) == null);
        check("  with an empty fingerprint too (FreeBSD's step, a jail's, a family held by an earlier step)", gate.apply(new JSONObject(body.toString())
                .put("steps", new JSONArray().put(new JSONObject().put("kind", "os").put("signature", "")))) == null);
        check("  a jail's version as \"version\" would not (that field has a hash's shape there)", gate.apply(new JSONObject(body.toString())
                .put("steps", new JSONArray().put(new JSONObject().put("kind", "jail").put("version", "8.4")))) != null);
        check("every new action answered by the system API", List.of("update_everything", "updates_search", "interruption_dismiss", "package_turn",
                "reboot_state", "interruption_status", "os_patch_status").stream().allMatch(SystemApi.ACTIONS::containsKey));
        check("the body bound holds the most approved changes", SystemApi.MAX_BODY >= UpdateEverything.MAX_APPROVED * 80);

        System.out.println("== FreeBSD left halfway, the order ==");
        List<UpdateEverything.Step> asked = List.of(st("os", "", ""), st("plain", "", SIG), st("package", "nginx", SIG), st("jail", "8.4", ""));
        UpdateEverything.oldLibrariesInUse = () -> false;
        check("FreeBSD first, as always", UpdateEverything.packagesFirst(asked).equals(asked));
        UpdateEverything.oldLibrariesInUse = () -> true;
        check("a package still asks for an old library: the packages, then FreeBSD, then the jails",
                UpdateEverything.packagesFirst(asked).stream().map(UpdateEverything.Step::kind).toList().equals(List.of("plain", "package", "os", "jail")));
        check("  with no package to update the order does not change", UpdateEverything.packagesFirst(List.of(st("os", "", ""), st("jail", "8.4", ""))).get(0).kind().equals("os"));
        UpdateEverything.oldLibrariesInUse = () -> false;
        JSONObject never = UpdateEverything.resume(new JSONObject().put("resume", new JSONObject().put("approved", new JSONObject())
                .put("steps", new JSONArray().put(new JSONObject().put("kind", "jail").put("name", "8.2").put("signature", "")))));
        check("resuming a step that is no longer possible: refused for good, with the reason", never.optBoolean("never") && !never.optBoolean("success")
                && never.optString("error").contains("8.2"));
        check("  and so is something that is not a list of steps", UpdateEverything.resume(new JSONObject()).optBoolean("never"));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
