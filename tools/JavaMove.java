import com.sun.source.doctree.DocCommentTree;
import com.sun.source.doctree.ReferenceTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ModifiersTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.DocSourcePositions;
import com.sun.source.util.DocTreePath;
import com.sun.source.util.DocTreePathScanner;
import com.sun.source.util.DocTrees;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.NestingKind;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.util.Elements;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Moves nested types out of their class into files of their own, with the compiler, not with the text (r26).
 *
 * javac analyses all the sources of the project together (src/main/java and tests). For each type to move it cuts
 * the class by its exact positions in the tree, with the comments right before it, and writes it as a top-level type
 * of the package chosen, keeping its simple name (names are changed before, with tools/JavaRename.java). Then, by
 * what each name resolves to:
 *   - a reference to a moved type written through its old class (SSLWebServer.KafkaApi, an import of it) becomes its
 *     simple name with an import, or its full new name in an import;
 *   - inside a moved type, a static member of its old class used by its simple name gets the class in front
 *     (SSLWebServer.getRealIpAddress); the imports of the new file are those of the types it really uses;
 *   - a declaration that a moved piece of code can no longer reach (private, or package-private in another package)
 *     is widened, as little as needed, and listed;
 *   - the links of the documentation ({@link}, @see) to a moved type follow it.
 *
 * Then the check: everything is analysed again, it must compile, and every name of every file must point to the
 * same declaration as before (the moved types counted under their new names): the same uses, file by file, minus
 * the old class written in front of a moved type, plus the old class written in front of its members. The proof
 * that the code is the same is tools/SameBytecode.java, on the classes compiled before and after.
 *
 * Usage, from the project root, with the built jar as the classpath of the dependencies:
 *
 *   java tools/JavaMove.java <classpath> <map.txt>
 *     one line per type: its binary name, its new qualified name (same simple name), e.g.
 *       org.daemoxcp.web.webserver.SSLWebServer$KafkaApi org.daemoxcp.web.handlers.kafka.KafkaApi
 */
public class JavaMove {

    // ===================== the analysis =====================

    static final class Analysis {
        JavacTask task;
        DocTrees trees;
        Elements elements;
        final List<CompilationUnitTree> units = new ArrayList<>();
        final Map<String, String> sources = new HashMap<>();
        final Map<String, CompilationUnitTree> unitOf = new HashMap<>();
    }

    static List<Path> sourceFiles(Path root) throws IOException {
        List<Path> files = new ArrayList<>();
        for (String dir : List.of("src/main/java", "tests")) {
            Path d = root.resolve(dir);
            if (!Files.isDirectory(d)) continue;
            Path planted = root.resolve("tests/planted");
            try (Stream<Path> s = Files.walk(d)) {
                s.filter(p -> p.toString().endsWith(".java") && !p.startsWith(planted)).sorted().forEach(files::add);
            }
        }
        return files;
    }

    static Analysis analyze(Path root, String classpath) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        StandardJavaFileManager fm = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8);
        List<String> options = List.of("-proc:none", "-nowarn", "-Xlint:none", "--release", "25",
                "-encoding", "UTF-8", "-cp", classpath, "-Xdoclint:reference/private");
        JavacTask task = (JavacTask) compiler.getTask(null, fm, diagnostics, options, null,
                fm.getJavaFileObjectsFromPaths(sourceFiles(root)));
        Iterable<? extends CompilationUnitTree> parsed = task.parse();
        task.analyze();
        List<String> errors = new ArrayList<>();
        for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics())
            if (d.getKind() == Diagnostic.Kind.ERROR) errors.add(d.toString());
        if (!errors.isEmpty()) {
            errors.stream().limit(30).forEach(System.err::println);
            throw new IllegalStateException(errors.size() + " compilation errors");
        }
        Analysis a = new Analysis();
        a.task = task;
        a.trees = DocTrees.instance(task);
        a.elements = task.getElements();
        for (CompilationUnitTree cu : parsed) {
            String file = root.relativize(Path.of(cu.getSourceFile().toUri())).toString();
            a.units.add(cu);
            a.sources.put(file, cu.getSourceFile().getCharContent(true).toString());
            a.unitOf.put(file, cu);
        }
        return a;
    }

    static String fileOf(Path root, CompilationUnitTree cu) {
        return root.relativize(Path.of(cu.getSourceFile().toUri())).toString();
    }

    // ===================== the names =====================

    /** A declaration by what it is, not by where it is written: the same before and after a move. */
    static String key(Element e, Elements elements) {
        if (e == null) return "?";
        return switch (e.getKind()) {
            case PACKAGE -> "P:" + ((PackageElement) e).getQualifiedName();
            case CLASS, INTERFACE, ENUM, RECORD, ANNOTATION_TYPE -> "T:" + elements.getBinaryName((TypeElement) e);
            case METHOD, CONSTRUCTOR -> "M:" + owner(e, elements) + "#" + e.getSimpleName() + ((ExecutableElement) e)
                    .getParameters().stream().map(p -> p.asType().toString()).toList();
            case FIELD, ENUM_CONSTANT, RECORD_COMPONENT -> "F:" + owner(e, elements) + "#" + e.getSimpleName();
            default -> "L:" + e.getKind() + ":" + e.getSimpleName() + ":" + e.asType();
        };
    }

    static String owner(Element e, Elements elements) {
        return e.getEnclosingElement() instanceof TypeElement t ? elements.getBinaryName(t).toString() : String.valueOf(e.getEnclosingElement());
    }

    record Move(String oldBinary, String newQualified) {
        String pkg() { return newQualified.substring(0, newQualified.lastIndexOf('.')); }
        String simple() { return newQualified.substring(newQualified.lastIndexOf('.') + 1); }
        String newFile() { return "src/main/java/" + newQualified.replace('.', '/') + ".java"; }
    }

    /** A replacement in the text of a file: [start, end) becomes text. */
    record Edit(int start, int end, String text, String why) {}

    /** A use of a name: the file it will be in after the move, the name, the declaration. */
    record Use(String file, String name, String key) {}

    /** A declaration outside the project's sources (the JDK, the libraries): its access does not change. */
    static final Object NOT_OURS = new Object();

    // ===================== the move =====================

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("usage: java tools/JavaMove.java <classpath> <map.txt>");
            System.exit(2);
        }
        System.exit(move(Path.of("").toAbsolutePath(), args[0], Path.of(args[1])));
    }

    static int move(Path root, String classpath, Path mapFile) throws IOException {
        Map<String, Move> moves = new LinkedHashMap<>();
        for (String l : Files.readAllLines(mapFile)) {
            String s = l.strip();
            if (s.isEmpty() || s.startsWith("#")) continue;
            String[] p = s.split("\\s+");
            if (p.length != 2 || !p[0].matches("[a-z][a-z0-9_.]*\\.[A-Z][A-Za-z0-9_$]*") || !p[1].matches("[a-z][a-z0-9_.]*\\.[A-Z][A-Za-z0-9_]*"))
                throw new IllegalArgumentException("invalid line: " + l);
            Move m = new Move(p[0], p[1]);
            if (!p[0].substring(p[0].lastIndexOf('$') + 1).equals(m.simple()))
                throw new IllegalArgumentException("a move keeps the simple name (rename first): " + l);
            if (moves.put(p[0], m) != null) throw new IllegalArgumentException("listed twice: " + p[0]);
        }
        Analysis a = analyze(root, classpath);
        Elements el = a.elements;
        DocTrees trees = a.trees;
        SourcePositions sp = trees.getSourcePositions();

        // The types, all members of one top-level class, static.
        Map<TypeElement, Move> moved = new IdentityHashMap<>();
        TypeElement outer = null;
        for (Move m : moves.values()) {
            TypeElement t = el.getTypeElement(m.oldBinary().replace('$', '.'));
            if (t == null || !el.getBinaryName(t).contentEquals(m.oldBinary())) throw new IllegalStateException("not found: " + m.oldBinary());
            if (t.getNestingKind() != NestingKind.MEMBER || !(t.getEnclosingElement() instanceof TypeElement o)
                    || o.getNestingKind() != NestingKind.TOP_LEVEL)
                throw new IllegalStateException("not a member of a top-level class: " + m.oldBinary());
            if (outer == null) outer = o;
            else if (outer != o) throw new IllegalStateException("one class at a time: " + m.oldBinary());
            if (t.getKind() == ElementKind.CLASS && !t.getModifiers().contains(Modifier.STATIC))
                throw new IllegalStateException("an inner (non-static) class cannot move: " + m.oldBinary());
            if (Files.exists(root.resolve(m.newFile()))) throw new IllegalStateException("already there: " + m.newFile());
            moved.put(t, m);
        }
        if (outer == null) throw new IllegalStateException("nothing to move");
        final TypeElement O = outer;
        String outerQualified = O.getQualifiedName().toString();
        String outerPkg = el.getPackageOf(O).getQualifiedName().toString();
        String outerSimple = O.getSimpleName().toString();
        TreePath outerPath = trees.getPath(O);
        CompilationUnitTree outerCu = outerPath.getCompilationUnit();
        String outerFile = fileOf(root, outerCu);
        String outerText = a.sources.get(outerFile);
        ClassTree outerTree = (ClassTree) outerPath.getLeaf();

        // ---- the regions: each moved class with the comments and blank lines right before it ----
        Map<TypeElement, int[]> region = new IdentityHashMap<>();
        int bodyOpen = outerText.indexOf('{', (int) sp.getStartPosition(outerCu, outerTree)
                + outerText.substring((int) sp.getStartPosition(outerCu, outerTree)).indexOf(outerSimple));
        int prevEnd = bodyOpen + 1;
        for (Tree member : outerTree.getMembers()) {
            long s = sp.getStartPosition(outerCu, member), e = sp.getEndPosition(outerCu, member);
            if (s < 0 || e < 0) continue;   // members the compiler adds (the default constructor)
            Element me = trees.getElement(new TreePath(outerPath, member));
            if (me instanceof TypeElement t && moved.containsKey(t)) {
                int start = outerText.indexOf('\n', prevEnd) + 1;
                if (start <= 0 || start > s) start = (int) s;
                String before = outerText.substring(start, (int) s);
                String stripped = before.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\n]*", "").strip();
                if (!stripped.isEmpty() && !stripped.startsWith("@"))
                    throw new IllegalStateException("something other than comments before " + t + ": " + stripped);
                int end = outerText.indexOf('\n', (int) e);
                end = end < 0 ? outerText.length() : end + 1;
                String after = outerText.substring((int) e, end).strip();
                if (!after.isEmpty() && !after.startsWith("//")) throw new IllegalStateException("code after " + t + " on its line");
                region.put(t, new int[]{start, end});
            }
            prevEnd = (int) e;
        }
        if (region.size() != moved.size()) throw new IllegalStateException("regions found " + region.size() + " of " + moved.size());

        // The unit a position will belong to: a moved type, or the file itself.
        java.util.function.BiFunction<String, Integer, Object> unitAt = (file, pos) -> {
            if (file.equals(outerFile))
                for (Map.Entry<TypeElement, int[]> r : region.entrySet())
                    if (pos >= r.getValue()[0] && pos < r.getValue()[1]) return r.getKey();
            return file;
        };
        java.util.function.Function<Object, String> pkgOfUnit = u -> u instanceof TypeElement t ? moved.get(t).pkg()
                : ((String) u).equals(outerFile) ? outerPkg
                : String.valueOf(a.unitOf.get((String) u).getPackageName());
        java.util.function.Function<Object, String> newFileOfUnit = u -> u instanceof TypeElement t ? moved.get(t).newFile() : (String) u;

        // The moved type that contains an element (or is it), or null.
        java.util.function.Function<Element, TypeElement> movedContaining = e -> {
            for (Element x = e; x != null; x = x.getEnclosingElement()) if (x instanceof TypeElement t && moved.containsKey(t)) return t;
            return null;
        };
        java.util.function.Function<Element, TypeElement> topOf = e -> {
            Element x = e;
            while (x != null && !(x instanceof TypeElement t && t.getNestingKind() == NestingKind.TOP_LEVEL)) x = x.getEnclosingElement();
            return (TypeElement) x;
        };
        // The unit where a declaration of the outer class's file will be.
        java.util.function.Function<Element, Object> declUnit = e -> {
            TypeElement m = movedContaining.apply(e);
            return m != null ? m : outerFile;
        };

        Map<String, List<Edit>> edits = new HashMap<>();
        Map<Object, Set<String>> imports = new HashMap<>();   // unit -> qualified names to import
        Map<Element, Integer> widen = new IdentityHashMap<>();   // 1 package, 2 public
        Map<Element, Object> declUnitCache = new IdentityHashMap<>();
        List<Object[]> docSimple = new ArrayList<>();   // file, unit, position, written name, type
        Map<String, int[]> removedRanges = new HashMap<>();
        List<Use> removedUses = new ArrayList<>(), addedUses = new ArrayList<>();
        Map<String, Integer> outerRefs = new HashMap<>(), outerRefsGone = new HashMap<>();
        String outerKey = key(O, el);

        for (CompilationUnitTree cu : a.units) {
            String file = fileOf(root, cu);
            String text = a.sources.get(file);
            List<Edit> fe = edits.computeIfAbsent(file, k -> new ArrayList<>());
            new TreePathScanner<Void, Void>() {
                boolean inImport = false;

                Object unit(Tree t) { return unitAt.apply(file, (int) sp.getStartPosition(cu, t)); }

                void needImport(Object unit, String qualified) {
                    imports.computeIfAbsent(unit, k -> new TreeSet<>()).add(qualified);
                }

                /**
                 * The access a reference from this unit needs to e, when the reference or the declaration moves to
                 * another file: package-private is enough in the same package, otherwise public. The types around
                 * e need it too, up to its top-level type.
                 */
                void access(Element e, Object site) {
                    if (e == null || e.getKind() == ElementKind.PACKAGE) return;
                    Object d = declUnitCache.computeIfAbsent(e, x -> {
                        TreePath p = trees.getPath(x);
                        if (p == null) return NOT_OURS;
                        String df = fileOf(root, p.getCompilationUnit());
                        return df.equals(outerFile) ? declUnit.apply(x) : df;
                    });
                    if (d == NOT_OURS || d.equals(site)) return;
                    if (!(site instanceof TypeElement) && !(d instanceof TypeElement)) return;   // neither moves
                    int need = pkgOfUnit.apply(d).equals(pkgOfUnit.apply(site)) ? 1 : 2;
                    for (Element x = e; x != null && x.getKind() != ElementKind.PACKAGE; x = x.getEnclosingElement()) {
                        widen.merge(x, need, Math::max);
                        if (x == d || x instanceof TypeElement t && t.getNestingKind() == NestingKind.TOP_LEVEL) break;
                    }
                }

                @Override public Void visitImport(ImportTree node, Void v) {
                    inImport = true;
                    try { return super.visitImport(node, v); } finally { inImport = false; }
                }

                @Override public Void visitIdentifier(IdentifierTree node, Void v) {
                    Element e = trees.getElement(getCurrentPath());
                    int pos = (int) sp.getStartPosition(cu, node);
                    Object u = unit(node);
                    if (e == O && !inImport) outerRefs.merge(file, 1, Integer::sum);
                    if (e instanceof TypeElement t) {
                        Move m = moved.get(t);
                        if (m != null) {
                            if (u != t) needImport(u, m.newQualified());
                        } else if (u instanceof TypeElement mu && t.getEnclosingElement() == O) {
                            // A member type of the old class (still there) used by its simple name in moved code.
                            fe.add(new Edit(pos, pos, outerSimple + ".", "qualify"));
                            addedUses.add(new Use(newFileOfUnit.apply(u), outerSimple, outerKey));
                            needImport(u, outerQualified);
                        } else if (u instanceof TypeElement mu && !inImport) {
                            TypeElement own = movedContaining.apply(t);
                            if (own != mu) {
                                String q = t.getQualifiedName().toString();
                                boolean lang = t.getNestingKind() == NestingKind.TOP_LEVEL
                                        && el.getPackageOf(t).getQualifiedName().contentEquals("java.lang");
                                if (!lang) needImport(u, q);
                            }
                        }
                    } else if (e != null && u instanceof TypeElement mu && e.getEnclosingElement() == O
                               && (e.getKind() == ElementKind.FIELD || e.getKind() == ElementKind.METHOD || e.getKind() == ElementKind.ENUM_CONSTANT)) {
                        if (!e.getModifiers().contains(Modifier.STATIC))
                            throw new IllegalStateException("an instance member of the old class in moved code: " + e + " at " + file + "@" + pos);
                        fe.add(new Edit(pos, pos, outerSimple + ".", "qualify"));
                        addedUses.add(new Use(newFileOfUnit.apply(u), outerSimple, outerKey));
                        needImport(u, outerQualified);
                    }
                    access(e, u);
                    return super.visitIdentifier(node, v);
                }

                @Override public Void visitMemberSelect(MemberSelectTree node, Void v) {
                    Element e = trees.getElement(getCurrentPath());
                    Object u = unit(node);
                    if (e instanceof TypeElement t && moved.containsKey(t)) {
                        Move m = moved.get(t);
                        int s = (int) sp.getStartPosition(cu, node), end = (int) sp.getEndPosition(cu, node);
                        if (s < 0 || end <= s) {
                            // Written by the compiler, not in the text: nothing to change; said, to be looked at.
                            long near = sp.getStartPosition(cu, getCurrentPath().getParentPath().getLeaf());
                            System.out.println("NOT IN THE TEXT: " + node + " in " + file + " near line "
                                    + (near < 0 ? "?" : cu.getLineMap().getLineNumber(near)));
                            return null;
                        }
                        String written = text.substring(s, end);
                        if (!written.endsWith(m.simple())) throw new IllegalStateException("unexpected text " + written + " at " + file + "@" + s);
                        String replacement = inImport ? m.newQualified() : m.simple();
                        if (!inImport && u != t) needImport(u, m.newQualified());
                        fe.add(new Edit(s, end - m.simple().length(), "", "unqualify"));
                        removedRanges.put(file + "@" + s, new int[]{s, end - m.simple().length()});
                        if (inImport) fe.add(new Edit(end - m.simple().length(), end, replacement, "import"));
                        // The old class and the packages written in front are gone; the simple name stays.
                        new TreePathScanner<Void, Void>() {
                            @Override public Void visitIdentifier(IdentifierTree n, Void x) {
                                Element ie = trees.getElement(getCurrentPath());
                                if (!inImport) removedUses.add(new Use(newFileOfUnit.apply(u), n.getName().toString(), key(ie, el)));
                                if (ie == O && !inImport) outerRefsGone.merge(file, 1, Integer::sum);
                                if (ie == O && !inImport) outerRefs.merge(file, 1, Integer::sum);
                                return null;
                            }
                            @Override public Void visitMemberSelect(MemberSelectTree n, Void x) {
                                Element ie = trees.getElement(getCurrentPath());
                                if (!inImport) removedUses.add(new Use(newFileOfUnit.apply(u), n.getIdentifier().toString(), key(ie, el)));
                                return super.visitMemberSelect(n, x);
                            }
                        }.scan(new TreePath(getCurrentPath(), node.getExpression()), null);
                        access(e, u);
                        return null;
                    }
                    access(e, u);
                    return super.visitMemberSelect(node, v);
                }

                @Override public Void visitMemberReference(MemberReferenceTree node, Void v) {
                    access(trees.getElement(getCurrentPath()), unit(node));
                    return super.visitMemberReference(node, v);
                }

                @Override public Void visitNewClass(NewClassTree node, Void v) {
                    access(trees.getElement(getCurrentPath()), unit(node));
                    return super.visitNewClass(node, v);
                }

                @Override public Void visitClass(ClassTree node, Void v) {
                    docLinks(getCurrentPath());
                    return super.visitClass(node, v);
                }

                @Override public Void visitMethod(MethodTree node, Void v) {
                    docLinks(getCurrentPath());
                    return super.visitMethod(node, v);
                }

                @Override public Void visitVariable(VariableTree node, Void v) {
                    docLinks(getCurrentPath());
                    return super.visitVariable(node, v);
                }

                /** The {@link} and @see of a declaration's comment that name a moved type through its old class. */
                void docLinks(TreePath path) {
                    DocCommentTree dc = trees.getDocCommentTree(path);
                    if (dc == null) return;
                    DocSourcePositions dsp = trees.getSourcePositions();
                    Object u = unitAt.apply(file, (int) sp.getStartPosition(cu, path.getLeaf()));
                    new DocTreePathScanner<Void, Void>() {
                        @Override public Void visitReference(ReferenceTree ref, Void x) {
                            Element e = trees.getElement(getCurrentPath());
                            if (e == null) return null;
                            String sig = ref.getSignature();
                            int s = (int) dsp.getStartPosition(cu, dc, ref);
                            if (s < 0 || !text.startsWith(sig, s)) return null;
                            int hash = sig.indexOf('#');
                            String cls = (hash < 0 ? sig : sig.substring(0, hash)).strip();
                            if (cls.contains("(")) return null;
                            TypeElement target = e instanceof TypeElement t ? t
                                    : e.getEnclosingElement() instanceof TypeElement te ? te : null;
                            if (target == null) return null;
                            TypeElement m = movedContaining.apply(target);
                            String oldCanon = target.getQualifiedName().toString();
                            if (m != null && !cls.isEmpty()) {
                                // A moved type (or one inside it): written through the old class it needs its new name.
                                String newCanon = moved.get(m).newQualified() + oldCanon.substring(m.getQualifiedName().length());
                                String to = cls;
                                if (u == m) {
                                    if (cls.startsWith(outerQualified + ".")) to = cls.substring(outerQualified.length() + 1);
                                    else if (cls.startsWith(outerSimple + ".")) to = cls.substring(outerSimple.length() + 1);
                                } else if (!cls.equals(newCanon)) to = newCanon;
                                if (!to.equals(cls)) fe.add(new Edit(s, s + cls.length(), to, "doc"));
                            } else if (u instanceof TypeElement mu && m == null) {
                                if (cls.isEmpty() && target == O) {
                                    fe.add(new Edit(s, s, outerQualified, "doc"));   // #member of the old class, from moved code
                                } else if (!cls.isEmpty() && !cls.contains(".") && target.getEnclosingElement() == O) {
                                    fe.add(new Edit(s, s, outerQualified + ".", "doc"));   // a member type of the old class
                                } else if (!cls.isEmpty() && !cls.contains(".")) {
                                    // A type by its simple name: fine if the new file imports it, otherwise written in full.
                                    docSimple.add(new Object[]{file, mu, s, cls, target});
                                }
                            }
                            return null;
                        }
                    }.scan(new DocTreePath(path, dc), null);
                }
            }.scan(cu, null);
        }

        // The documentation's simple type names in moved code that the new file does not import: written in full.
        for (Object[] d : docSimple) {
            TypeElement t = (TypeElement) d[4];
            String q = t.getQualifiedName().toString();
            boolean lang = t.getNestingKind() == NestingKind.TOP_LEVEL && el.getPackageOf(t).getQualifiedName().contentEquals("java.lang");
            boolean samePkg = t.getNestingKind() == NestingKind.TOP_LEVEL
                    && el.getPackageOf(t).getQualifiedName().contentEquals(pkgOfUnit.apply(d[1]));
            if (lang || samePkg || imports.getOrDefault(d[1], Set.of()).contains(q) || movedContaining.apply(t) == d[1]) continue;
            int at = (Integer) d[2];
            edits.get((String) d[0]).add(new Edit(at, at + ((String) d[3]).length(), q, "doc"));
        }

        // ---- widening, written on the declarations ----
        List<String> widened = new ArrayList<>();
        for (Map.Entry<Element, Integer> w : widen.entrySet()) {
            Element e = w.getKey();
            Set<Modifier> mods = e.getModifiers();
            int has = mods.contains(Modifier.PUBLIC) ? 3 : mods.contains(Modifier.PROTECTED) ? 1 : mods.contains(Modifier.PRIVATE) ? 0 : 1;
            if (e.getEnclosingElement() != null && e.getEnclosingElement().getKind() == ElementKind.INTERFACE) has = 3;
            if (e.getKind() == ElementKind.ENUM_CONSTANT) has = 3;
            int need = w.getValue() == 2 ? 3 : 1;
            boolean protectedToPublic = mods.contains(Modifier.PROTECTED) && need == 3;
            if (has >= need && !protectedToPublic) continue;
            TreePath dp = trees.getPath(e);
            if (dp == null) throw new IllegalStateException("no declaration to widen: " + e);
            Tree decl = dp.getLeaf();
            CompilationUnitTree dcu = dp.getCompilationUnit();
            String dfile = fileOf(root, dcu), dtext = a.sources.get(dfile);
            int ds = (int) sp.getStartPosition(dcu, decl);
            if (ds < 0) {
                // Written by the compiler (a default constructor): it has the access of its class, widened with it.
                if (e.getKind() == ElementKind.CONSTRUCTOR) continue;
                throw new IllegalStateException("no text to widen: " + e);
            }
            ModifiersTree mt = decl instanceof ClassTree c ? c.getModifiers() : decl instanceof MethodTree mth ? mth.getModifiers()
                    : decl instanceof VariableTree var ? var.getModifiers() : null;
            if (mt == null) throw new IllegalStateException("no modifiers for " + e);
            int ms = (int) sp.getStartPosition(dcu, mt), me = (int) sp.getEndPosition(dcu, mt);
            String word = mods.contains(Modifier.PRIVATE) ? "private" : mods.contains(Modifier.PROTECTED) ? "protected" : null;
            String to = need == 3 ? "public" : "";
            List<Edit> fe = edits.computeIfAbsent(dfile, k -> new ArrayList<>());
            if (word != null) {
                int at = findWord(dtext, ms < 0 ? ds : ms, me < 0 ? ds + 200 : me, word);
                if (at < 0) throw new IllegalStateException("'" + word + "' not found for " + e);
                int len = word.length();
                if (to.isEmpty()) while (at + len < dtext.length() && dtext.charAt(at + len) == ' ') len++;
                fe.add(new Edit(at, at + len, to, "widen"));
            } else {
                int at = ds;
                if (!mt.getAnnotations().isEmpty()) {
                    at = (int) sp.getEndPosition(dcu, mt.getAnnotations().get(mt.getAnnotations().size() - 1));
                    while (Character.isWhitespace(dtext.charAt(at))) at++;
                }
                fe.add(new Edit(at, at, "public ", "widen"));
            }
            widened.add((need == 3 ? "public  " : "package ") + e.getKind() + " " + owner(e, el) + "#" + e.getSimpleName());
        }
        // The moved classes lose "static" (a top-level class is static by nature) and "private"/"protected" if left.
        for (Map.Entry<TypeElement, int[]> r : region.entrySet()) {
            ClassTree ct = trees.getTree(r.getKey());
            ModifiersTree mt = ct.getModifiers();
            int ms = (int) sp.getStartPosition(outerCu, mt), me = (int) sp.getEndPosition(outerCu, mt);
            if (r.getKey().getModifiers().contains(Modifier.STATIC) && ms >= 0) {
                int at = findWord(outerText, ms, me, "static");
                if (at >= 0) {
                    int len = 6;
                    while (outerText.charAt(at + len) == ' ') len++;
                    edits.get(outerFile).add(new Edit(at, at + len, "", "static"));
                }
            }
        }
        // ---- the indentation of the moved classes: four spaces less, text blocks only if it leaves them the same ----
        for (Map.Entry<TypeElement, int[]> r : region.entrySet()) {
            int[] reg = r.getValue();
            List<int[]> blocks = new ArrayList<>();
            new TreePathScanner<Void, Void>() {
                @Override public Void visitLiteral(LiteralTree node, Void v) {
                    int s = (int) sp.getStartPosition(outerCu, node), e = (int) sp.getEndPosition(outerCu, node);
                    if (s >= 0 && outerText.startsWith("\"\"\"", s)) blocks.add(new int[]{s, e});
                    return null;
                }
            }.scan(trees.getPath(r.getKey()), null);
            Set<Integer> keep = new TreeSet<>();   // line starts left as they are
            for (int[] b : blocks) {
                List<Integer> lines = new ArrayList<>();
                for (int i = outerText.indexOf('\n', b[0]) + 1; i > 0 && i < b[1]; i = outerText.indexOf('\n', i) + 1) lines.add(i);
                boolean uniform = true;
                for (int ls : lines) {
                    int le = outerText.indexOf('\n', ls);
                    String line = outerText.substring(ls, le < 0 ? outerText.length() : le);
                    if (!line.isBlank() && !line.startsWith("    ")) uniform = false;
                }
                if (!uniform) keep.addAll(lines);
            }
            for (int ls = reg[0]; ls < reg[1]; ) {
                int le = outerText.indexOf('\n', ls);
                if (le < 0 || le >= reg[1]) le = reg[1] - 1;
                if (!keep.contains(ls) && outerText.startsWith("    ", ls)) edits.get(outerFile).add(new Edit(ls, ls + 4, "", "dedent"));
                ls = le + 1;
            }
        }

        // ---- the texts ----
        Map<String, String> out = new TreeMap<>();
        for (Map.Entry<String, List<Edit>> f : edits.entrySet()) {
            String file = f.getKey();
            // The compiler visits some names twice (the class of an anonymous class is also its "extends"): the same
            // edit twice is one edit. Two different edits on the same text are still refused below.
            List<Edit> list = new ArrayList<>(new java.util.LinkedHashSet<>(f.getValue()));
            String text = a.sources.get(file);
            list.sort(Comparator.comparingInt(Edit::start).thenComparingInt(Edit::end));
            for (int i = 1; i < list.size(); i++)
                if (list.get(i).start() < list.get(i - 1).end())
                    throw new IllegalStateException("edits overlap in " + file + ": " + list.get(i - 1) + " " + list.get(i));
            if (file.equals(outerFile)) {
                for (Map.Entry<TypeElement, int[]> r : region.entrySet()) {
                    int[] reg = r.getValue();
                    Move m = moved.get(r.getKey());
                    String body = apply(text, list, reg[0], reg[1]).replaceFirst("^(\\s*\\n)+", "");
                    out.put(m.newFile(), "package " + m.pkg() + ";\n\n" + importBlock(imports.get(r.getKey()), m.pkg(), Set.of()) + body);
                }
                StringBuilder rest = new StringBuilder();
                int at = 0;
                List<int[]> regs = new ArrayList<>(region.values());
                regs.sort(Comparator.comparingInt(x -> x[0]));
                for (int[] reg : regs) { rest.append(apply(text, list, at, reg[0])); at = reg[1]; }
                rest.append(apply(text, list, at, text.length()));
                out.put(file, addImports(rest.toString(), imports.get(file), outerPkg, outerFile, false, outerQualified));
            } else {
                String t = apply(text, list, 0, text.length());
                boolean dropOuter = outerRefs.getOrDefault(file, 0) > 0 && outerRefs.get(file).equals(outerRefsGone.getOrDefault(file, 0));
                String pkg = String.valueOf(a.unitOf.get(file).getPackageName());
                String n = addImports(t, imports.get(file), pkg, file, dropOuter, outerQualified);
                if (!n.equals(text)) out.put(file, n);
            }
        }
        for (Map.Entry<String, String> o : out.entrySet()) {
            Path target = root.resolve(o.getKey());
            Files.createDirectories(target.getParent());
            Files.writeString(target, o.getValue(), StandardCharsets.UTF_8);
        }
        System.out.println("moved " + moved.size() + " types; files written " + out.size() + "; widened " + widened.size() + ":");
        widened.stream().sorted().forEach(w -> System.out.println("  " + w));

        // ---- the check ----
        Map<String, Integer> expected = new TreeMap<>();
        Map<String, String> binaryMap = new TreeMap<>(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));
        // The old names as the keys write them: binary (Outer$Type) and canonical (Outer.Type, in parameter types).
        for (Move m : moves.values()) {
            binaryMap.put(m.oldBinary(), m.newQualified());
            binaryMap.put(m.oldBinary().replace('$', '.'), m.newQualified());
        }
        java.util.function.Function<String, String> mapKey = k -> {
            for (Map.Entry<String, String> b : binaryMap.entrySet())
                k = k.replaceAll(java.util.regex.Pattern.quote(b.getKey()) + "(?![A-Za-z0-9_])", java.util.regex.Matcher.quoteReplacement(b.getValue()));
            return k;
        };
        for (Use x : uses(root, a, unitAt, newFileOfUnit)) expected.merge(x.file() + " " + x.name() + " " + mapKey.apply(x.key()), 1, Integer::sum);
        for (Use x : removedUses) expected.merge(x.file() + " " + x.name() + " " + mapKey.apply(x.key()), -1, Integer::sum);
        for (Use x : addedUses) expected.merge(x.file() + " " + x.name() + " " + x.key(), 1, Integer::sum);
        Analysis after = analyze(root, classpath);
        Map<String, Integer> got = new TreeMap<>();
        for (Use x : uses(root, after, (f, p) -> f, u -> (String) u)) got.merge(x.file() + " " + x.name() + " " + x.key(), 1, Integer::sum);
        expected.values().removeIf(c -> c == 0);
        int bad = 0;
        Set<String> all = new TreeSet<>(expected.keySet());
        all.addAll(got.keySet());
        for (String k : all) {
            int ex = expected.getOrDefault(k, 0), g = got.getOrDefault(k, 0);
            if (ex != g && bad++ < 40) System.out.println("DOES NOT MATCH: " + k + " expected " + ex + ", found " + g);
        }
        int total = got.values().stream().mapToInt(Integer::intValue).sum();
        System.out.println(bad == 0 ? "CHECK: all " + total + " uses of names point to the same declarations as before"
                : "CHECK FAILED: " + bad + " differences");
        return bad == 0 ? 0 : 1;
    }

    /** Every use of a name outside the imports: the file it will be in, the name, the declaration. */
    static List<Use> uses(Path root, Analysis a, java.util.function.BiFunction<String, Integer, Object> unitAt,
                          java.util.function.Function<Object, String> newFile) {
        List<Use> list = new ArrayList<>();
        SourcePositions sp = a.trees.getSourcePositions();
        for (CompilationUnitTree cu : a.units) {
            String file = fileOf(root, cu);
            String text = a.sources.get(file);
            new TreePathScanner<Void, Void>() {
                void use(Tree t, String name, int pos) {
                    if (pos < 0 || name.equals("this") || name.equals("super") || name.equals("class") || !text.startsWith(name, pos)) return;
                    Element e = a.trees.getElement(getCurrentPath());
                    if (e == null) return;
                    list.add(new Use(newFile.apply(unitAt.apply(file, pos)), name, key(e, a.elements)));
                }
                @Override public Void visitImport(ImportTree node, Void v) { return null; }
                @Override public Void visitPackage(com.sun.source.tree.PackageTree node, Void v) { return null; }
                @Override public Void visitIdentifier(IdentifierTree node, Void v) {
                    use(node, node.getName().toString(), (int) sp.getStartPosition(cu, node));
                    return super.visitIdentifier(node, v);
                }
                @Override public Void visitMemberSelect(MemberSelectTree node, Void v) {
                    String name = node.getIdentifier().toString();
                    long end = sp.getEndPosition(cu, node);
                    use(node, name, end < 0 ? -1 : (int) end - name.length());
                    return super.visitMemberSelect(node, v);
                }
                @Override public Void visitMemberReference(MemberReferenceTree node, Void v) {
                    String name = node.getName().toString();
                    long end = sp.getEndPosition(cu, node);
                    if (!name.equals("<init>")) use(node, name, end < 0 ? -1 : (int) end - name.length());
                    return super.visitMemberReference(node, v);
                }
            }.scan(cu, null);
        }
        return list;
    }

    /** The text from start to end with the edits inside it applied. */
    static String apply(String text, List<Edit> edits, int start, int end) {
        StringBuilder sb = new StringBuilder();
        int at = start;
        for (Edit e : edits) {
            if (e.start() < start && e.end() > start) throw new IllegalStateException("an edit crosses the start of a region: " + e);
            if (e.start() < start || e.start() >= end) continue;
            if (e.end() > end) throw new IllegalStateException("an edit crosses the end of a region: " + e);
            sb.append(text, at, e.start()).append(e.text());
            at = e.end();
        }
        sb.append(text, at, end);
        return sb.toString();
    }

    static int findWord(String text, int from, int to, String word) {
        for (int i = text.indexOf(word, from); i >= 0 && i < to; i = text.indexOf(word, i + 1)) {
            boolean b = i > 0 && Character.isJavaIdentifierPart(text.charAt(i - 1));
            boolean f = i + word.length() < text.length() && Character.isJavaIdentifierPart(text.charAt(i + word.length()));
            if (!b && !f) return i;
        }
        return -1;
    }

    /** The import lines of a new file: the types it uses from other packages, sorted. */
    static String importBlock(Set<String> names, String pkg, Set<String> already) {
        if (names == null || names.isEmpty()) return "";
        TreeSet<String> own = new TreeSet<>(), java = new TreeSet<>();
        Map<String, String> bySimple = new HashMap<>();
        for (String q : names) {
            String p = q.substring(0, q.lastIndexOf('.'));
            if (p.equals(pkg) || already.contains(q)) continue;
            String simple = q.substring(q.lastIndexOf('.') + 1);
            String prev = bySimple.put(simple, q);
            if (prev != null && !prev.equals(q)) throw new IllegalStateException("two types named " + simple + ": " + prev + ", " + q);
            (q.startsWith("java.") || q.startsWith("javax.") ? java : own).add(q);
        }
        StringBuilder sb = new StringBuilder();
        for (String q : own) sb.append("import ").append(q).append(";\n");
        if (!own.isEmpty() && !java.isEmpty()) sb.append('\n');
        for (String q : java) sb.append("import ").append(q).append(";\n");
        return sb.length() == 0 ? "" : sb.append('\n').toString();
    }

    /** A file with the imports it now needs added after its last import, and the old class's import dropped if unused. */
    static String addImports(String text, Set<String> names, String pkg, String file, boolean dropOuter, String outerQualified) {
        String t = text;
        if (dropOuter) t = t.replaceFirst("(?m)^import " + java.util.regex.Pattern.quote(outerQualified) + ";\\n", "");
        if (names == null || names.isEmpty()) return t;
        Set<String> present = new TreeSet<>();
        java.util.regex.Matcher im = java.util.regex.Pattern.compile("(?m)^import\\s+([A-Za-z0-9_.]+)\\s*;").matcher(t);
        int lastEnd = -1;
        Map<String, String> simpleTaken = new HashMap<>();
        while (im.find()) {
            present.add(im.group(1));
            simpleTaken.put(im.group(1).substring(im.group(1).lastIndexOf('.') + 1), im.group(1));
            lastEnd = im.end();
        }
        StringBuilder add = new StringBuilder();
        for (String q : names) {
            if (q.substring(0, q.lastIndexOf('.')).equals(pkg) || present.contains(q)) continue;
            String simple = q.substring(q.lastIndexOf('.') + 1);
            String other = simpleTaken.get(simple);
            if (other != null && !other.equals(q)) throw new IllegalStateException(file + " already imports a " + simple + ": " + other);
            add.append("import ").append(q).append(";\n");
        }
        if (add.length() == 0) return t;
        if (lastEnd < 0) {
            java.util.regex.Matcher p = java.util.regex.Pattern.compile("(?m)^package\\s+[A-Za-z0-9_.]+\\s*;\\n").matcher(t);
            if (!p.find()) throw new IllegalStateException("no package line in " + file);
            return t.substring(0, p.end()) + "\n" + add + t.substring(p.end());
        }
        int eol = t.indexOf('\n', lastEnd) + 1;
        return t.substring(0, eol) + add + t.substring(eol);
    }
}
