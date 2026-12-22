package org.daemoxcp.web.util;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;

import javax.lang.model.element.Element;
import javax.lang.model.element.TypeElement;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Every process of the panel starts in Shell, and in the web part Shell starts none (stage 5 of PRIVILEGE-SEPARATION.md,
 * 27/11/2026).
 *
 * <p>The sources are read by the compiler, attributed, as the compiler sees them: a start() that is ProcessBuilder's, an
 * exec() that is Runtime's, a method reference to them. A text search would also count a thread's start(), and miss a
 * start() on a builder returned by a call. Any of them outside Shell's own start and startPipeline fails this test: so
 * the web part's refusal in Shell covers every command the panel's code can start.
 *
 *   (D=$(mktemp -d) && ln -s $PWD/src $D/src && cd $D && java -cp "$OLDPWD/tests:$OLDPWD/target/daemoxcp-web.jar" org.daemoxcp.web.util.ProcessStartsTest)
 */
public class ProcessStartsTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    /** A process start found in the sources: file, line, what, and the method it is in. */
    record Site(String file, long line, String what, String method) {}

    /** The process starts of a source tree, attributed by the compiler against the given classpath. */
    static List<Site> starts(Path src, String classpath) throws Exception {
        List<Path> files;
        try (var w = Files.walk(src)) { files = w.filter(p -> p.toString().endsWith(".java")).sorted().toList(); }
        JavaCompiler c = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> d = new DiagnosticCollector<>();
        StandardJavaFileManager fm = c.getStandardFileManager(d, null, StandardCharsets.UTF_8);
        JavacTask t = (JavacTask) c.getTask(null, fm, d, List.of("-proc:none", "-cp", classpath, "-encoding", "UTF-8", "-nowarn"),
                null, fm.getJavaFileObjectsFromPaths(files));
        Iterable<? extends CompilationUnitTree> units = t.parse();
        t.analyze();
        for (Diagnostic<? extends JavaFileObject> x : d.getDiagnostics())
            if (x.getKind() == Diagnostic.Kind.ERROR) throw new IllegalStateException("the sources do not compile: " + x);
        Trees trees = Trees.instance(t);
        List<Site> out = new ArrayList<>();
        Path base = src.toAbsolutePath();
        for (CompilationUnitTree u : units) {
            String file = base.relativize(Path.of(u.getSourceFile().toUri())).toString();
            new TreePathScanner<Void, Void>() {
                void found(Element e, com.sun.source.tree.Tree n) {
                    String owner = e != null && e.getEnclosingElement() instanceof TypeElement te ? te.getQualifiedName().toString() : "";
                    String name = e == null ? "" : e.getSimpleName().toString();
                    boolean start = owner.equals("java.lang.ProcessBuilder") && (name.equals("start") || name.equals("startPipeline"));
                    boolean exec = owner.equals("java.lang.Runtime") && name.equals("exec");
                    if (!start && !exec) return;
                    String method = "";
                    for (TreePath p = getCurrentPath(); p != null; p = p.getParentPath())
                        if (p.getLeaf() instanceof MethodTree m) { method = m.getName().toString(); break; }
                    long line = u.getLineMap().getLineNumber(trees.getSourcePositions().getStartPosition(u, n));
                    out.add(new Site(file, line, owner.substring(owner.lastIndexOf('.') + 1) + "." + name, method));
                }

                @Override public Void visitMethodInvocation(MethodInvocationTree n, Void v) {
                    found(trees.getElement(getCurrentPath()), n);
                    return super.visitMethodInvocation(n, v);
                }

                @Override public Void visitMemberReference(MemberReferenceTree n, Void v) {
                    found(trees.getElement(getCurrentPath()), n);
                    return super.visitMemberReference(n, v);
                }
            }.scan(u, null);
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        String cp = System.getProperty("java.class.path");

        System.out.println("== 1. The reading of the sources finds every kind of start, and only those ==");
        Path planted = Files.createTempDirectory("planted-starts");
        try {
            Files.writeString(planted.resolve("Planted.java"), """
                    import java.util.List;
                    class Planted {
                        interface Starter { Object go(ProcessBuilder pb) throws Exception; }
                        static ProcessBuilder builder() { return new ProcessBuilder("x"); }
                        void a() throws Exception { new ProcessBuilder("x").start(); }
                        void b() throws Exception { Runtime.getRuntime().exec(new String[]{"x"}); }
                        void c() throws Exception { builder().redirectErrorStream(true).start(); }
                        void d() { new Thread(() -> { }).start(); }
                        void e() throws Exception { ProcessBuilder.startPipeline(List.of(new ProcessBuilder("x"))); }
                        void f() { Starter s = ProcessBuilder::start; }
                        void g() throws Exception { Runtime r = Runtime.getRuntime(); r.exec("x"); }
                    }
                    """);
            List<Site> found = starts(planted, cp);
            List<String> methods = found.stream().map(Site::method).toList();
            check("a builder's start, a chain's, Runtime.exec twice, startPipeline, a method reference: " + methods,
                    methods.equals(List.of("a", "b", "c", "e", "f", "g")));
            check("  a thread's start() is not a process", !methods.contains("d"));
        } finally {
            try (var w = Files.walk(planted)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        }

        System.out.println("\n== 2. The panel's sources: every process starts in Shell ==");
        List<Site> sites = starts(Path.of("src/main/java"), cp);
        List<String> outside = sites.stream()
                .filter(s -> !(s.file().equals("org/daemoxcp/web/util/Shell.java") && List.of("start", "startPipeline").contains(s.method())))
                .map(s -> s.file() + ":" + s.line() + " " + s.what()).toList();
        check("no process started outside Shell.start and Shell.startPipeline (" + sites.size() + " found; outside: " + outside + ")",
                outside.isEmpty() && sites.size() == 2);

        System.out.println("\n== 3. Shell, before and in the web part ==");
        Path dir = Files.createTempDirectory("web-part-shell");
        Path marker = dir.resolve("ran");
        try {
            check("in the root part (or one process): a command runs", Shell.run(Duration.ofSeconds(10), "/usr/bin/true").success()
                    && !Shell.inWebPart());
            Shell.webPartOnly();
            check("the web part: Shell says so", Shell.inWebPart());
            List<String> refused = new ArrayList<>();
            String[] secret = {"/usr/bin/touch", marker.toString(), "s3cret-argument"};
            for (String how : List.of("run", "runShell", "runWithInput", "start", "startPipeline")) {
                try {
                    switch (how) {
                        case "run" -> Shell.run(Duration.ofSeconds(10), secret);
                        case "runShell" -> Shell.runShell(Duration.ofSeconds(10), "touch " + marker);
                        case "runWithInput" -> Shell.runWithInput(Duration.ofSeconds(10), "input", secret);
                        case "start" -> Shell.start(new ProcessBuilder(secret));
                        default -> Shell.startPipeline(List.of(new ProcessBuilder("/bin/echo", "x"), new ProcessBuilder(secret)));
                    }
                } catch (SecurityException e) {
                    if (e.getMessage().contains("touch") || e.getMessage().contains("sh") || e.getMessage().contains("echo"))
                        refused.add(how + (e.getMessage().contains("s3cret") ? "(with the arguments!)" : ""));
                }
            }
            check("every way to start a command refused before it starts (" + refused + ")",
                    refused.equals(List.of("run", "runShell", "runWithInput", "start", "startPipeline")));
            check("  nothing ran: no marker file", !Files.exists(marker));

            System.out.println("\n== 4. The web part's IPv4 or IPv6, from the root part ==");
            System.setProperty("daemoxcp.web.outbound", "ipv6-first");
            org.daemoxcp.web.system.Outbound.choose();
            check("the root part's choice taken, with no command (route would be refused here): "
                    + org.daemoxcp.web.system.Outbound.chosen(), "ipv6-first".equals(org.daemoxcp.web.system.Outbound.chosen()));
            System.setProperty("daemoxcp.web.outbound", "ipv6-first; x");
            org.daemoxcp.web.system.Outbound.choose();
            check("  a value that is not a choice: Java's own order", "default".equals(org.daemoxcp.web.system.Outbound.chosen()));
            System.clearProperty("java.net.preferIPv6Addresses");
            check("  handed on: the choice alone when Java's property is not set (" + org.daemoxcp.web.system.Outbound.forWebPart() + ")",
                    org.daemoxcp.web.system.Outbound.forWebPart().equals(List.of("-Ddaemoxcp.web.outbound=default")));
            System.setProperty("java.net.preferIPv6Addresses", "true");
            System.setProperty("daemoxcp.web.outbound", "ipv6-first");
            org.daemoxcp.web.system.Outbound.choose();
            check("  and with it, its value (" + org.daemoxcp.web.system.Outbound.forWebPart() + ")",
                    org.daemoxcp.web.system.Outbound.forWebPart().equals(List.of("-Djava.net.preferIPv6Addresses=true", "-Ddaemoxcp.web.outbound=ipv6-first")));
        } finally {
            try (var w = Files.walk(dir)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        }

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
