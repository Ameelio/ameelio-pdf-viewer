package org.ameelio.pdfviewer;

import static org.junit.Assert.assertEquals;

import android.content.Context;
import android.net.Uri;
import org.robolectric.RuntimeEnvironment;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class ReadingPositionStoreTest {

    private Context context;
    private ReadingPositionStore store;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        store = new ReadingPositionStore(context);
    }

    @Test
    public void savedPageSurvivesANewStore() {
        store.save("book.pdf", 7);

        assertEquals(7, new ReadingPositionStore(context).load("book.pdf"));
    }

    @Test
    public void unknownFileStartsAtFirstPage() {
        assertEquals(0, store.load("other.pdf"));
    }

    @Test
    public void savingAgainOverwrites() {
        store.save("book.pdf", 7);
        store.save("book.pdf", 2);

        assertEquals(2, store.load("book.pdf"));
    }

    @Test
    public void missingNameIsIgnored() {
        store.save(null, 4);

        assertEquals(0, store.load(null));
    }

    @Test
    public void leastRecentlySavedIsDroppedAtTheCap() {
        for (int i = 0; i < ReadingPositionStore.MAX_ENTRIES; i++) {
            store.save(i + ".pdf", 1);
        }
        store.save("0.pdf", 5); // refreshed, so 1.pdf is now the oldest
        store.save("new.pdf", 3);

        assertEquals(5, store.load("0.pdf"));
        assertEquals(0, store.load("1.pdf"));
        assertEquals(3, store.load("new.pdf"));
    }

    @Test
    public void fileUriUsesItsLastSegmentAsName() {
        assertEquals("book.pdf", ReadingPositionStore.fileNameFor(
                context.getContentResolver(), Uri.parse("file:///storage/emulated/0/book.pdf")));
    }
}
