import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;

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
 * The code values written as string literals in the Java (r26: status codes, levels, phases), found with the compiler.
 *
 * A value is a string literal whose whole content is the old value: "attendi" is one, "server.attendi" and a comment
 * are not, and the parts of a text block are never touched. Every occurrence is printed with its line, so the review
 * reads each use before the rename: the same word can mean two things in two places.
 *
 * Usage, from the project root, with the built jar as the classpath of the dependencies:
 *   java tools/StringValues.java where  target/daemoxcp-web.jar map.txt [files.txt]   every occurrence of the old values
 *   java tools/StringValues.java rename target/daemoxcp-web.jar map.txt [files.txt]   applies the "old new" lines
 * files.txt limits it to some files, one per line, "path" or "path:from-to" for a range of lines.
 */
public class StringValues {

    record Hit(Path file, long start, long end, int line, String value) {}

    public static void main(String[] args) throws Exception {
        if (args.length < 3 || !(args[0].equals("where") || args[0].equals("rename"))) {
            System.err.println("usage: where|rename <classpath> <map.txt> [files.txt]");
            System.exit(2);
        }
        Map<String, String> map = new LinkedHashMap<>();
        for (String l : Files.readAllLines(Path.of(args[2]))) {
            String t = l.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            String[] p = t.split("\\s+");
            if (p.length != 2) throw new IllegalArgumentException("not \"old new\": " + l);
            if (map.put(p[0], p[1]) != null) throw new IllegalArgumentException("twice: " + p[0]);
        }
        Path root = Path.of("").toAbsolutePath();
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
        Trees trees = Trees.instance(task);
        SourcePositions sp = trees.getSourcePositions();
        Map<Path, List<Hit>> byFile = new TreeMap<>();
        for (CompilationUnitTree cu : units) {
            Path file = Path.of(cu.getSourceFile().toUri());
            List<int[]> ranges = only.get(file);
            if (args.length == 4 && ranges == null) continue;
            new TreePathScanner<Void, Void>() {
                @Override public Void visitLiteral(LiteralTree lt, Void v) {
                    if (lt.getValue() instanceof String s && map.containsKey(s)) {
                        long start = sp.getStartPosition(cu, lt), end = sp.getEndPosition(cu, lt);
                        int line = (int) cu.getLineMap().getLineNumber(start);
                        if (ranges == null || ranges.stream().anyMatch(r -> line >= r[0] && line <= r[1]))
                            byFile.computeIfAbsent(file, k -> new ArrayList<>()).add(new Hit(file, start, end, line, s));
                    }
                    return super.visitLiteral(lt, v);
                }
            }.scan(cu, null);
        }
        int n = 0;
        for (Map.Entry<Path, List<Hit>> e : byFile.entrySet()) {
            String text = Files.readString(e.getKey());
            String[] lines = text.split("\n", -1);
            List<Hit> list = e.getValue();
            list.sort((a, b) -> Long.compare(b.start(), a.start()));
            StringBuilder sb = new StringBuilder(text);
            for (Hit h : list) {
                String literal = text.substring((int) h.start(), (int) h.end());
                if (!literal.equals("\"" + h.value() + "\"")) throw new IllegalStateException("not a plain literal at " + e.getKey() + ":" + h.line());
                System.out.println(root.relativize(e.getKey()) + ":" + h.line() + "\t" + h.value() + " -> " + map.get(h.value())
                        + "\t" + lines[h.line() - 1].strip());
                sb.replace((int) h.start(), (int) h.end(), "\"" + map.get(h.value()) + "\"");
                n++;
            }
            if (args[0].equals("rename")) Files.writeString(e.getKey(), sb.toString());
        }
        System.out.println(n + (args[0].equals("rename") ? " values changed" : " occurrences"));
    }
}
