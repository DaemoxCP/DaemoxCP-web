import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;

import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * The JSON keys written as string literals in the Java (r26), found with the compiler, not with the text.
 *
 * A key is the first argument, a string literal, of a method of org.json.JSONObject: put, opt*, get*, has, remove,
 * isNull, accumulate, append, increment. The compiler resolves which class each call belongs to, so the same shape on
 * another class is never taken for a key: ResultSet.getString("column") is a database column, Map.of("name", ...) a
 * placeholder of a translation.
 *
 * Usage, from the project root, with the built jar as the classpath of the dependencies:
 *   java tools/JsonKeys.java list   target/daemoxcp-web.jar            every key, with its count and first place
 *   java tools/JsonKeys.java where  target/daemoxcp-web.jar            every occurrence, one per line (key, file:line)
 *   java tools/JsonKeys.java rename target/daemoxcp-web.jar map.txt [files.txt]
 *        applies "old new" lines and prints every change; files.txt limits it to some files, one per line,
 *        "path" for the whole file or "path:from-to" for a range of lines (a slice of the panel at a time)
 */
public class JsonKeys {

    record Hit(Path file, long start, long end, int line, String key) {}

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || !(args[0].equals("list") || args[0].equals("where") || (args[0].equals("rename") && args.length >= 3))) {
            System.err.println("usage: list <classpath> | where <classpath> | rename <classpath> <map.txt>");
            System.exit(2);
        }
        Map<String, String> map = new LinkedHashMap<>();
        if (args[0].equals("rename")) {
            for (String l : Files.readAllLines(Path.of(args[2]))) {
                String t = l.trim();
                if (t.isEmpty() || t.startsWith("#")) continue;
                String[] p = t.split("\\s+");
                if (p.length != 2) throw new IllegalArgumentException("not \"old new\": " + l);
                if (map.put(p[0], p[1]) != null) throw new IllegalArgumentException("twice: " + p[0]);
            }
        }
        List<Path> files = new ArrayList<>();
        for (String d : List.of("src/main/java", "tests")) {
            try (Stream<Path> s = Files.walk(Path.of(d))) {
                s.filter(p -> p.toString().endsWith(".java")).sorted().forEach(files::add);
            }
        }
        JavaCompiler c = ToolProvider.getSystemJavaCompiler();
        StandardJavaFileManager fm = c.getStandardFileManager(null, null, StandardCharsets.UTF_8);
        JavacTask task = (JavacTask) c.getTask(null, fm, d -> {}, List.of("-proc:none", "-nowarn", "--release", "25",
                "-encoding", "UTF-8", "-cp", args[1]), null, fm.getJavaFileObjectsFromPaths(files));
        Iterable<? extends CompilationUnitTree> units = task.parse();
        task.analyze();
        Trees trees = Trees.instance(task);
        SourcePositions sp = trees.getSourcePositions();
        List<Hit> hits = new ArrayList<>();
        for (CompilationUnitTree cu : units) {
            Path file = Path.of(cu.getSourceFile().toUri());
            new TreePathScanner<Void, Void>() {
                @Override public Void visitMethodInvocation(MethodInvocationTree mi, Void v) {
                    Element e = trees.getElement(getCurrentPath());
                    if (e instanceof ExecutableElement m && m.getEnclosingElement() instanceof TypeElement owner
                            && owner.getQualifiedName().contentEquals("org.json.JSONObject")
                            && !mi.getArguments().isEmpty() && mi.getArguments().get(0) instanceof LiteralTree lt
                            && lt.getValue() instanceof String key && mi.getMethodSelect() instanceof MemberSelectTree) {
                        long start = sp.getStartPosition(cu, lt), end = sp.getEndPosition(cu, lt);
                        hits.add(new Hit(file, start, end, (int) cu.getLineMap().getLineNumber(start), key));
                    }
                    return super.visitMethodInvocation(mi, v);
                }
            }.scan(cu, null);
        }
        Path root = Path.of("").toAbsolutePath();
        if (args[0].equals("where")) {
            for (Hit h : hits) System.out.println(h.key() + "\t" + root.relativize(h.file()) + ":" + h.line());
            return;
        }
        if (args[0].equals("list")) {
            Map<String, List<Hit>> byKey = new TreeMap<>();
            for (Hit h : hits) byKey.computeIfAbsent(h.key(), k -> new ArrayList<>()).add(h);
            for (Map.Entry<String, List<Hit>> e : byKey.entrySet()) {
                Hit f = e.getValue().get(0);
                System.out.println(e.getKey() + "\t" + e.getValue().size() + "\t" + root.relativize(f.file()) + ":" + f.line());
            }
            return;
        }
        // rename: from the end of each file, so the earlier positions stay valid
        Map<Path, List<int[]>> only = new TreeMap<>();
        if (args.length == 4) {
            for (String l : Files.readAllLines(Path.of(args[3]))) {
                String t = l.trim();
                if (t.isEmpty() || t.startsWith("#")) continue;
                String[] p = t.split(":");
                int[] range = p.length == 2 ? new int[]{Integer.parseInt(p[1].split("-")[0]), Integer.parseInt(p[1].split("-")[1])}
                        : new int[]{1, Integer.MAX_VALUE};
                only.computeIfAbsent(root.resolve(p[0]), k -> new ArrayList<>()).add(range);
            }
        }
        Map<Path, List<Hit>> byFile = new TreeMap<>();
        for (Hit h : hits) {
            if (!map.containsKey(h.key())) continue;
            if (args.length == 4 && (only.get(h.file()) == null
                    || only.get(h.file()).stream().noneMatch(r -> h.line() >= r[0] && h.line() <= r[1]))) continue;
            byFile.computeIfAbsent(h.file(), k -> new ArrayList<>()).add(h);
        }
        int n = 0;
        for (Map.Entry<Path, List<Hit>> e : byFile.entrySet()) {
            String text = Files.readString(e.getKey());
            List<Hit> list = e.getValue();
            list.sort((a, b) -> Long.compare(b.start(), a.start()));
            StringBuilder sb = new StringBuilder(text);
            for (Hit h : list) {
                String literal = text.substring((int) h.start(), (int) h.end());
                if (!literal.equals("\"" + h.key() + "\"")) throw new IllegalStateException("not a plain literal at " + e.getKey() + ":" + h.line());
                sb.replace((int) h.start(), (int) h.end(), "\"" + map.get(h.key()) + "\"");
                System.out.println(root.relativize(e.getKey()) + ":" + h.line() + "\t" + h.key() + " -> " + map.get(h.key()));
                n++;
            }
            Files.writeString(e.getKey(), sb.toString());
        }
        System.out.println(n + " keys changed");
    }
}
