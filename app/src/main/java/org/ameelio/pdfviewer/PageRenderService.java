package org.ameelio.pdfviewer;

import android.app.Service;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.pdf.PdfRenderer;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.util.Log;
import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;

/**
 * Parses and renders the PDF in a separate, isolated process. Some pages need gigabytes of memory
 * whatever size they are drawn at; here that only costs this process, which ends itself at the
 * limit the client sets, before Android has to kill other apps to make room.
 */
public class PageRenderService extends Service {

    private static final String TAG = "PageRenderService";
    private static final long CHECK_INTERVAL_MS = 50;

    private PdfRenderer renderer;
    private volatile long memoryLimitBytes = Long.MAX_VALUE;
    private Thread watchdog;
    private final PdfSearcher searcher = new PdfSearcher();

    private final IPageRenderer.Stub binder = new IPageRenderer.Stub() {
        @Override
        public int open(ParcelFileDescriptor document, long limitBytes) {
            return PageRenderService.this.open(document, limitBytes);
        }

        @Override
        public Bitmap render(int page, int targetWidth, int maxDimension) {
            return PageRenderService.this.render(page, targetWidth, maxDimension);
        }

        @Override
        public Bundle search(int page, String query) {
            return PageRenderService.this.search(page, query);
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        watchdog = new Thread(this::watchMemory, "memory-watchdog");
        watchdog.start();
    }

    @Override
    public void onDestroy() {
        watchdog.interrupt();
        closeRenderer();
        searcher.close();
        super.onDestroy();
    }

    private synchronized int open(ParcelFileDescriptor document, long limitBytes) {
        memoryLimitBytes = limitBytes;
        enforceMemoryLimit();
        closeRenderer();
        searcher.close();
        try {
            // Its own descriptor for text search, since PdfRenderer takes over this one
            searcher.setDocument(document.dup());
            renderer = new PdfRenderer(document);
        } catch (IOException e) {
            closeQuietly(document);
            // Binder can only carry a few exception types back to the client
            throw new IllegalStateException(e.getMessage());
        } catch (RuntimeException e) {
            // For example SecurityException for a password-protected file
            closeQuietly(document);
            throw e;
        }
        return renderer.getPageCount();
    }

    private synchronized Bitmap render(int index, int targetWidth, int maxDimension) {
        // Checked here too, so an exceeded limit cannot lose the race with a quick page
        enforceMemoryLimit();
        try (PdfRenderer.Page page = renderer.openPage(index)) {
            float scale = Math.min((float) targetWidth / page.getWidth(), Math.min(
                    (float) maxDimension / page.getWidth(),
                    (float) maxDimension / page.getHeight()));
            Bitmap bitmap = Bitmap.createBitmap(
                    Math.max(1, (int) (page.getWidth() * scale)),
                    Math.max(1, (int) (page.getHeight() * scale)),
                    Bitmap.Config.ARGB_8888);
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            return bitmap;
        }
    }

    private synchronized Bundle search(int index, String query) {
        enforceMemoryLimit();
        try {
            return searcher.search(index, query);
        } catch (IOException e) {
            throw new IllegalStateException(e.getClass().getSimpleName());
        }
    }

    private synchronized void closeRenderer() {
        if (renderer != null) {
            renderer.close();
            renderer = null;
        }
    }

    private void closeQuietly(ParcelFileDescriptor document) {
        try {
            document.close();
        } catch (IOException e) {
            Log.w(TAG, "Error closing document: " + e.getClass().getSimpleName());
        }
    }

    private void enforceMemoryLimit() {
        if (usedMemoryBytes() > memoryLimitBytes) {
            Log.w(TAG, "Memory limit reached, ending the renderer process");
            Process.killProcess(Process.myPid());
        }
    }

    private void watchMemory() {
        while (!Thread.currentThread().isInterrupted()) {
            enforceMemoryLimit();
            try {
                Thread.sleep(CHECK_INTERVAL_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Resident plus swapped memory of this process. */
    private static long usedMemoryBytes() {
        long kilobytes = 0;
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/status"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("VmRSS:") || line.startsWith("VmSwap:")) {
                    kilobytes += Long.parseLong(line.replaceAll("\\D", ""));
                }
            }
        } catch (IOException | NumberFormatException e) {
            Log.w(TAG, "Could not read memory usage: " + e.getClass().getSimpleName());
        }
        return kilobytes * 1024;
    }
}
