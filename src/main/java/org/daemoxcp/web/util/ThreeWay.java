package org.daemoxcp.web.util;

import java.util.ArrayList;
import java.util.List;

/**
 * A change of the panel's carried into a text somebody changed by hand (29/12/2026): from what the panel had written to what it
 * writes now there are a few lines of difference, and only those go into the other text, each where it was. What the
 * administrator wrote stays; where both changed the same lines nothing is guessed, and the lines without a place are said.
 */
public final class ThreeWay {

    private ThreeWay() {}

    /** Lines {@code at} (included) to {@code until} (excluded) of a text, replaced by others. */
    record Change(int at, int until, List<String> with) {}

    /** The text with the panel's change in it; or null, and the lines that have no place in it. */
    public record Merged(String text, List<String> stuck) {}

    /** {@code theirs} with the difference between {@code before} and {@code after}. Pure. */
    public static Merged merge(String before, String after, String theirs) {
        List<String> base = lines(before), out = new ArrayList<>(lines(theirs));
        List<Change> panel = changes(base, lines(after)), hand = changes(base, out);
        // Where each line nobody touched is in the other text; -1 for one that is no longer there.
        int[] there = new int[base.size()];
        int moved = 0, h = 0;
        for (int i = 0; i < there.length; i++) {
            for (; h < hand.size() && hand.get(h).until() <= i; h++) moved += hand.get(h).with().size() - (hand.get(h).until() - hand.get(h).at());
            there[i] = h < hand.size() && hand.get(h).at() <= i ? -1 : i + moved;
        }
        List<String> stuck = new ArrayList<>();
        List<Change> edits = new ArrayList<>();
        for (Change p : panel) {
            if (hand.stream().anyMatch(o -> same(p, o))) continue;
            int at = p.at() < p.until() ? there[p.at()]
                    : p.at() > 0 && there[p.at() - 1] >= 0 ? there[p.at() - 1] + 1
                    : p.at() == base.size() ? out.size() : there[p.at()];
            if (at >= 0 && hand.stream().noneMatch(o -> overlap(p, o))) edits.add(new Change(at, at + p.until() - p.at(), p.with()));
            else for (String l : p.with().isEmpty() ? base.subList(p.at(), p.until()) : p.with()) if (!stuck.contains(l.strip())) stuck.add(l.strip());
        }
        if (!stuck.isEmpty()) return new Merged(null, stuck);
        for (Change e : edits.reversed()) {
            List<String> place = out.subList(e.at(), e.until());
            place.clear();
            place.addAll(e.with());
        }
        return new Merged(out.isEmpty() ? "" : String.join("\n", out) + "\n", List.of());
    }

    private static boolean same(Change a, Change b) {
        return a.at() == b.at() && a.until() == b.until() && a.with().stream().map(ThreeWay::key).toList().equals(b.with().stream().map(ThreeWay::key).toList());
    }

    /** Both touch the same lines, or one adds lines in the middle of those the other changes. Two additions at one point do not. */
    private static boolean overlap(Change a, Change b) {
        if (a.at() == a.until()) return b.at() < a.at() && a.at() < b.until();
        if (b.at() == b.until()) return a.at() < b.at() && b.at() < a.until();
        return a.at() < b.until() && b.at() < a.until();
    }

    static List<String> lines(String text) { return text == null ? List.of() : text.lines().toList(); }

    /** A line as compared: its indentation and its double spaces do not count. */
    private static String key(String line) { return line.strip().replaceAll("\\s+", " "); }

    /** What changed between two texts, in the order and with the line numbers of the first (the longest common subsequence). Pure. */
    static List<Change> changes(List<String> from, List<String> to) {
        List<String> a = from.stream().map(ThreeWay::key).toList(), b = to.stream().map(ThreeWay::key).toList();
        int[][] common = new int[a.size() + 1][b.size() + 1];
        for (int i = a.size() - 1; i >= 0; i--)
            for (int j = b.size() - 1; j >= 0; j--)
                common[i][j] = a.get(i).equals(b.get(j)) ? common[i + 1][j + 1] + 1 : Math.max(common[i + 1][j], common[i][j + 1]);
        List<Change> out = new ArrayList<>();
        int i = 0, j = 0;
        while (i < a.size() || j < b.size()) {
            if (i < a.size() && j < b.size() && a.get(i).equals(b.get(j))) { i++; j++; continue; }
            int at = i, first = j;
            while (i < a.size() || j < b.size()) {
                if (i < a.size() && j < b.size() && a.get(i).equals(b.get(j))) break;
                if (j >= b.size() || i < a.size() && common[i + 1][j] >= common[i][j + 1]) i++; else j++;
            }
            out.add(new Change(at, i, List.copyOf(to.subList(first, j))));
        }
        return out;
    }
}
