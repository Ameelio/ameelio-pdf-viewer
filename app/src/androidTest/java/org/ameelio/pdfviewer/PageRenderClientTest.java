package org.ameelio.pdfviewer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.pdf.PdfDocument;
import android.os.DeadObjectException;
import android.os.ParcelFileDescriptor;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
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
        file = createPdf("render-client.pdf", 600, 800);
    }

    private File createPdf(String name, int width, int height) throws IOException {
        File pdf = new File(context.getCacheDir(), name);
        PdfDocument document = new PdfDocument();
        document.finishPage(document.startPage(
                new PdfDocument.PageInfo.Builder(width, height, 1).create()));
        try (OutputStream out = new FileOutputStream(pdf)) {
            document.writeTo(out);
        }
        document.close();
        return pdf;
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
    public void clientsDoNotReplaceEachOthersDocument() throws Exception {
        PageRenderClient tall = new PageRenderClient(context);
        PageRenderClient wide = new PageRenderClient(context);
        open(tall).get(20, TimeUnit.SECONDS);
        file = createPdf("wide.pdf", 800, 600);
        open(wide).get(20, TimeUnit.SECONDS);

        Bitmap page = render(tall).get(20, TimeUnit.SECONDS);

        assertTrue(page.getHeight() > page.getWidth());
        tall.close();
        wide.close();
    }

    @Test
    public void openingOverTheLimitFailsWithoutTakingTheAppDown() {
        // Far below what any process needs, so the renderer ends itself before opening
        PageRenderClient client = new PageRenderClient(context, 1024);

        ExecutionException error = assertThrows(ExecutionException.class,
                () -> open(client).get(20, TimeUnit.SECONDS));

        assertTrue(error.getCause() instanceof DeadObjectException);
        client.close();
    }

    @Test
    public void pageOverTheLimitIsReportedAsUnavailable() throws Exception {
        PageRenderClient client = new PageRenderClient(context);
        open(client).get(20, TimeUnit.SECONDS);
        client.restartWithMemoryLimit(1024);

        assertNull(render(client).get(20, TimeUnit.SECONDS));
        client.close();
    }

    @Test
    public void closingDropsPendingWork() throws Exception {
        PageRenderClient client = new PageRenderClient(context);
        open(client).get(20, TimeUnit.SECONDS);
        CountDownLatch delivered = new CountDownLatch(1);

        // On the main thread, so no result can arrive between the request and the close
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            client.render(0, 300, 2048, () -> true, bitmap -> delivered.countDown());
            client.close();
            client.close();
        });

        assertFalse(delivered.await(2, TimeUnit.SECONDS));
    }

    private CompletableFuture<Bitmap> render(PageRenderClient client) {
        CompletableFuture<Bitmap> page = new CompletableFuture<>();
        client.render(0, 300, 2048, () -> true, page::complete);
        return page;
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
