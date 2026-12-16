package org.ameelio.pdfviewer;

import android.graphics.RectF;
import java.util.ArrayList;
import java.util.List;

/** The matches of the current search, held in memory only, and which one is selected. */
class SearchResults {

    /** One occurrence; bounds are in page coordinates and may span several lines. */
    static class Match {
        final int page;
        final int pageWidth;
        final int pageHeight;
        final List<RectF> bounds;

        Match(int page, int pageWidth, int pageHeight, List<RectF> bounds) {
            this.page = page;
            this.pageWidth = pageWidth;
            this.pageHeight = pageHeight;
            this.bounds = bounds;
        }
    }

    private final List<Match> matches = new ArrayList<>();
    private int currentIndex = -1;

    void addAll(List<Match> newMatches) {
        matches.addAll(newMatches);
        if (currentIndex < 0 && !matches.isEmpty()) {
            currentIndex = 0;
        }
    }

    void clear() {
        matches.clear();
        currentIndex = -1;
    }

    int size() {
        return matches.size();
    }

    /** 1-based position of the selected match, or 0 when there are none. */
    int currentNumber() {
        return currentIndex + 1;
    }

    Match current() {
        return currentIndex < 0 ? null : matches.get(currentIndex);
    }

    Match next() {
        return move(1);
    }

    Match previous() {
        return move(-1);
    }

    private Match move(int step) {
        if (matches.isEmpty()) {
            return null;
        }
        currentIndex = Math.floorMod(currentIndex + step, matches.size());
        return current();
    }

    List<Match> onPage(int page) {
        List<Match> result = new ArrayList<>();
        for (Match match : matches) {
            if (match.page == page) {
                result.add(match);
            }
        }
        return result;
    }
}
