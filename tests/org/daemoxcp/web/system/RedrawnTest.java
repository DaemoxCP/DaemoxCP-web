package org.daemoxcp.web.system;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * A file the panel draws again as things change (Redrawn), and what somebody wrote in it meanwhile (29/12/2026): untouched, it is
 * drawn whole; changed by hand, it only gets what the panel adds or takes away since, and the page shows both.
 *   java -cp "tests:target/daemoxcp-web.jar" org.daemoxcp.web.system.RedrawnTest
 */
public class RedrawnTest {

    static int failed = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  OK     " : "  FAILED ") + what);
        if (!ok) failed++;
    }

    static Path dir, conf;
    static String wanted;
    static boolean refuses;

    static Redrawn.File file() {
        return new Redrawn.File("logs", conf, () -> wanted, text -> {
            if (refuses) return false;
            return Redrawn.plain(conf).to(text);
        });
    }

    static String now() throws Exception { return HandEdits.text(conf); }

    static List<HandEdits.Edit> shown() { return HandEdits.list(List.of(Redrawn.place(file()))); }

    static final String ONE = "# the panel's\n/one.log 640 7\n", TWO = ONE + "/two.log 640 7\n";

    public static void main(String[] args) throws Exception {
        dir = Files.createTempDirectory("redrawn");
        conf = dir.resolve("etc/logs.conf");
        HandEdits.in(dir.resolve("state"));

        System.out.println("== nobody touches it ==");
        wanted = ONE;
        check("written the first time, its folder made", Redrawn.tend(file()) && ONE.equals(now()));
        check("then nothing to do, nothing to show", !Redrawn.tend(file()) && shown().isEmpty());
        wanted = TWO;
        check("a site more: drawn again", Redrawn.tend(file()) && TWO.equals(now()));
        wanted = null;
        check("nothing wanted: taken away", Redrawn.tend(file()) && now() == null);
        check("  and it stays so", !Redrawn.tend(file()) && now() == null && shown().isEmpty());
        wanted = ONE;
        check("  and back", Redrawn.tend(file()) && ONE.equals(now()));

        System.out.println("\n== somebody changes it ==");
        String mine = ONE.replace("640 7", "600 30") + "/mine.log 600 5\n";
        Files.writeString(conf, mine);
        check("left as it is", !Redrawn.tend(file()) && mine.equals(now()));
        var s = shown();
        check("  the page shows both", s.size() == 1 && s.getFirst().yours().equals(mine) && s.getFirst().panels().equals(ONE) && !s.getFirst().kept());
        wanted = TWO;
        check("a site more: its line only", Redrawn.tend(file()) && now().equals(ONE.replace("640 7", "600 30") + "/two.log 640 7\n/mine.log 600 5\n")
                || now().equals(mine + "/two.log 640 7\n"));
        String both = now();
        check("  once", !Redrawn.tend(file()) && both.equals(now()));
        wanted = ONE;
        check("the site gone: its line gone, theirs still there", Redrawn.tend(file()) && mine.equals(now()));
        wanted = ONE.replace("640 7", "640 14");
        check("the same line changed by both: theirs stays", !Redrawn.tend(file()) && mine.equals(now()));
        wanted = ONE;
        Redrawn.tend(file());

        System.out.println("\n== the choice ==");
        HandEdits.keep(Redrawn.place(file()));
        check("left as it is by choice", shown().getFirst().kept());
        String copy = HandEdits.use(Redrawn.place(file()));
        check("the panel's put there, theirs in a copy", ONE.equals(now()) && Files.readString(Path.of(copy).resolve("logs.conf")).contains("/mine.log") && shown().isEmpty());
        wanted = TWO;
        check("  and from then on drawn again whole", Redrawn.tend(file()) && TWO.equals(now()));

        System.out.println("\n== taken away by hand ==");
        Files.delete(conf);
        check("not written again", !Redrawn.tend(file()) && now() == null);
        wanted = ONE;
        check("  not even when something changes", !Redrawn.tend(file()) && now() == null);
        check("  and the page offers it", shown().size() == 1 && shown().getFirst().yours() == null);
        HandEdits.use(Redrawn.place(file()));
        check("  the panel's put back when asked for", ONE.equals(now()));

        System.out.println("\n== a link to a file of somebody's ==");
        Path theirs = Files.writeString(dir.resolve("theirs"), mine);
        Files.delete(conf);
        Files.createSymbolicLink(conf, theirs);
        wanted = TWO;
        check("nothing written, neither in it nor in its place", !Redrawn.tend(file()) && Files.isSymbolicLink(conf) && Files.readString(theirs).equals(mine));
        check("  the page shows both", shown().size() == 1 && shown().getFirst().yours().equals(mine));
        HandEdits.use(Redrawn.place(file()));
        check("  asked for, the panel's file is there, theirs as it was", !Files.isSymbolicLink(conf) && TWO.equals(now()) && Files.readString(theirs).equals(mine));
        wanted = ONE;
        Redrawn.tend(file());

        System.out.println("\n== who reads it refuses it ==");
        wanted = TWO;
        refuses = true;
        check("as it was", !Redrawn.tend(file()) && ONE.equals(now()));
        check("  and nobody's by hand", !Redrawn.byHand(file(), now()));
        refuses = false;
        check("  written when it takes it", Redrawn.tend(file()) && TWO.equals(now()));

        System.out.println("\n== the panel up to 1.0.6 kept no copy ==");
        Redrawn.forget("logs");
        Files.writeString(conf, mine);
        HandEdits.previous = () -> "1.0.6";
        check("a text it would not have left: somebody's", !Redrawn.tend(file()) && mine.equals(now()));
        Redrawn.forget("logs");
        Files.writeString(conf, TWO.replace("# the panel's", "# as an old panel said it"));
        check("the same but for its comments: the panel's, drawn again", Redrawn.tend(file()) && TWO.equals(now()));
        Redrawn.forget("logs");
        String noted = TWO.replace("# the panel's", "# as an old panel said it") + "# kept longer: the auditors ask for it\n";
        Files.writeString(conf, noted);
        HandEdits.wrote = () -> java.util.Set.of("# as an old panel said it");
        check("  and a comment that no panel wrote: somebody's", !Redrawn.tend(file()) && noted.equals(now()));
        Redrawn.forget("logs");
        Files.writeString(conf, mine);
        HandEdits.previous = () -> "1.0.4";
        check("after an older panel: drawn again, with a copy put aside", Redrawn.tend(file()) && TWO.equals(now()));

        Redrawn.forget("logs");
        HandEdits.previous = () -> "1.0.6";
        Files.writeString(conf, ONE);
        check("what the panel up to 1.0.6 drew, where today's text is another: the panel's", !Redrawn.byHand(file().older(() -> ONE), now()) && Redrawn.byHand(file(), now()));
        check("  drawn again, and nobody's by hand", Redrawn.tend(file().older(() -> ONE)) && TWO.equals(now()) && shown().isEmpty());
        Redrawn.forget("logs");
        Files.writeString(conf, mine);
        check("  neither of the two: somebody's", !Redrawn.tend(file().older(() -> ONE)) && mine.equals(now()));

        System.out.println("\n== a folder made anew ==");
        Files.writeString(conf, mine);
        wanted = TWO.replace("two", "three");
        check("the next text has what was written by hand", Redrawn.next(file()) != null && Redrawn.next(file()).contains("600 30") && !Redrawn.next(file()).equals(TWO));

        System.out.println(failed == 0 ? "\nALL OK" : "\n" + failed + " CHECKS FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
