import com.sun.source.tree.*;
import com.sun.source.util.*;

import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.tools.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/* Ported from DaemoxCP Mail (tools/PlaceholderRename.java). */
/**
 * The names of the placeholders in the Java (r26): the keys of the Map.of passed to I18n.tr, I18n.trn and I18n.t.
 *
 * The compiler resolves which method each call belongs to (org.daemoxcp.web.i18n.I18n, not another tr) and which
 * strings are in KEY position (even) of a Map.of that is an argument of that call: only those are renamed. I18n.format
 * is left out on purpose: its texts are written in the call, not in the language files. If two keys of the same Map.of
 * end up with the same name it stops: the text would lose one of the two values. A call that passes a Map built
 * elsewhere is listed, for a look by hand.
 *
 * Usage, from the project root: java tools/PlaceholderRename.java target/daemoxcp-web.jar map.txt [--dry]
 */
public class PlaceholderRename {
    record Edit(Path file, int pos, int end, String value) {}

    static final String I18N = "org.daemoxcp.web.i18n.I18n";
    static final Set<String> METHODS = Set.of("tr", "trn", "t");

    public static void main(String[] a) throws Exception {
        Map<String, String> map = new HashMap<>();
        for (String l : Files.readAllLines(Path.of(a[1]))) {
            if (l.startsWith("#")) continue;
            String[] p = l.trim().split("\\s+");
            if (p.length == 2) map.put(p[0], p[1]);
        }
        boolean dry = a.length > 2 && a[2].equals("--dry");
        List<Path> files = new ArrayList<>();
        for (String d : List.of("src/main/java", "tests")) try (Stream<Path> s = Files.walk(Path.of(d))) {
            s.filter(p -> p.toString().endsWith(".java")).forEach(files::add);
        }
        JavaCompiler c = ToolProvider.getSystemJavaCompiler();
        StandardJavaFileManager fm = c.getStandardFileManager(null, null, StandardCharsets.UTF_8);
        JavacTask task = (JavacTask) c.getTask(null, fm, d -> {}, List.of("-proc:none", "-nowarn", "--release", "25", "-cp", a[0]),
                null, fm.getJavaFileObjectsFromPaths(files));
        Iterable<? extends CompilationUnitTree> cus = task.parse();
        task.analyze();
        Trees trees = Trees.instance(task);
        SourcePositions sp = trees.getSourcePositions();
        List<Edit> edits = new ArrayList<>();
        List<String> clashes = new ArrayList<>();
        List<String> elsewhere = new ArrayList<>();
        int[] calls = {0};
        for (CompilationUnitTree cu : cus) {
            Path file = Path.of(cu.getSourceFile().toUri());
            LineMap lm = cu.getLineMap();
            new TreePathScanner<Void, Void>() {
                @Override public Void visitMethodInvocation(MethodInvocationTree mi, Void v) {
                    Element el = trees.getElement(getCurrentPath());
                    if (el instanceof ExecutableElement ex && METHODS.contains(ex.getSimpleName().toString())
                            && ex.getEnclosingElement() instanceof TypeElement te && te.getQualifiedName().contentEquals(I18N)) {
                        calls[0]++;
                        List<? extends ExpressionTree> callArgs = mi.getArguments();
                        ExpressionTree last = callArgs.isEmpty() ? null : callArgs.get(callArgs.size() - 1);
                        boolean hasParams = ex.getParameters().size() >= 2
                                && ex.getParameters().get(ex.getParameters().size() - 1).asType().toString().startsWith("java.util.Map");
                        if (hasParams && last instanceof MethodInvocationTree m2 && m2.getMethodSelect().toString().endsWith("Map.of")) {
                            Set<String> after = new HashSet<>();
                            List<? extends ExpressionTree> args = m2.getArguments();
                            for (int i = 0; i < args.size(); i += 2) {
                                if (!(args.get(i) instanceof LiteralTree lt) || !(lt.getValue() instanceof String k)) continue;
                                String nk = map.getOrDefault(k, k);
                                if (!after.add(nk)) clashes.add(file.getFileName() + ":" + lm.getLineNumber(sp.getStartPosition(cu, lt)) + " " + nk);
                                if (map.containsKey(k))
                                    edits.add(new Edit(file, (int) sp.getStartPosition(cu, lt), (int) sp.getEndPosition(cu, lt), k));
                            }
                        } else if (hasParams && last != null) {
                            elsewhere.add(file.getFileName() + ":" + lm.getLineNumber(sp.getStartPosition(cu, mi)) + " " + last.toString().replaceAll("\\s+", " "));
                        }
                    }
                    return super.visitMethodInvocation(mi, v);
                }
            }.scan(cu, null);
        }
        System.out.println("I18n calls: " + calls[0] + "; keys to rename: " + edits.size() + "; clashes: " + clashes.size()
                + "; values built elsewhere: " + elsewhere.size());
        clashes.forEach(x -> System.out.println("  CLASH " + x));
        elsewhere.forEach(x -> System.out.println("  ELSEWHERE " + x));
        if (!clashes.isEmpty()) System.exit(1);
        if (dry) return;
        Map<Path, List<Edit>> per = new TreeMap<>();
        for (Edit e : edits) per.computeIfAbsent(e.file(), k -> new ArrayList<>()).add(e);
        for (var e : per.entrySet()) {
            StringBuilder sb = new StringBuilder(Files.readString(e.getKey()));
            e.getValue().sort(Comparator.comparingInt(Edit::pos).reversed());
            for (Edit x : e.getValue()) {
                if (!sb.substring(x.pos(), x.end()).equals("\"" + x.value() + "\"")) throw new IllegalStateException("unexpected text " + e.getKey() + "@" + x.pos());
                sb.replace(x.pos(), x.end(), "\"" + map.get(x.value()) + "\"");
            }
            Files.writeString(e.getKey(), sb.toString());
        }
        System.out.println("written " + per.size() + " files");
    }
}
