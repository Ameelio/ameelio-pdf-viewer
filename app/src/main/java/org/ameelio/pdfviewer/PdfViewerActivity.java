package org.ameelio.pdfviewer;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.view.KeyEvent;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;
import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public class PdfViewerActivity extends AppCompatActivity {

    private static final String TAG = "PdfViewerActivity";

    private Button selectFileButton;
    private ImageButton resetZoomButton;
    private ImageButton zoomInButton;
    private ImageButton zoomOutButton;
    private RecyclerView recyclerView;
    private TextView errorText;
    private PageRenderClient renderClient;
    private int pageCount;
    // Bumped for every opened document, so that late results from an older one are dropped
    private int documentGeneration;
    // Bumped by every open request, so that a slower, older one cannot override a newer one
    private int openRequest;
    private float pageAspectRatio = 1.29f;
    private Bitmap loadingPage;
    private ActivityResultLauncher<Intent> filePickerLauncher;
    private PdfPageAdapter adapter;
    private final ZoomCoordinator zoomCoordinator = new ZoomCoordinator();
    private DocumentZoomController documentZoomController;

    // Performance optimization variables
    private Map<Integer, Bitmap> bitmapCache = new HashMap<>();
    private static final int MAX_CACHED_PAGES = 3;
    private static final int MAX_RENDER_DIMENSION = 2048; // Prevent huge bitmaps
    private static final float MIN_SCALE = ZoomCoordinator.MIN_SCALE;
    private static final float MAX_SCALE = ZoomCoordinator.MAX_SCALE;
    private static final float ZOOM_STEP = 0.25f;
    // How long a resumed page must stay up before it is trusted again
    private static final long RESUME_CONFIRM_DELAY_MS = 5000;
    private final Runnable confirmResumePosition = this::saveReadingPosition;
    private View zoomControlsContainer;

    // Resume and search
    private ReadingPositionStore positionStore;
    private String currentFileName;
    private Uri currentUri;
    private final PdfSearcher searcher = new PdfSearcher();
    private final SearchResults searchResults = new SearchResults();
    private ImageButton searchButton;
    private View searchBar;
    private SearchQueryField searchField;
    private TextView searchStatus;
    private String submittedQuery = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_pdf_viewer);

        setupActionBar();
        renderClient = new PageRenderClient(this);

        selectFileButton = findViewById(R.id.selectFileButton);
        resetZoomButton = findViewById(R.id.resetZoomButton);
        zoomInButton = findViewById(R.id.zoomInButton);
        zoomOutButton = findViewById(R.id.zoomOutButton);
        zoomControlsContainer = findViewById(R.id.zoomControlsContainer);
        recyclerView = findViewById(R.id.pdfRecyclerView);
        errorText = findViewById(R.id.errorText);
        documentZoomController = new DocumentZoomController(recyclerView, zoomCoordinator);
        // Keep multi-touch streams unified so pinch gestures spanning multiple pages are detected
        recyclerView.setMotionEventSplittingEnabled(false);
        // Detect pinches at the RecyclerView level so zoom works even mid-scroll
        recyclerView.addOnItemTouchListener(new PinchZoomItemTouchListener(recyclerView, zoomCoordinator));

        // Setup RecyclerView
        LinearLayoutManager layoutManager = new LinearLayoutManager(this);
        recyclerView.setLayoutManager(layoutManager);
        recyclerView.setHasFixedSize(false);

        // Initialize file picker launcher (no persistence)
        filePickerLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                new ActivityResultCallback<ActivityResult>() {
                    @Override
                    public void onActivityResult(ActivityResult result) {
                        if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                            Uri uri = result.getData().getData();
                            if (uri != null) {
                                openPdf(uri);
                            }
                        }
                    }
                }
        );

        selectFileButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openFilePicker();
            }
        });

        resetZoomButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                resetZoomToDefault();
            }
        });

        if (zoomInButton != null) {
            zoomInButton.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    applyZoomDelta(ZOOM_STEP);
                }
            });
        }

        if (zoomOutButton != null) {
            zoomOutButton.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    applyZoomDelta(-ZOOM_STEP);
                }
            });
        }

        positionStore = new ReadingPositionStore(this);
        setupSearch();

        handleIncomingIntent(getIntent());
    }

    private void setupSearch() {
        searchButton = findViewById(R.id.searchButton);
        searchBar = findViewById(R.id.searchBar);
        searchField = findViewById(R.id.searchField);
        searchStatus = findViewById(R.id.searchStatus);

        searchButton.setOnClickListener(v -> openSearch());
        findViewById(R.id.searchCloseButton).setOnClickListener(v -> closeSearch());
        findViewById(R.id.searchNextButton).setOnClickListener(v -> showMatch(searchResults.next()));
        findViewById(R.id.searchPreviousButton)
                .setOnClickListener(v -> showMatch(searchResults.previous()));
        searchField.setOnEditorActionListener((view, actionId, event) -> {
            boolean enterPressed = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN;
            if (actionId != EditorInfo.IME_ACTION_SEARCH && !enterPressed) {
                return false;
            }
            submitSearch();
            return true;
        });
    }

    private void openSearch() {
        searchBar.setVisibility(View.VISIBLE);
        searchField.requestFocus();
        getSystemService(InputMethodManager.class)
                .showSoftInput(searchField, InputMethodManager.SHOW_IMPLICIT);
    }

    /** Hides the search bar and forgets the query and its matches. */
    private void closeSearch() {
        searcher.cancel();
        searchResults.clear();
        submittedQuery = "";
        searchField.setText("");
        searchStatus.setText("");
        hideKeyboard();
        searchBar.setVisibility(View.GONE);
        refreshHighlights();
    }

    private void hideKeyboard() {
        InputMethodManager inputMethodManager =
                (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        inputMethodManager.hideSoftInputFromWindow(searchField.getWindowToken(), 0);
    }

    private void submitSearch() {
        String query = searchField.getText().toString().trim();
        hideKeyboard();
        if (query.equals(submittedQuery) && searchResults.size() > 0) {
            showMatch(searchResults.next());
            return;
        }
        searcher.cancel();
        searchResults.clear();
        submittedQuery = query;
        refreshHighlights();
        if (query.isEmpty() || currentUri == null) {
            searchStatus.setText("");
            return;
        }
        searchStatus.setText(R.string.search_searching);
        searcher.search(getContentResolver(), currentUri, query, this::onSearchMatches);
    }

    private void onSearchMatches(List<SearchResults.Match> matches, boolean finished, boolean failed) {
        boolean hadMatches = searchResults.size() > 0;
        searchResults.addAll(matches);
        if (!hadMatches && searchResults.size() > 0) {
            showMatch(searchResults.current());
        } else {
            refreshHighlights();
        }
        if (failed) {
            searchStatus.setText(R.string.search_failed);
        } else if (searchResults.size() > 0) {
            updateSearchPosition();
        } else if (finished) {
            searchStatus.setText(R.string.search_no_matches);
        }
    }

    private void updateSearchPosition() {
        searchStatus.setText(getString(R.string.search_position,
                searchResults.currentNumber(), searchResults.size()));
    }

    private void showMatch(SearchResults.Match match) {
        if (match == null) {
            return;
        }
        // Zoomed in, the match could end up outside the visible area.
        if (zoomCoordinator.getCurrentScale() > 1f) {
            resetZoomToDefault();
        }
        float top = match.bounds.isEmpty() ? 0f : match.bounds.get(0).top;
        int offset = recyclerView.getHeight() / 3 - (int) (top * displayScale(match));
        ((LinearLayoutManager) recyclerView.getLayoutManager())
                .scrollToPositionWithOffset(match.page, Math.min(0, offset));
        refreshHighlights();
        updateSearchPosition();
    }

    /** Screen pixels per page unit, following the sizing in {@link PageRenderService}. */
    private float displayScale(SearchResults.Match match) {
        float screenFit = (getResources().getDisplayMetrics().widthPixels - 32f) / match.pageWidth;
        return Math.min(screenFit, (float) MAX_RENDER_DIMENSION
                / Math.max(match.pageWidth, match.pageHeight));
    }

    private void refreshHighlights() {
        for (int i = 0; i < recyclerView.getChildCount(); i++) {
            View child = recyclerView.getChildAt(i);
            applyHighlights((ZoomableImageView) child, recyclerView.getChildAdapterPosition(child));
        }
    }

    private void applyHighlights(ZoomableImageView view, int page) {
        List<RectF> others = new ArrayList<>();
        List<RectF> current = new ArrayList<>();
        for (SearchResults.Match match : searchResults.onPage(page)) {
            List<RectF> target = match == searchResults.current() ? current : others;
            for (RectF rect : match.bounds) {
                target.add(new RectF(rect.left / match.pageWidth, rect.top / match.pageHeight,
                        rect.right / match.pageWidth, rect.bottom / match.pageHeight));
            }
        }
        view.setHighlights(others, current);
    }

    private void saveReadingPosition() {
        if (pageCount == 0) {
            return;
        }
        int page = ((LinearLayoutManager) recyclerView.getLayoutManager())
                .findFirstVisibleItemPosition();
        // Not laid out yet: keep what is already saved.
        if (page != RecyclerView.NO_POSITION) {
            positionStore.save(currentFileName, page);
        }
    }

    @Override
    protected void onPause() {
        saveReadingPosition();
        super.onPause();
    }

    @Override
    protected void onStop() {
        closeSearch();
        super.onStop();
    }

    private void setupActionBar() {
        ActionBar actionBar = getSupportActionBar();
        if (actionBar == null) {
            return;
        }

        View customView = LayoutInflater.from(this).inflate(R.layout.view_action_bar_header, null, false);
        TextView titleView = customView.findViewById(R.id.actionBarTitle);
        ImageView logoView = customView.findViewById(R.id.actionBarLogo);
        titleView.setText(R.string.app_name);
        logoView.setImageResource(R.mipmap.ic_launcher);

        ActionBar.LayoutParams params = new ActionBar.LayoutParams(
                ActionBar.LayoutParams.WRAP_CONTENT,
                ActionBar.LayoutParams.MATCH_PARENT);
        params.gravity = Gravity.START | Gravity.CENTER_VERTICAL;

        actionBar.setDisplayShowCustomEnabled(true);
        actionBar.setDisplayShowTitleEnabled(false);
        actionBar.setDisplayShowHomeEnabled(false);
        actionBar.setDisplayUseLogoEnabled(false);
        actionBar.setCustomView(customView, params);
    }

    private void openFilePicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/pdf");
        // No persistence - don't save recent files or history
        intent.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        filePickerLauncher.launch(intent);
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        Uri pdfUri = intent.getData();
        if (pdfUri != null) {
            openPdf(pdfUri);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null) {
            setIntent(intent);
            handleIncomingIntent(intent);
        }
    }

    private void openPdf(Uri uri) {
        Log.i(TAG, "Attempting to open PDF: " + uri);
        int request = ++openRequest;

        ParcelFileDescriptor descriptor;
        try {
            descriptor = getContentResolver().openFileDescriptor(uri, "r");
        } catch (FileNotFoundException e) {
            showOpenError("PDF file not found: " + e.getMessage(), e);
            return;
        } catch (SecurityException e) {
            showOpenError("Permission denied to access PDF: " + e.getMessage(), e);
            return;
        } catch (Exception e) {
            showOpenError("Unexpected error opening PDF: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage(), e);
            return;
        }
        if (descriptor == null) {
            showError("Failed to open file descriptor for PDF");
            return;
        }
        Log.i(TAG, "PDF file size: " + descriptor.getStatSize() + " bytes");

        renderClient.open(descriptor, new PageRenderClient.OpenCallback() {
            @Override
            public void onOpened(int openedPageCount) {
                if (isDestroyed() || request != openRequest) {
                    return;
                }
                Log.i(TAG, "PDF opened successfully. Pages: " + openedPageCount);
                // Save the outgoing document's page before it is replaced
                saveReadingPosition();
                closeSearch();
                currentUri = uri;
                currentFileName = ReadingPositionStore.fileNameFor(getContentResolver(), uri);
                documentGeneration++;
                pageCount = openedPageCount;
                clearBitmapCache();
                hideFileSelector();
                setupRecyclerView();
            }

            @Override
            public void onError(Exception error) {
                if (!isDestroyed() && request == openRequest) {
                    showOpenError("Error reading PDF file: " + error.getMessage(), error);
                }
            }
        });
    }

    private void showOpenError(String message, Exception error) {
        Log.e(TAG, message, error);
        showError(message);
    }

    private void hideFileSelector() {
        selectFileButton.setVisibility(View.GONE);
        recyclerView.setVisibility(View.VISIBLE);
        errorText.setVisibility(View.GONE);
        resetZoomButton.setVisibility(View.VISIBLE);
        if (zoomControlsContainer != null) {
            zoomControlsContainer.setVisibility(View.VISIBLE);
        }
        searchButton.setVisibility(PdfSearcher.isSupported() ? View.VISIBLE : View.GONE);
    }

    private void setupRecyclerView() {
        try {
            Log.i(TAG, "Setting up RecyclerView for " + pageCount + " pages");

            adapter = new PdfPageAdapter(zoomCoordinator);
            recyclerView.setAdapter(adapter);
            int resumePage = Math.min(positionStore.load(currentFileName), pageCount - 1);
            ((LinearLayoutManager) recyclerView.getLayoutManager())
                    .scrollToPositionWithOffset(Math.max(0, resumePage), 0);
            // Some pages need so much memory that Android kills the app. Forget the position until
            // the app has survived showing it, so that the document cannot get stuck on one.
            recyclerView.removeCallbacks(confirmResumePosition);
            if (resumePage > 0) {
                positionStore.save(currentFileName, 0);
                recyclerView.postDelayed(confirmResumePosition, RESUME_CONFIRM_DELAY_MS);
            }
            zoomCoordinator.propagateScale(null, 1f, Float.NaN, Float.NaN);

            recyclerView.clearOnScrollListeners();
            // Add scroll listener for cache management
            recyclerView.addOnScrollListener(new RecyclerView.OnScrollListener() {
                @Override
                public void onScrolled(RecyclerView recyclerView, int dx, int dy) {
                    super.onScrolled(recyclerView, dx, dy);
                    cleanupDistantPages();
                }

                @Override
                public void onScrollStateChanged(RecyclerView recyclerView, int newState) {
                    // A killed app never gets onPause, so also save whenever scrolling stops
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                        saveReadingPosition();
                    }
                }
            });

            Log.i(TAG, "RecyclerView setup complete");
        } catch (Exception e) {
            String errorMsg = "Error setting up PDF viewer: " + e.getMessage();
            Log.e(TAG, errorMsg, e);
            showError(errorMsg);
        }
    }

    private void showError(String errorMessage) {
        closeSearch();
        selectFileButton.setVisibility(View.GONE);
        recyclerView.setVisibility(View.GONE);
        errorText.setVisibility(View.VISIBLE);
        errorText.setText("Error: " + errorMessage);
        resetZoomButton.setVisibility(View.GONE);
        if (zoomControlsContainer != null) {
            zoomControlsContainer.setVisibility(View.GONE);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        // Do not save any state - security requirement
        // This prevents any user input or file selection from being persisted
        super.onSaveInstanceState(new Bundle());
        outState.clear();
    }

    @Override
    protected void onRestoreInstanceState(Bundle savedInstanceState) {
        // Do not restore any state - security requirement
        super.onRestoreInstanceState(new Bundle());
    }

    /**
     * RecyclerView Adapter for PDF pages
     */
    private class PdfPageAdapter extends RecyclerView.Adapter<PdfPageAdapter.PageViewHolder> {

        private final ZoomCoordinator zoomCoordinator;

        PdfPageAdapter(ZoomCoordinator zoomCoordinator) {
            this.zoomCoordinator = zoomCoordinator;
        }

        @Override
        public int getItemCount() {
            return pageCount;
        }

        @Override
        public PageViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            Log.d(TAG, "Creating new ViewHolder");

            ZoomableImageView imageView = new ZoomableImageView(parent.getContext());
            imageView.setZoomCoordinator(zoomCoordinator);

            // Set layout params for proper sizing
            RecyclerView.LayoutParams params = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            params.setMargins(16, 8, 16, 8);
            imageView.setLayoutParams(params);

            return new PageViewHolder(imageView);
        }

        @Override
        public void onBindViewHolder(PageViewHolder holder, int position) {
            Log.d(TAG, "Binding page " + position);
            holder.wantedPage.set(position);
            holder.imageView.setContentDescription(null);

            Bitmap cached = bitmapCache.get(position);
            if (cached != null) {
                holder.imageView.setImageBitmap(cached);
                applyHighlights(holder.imageView, position);
                return;
            }

            // Takes up a page's worth of space until the real one arrives
            holder.imageView.setImageBitmap(loadingPage());
            int generation = documentGeneration;
            renderClient.render(position, renderWidth(), MAX_RENDER_DIMENSION,
                    () -> holder.wantedPage.get() == position,
                    bitmap -> showPage(holder, position, generation, bitmap));
        }

        private void showPage(PageViewHolder holder, int position, int generation, Bitmap bitmap) {
            if (generation != documentGeneration || isDestroyed()) {
                return;
            }
            if (bitmap != null) {
                pageAspectRatio = (float) bitmap.getHeight() / bitmap.getWidth();
                bitmapCache.put(position, bitmap);
                if (bitmapCache.size() > MAX_CACHED_PAGES) {
                    cleanupOldestCacheEntry();
                }
            }
            if (holder.wantedPage.get() == position) {
                holder.imageView.setImageBitmap(bitmap != null ? bitmap : unavailablePage());
                // The message is drawn into the bitmap, which screen readers cannot see
                holder.imageView.setContentDescription(
                        bitmap != null ? null : getString(R.string.page_unavailable));
                applyHighlights(holder.imageView, position);
            }
            logMemoryInfo("After rendering page " + position);
        }

        @Override
        public void onViewAttachedToWindow(PageViewHolder holder) {
            super.onViewAttachedToWindow(holder);
            // A cached view can be reattached without rebinding, after the matches changed
            applyHighlights(holder.imageView, holder.getBindingAdapterPosition());
        }

        @Override
        public void onViewRecycled(PageViewHolder holder) {
            super.onViewRecycled(holder);
            holder.wantedPage.set(RecyclerView.NO_POSITION);
            // Clear the image to free memory when view is recycled
            holder.imageView.setImageDrawable(null);
            holder.imageView.setContentDescription(null);
            holder.imageView.setHighlights(new ArrayList<>(), new ArrayList<>());
            Log.d(TAG, "ViewHolder recycled");
        }

        class PageViewHolder extends RecyclerView.ViewHolder {
            ZoomableImageView imageView;
            // The page this view is showing; read by the render thread
            final AtomicInteger wantedPage = new AtomicInteger(RecyclerView.NO_POSITION);

            PageViewHolder(ZoomableImageView itemView) {
                super(itemView);
                this.imageView = itemView;
            }
        }
    }

    private int renderWidth() {
        return getResources().getDisplayMetrics().widthPixels - 32;
    }

    private Bitmap blankPage() {
        int width = Math.min(renderWidth(), MAX_RENDER_DIMENSION);
        int height = Math.min((int) (width * pageAspectRatio), MAX_RENDER_DIMENSION);
        Bitmap bitmap = Bitmap.createBitmap(
                Math.max(1, width), Math.max(1, height), Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.WHITE);
        return bitmap;
    }

    private Bitmap loadingPage() {
        if (loadingPage == null) {
            loadingPage = blankPage();
        }
        return loadingPage;
    }

    /** Shown in place of a page that needs more memory than the device can spare. */
    private Bitmap unavailablePage() {
        Bitmap bitmap = blankPage();
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.DKGRAY);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(16 * getResources().getDisplayMetrics().scaledDensity);
        new Canvas(bitmap).drawText(getString(R.string.page_unavailable),
                bitmap.getWidth() / 2f, bitmap.getHeight() / 2f, paint);
        return bitmap;
    }

    private void cleanupDistantPages() {
        if (recyclerView == null || recyclerView.getLayoutManager() == null || pageCount == 0) return;

        LinearLayoutManager layoutManager = (LinearLayoutManager) recyclerView.getLayoutManager();
        int firstVisible = layoutManager.findFirstVisibleItemPosition();
        int lastVisible = layoutManager.findLastVisibleItemPosition();

        if (firstVisible == RecyclerView.NO_POSITION || lastVisible == RecyclerView.NO_POSITION) {
            return;
        }

        // Keep a buffer of 2 pages on each side
        int keepStart = Math.max(0, firstVisible - 2);
        int keepEnd = Math.min(pageCount - 1, lastVisible + 2);

        // Remove cached pages outside the keep range
        // BUT DON'T RECYCLE - just remove from cache
        // Android will handle bitmap memory automatically
        for (Iterator<Map.Entry<Integer, Bitmap>> iterator = bitmapCache.entrySet().iterator(); iterator.hasNext();) {
            Map.Entry<Integer, Bitmap> entry = iterator.next();
            int pageIndex = entry.getKey();
            if (pageIndex < keepStart || pageIndex > keepEnd) {
                Log.d(TAG, "Removing page " + pageIndex + " from cache (outside keep range " +
                        keepStart + "-" + keepEnd + ")");
                iterator.remove();
                // DO NOT call bitmap.recycle() here - it may still be displayed
            }
        }

        logMemoryInfo("After cleanup");
    }

    private void cleanupOldestCacheEntry() {
        if (bitmapCache.isEmpty()) return;

        // Simple cleanup: remove first entry
        // DO NOT recycle - bitmap may still be displayed
        Integer firstKey = bitmapCache.keySet().iterator().next();
        bitmapCache.remove(firstKey);
        Log.d(TAG, "Removed page " + firstKey + " from cache (cache full)");
    }

    private void clearBitmapCache() {
        Log.d(TAG, "Clearing entire bitmap cache (" + bitmapCache.size() + " entries)");
        // Just clear the cache - don't recycle bitmaps as they may still be displayed
        // Android's garbage collector will handle bitmap cleanup when they're no longer referenced
        bitmapCache.clear();
    }

    private void logMemoryInfo(String context) {
        Runtime runtime = Runtime.getRuntime();
        long usedMemory = (runtime.totalMemory() - runtime.freeMemory()) / 1024 / 1024;
        long maxMemory = runtime.maxMemory() / 1024 / 1024;
        long totalMemory = runtime.totalMemory() / 1024 / 1024;
        long freeMemory = runtime.freeMemory() / 1024 / 1024;
        Log.i(TAG, String.format("[%s] Memory - Used: %d MB, Free: %d MB, Total: %d MB, Max: %d MB, Cache: %d pages",
                context, usedMemory, freeMemory, totalMemory, maxMemory, bitmapCache.size()));
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        Log.d(TAG, "Activity destroying, cleaning up resources");

        if (documentZoomController != null) {
            documentZoomController.detach();
        }
        searcher.shutdown();
        clearBitmapCache();

        renderClient.close();
    }

    private void resetZoomToDefault() {
        if (zoomCoordinator != null) {
            zoomCoordinator.propagateScale(null, 1f, Float.NaN, Float.NaN);
        }
    }

    private void applyZoomDelta(float delta) {
        if (zoomCoordinator == null) {
            return;
        }
        float currentScale = zoomCoordinator.getCurrentScale();
        float targetScale = currentScale + delta;
        if (targetScale < MIN_SCALE) {
            targetScale = MIN_SCALE;
        } else if (targetScale > MAX_SCALE) {
            targetScale = MAX_SCALE;
        }
        if (Math.abs(targetScale - currentScale) < 0.0001f) {
            return;
        }
        zoomCoordinator.propagateScale(null, targetScale, Float.NaN, Float.NaN);
    }
}
