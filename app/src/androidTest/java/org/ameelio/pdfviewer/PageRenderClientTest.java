package org.ameelio.pdfviewer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.pdf.PdfDocument;
import android.os.ParcelFileDescriptor;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Rendering through the separate renderer process. */
@RunWith(AndroidJUnit4.class)
public class PageRenderClientTest {

    private Context context;
    private File file;

    @Before
    public void setUp() throws IOException {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        file = new File(context.getCacheDir(), "render-client.pdf");
        PdfDocument document = new PdfDocument();
        document.finishPage(
                document.startPage(new PdfDocument.PageInfo.Builder(600, 800, 1).create()));
        try (OutputStream out = new FileOutputStream(file)) {
            document.writeTo(out);
        }
        document.close();
    }

    @Test
    public void rendersAPageInTheOtherProcess() throws Exception {
        PageRenderClient client = new PageRenderClient(context);
        assertEquals(Integer.valueOf(1), open(client).get(20, TimeUnit.SECONDS));

        CompletableFuture<Bitmap> page = new CompletableFuture<>();
        client.render(0, 300, 2048, () -> true, page::complete);

        assertNotNull(page.get(20, TimeUnit.SECONDS));
        client.close();
    }

    @Test
    public void rendererOverItsLimitDoesNotTakeTheAppDown() throws Exception {
        // Far below what any process needs, so the renderer ends itself immediately
        PageRenderClient client = new PageRenderClient(context, 1024);

        CompletableFuture<Integer> opened = open(client);
        Integer pageCount = opened.handle((count, error) -> count).get(20, TimeUnit.SECONDS);
        if (pageCount != null) {
            // Opened before the watchdog fired: the page itself must then fail
            Thread.sleep(500);
            CompletableFuture<Bitmap> page = new CompletableFuture<>();
            client.render(0, 300, 2048, () -> true, page::complete);
            assertNull(page.get(20, TimeUnit.SECONDS));
        } else {
            assertTrue(opened.isCompletedExceptionally());
        }
        client.close();
    }

    private CompletableFuture<Integer> open(PageRenderClient client) throws IOException {
        CompletableFuture<Integer> result = new CompletableFuture<>();
        client.open(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY),
                new PageRenderClient.OpenCallback() {
                    @Override
                    public void onOpened(int pageCount) {
                        result.complete(pageCount);
                    }

                    @Override
                    public void onError(Exception error) {
                        result.completeExceptionally(error);
                    }
                });
        return result;
    }
}
