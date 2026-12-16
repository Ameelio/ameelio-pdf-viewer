package org.ameelio.pdfviewer;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Log;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Talks to {@link PageRenderService} from a background thread and starts it again when it dies.
 * Each client gets a renderer process of its own. Callbacks arrive on the main thread, and none
 * arrive after {@link #close}.
 */
class PageRenderClient {

    private static final String TAG = "PageRenderClient";
    private static final long MIN_MEMORY_LIMIT = 384L * 1024 * 1024;
    private static final long CONNECT_TIMEOUT_SECONDS = 10;
    private static final int ATTEMPTS_PER_PAGE = 2;

    interface OpenCallback {
        void onOpened(int pageCount);

        void onError(Exception error);
    }

    interface SearchListener {
        /**
         * Called on the main thread. {@code finished} is true on the last call of a search;
         * {@code skippedPages} counts the pages that could not be searched.
         */
        void onMatches(List<SearchResults.Match> matches, boolean finished, int skippedPages);
    }

    private final Context context;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile boolean closed;
    // Guarded by "this", so that close() can unbind while the executor is waiting on the renderer
    private ServiceConnection connection;
    private CompletableFuture<IPageRenderer> connecting;

    // Only touched on the executor thread
    private long fixedMemoryLimit;
    private IPageRenderer service;
    private ParcelFileDescriptor document;
    private boolean documentLoaded;
    private int pageCount;
    private final Set<Integer> failedPages = new HashSet<>();

    // Bumped on every new search and cancel; work from an older generation is dropped
    private final AtomicInteger searchGeneration = new AtomicInteger();

    PageRenderClient(Context context) {
        this(context, 0);
    }

    /** @param fixedMemoryLimit limit for the renderer process, or 0 to derive it from free memory */
    PageRenderClient(Context context, long fixedMemoryLimit) {
        this.context = context.getApplicationContext();
        this.fixedMemoryLimit = fixedMemoryLimit;
    }

    /** Takes ownership of the descriptor. The previous document stays open if this one fails. */
    void open(ParcelFileDescriptor newDocument, OpenCallback callback) {
        cancelSearch();
        executor.execute(() -> {
            if (closed) {
                closeQuietly(newDocument);
                return;
            }
            try {
                connect();
                documentLoaded = false;
                int openedPageCount = service.open(newDocument, memoryLimit());
                closeQuietly(document);
                document = newDocument;
                documentLoaded = true;
                pageCount = openedPageCount;
                failedPages.clear();
                post(() -> callback.onOpened(openedPageCount));
            } catch (Exception e) {
                closeQuietly(newDocument);
                if (e instanceof RemoteException) {
                    disconnect();
                }
                post(() -> callback.onError(e));
            }
        });
    }

    /**
     * Renders a page, unless {@code stillWanted} is false by the time its turn comes. The result is
     * null if the page cannot be rendered.
     */
    void render(int page, int targetWidth, int maxDimension, BooleanSupplier stillWanted,
            Consumer<Bitmap> callback) {
        executor.execute(() -> {
            if (closed || !stillWanted.getAsBoolean()) {
                return;
            }
            Bitmap bitmap = failedPages.contains(page)
                    ? null : renderNow(page, targetWidth, maxDimension);
            post(() -> callback.accept(bitmap));
        });
    }

    private Bitmap renderNow(int page, int targetWidth, int maxDimension) {
        Bitmap bitmap = onPage(page, () -> service.render(page, targetWidth, maxDimension));
        if (bitmap == null) {
            failedPages.add(page);
        }
        return bitmap;
    }

    /**
     * Searches page by page, taking turns with rendering so that scrolling stays responsive. Pages
     * too heavy to read are skipped. The query is never logged or stored.
     */
    void search(String query, SearchListener listener) {
        int generation = searchGeneration.incrementAndGet();
        executor.execute(() -> searchFrom(0, 0, query, listener, generation));
    }

    void cancelSearch() {
        searchGeneration.incrementAndGet();
    }

    private void searchFrom(int page, int skippedPages, String query, SearchListener listener,
            int generation) {
        if (generation != searchGeneration.get()) {
            return;
        }
        if (page >= pageCount) {
            deliver(listener, new ArrayList<>(), true, skippedPages, generation);
            return;
        }
        Bundle result = failedPages.contains(page)
                ? null : onPage(page, () -> service.search(page, query));
        int skipped = result == null ? skippedPages + 1 : skippedPages;
        if (result != null) {
            List<SearchResults.Match> matches = PdfSearcher.matches(page, result);
            if (!matches.isEmpty()) {
                deliver(listener, matches, false, skipped, generation);
            }
        }
        try {
            executor.execute(() -> searchFrom(page + 1, skipped, query, listener, generation));
        } catch (RejectedExecutionException e) {
            Log.d(TAG, "Search stopped: client closed");
        }
    }

    private void deliver(SearchListener listener, List<SearchResults.Match> matches,
            boolean finished, int skippedPages, int generation) {
        mainHandler.post(() -> {
            if (generation == searchGeneration.get()) {
                listener.onMatches(matches, finished, skippedPages);
            }
        });
    }

    private interface ServiceCall<T> {
        T run() throws RemoteException;
    }

    /** Runs a call about one page, returning null if the page cannot be processed. */
    private <T> T onPage(int page, ServiceCall<T> call) {
        // A second try in a fresh process tells a page that is too heavy by itself apart from
        // memory left over by earlier pages.
        for (int attempt = 0; attempt < ATTEMPTS_PER_PAGE && !closed; attempt++) {
            try {
                connect();
                if (!documentLoaded) {
                    service.open(document, memoryLimit());
                    documentLoaded = true;
                }
                return call.run();
            } catch (RemoteException e) {
                Log.w(TAG, "Renderer process ended on page " + page);
                disconnect();
            } catch (Exception e) {
                // Class name only: messages could echo a search query
                Log.e(TAG, "Could not process page " + page + ": " + e.getClass().getSimpleName());
                break;
            }
        }
        return null;
    }

    /** Drops all pending work, without waiting for a page that is still being rendered. */
    void close() {
        cancelSearch();
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            if (connecting != null) {
                connecting.cancel(false);
            }
            // Ends the renderer process, which fails any call still waiting on it
            unbind();
        }
        executor.execute(() -> {
            service = null;
            closeQuietly(document);
            document = null;
        });
        executor.shutdown();
    }

    /** For tests: starts over with a new renderer process, limited to the given memory. */
    void restartWithMemoryLimit(long limitBytes) {
        executor.execute(() -> {
            fixedMemoryLimit = limitBytes;
            disconnect();
        });
    }

    private void post(Runnable callback) {
        mainHandler.post(() -> {
            if (!closed) {
                callback.run();
            }
        });
    }

    private void connect() throws Exception {
        if (service != null && service.asBinder().isBinderAlive()) {
            return;
        }
        disconnect();
        CompletableFuture<IPageRenderer> connected = new CompletableFuture<>();
        synchronized (this) {
            if (closed) {
                throw new IllegalStateException("The PDF renderer is closed");
            }
            connecting = connected;
            connection = new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder binder) {
                    connected.complete(IPageRenderer.Stub.asInterface(binder));
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    // Noticed on the next call, through isBinderAlive or a RemoteException
                }
            };
            // A unique instance name: clients sharing a process would replace each other's document
            if (!context.bindIsolatedService(new Intent(context, PageRenderService.class),
                    Context.BIND_AUTO_CREATE,
                    // Hyphens are not allowed in instance names
                    UUID.randomUUID().toString().replace("-", ""),
                    context.getMainExecutor(), connection)) {
                throw new IllegalStateException("Could not start the PDF renderer");
            }
        }
        service = connected.get(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private void disconnect() {
        unbind();
        service = null;
        documentLoaded = false;
    }

    private synchronized void unbind() {
        if (connection != null) {
            // Unbinding also stops Android from restarting a dead service with a growing delay
            context.unbindService(connection);
            connection = null;
        }
    }

    private long memoryLimit() {
        if (fixedMemoryLimit > 0) {
            return fixedMemoryLimit;
        }
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        context.getSystemService(ActivityManager.class).getMemoryInfo(info);
        return memoryLimitFor(info.availMem);
    }

    /**
     * Half of the memory free right now, so one page cannot push other apps out. Ordinary pages
     * still need some room on a busy device, but never more than is free.
     */
    static long memoryLimitFor(long availableBytes) {
        return Math.max(availableBytes / 2, Math.min(MIN_MEMORY_LIMIT, availableBytes));
    }

    private void closeQuietly(ParcelFileDescriptor descriptor) {
        if (descriptor != null) {
            try {
                descriptor.close();
            } catch (IOException e) {
                Log.w(TAG, "Error closing document: " + e.getClass().getSimpleName());
            }
        }
    }
}
