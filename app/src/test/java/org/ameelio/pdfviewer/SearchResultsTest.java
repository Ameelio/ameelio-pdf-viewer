package org.ameelio.pdfviewer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

public class SearchResultsTest {

    private static SearchResults.Match match(int page) {
        return new SearchResults.Match(page, 100, 200, Collections.emptyList());
    }

    @Test
    public void emptyResultsHaveNoCurrentMatch() {
        SearchResults results = new SearchResults();

        assertNull(results.next());
        assertNull(results.previous());
        assertEquals(0, results.currentNumber());
    }

    @Test
    public void navigationWrapsAround() {
        SearchResults results = new SearchResults();
        results.addAll(Arrays.asList(match(0), match(4)));

        assertEquals(4, results.previous().page);
        assertEquals(0, results.next().page);
        assertEquals(1, results.currentNumber());
    }

    @Test
    public void laterMatchesKeepTheSelection() {
        SearchResults results = new SearchResults();
        results.addAll(Arrays.asList(match(0), match(1)));
        results.next();
        results.addAll(Collections.singletonList(match(1)));

        assertEquals(2, results.currentNumber());
        assertEquals(2, results.onPage(1).size());
    }

    @Test
    public void clearForgetsEverything() {
        SearchResults results = new SearchResults();
        results.addAll(Collections.singletonList(match(0)));
        results.clear();

        assertEquals(0, results.size());
        assertNull(results.current());
    }
}
