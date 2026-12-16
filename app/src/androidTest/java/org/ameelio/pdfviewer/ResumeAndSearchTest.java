package org.ameelio.pdfviewer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.content.Intent;
import android.graphics.Paint;
import android.graphics.pdf.PdfDocument;
import android.net.Uri;
import android.os.StrictMode;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Resume and search against a real, generated PDF (Robolectric cannot render one). */
@RunWith(AndroidJUnit4.class)
public class ResumeAndSearchTest {

    private Context context;
    private Uri uri;

    @Before
    public void setUp() throws IOException {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        // Allow handing our own file:// URI to the activity
        StrictMode.setVmPolicy(new StrictMode.VmPolicy.Builder().build());

        File file = new File(context.getCacheDir(), "resume-and-search.pdf");
        PdfDocument document = new PdfDocument();
        for (int i = 0; i < 5; i++) {
            PdfDocument.Page page =
                    document.startPage(new PdfDocument.PageInfo.Builder(600, 800, i + 1).create());
            page.getCanvas().drawText(i == 3 ? "needle" : "hay", 50, 100, new Paint());
            document.finishPage(page);
        }
        try (OutputStream out = new FileOutputStream(file)) {
            document.writeTo(out);
        }
        document.close();
        uri = Uri.fromFile(file);
        context.deleteSharedPreferences(ReadingPositionStore.PREFS_NAME);
    }

    @Test
    public void reopensAtTheSavedPage() {
        new ReadingPositionStore(context).save("resume-and-search.pdf", 2);
        Intent intent = new Intent(context, PdfViewerActivity.class)
                .setAction(Intent.ACTION_VIEW)
                .setData(uri);

        try (ActivityScenario<PdfViewerActivity> scenario = ActivityScenario.launch(intent)) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            scenario.onActivity(activity -> {
                RecyclerView pages = activity.findViewById(R.id.pdfRecyclerView);
                assertEquals(2, ((LinearLayoutManager) pages.getLayoutManager())
                        .findFirstVisibleItemPosition());
            });
        }
    }

    @Test
    public void findsTextOnTheRightPage() throws InterruptedException {
        assumeTrue("Search needs SDK extension S 13", PdfSearcher.isSupported());
        List<SearchResults.Match> found = new ArrayList<>();
        CountDownLatch finished = new CountDownLatch(1);
        PdfSearcher searcher = new PdfSearcher();

        searcher.search(context.getContentResolver(), uri, "needle", (matches, done, failed) -> {
            found.addAll(matches);
            if (done) {
                finished.countDown();
            }
        });

        assertTrue(finished.await(10, TimeUnit.SECONDS));
        searcher.shutdown();
        assertEquals(1, found.size());
        assertEquals(3, found.get(0).page);
    }
}
