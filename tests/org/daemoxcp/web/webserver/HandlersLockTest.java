package org.daemoxcp.web.webserver;

import com.sun.net.httpserver.HttpHandler;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The handlers' lock (SSLWebServer.oneAtATime) and what may not hold it, from the security review of 01/12/2026:
 *
 *  - F15: the sign-in's constant-time wait (AuthHandlers.padTo) is done without the lock. Until then it slept holding
 *    it, and a few anonymous code requests a second kept every page of the panel waiting;
 *  - F32: every route that only reads files of the jar (StaticFiles, the dictionary) skips the lock. /assets/ and /cm/
 *    were missing, so the sign-in page's own scripts stood in line behind any long handler.
 *
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.webserver.HandlersLockTest)
 */
public class HandlersLockTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== F15: the sign-in's wait without the handlers' lock ==");
        long savedMin = AuthHandlers.codeRequestMinMs;
        AuthHandlers.codeRequestMinMs = 2000;
        CountDownLatch waiting = new CountDownLatch(1);
        AtomicLong padded = new AtomicLong(-1);
        HttpHandler signIn = SSLWebServer.oneAtATime(ex -> {
            long start = System.currentTimeMillis();
            waiting.countDown();
            try {
                AuthHandlers.padTo(start);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            padded.set(System.currentTimeMillis() - start);
        });
        Thread a = new Thread(() -> { try { signIn.handle(null); } catch (Exception e) { e.printStackTrace(); } });
        a.start();
        check("the sign-in request started its wait", waiting.await(10, TimeUnit.SECONDS));
        Thread.sleep(200);
        long before = System.nanoTime();
        SSLWebServer.oneAtATime(ex -> { }).handle(null);
        long otherMs = (System.nanoTime() - before) / 1_000_000;
        check("another page answers while the sign-in waits (" + otherMs + " ms, the wait is 2000 ms)", otherMs < 1000);
        a.join(10_000);
        check("the sign-in still waited its full time (" + padded.get() + " ms)", padded.get() >= 2000);
        check("and it ends holding the lock again, as it began", !SSLWebServer.handlersLocked());
        AuthHandlers.codeRequestMinMs = savedMin;

        System.out.println("\n== F32: the jar's files never wait for the lock ==");
        List<String> inLine = new ArrayList<>();
        int files = 0;
        for (Routes.Route r : Routes.all()) {
            HttpHandler h = r.handler().get();
            if (h instanceof StaticFiles || h instanceof PageRenderer.Dictionary) {
                files++;
                if (!SSLWebServer.staticAsset(r.path())) inLine.add(r.path());
            }
        }
        check(files + " routes serve only the jar's files, and none waits in line" + (inLine.isEmpty() ? "" : ": " + inLine),
                files >= 5 && inLine.isEmpty());
        check("the panel's own scripts and styles and CodeMirror among them", SSLWebServer.staticAsset("/assets/") && SSLWebServer.staticAsset("/cm/"));
        check("a page or an API still waits in line", !SSLWebServer.staticAsset("/") && !SSLWebServer.staticAsset("/api/login/code/request"));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
