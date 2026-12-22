import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.spi.ToolProvider;
import java.util.stream.Stream;

/**
 * The proof that a move or a rename of classes changed only names: every class compiled before has a class compiled
 * after, and their code is the same, instruction by instruction.
 *
 * Each class is printed with javap (-c -p -constants: every member, its code, its constants), together with its table of
 * bootstrap methods from javap -v: a string built with + keeps its text there ("Error: \u0001"), not in the code, and
 * so does a lambda its target (found by trying: a changed text in a concatenation passed unseen). In the old one the old
 * class names become the new ones; the numbers of the constant pool, which only say where a constant was written,
 * are left out. What remains must be identical. A declaration that differs only by public/protected/private is a
 * widening (tools/JavaMove.java lists the ones it made): those are counted and listed, never taken as the same code.
 *
 * The tables of a switch over an enum are the one thing the compiler places by file: they live in a hidden class of
 * the top-level type ($SwitchMap$...), so a moved switch finds its table in a new hidden class. Those classes are
 * paired by the tables they hold, and compared like the others; the code that reads a table is compared without the
 * name of the class that holds it.
 *
 *   java tools/SameBytecode.java <classes before> <classes after> <map> [<map>...] [--access=<file>]
 *     each map one step, applied in order, in the formats of tools/JavaRename.java ("type:<binary name> <new simple
 *     name>") or of tools/JavaMove.java ("<binary name> <new qualified name>").
 *     --access: the widenings tools/JavaMove.java printed ("public  METHOD <class>#<name>"); then a wider access is
 *     the same code only if it is on that list, and every line of the list must be found.
 */
public class SameBytecode {

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: java tools/SameBytecode.java <classes before> <classes after> <map> [<map>...]");
            System.exit(2);
        }
        Path before = Path.of(args[0]), after = Path.of(args[1]);
        List<Map<String, String>> steps = new ArrayList<>();
        Path accessFile = null;
        for (int i = 2; i < args.length; i++) {
            if (args[i].startsWith("--access=")) accessFile = Path.of(args[i].substring("--access=".length()));
            else steps.add(readMap(Path.of(args[i])));
        }

        Map<String, Path> oldClasses = classes(before), newClasses = classes(after);
        Map<String, String> rename = new TreeMap<>(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));
        for (String b : oldClasses.keySet()) {
            String n = map(b, steps);
            if (!n.equals(b)) rename.put(b, n);
        }
        ToolProvider javap = ToolProvider.findFirst("javap").orElseThrow();
        int same = 0, widened = 0, bad = 0;
        List<String> widenings = new ArrayList<>();
        // The switch tables first: paired by the tables they hold.
        Map<String, List<String>> newTables = new TreeMap<>();
        // (The names are copied first: a TreeMap reuses its entries when a key is removed.)
        for (String name : List.copyOf(newClasses.keySet())) {
            String text = print(javap, newClasses.get(name));
            String key = switchTables(text);
            if (key == null) continue;
            newClasses.remove(name);
            if (newTables.put(key, normalize(text.replace(name, "SWITCH-TABLES"), Map.of())) != null)
                throw new IllegalStateException("two hidden classes with the same tables: " + key);
        }
        for (String name : List.copyOf(oldClasses.keySet())) {
            String text = print(javap, oldClasses.get(name));
            String key = switchTables(text);
            if (key == null) continue;
            oldClasses.remove(name);
            List<String> n = newTables.remove(key);
            if (n == null) { System.out.println("SWITCH TABLES NOT FOUND AFTER: " + name + " " + key); bad++; continue; }
            if (!normalize(text.replace(name, "SWITCH-TABLES"), Map.of()).equals(n)) {
                System.out.println("SWITCH TABLES DIFFERENT: " + name + " " + key); bad++; continue;
            }
            same++;
        }
        for (String k : newTables.keySet()) { System.out.println("SWITCH TABLES ONLY AFTER: " + k); bad++; }
        for (Map.Entry<String, Path> c : oldClasses.entrySet()) {
            String newName = map(c.getKey(), steps);
            Path np = newClasses.remove(newName);
            if (np == null) { System.out.println("MISSING AFTER: " + c.getKey() + " (expected " + newName + ")"); bad++; continue; }
            List<String> o = normalize(print(javap, c.getValue()), rename);
            List<String> n = normalize(print(javap, np), Map.of());
            if (o.equals(n)) { same++; continue; }
            if (o.size() == n.size()) {
                List<String> diffs = new ArrayList<>();
                boolean onlyAccess = true;
                for (int i = 0; i < o.size(); i++) {
                    if (o.get(i).equals(n.get(i))) continue;
                    if (!withoutAccess(o.get(i)).equals(withoutAccess(n.get(i)))) { onlyAccess = false; break; }
                    diffs.add(o.get(i).strip() + "  ->  " + n.get(i).strip());
                }
                if (onlyAccess) {
                    widened++;
                    for (String d : diffs) widenings.add(newName + ": " + d);
                    continue;
                }
            }
            bad++;
            System.out.println("DIFFERENT: " + c.getKey() + " -> " + newName);
            int shown = 0;
            for (int i = 0; i < Math.max(o.size(), n.size()) && shown < 8; i++) {
                String a = i < o.size() ? o.get(i) : "<none>", b = i < n.size() ? n.get(i) : "<none>";
                if (!a.equals(b)) { System.out.println("   before: " + a.strip() + "\n   after:  " + b.strip()); shown++; }
            }
        }
        for (String extra : newClasses.keySet()) { System.out.println("ONLY AFTER: " + extra); bad++; }
        if (accessFile != null) {
            // The widenings found must be the ones the move made: each declaration by class and name.
            java.util.Set<String> expected = new java.util.TreeSet<>(), found = new java.util.TreeSet<>();
            for (String l : Files.readAllLines(accessFile)) {
                String[] p = l.strip().split("\\s+");
                if (p.length != 3 || !p[2].contains("#")) continue;
                String owner = map(p[2].substring(0, p[2].indexOf('#')), steps), name = p[2].substring(p[2].indexOf('#') + 1);
                expected.add(p[1].equals("CLASS") || p[1].equals("INTERFACE") || p[1].equals("ENUM") || p[1].equals("RECORD")
                        ? map(p[2].replace('#', '$'), steps) + "#<class>" : owner + "#" + name);
            }
            for (String w : widenings) {
                String cls = w.substring(0, w.indexOf(": ")), decl = w.substring(w.indexOf(": ") + 2, w.indexOf("  ->  "));
                String member;
                if (decl.matches(".*\\b(class|interface|enum|record) " + Pattern.quote(cls) + "\\b.*")) member = "<class>";
                else if (decl.matches(".*\\b" + Pattern.quote(cls) + "\\(.*")) member = "<init>";
                else {
                    Matcher m = Pattern.compile("([A-Za-z_$][A-Za-z0-9_$]*)\\s*(\\(|;| =)").matcher(decl);
                    member = m.find() ? m.group(1) : decl;
                }
                // An implicit constructor has its class's access: it widens with it.
                if (member.equals("<init>") && expected.contains(cls + "#<class>")) continue;
                found.add(cls + "#" + member);
            }
            for (String x : found) if (!expected.contains(x)) { System.out.println("WIDER ACCESS NOT MADE BY THE MOVE: " + x); bad++; }
            for (String x : expected) if (!found.contains(x)) { System.out.println("WIDENING LISTED BUT NOT FOUND: " + x); bad++; }
            System.out.println("widenings: " + found.size() + " found, " + expected.size() + " listed by the move");
        }
        System.out.println("access changed (" + widenings.size() + " declarations, in " + widened + " classes):");
        widenings.forEach(w -> System.out.println("  " + w));
        System.out.println(bad == 0
                ? "SAME CODE: " + (same + widened) + " classes, " + rename.size() + " of them under a new name; " + widened + " with a wider access"
                : "NOT THE SAME: " + bad + " classes");
        System.exit(bad == 0 ? 0 : 1);
    }

    /** The binary name of every class in a folder of compiled classes. */
    static Map<String, Path> classes(Path dir) throws IOException {
        Map<String, Path> m = new TreeMap<>();
        try (Stream<Path> s = Files.walk(dir)) {
            s.filter(p -> p.toString().endsWith(".class")).forEach(p -> {
                String rel = dir.relativize(p).toString();
                m.put(rel.substring(0, rel.length() - 6).replace('/', '.'), p);
            });
        }
        return m;
    }

    static Map<String, String> readMap(Path file) throws IOException {
        Map<String, String> m = new TreeMap<>(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));
        for (String l : Files.readAllLines(file)) {
            String s = l.strip();
            if (s.isEmpty() || s.startsWith("#")) continue;
            String[] p = s.split("\\s+");
            if (p.length != 2) throw new IllegalArgumentException("invalid line: " + l);
            if (p[0].startsWith("type:")) {
                String bin = p[0].substring(5);
                int cut = Math.max(bin.lastIndexOf('$'), bin.lastIndexOf('.'));
                m.put(bin, bin.substring(0, cut + 1) + p[1]);
            } else if (p[0].contains(":")) {
                throw new IllegalArgumentException("only types are mapped here: " + l);
            } else {
                m.put(p[0], p[1]);
            }
        }
        return m;
    }

    /** A binary name after the steps: a mapped class, or a class inside one ($...), takes the new name. */
    static String map(String binary, List<Map<String, String>> steps) {
        String b = binary;
        for (Map<String, String> step : steps) {
            for (Map.Entry<String, String> e : step.entrySet()) {
                if (b.equals(e.getKey()) || b.startsWith(e.getKey() + "$")) { b = e.getValue() + b.substring(e.getKey().length()); break; }
            }
        }
        return b;
    }

    static String print(ToolProvider javap, Path classFile) {
        String code = run(javap, "-c", "-p", "-constants", classFile.toString());
        // The bootstrap methods: their arguments are the texts of the concatenations and the targets of the lambdas.
        StringBuilder bsm = new StringBuilder();
        boolean in = false;
        for (String l : run(javap, "-v", "-p", classFile.toString()).split("\n")) {
            if (l.equals("BootstrapMethods:")) { in = true; bsm.append("BOOTSTRAP METHODS:\n"); continue; }
            if (in && !l.startsWith(" ")) in = false;
            if (in) bsm.append(l).append('\n');
        }
        return code + "\n" + bsm;
    }

    static String run(ToolProvider javap, String... args) {
        StringWriter out = new StringWriter(), err = new StringWriter();
        int rc = javap.run(new PrintWriter(out), new PrintWriter(err), args);
        if (rc != 0) throw new IllegalStateException("javap failed on " + String.join(" ", args) + ": " + err);
        return out.toString();
    }

    static final Pattern POOL = Pattern.compile("#\\d+(,\\s*\\d+)?");
    static final Pattern TABLE_READ = Pattern.compile("[A-Za-z0-9_/$.]+\\.\\$SwitchMap\\$");
    static final Pattern TABLE_FIELD = Pattern.compile("^\\s*static final int\\[\\] (\\$SwitchMap\\$[A-Za-z0-9_$]+);$");

    /** The tables a hidden switch class holds, sorted, or null if the class is something else. */
    static String switchTables(String javapText) {
        List<String> tables = new ArrayList<>();
        for (String l : javapText.split("\n")) {
            Matcher m = TABLE_FIELD.matcher(l);
            if (m.matches()) tables.add(m.group(1));
            else if (l.matches("^  [a-z].*;$") && !l.strip().equals("static {};")) return null;   // any other member
        }
        if (tables.isEmpty()) return null;
        tables.sort(null);
        return String.join(",", tables);
    }

    /** The lines of javap's output, with the old names written as the new ones and without the constant pool's numbers. */
    static List<String> normalize(String text, Map<String, String> rename) {
        String t = text;
        for (Map.Entry<String, String> r : rename.entrySet()) {
            String from = r.getKey(), to = r.getValue();
            t = replaceName(t, from, to);
            t = replaceName(t, from.replace('.', '/'), to.replace('.', '/'));
        }
        List<String> lines = new ArrayList<>();
        for (String l : t.split("\n")) {
            if (l.startsWith("Compiled from ")) continue;   // the source file's name: a moved class has a new one
            // Which bootstrap method a call uses is its place in the table, kept; the pool's numbers are not.
            String x = l.replaceAll("InvokeDynamic #(\\d+):", "InvokeDynamic BSM$1:");
            x = POOL.matcher(x).replaceAll("#");
            x = TABLE_READ.matcher(x).replaceAll("SWITCH-TABLES.\\$SwitchMap\\$");
            lines.add(x.replaceAll("\\s+", " ").strip());   // the columns move with the numbers' length
        }
        return lines;
    }

    static String replaceName(String text, String from, String to) {
        Matcher m = Pattern.compile(Pattern.quote(from) + "(?![A-Za-z0-9_])").matcher(text);
        return m.replaceAll(Matcher.quoteReplacement(to));
    }

    static String withoutAccess(String line) {
        return line.replaceAll("\\b(public|protected|private) ", "").replaceAll("\\s+", " ").strip();
    }
}
