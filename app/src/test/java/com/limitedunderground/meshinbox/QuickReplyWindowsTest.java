package com.limitedunderground.meshinbox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;

import java.util.List;

/** Quick replies (0.2.8) on the screen: picking one, and adding, changing and deleting them. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w360dp-h640dp-port-xxhdpi")
public class QuickReplyWindowsTest {
    private MainActivity activity;
    private SharedPreferences settings;

    @Before
    public void start() {
        // The screens render as they do before the radio service connects.
        shadowOf(RuntimeEnvironment.getApplication()).declareComponentUnbindable(
                new ComponentName(RuntimeEnvironment.getApplication(), MeshService.class));
        settings = RuntimeEnvironment.getApplication().getSharedPreferences("settings", Context.MODE_PRIVATE);
        // Past the windows a first start shows: chat rules, the notification prompt and What's new.
        ChatModeration.acceptRules(settings);
        settings.edit().putBoolean("notifications_asked", true)
                .putString("whats_new_seen", BuildConfig.VERSION_NAME).apply();
        activity = Robolectric.buildActivity(MainActivity.class).setup().get();
        idle();
    }

    @Test
    public void theMessagesScreenHasTheQuickRepliesButton() {
        Button button = find(activity.getWindow().getDecorView(), Button.class, activity.getString(R.string.quick_replies));
        assertNotNull(button);
        button.performClick();
        idle();
        assertEquals("the starter replies", 6, latest().getListView().getAdapter().getCount());
    }

    @Test
    public void aPickedReplyGoesIntoTheMessageBoxAndIsNotSent() {
        EditText box = find(activity.getWindow().getDecorView(), EditText.class, null);
        assertNotNull("message box", box);

        activity.showQuickReplies();
        ListView list = latest().getListView();
        assertEquals("On my way", list.getAdapter().getItem(2).toString());
        list.performItemClick(null, 2, 2);
        idle();
        assertEquals("On my way", box.getText().toString());
        assertEquals("the cursor is at the end, ready to add to it", 9, box.getSelectionStart());

        box.setText("At the hut.");
        activity.showQuickReplies();
        latest().getListView().performItemClick(null, 0, 0);
        idle();
        assertEquals("a reply follows what is already typed", "At the hut. Yes", box.getText().toString());
        assertNull("picking a reply saves nothing", settings.getString(QuickReplies.KEY, null));
    }

    @Test
    public void aReplyIsAddedChangedAndDeleted() {
        activity.editQuickReply(-1);
        AlertDialog form = latest();
        EditText input = find(form.getWindow().getDecorView(), EditText.class, null);
        input.setText("  Back at the car  ");
        form.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        idle();
        List<String> saved = saved();
        assertEquals("added after the six starter replies", 7, saved.size());
        assertEquals("Back at the car", saved.get(6));
        assertEquals("back on the list, which shows it", 7, latest().getListView().getAdapter().getCount());

        activity.editQuickReply(6);
        form = latest();
        input = find(form.getWindow().getDecorView(), EditText.class, null);
        assertEquals("Back at the car", input.getText().toString());
        input.setText("Back at the car, all fine");
        form.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        idle();
        assertEquals("Back at the car, all fine", saved().get(6));
        assertEquals(7, saved().size());

        activity.editQuickReply(0);
        latest().getButton(AlertDialog.BUTTON_NEUTRAL).performClick();
        idle();
        assertEquals("the first starter reply is deleted", 6, saved().size());
        assertEquals("No", saved().get(0));
    }

    @Test
    public void aReplyThatCannotBeSavedStaysInTheFormWithTheReason() {
        activity.editQuickReply(-1);
        AlertDialog form = latest();
        EditText input = find(form.getWindow().getDecorView(), EditText.class, null);
        Button save = form.getButton(AlertDialog.BUTTON_POSITIVE);

        save.performClick();
        assertEquals(activity.getString(R.string.text_enter_message), String.valueOf(input.getError()));
        input.setText("Yes");
        save.performClick();
        assertEquals(activity.getString(R.string.quick_reply_duplicate), String.valueOf(input.getError()));
        input.setText("x".repeat(QuickReplies.MAX_BYTES + 1));
        save.performClick();
        assertEquals(activity.getString(R.string.quick_reply_too_long, QuickReplies.MAX_BYTES), String.valueOf(input.getError()));
        assertTrue("the form is still open", form.isShowing());
        assertNull("nothing saved", settings.getString(QuickReplies.KEY, null));
    }

    @Test
    public void aFullListTakesNoMore() {
        StringBuilder full = new StringBuilder();
        for (int i = 0; i < QuickReplies.MAX_REPLIES; i++) full.append(i == 0 ? "" : "\n").append("Reply ").append(i);
        settings.edit().putString(QuickReplies.KEY, full.toString()).apply();
        activity.editQuickReply(-1);
        idle();
        AlertDialog shown = latest();
        assertNull("no form: back on the list", find(shown.getWindow().getDecorView(), EditText.class, null));
        assertEquals(QuickReplies.MAX_REPLIES, shown.getListView().getAdapter().getCount());
    }

    @Test
    public void anEmptiedListSaysSoAndStaysEmpty() {
        settings.edit().putString(QuickReplies.KEY, "").apply();
        activity.showQuickReplies();
        AlertDialog pick = latest();
        assertNotNull("the list is empty: a hint shows instead",
                find(pick.getWindow().getDecorView(), android.widget.TextView.class, activity.getString(R.string.quick_replies_empty)));
        pick.getButton(AlertDialog.BUTTON_NEUTRAL).performClick();
        idle();
        assertNotNull("Edit list opens the list to add to",
                find(latest().getWindow().getDecorView(), android.widget.TextView.class, activity.getString(R.string.quick_replies_none)));
    }

    private List<String> saved() {
        return QuickReplies.read(settings.getString(QuickReplies.KEY, null));
    }

    private static AlertDialog latest() {
        AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull("a window is open", dialog);
        idle();
        return dialog;
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    /** The first view of the type, with the given text when one is given. */
    private static <T extends android.widget.TextView> T find(View view, Class<T> type, String text) {
        if (type.isInstance(view) && (text == null || text.contentEquals(((android.widget.TextView) view).getText()))) {
            return type.cast(view);
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                T found = find(group.getChildAt(i), type, text);
                if (found != null) return found;
            }
        }
        return null;
    }
}
