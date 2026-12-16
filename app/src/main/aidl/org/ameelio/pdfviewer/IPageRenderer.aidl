package org.ameelio.pdfviewer;

import android.graphics.Bitmap;
import android.os.ParcelFileDescriptor;

/** Implemented by PageRenderService, which runs in its own process. */
interface IPageRenderer {
    /** Opens the document and returns its page count. */
    int open(in ParcelFileDescriptor document, long memoryLimitBytes);

    /** Renders a page scaled to targetWidth, with neither side larger than maxDimension. */
    Bitmap render(int page, int targetWidth, int maxDimension);
}
