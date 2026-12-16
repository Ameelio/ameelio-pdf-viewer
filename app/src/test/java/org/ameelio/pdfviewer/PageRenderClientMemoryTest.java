package org.ameelio.pdfviewer;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** How much memory the renderer process may use. */
public class PageRenderClientMemoryTest {

    private static final long MB = 1024 * 1024;

    @Test
    public void takesHalfOfPlentifulMemory() {
        assertEquals(2000 * MB, PageRenderClient.memoryLimitFor(4000 * MB));
    }

    @Test
    public void keepsRoomForOrdinaryPagesOnABusyDevice() {
        assertEquals(384 * MB, PageRenderClient.memoryLimitFor(500 * MB));
    }

    @Test
    public void neverTakesMoreThanIsFree() {
        assertEquals(256 * MB, PageRenderClient.memoryLimitFor(256 * MB));
    }
}
