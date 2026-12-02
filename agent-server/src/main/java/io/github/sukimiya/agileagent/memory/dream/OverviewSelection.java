package io.github.sukimiya.agileagent.memory.dream;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

import io.github.sukimiya.agileagent.memory.MemoryProperties;
import io.github.sukimiya.agileagent.memory.context.TokenEstimator;
import io.github.sukimiya.agileagent.memory.recall.EntityTerms;

/**
 * Per-message selection from a stored inventory overview. The selection is only for one prompt. It is not written
 * back over the inventory. Its size is {@code contextWindow × selection-window-share × deployment factor}.
 */
public final class OverviewSelection {

    private OverviewSelection() {}

    /** Raw estimated tokens the selection may use, at least 1. */
    public static int budgetTokens(int contextWindowTokens, MemoryProperties.Profile profile) {
        if (contextWindowTokens <= 0) {
            throw new IllegalArgumentException("context window must be > 0");
        }
        double scaled = contextWindowTokens * profile.getSelectionWindowShare() * profile.selectionFactor();
        long budget = (long) Math.floor(scaled);
        if (budget < 1) {
            return 1;
        }
        return budget > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) budget;
    }

    /**
     * Lines of {@code inventory} that fit {@code budgetTokens}, preferring lines that share terms with
     * {@code question}, emitted in their original order. The whole inventory is returned when it already fits.
     * {@code inventory} is not modified.
     */
    public static String select(String inventory, String question, int budgetTokens) {
        if (inventory == null || inventory.isBlank() || budgetTokens <= 0) {
            return "";
        }
        String full = inventory.strip();
        if (TokenEstimator.estimate(full) <= budgetTokens) {
            return full;
        }
        var terms = EntityTerms.terms(question);
        var lines = full.split("\\R", -1);
        var scored = new ArrayList<Line>();
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].isBlank()) {
                scored.add(new Line(i, lines[i], score(lines[i], terms)));
            }
        }
        var chosen = new boolean[lines.length];
        var preferred = scored.stream().filter(line -> line.score > 0)
                .sorted(Comparator.comparingInt(Line::score).reversed().thenComparingInt(Line::index))
                .toList();
        long used = take(preferred, chosen, 0, budgetTokens);
        if (used == 0) {
            used = take(scored, chosen, 0, budgetTokens);
        }
        if (used == 0) {
            Line source = preferred.isEmpty() ? scored.getFirst() : preferred.getFirst();
            return cut(source.text, budgetTokens);
        }
        var out = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (!chosen[i]) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append(lines[i]);
        }
        return out.toString().strip();
    }

    private static long take(List<Line> lines, boolean[] chosen, long used, int budgetTokens) {
        for (var line : lines) {
            if (chosen[line.index]) {
                continue;
            }
            long next = used + TokenEstimator.estimate(line.text);
            if (next > budgetTokens) {
                continue;
            }
            chosen[line.index] = true;
            used = next;
        }
        return used;
    }

    private static String cut(String text, int budgetTokens) {
        int low = 0;
        int high = text.length();
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            if (TokenEstimator.estimate(text.substring(0, mid)) <= budgetTokens) {
                low = mid;
            } else {
                high = mid - 1;
            }
        }
        return text.substring(0, low).strip();
    }

    private static int score(String line, List<String> terms) {
        String lower = line.toLowerCase(Locale.ROOT);
        int score = 0;
        for (var term : terms) {
            if (term != null && term.length() >= 2 && lower.contains(term.toLowerCase(Locale.ROOT))) {
                score++;
            }
        }
        return score;
    }

    private record Line(int index, String text, int score) {}
}
