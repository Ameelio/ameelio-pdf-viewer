package org.ameelio.pdfviewer;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Log;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Talks to {@link PageRenderService} from a background thread and starts it again when it dies.
 * Callbacks arrive on the main thread.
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

    private final Context context;
    private final long fixedMemoryLimit;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    // Only touched on the executor thread
    private IPageRenderer service;
    private ServiceConnection connection;
    private ParcelFileDescriptor document;
    private boolean documentLoaded;
    private final Set<Integer> failedPages = new HashSet<>();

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
        executor.execute(() -> {
            try {
                connect();
                documentLoaded = false;
                int pageCount = service.open(newDocument, memoryLimit());
                closeQuietly(document);
                document = newDocument;
                documentLoaded = true;
                failedPages.clear();
                mainHandler.post(() -> callback.onOpened(pageCount));
            } catch (Exception e) {
                closeQuietly(newDocument);
                if (e instanceof RemoteException) {
                    disconnect();
                }
                mainHandler.post(() -> callback.onError(e));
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
            if (!stillWanted.getAsBoolean()) {
                return;
            }
            Bitmap bitmap = failedPages.contains(page)
                    ? null : renderNow(page, targetWidth, maxDimension);
            mainHandler.post(() -> callback.accept(bitmap));
        });
    }

    private Bitmap renderNow(int page, int targetWidth, int maxDimension) {
        // A second try in a fresh process tells a page that is too heavy by itself apart from
        // memory left over by earlier pages.
        for (int attempt = 0; attempt < ATTEMPTS_PER_PAGE; attempt++) {
            try {
                connect();
                if (!documentLoaded) {
                    service.open(document.dup(), memoryLimit());
                    documentLoaded = true;
                }
                return service.render(page, targetWidth, maxDimension);
            } catch (RemoteException e) {
                Log.w(TAG, "Renderer process ended on page " + page);
                disconnect();
            } catch (Exception e) {
                Log.e(TAG, "Could not render page " + page + ": " + e.getClass().getSimpleName());
                break;
            }
        }
        failedPages.add(page);
        return null;
    }

    void close() {
        executor.execute(() -> {
            disconnect();
            closeQuietly(document);
            document = null;
        });
        executor.shutdown();
    }

    private void connect() throws Exception {
        if (service != null && service.asBinder().isBinderAlive()) {
            return;
        }
        disconnect();
        CompletableFuture<IPageRenderer> connected = new CompletableFuture<>();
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
        if (!context.bindService(new Intent(context, PageRenderService.class), connection,
                Context.BIND_AUTO_CREATE)) {
            throw new IllegalStateException("Could not start the PDF renderer");
        }
        service = connected.get(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private void disconnect() {
        if (connection != null) {
            // Unbinding also stops Android from restarting a dead service with a growing delay
            context.unbindService(connection);
            connection = null;
        }
        service = null;
        documentLoaded = false;
    }

    /** Half of the memory free right now, so one page cannot push other apps out. */
    private long memoryLimit() {
        if (fixedMemoryLimit > 0) {
            return fixedMemoryLimit;
        }
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        context.getSystemService(ActivityManager.class).getMemoryInfo(info);
        return Math.max(MIN_MEMORY_LIMIT, info.availMem / 2);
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
