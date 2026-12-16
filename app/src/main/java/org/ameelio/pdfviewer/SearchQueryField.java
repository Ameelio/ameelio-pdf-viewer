package org.ameelio.pdfviewer;

import android.content.Context;
import android.util.AttributeSet;
import android.view.ActionMode;
import android.view.DragEvent;
import android.view.Menu;
import android.view.MenuItem;
import androidx.appcompat.widget.AppCompatEditText;

/**
 * Text field for the search query that can only be typed into: no copy, cut, paste, share, undo,
 * drag and drop or selection menus, so it cannot move text into or out of the app.
 */
public class SearchQueryField extends AppCompatEditText {

    private static final ActionMode.Callback NO_MENU = new ActionMode.Callback() {
        @Override
        public boolean onCreateActionMode(ActionMode mode, Menu menu) {
            return false;
        }

        @Override
        public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
            return false;
        }

        @Override
        public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
            return false;
        }

        @Override
        public void onDestroyActionMode(ActionMode mode) {
        }
    };

    public SearchQueryField(Context context, AttributeSet attrs) {
        super(context, attrs);
        setLongClickable(false);
        setCustomSelectionActionModeCallback(NO_MENU);
        setCustomInsertionActionModeCallback(NO_MENU);
    }

    @Override
    public boolean onTextContextMenuItem(int id) {
        return false;
    }

    @Override
    public boolean onDragEvent(DragEvent event) {
        return false;
    }
}
