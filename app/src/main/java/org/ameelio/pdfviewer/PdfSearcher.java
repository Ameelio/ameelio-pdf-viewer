package org.ameelio.pdfviewer;

import android.graphics.RectF;
import android.graphics.pdf.PdfRendererPreV;
import android.graphics.pdf.models.PageMatchBounds;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.ext.SdkExtensions;
import android.util.Log;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Finds text one page at a time. Runs inside {@link PageRenderService}, never in the app process.
 * The query is not logged or stored.
 */
class PdfSearcher {

    private static final String TAG = "PdfSearcher";
    private static final int MIN_EXTENSION_VERSION = 13;
    // The native renderer's memory grows with every page read until it is closed
    private static final int PAGES_PER_RENDERER = 10;
    private static final String KEY_WIDTH = "width";
    private static final String KEY_HEIGHT = "height";
    private static final String KEY_COUNT = "count";

    private ParcelFileDescriptor document;
    private PdfRendererPreV renderer;
    private int pagesRead;

    static boolean isSupported() {
        return SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= MIN_EXTENSION_VERSION;
    }

    /** Replaces the document, taking ownership of the descriptor. */
    void setDocument(ParcelFileDescriptor newDocument) {
        close();
        document = newDocument;
    }

    Bundle search(int index, String query) throws IOException {
        Bundle result = new Bundle();
        // Checked inline (not via isSupported) so that lint can verify the API calls below.
        if (SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) < MIN_EXTENSION_VERSION) {
            return result;
        }
        if (renderer != null && pagesRead >= PAGES_PER_RENDERER) {
            renderer.close();
            renderer = null;
        }
        if (renderer == null) {
            // The renderer closes the descriptor it is given, so keep the original
            renderer = new PdfRendererPreV(document.dup());
            pagesRead = 0;
        }
        pagesRead++;
        try (PdfRendererPreV.Page page = renderer.openPage(index)) {
            int count = 0;
            for (PageMatchBounds match : page.searchText(query)) {
                result.putParcelableArrayList(
                        String.valueOf(count++), new ArrayList<>(match.getBounds()));
            }
            result.putInt(KEY_COUNT, count);
            result.putInt(KEY_WIDTH, page.getWidth());
            result.putInt(KEY_HEIGHT, page.getHeight());
        }
        return result;
    }

    /** Reads what {@link #search} returned on the other side of the process boundary. */
    static List<SearchResults.Match> matches(int index, Bundle result) {
        List<SearchResults.Match> matches = new ArrayList<>();
        for (int i = 0; i < result.getInt(KEY_COUNT); i++) {
            List<RectF> bounds = result.getParcelableArrayList(String.valueOf(i), RectF.class);
            matches.add(new SearchResults.Match(
                    index, result.getInt(KEY_WIDTH), result.getInt(KEY_HEIGHT), bounds));
        }
        return matches;
    }

    void close() {
        if (SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= MIN_EXTENSION_VERSION
                && renderer != null) {
            renderer.close();
            renderer = null;
        }
        if (document != null) {
            try {
                document.close();
            } catch (IOException e) {
                Log.w(TAG, "Error closing document: " + e.getClass().getSimpleName());
            }
            document = null;
        }
    }
}
