package com.limitedunderground.meshinbox;

import static com.limitedunderground.meshinbox.MeshService.Network.MESHCORE;
import static com.limitedunderground.meshinbox.MeshService.Network.MESHTASTIC;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.limitedunderground.meshinbox.MeshService.Message;
import com.limitedunderground.meshinbox.RadioProtocol.Destination;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;

import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "en-w360dp-h640dp-port-xxhdpi")
public class ConversationsScreenTest {
    private static final String ADDRESS = "01:23:45:67:89:AB";
    private static final Destination CHANNEL = new Destination("channel:1", "Hike", true);
    private static final Destination CONTACT = new Destination("a".repeat(64), "Jo", false);
    private MeshService service;
    private SharedPreferences settings;
    private MainActivity activity;
    private ActivityController<MainActivity> controller;

    @Before public void start() {
        var app = RuntimeEnvironment.getApplication();
        settings = app.getSharedPreferences("settings", Context.MODE_PRIVATE);
        ChatModeration.acceptRules(settings);
        settings.edit().putBoolean("notifications_asked", true)
                .putString("whats_new_seen", BuildConfig.VERSION_NAME).apply();
        service = Robolectric.setupService(MeshService.class);
        shadowOf(app).setComponentNameAndServiceForBindService(new ComponentName(app, MeshService.class),
                service.onBind(new Intent()));
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        controller.windowFocusChanged(true);
        shadowOf(Looper.getMainLooper()).idle();
    }

    private void incoming() {
        service.appendMessage(MESHTASTIC, CHANNEL, "node:12345678", "Pat", "Trail open", 200, false,
                ADDRESS, Message.UNKNOWN);
    }

    @Test public void onlyAnOpenForegroundConversationClearsItsOwnCount() {
        incoming();
        service.appendMessage(MESHCORE, CONTACT, CONTACT.id(), "Jo", "Coffee", 100, false, ADDRESS, Message.UNKNOWN);
        assertNotNull(find("Messages (2)"));
        click("Conversations");
        assertNotNull(find("Messages (2)"));
        click("Meshtastic · # Hike (1)");
        assertNotNull(find("Trail open"));
        assertNull(find("Coffee"));
        assertNotNull(find("Messages (1)"));
        incoming();
        assertNotNull(find("Messages (1)"));
        controller.windowFocusChanged(false);
        incoming();
        assertNotNull(find("Messages (2)"));
        controller.windowFocusChanged(true);
        assertNotNull(find("Messages (1)"));
        click("Radios");
        incoming();
        assertNotNull(find("Messages (2)"));
        click("Messages (2)");
        assertNotNull(find("Messages (1)"));
        click("Add to favourites");
        click("Back to inbox");
        click("Favourites");
        assertNotNull(find("Trail open"));
        assertNull(find("Coffee"));
        click("Conversations");
        assertNotNull(find("★ Meshtastic · # Hike"));
        assertEquals(1, service.unreadCounts().size());
    }

    @Test public void pickerEditsFavouritesWithoutSendingOrChangingOrderMidEdit() {
        MeshService.RadioState radio = new MeshService.RadioState("Radio", ADDRESS, "", true, true,
                List.of(CHANNEL, CONTACT), List.of(), null);
        activity.showDestinations(MESHCORE, radio);
        latest().getButton(AlertDialog.BUTTON_NEUTRAL).performClick();
        AlertDialog editor = latest();
        var list = editor.getListView();
        list.performItemClick(null, 1, 1);
        String contact = Conversation.of(MESHCORE, ADDRESS, CONTACT).key();
        assertTrue(Conversation.favourites(settings).contains(contact));
        assertTrue(list.getAdapter().getItem(1).toString().contains("Jo"));
        editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        activity.showDestinations(MESHCORE, radio);
        String first = latest().getListView().getAdapter().getItem(0).toString();
        assertTrue(first, first.startsWith("★ ") && first.contains("Jo"));
        latest().dismiss();
        activity.showFavourites(List.of(Conversation.of(MESHCORE, ADDRESS, CONTACT)));
        latest().getListView().performItemClick(null, 0, 0);
        assertFalse(Conversation.favourites(settings).contains(contact));
        assertTrue(service.messages().isEmpty());
    }

    private AlertDialog latest() {
        shadowOf(Looper.getMainLooper()).idle();
        return (AlertDialog) ShadowDialog.getLatestDialog();
    }

    private void click(String text) {
        View view = find(text);
        assertNotNull(text, view);
        view.performClick();
        shadowOf(Looper.getMainLooper()).idle();
    }

    private View find(String text) {
        return find(activity.getWindow().getDecorView(), text);
    }

    private static View find(View view, String text) {
        if (view instanceof TextView label && text.contentEquals(label.getText())) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = find(group.getChildAt(i), text);
                if (match != null) return match;
            }
        }
        return null;
    }
}
