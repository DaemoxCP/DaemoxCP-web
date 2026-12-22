package org.daemoxcp.web.webserver;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Set;
import java.util.TreeSet;

/**
 * No route's handler keeps state of a request in itself (CLASS-SPLIT.md, stage 3b, 28/11/2026). Routes builds each
 * handler once and the server gives every request to that one object, from several threads: a field the handler
 * writes while answering is read by the other requests. SystemApi kept why the protected packages could not be read
 * in such a field until stage 3b; it now returns it with the list. So every instance field of a handler, and of the
 * classes it extends that are the panel's, must be final (set when it is built, as a page's text is).
 *
 *   (D=$(mktemp -d) && mkdir $D/database && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.webserver.HandlerStateTest)
 */
public class HandlerStateTest {

    // Volatile as the check below wants of every class a handler is nested in: the fixtures are nested in this one.
    static volatile int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** The instance fields of c and of the panel's classes it extends that are not final, as Class.field. */
    static Set<String> mutableFields(Class<?> c) {
        Set<String> out = new TreeSet<>();
        for (Class<?> k = c; k != null && k.getName().startsWith("org.daemoxcp."); k = k.getSuperclass())
            for (Field f : k.getDeclaredFields()) {
                int m = f.getModifiers();
                if (!Modifier.isStatic(m) && !Modifier.isFinal(m) && !f.isSynthetic()) out.add(k.getSimpleName() + "." + f.getName());
            }
        return out;
    }

    /**
     * The static fields of c and of the panel's classes it extends that are neither final nor volatile, as Class.field:
     * every request of every route writes them and reads them, with no order between threads. About twenty handlers
     * kept the session cookie's name so (COOKIE_NAME) until stage 3d (SessionCookie). The classes a handler is nested
     * in count too: their statics are read by its requests as its own are. Until 06/12/2026 they were not looked at,
     * and the sign-in's minimum time (AuthHandlers.codeRequestMinMs, read by every code request) was neither.
     */
    static Set<String> sharedStatics(Class<?> c) {
        Set<String> out = new TreeSet<>();
        for (Class<?> k = c; k != null && k.getName().startsWith("org.daemoxcp."); k = k.getSuperclass())
            for (Class<?> o = k; o != null; o = o.getEnclosingClass())
                for (Field f : o.getDeclaredFields()) {
                    int m = f.getModifiers();
                    if (Modifier.isStatic(m) && !Modifier.isFinal(m) && !Modifier.isVolatile(m) && !f.isSynthetic())
                        out.add(o.getSimpleName() + "." + f.getName());
                }
        return out;
    }

    /** A handler that keeps a request's state in itself: what the check must find. */
    static class Remembers {
        private String lastError = "";
        @Override public String toString() { return lastError; }
    }

    /** A handler built with what it serves, and nothing written later. */
    static class Built {
        private final String page;
        private static int requests;
        Built(String page) { this.page = page; }
        @Override public String toString() { return page + requests; }
    }

    /** A handler nested in a class with a static its requests read, as AuthHandlers' handlers are. */
    static class Outer {
        static long minimum = 900;
        static class Inner {
            @Override public String toString() { return String.valueOf(minimum); }
        }
    }

    public static void main(String[] args) {
        System.out.println("== 1. The check itself ==");
        check("a field written while answering is found", mutableFields(Remembers.class).equals(Set.of("Remembers.lastError")));
        check("final fields and static ones are not", mutableFields(Built.class).isEmpty());
        check("a static field written by the requests is found (the other check)", sharedStatics(Built.class).equals(Set.of("Built.requests"))
                && sharedStatics(Remembers.class).isEmpty());
        check("a static of the class a handler is nested in is found too", sharedStatics(Outer.Inner.class).equals(Set.of("Outer.minimum")));

        System.out.println("== 2. Every route's handler ==");
        Set<String> classes = new TreeSet<>(), found = new TreeSet<>(), statics = new TreeSet<>();
        for (Routes.Route r : Routes.all()) {
            Class<?> c = r.handler().get().getClass();
            classes.add(c.getName());
            for (String f : mutableFields(c)) found.add(r.path() + " " + f);
            for (String f : sharedStatics(c)) statics.add(r.path() + " " + f);
        }
        check(Routes.all().size() + " routes, " + classes.size() + " handler classes, each without a field written after it is built"
                + (found.isEmpty() ? "" : ": " + found), found.isEmpty() && classes.size() >= 30
                && classes.contains("org.daemoxcp.web.handlers.system.SystemApi") && classes.contains("org.daemoxcp.web.handlers.kafka.KafkaApi"));
        check("... and without a static field the requests write (final or volatile only)" + (statics.isEmpty() ? "" : ": " + statics),
                statics.isEmpty());

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
