package org.ameelio.pdfviewer;

import android.content.ContentResolver;
import android.graphics.pdf.PdfRendererPreV;
import android.graphics.pdf.models.PageMatchBounds;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.ext.SdkExtensions;
import android.util.Log;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Searches a document's text on a background thread. Each search opens its own descriptor and
 * renderer, so it never touches the one that draws the pages. The query is never logged or stored.
 */
class PdfSearcher {

    private static final String TAG = "PdfSearcher";
    private static final int MIN_EXTENSION_VERSION = 13;
    // The native renderer's memory grows with every page read until it is closed, which gets the
    // app killed on large, image-heavy books. Reopening it regularly keeps that bounded.
    private static final int PAGES_PER_RENDERER = 10;

    interface Listener {
        /** Called on the main thread. {@code finished} is true on the last call of a search. */
        void onMatches(List<SearchResults.Match> matches, boolean finished, boolean failed);
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    // Bumped on every new search and cancel; work from an older generation is dropped.
    private final AtomicInteger generation = new AtomicInteger();

    static boolean isSupported() {
        return SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= MIN_EXTENSION_VERSION;
    }

    void search(ContentResolver resolver, Uri uri, String query, Listener listener) {
        int searchGeneration = generation.incrementAndGet();
        if (!isSupported()) {
            return;
        }
        executor.execute(() -> run(resolver, uri, query, listener, searchGeneration));
    }

    void cancel() {
        generation.incrementAndGet();
    }

    void shutdown() {
        cancel();
        executor.shutdown();
    }

    private void run(ContentResolver resolver, Uri uri, String query, Listener listener,
            int searchGeneration) {
        // Checked inline (not via isSupported) so that lint can verify the API calls below.
        if (SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) < MIN_EXTENSION_VERSION
                || searchGeneration != generation.get()) {
            return;
        }
        boolean failed = false;
        try {
            int page = 0;
            int pageCount;
            do {
                try (ParcelFileDescriptor descriptor = resolver.openFileDescriptor(uri, "r");
                        PdfRendererPreV renderer = new PdfRendererPreV(descriptor)) {
                    pageCount = renderer.getPageCount();
                    int end = Math.min(pageCount, page + PAGES_PER_RENDERER);
                    for (; page < end; page++) {
                        if (searchGeneration != generation.get()) {
                            return;
                        }
                        List<SearchResults.Match> matches = searchPage(renderer, page, query);
                        if (!matches.isEmpty()) {
                            deliver(listener, matches, false, false, searchGeneration);
                        }
                    }
                }
            } while (page < pageCount);
        } catch (Exception | OutOfMemoryError e) {
            // Class name only: messages could echo the query or the file path.
            Log.e(TAG, "Search failed: " + e.getClass().getSimpleName());
            failed = true;
        }
        deliver(listener, new ArrayList<>(), true, failed, searchGeneration);
    }

    private List<SearchResults.Match> searchPage(PdfRendererPreV renderer, int index, String query) {
        List<SearchResults.Match> matches = new ArrayList<>();
        if (SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) < MIN_EXTENSION_VERSION) {
            return matches;
        }
        try (PdfRendererPreV.Page page = renderer.openPage(index)) {
            for (PageMatchBounds match : page.searchText(query)) {
                matches.add(new SearchResults.Match(
                        index, page.getWidth(), page.getHeight(), match.getBounds()));
            }
        }
        return matches;
    }

    private void deliver(Listener listener, List<SearchResults.Match> matches, boolean finished,
            boolean failed, int searchGeneration) {
        mainHandler.post(() -> {
            if (searchGeneration == generation.get()) {
                listener.onMatches(matches, finished, failed);
            }
        });
    }
}
