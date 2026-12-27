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
import android.widget.EditText;
import android.widget.TextView;

import com.limitedunderground.meshinbox.MeshService.Message;
import com.limitedunderground.meshinbox.MeshService.Network;
import com.limitedunderground.meshinbox.RadioProtocol.Destination;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowToast;
import org.robolectric.util.ReflectionHelpers;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** One message to both networks (0.3.0), with simulated radios. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "en-w360dp-h640dp-port-xxhdpi")
public class SendBothTest {
    private static final Destination HIKE = new Destination("channel:1", "Hike", true);
    private static final Destination JO = new Destination("b".repeat(64), "Jo", false);

    private final List<String> sent = new ArrayList<>();
    private final Map<Network, String> refuses = new EnumMap<>(Network.class);
    private final Map<Network, String> breaks = new EnumMap<>(Network.class);
    private MeshService service;
    private SharedPreferences settings;
    private MainActivity activity;

    @Before public void start() {
        var app = RuntimeEnvironment.getApplication();
        settings = app.getSharedPreferences("settings", Context.MODE_PRIVATE);
        ChatModeration.acceptRules(settings);
        settings.edit().putBoolean("notifications_asked", true)
                .putString("whats_new_seen", BuildConfig.VERSION_NAME).apply();
        service = Robolectric.setupService(MeshService.class);
        radio(MESHTASTIC, "AA:AA:AA:AA:AA:01", HIKE);
        radio(MESHCORE, "AA:AA:AA:AA:AA:02", JO);
        shadowOf(app).setComponentNameAndServiceForBindService(new ComponentName(app, MeshService.class),
                service.onBind(new Intent()));
        var controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        controller.windowFocusChanged(true);
        idle();
    }

    private void radio(Network network, String address, Destination destination) {
        Object session = ReflectionHelpers.<Map<?, ?>>getField(service, "sessions").get(network);
        RadioProtocol protocol = (RadioProtocol) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{RadioProtocol.class}, (proxy, method, args) -> {
                    if (method.getName().equals("checkSend") && refuses.containsKey(network)) {
                        throw new IllegalArgumentException(refuses.get(network));
                    }
                    if (method.getName().equals("send")) {
                        if (breaks.containsKey(network)) throw new IllegalStateException(breaks.get(network));
                        sent.add(network + ":" + args[1]);
                        return (long) sent.size();
                    }
                    return null;
                });
        ReflectionHelpers.setField(session, "protocol", protocol);
        ReflectionHelpers.setField(session, "address", address);
        ReflectionHelpers.setField(session, "active", true);
        ReflectionHelpers.setField(session, "ready", true);
        ReflectionHelpers.setField(session, "destinations", List.of(destination));
    }

    @Test public void appearsOnlyWithADestinationOnBothNetworksAndSendsOnceOnEach() {
        assertFalse(shown("Send to both"));
        choose(MESHTASTIC);
        assertFalse(shown("Send to both"));
        assertTrue(shown("Send via Meshtastic"));
        choose(MESHCORE);
        assertTrue(shown("Send to both"));
        assertFalse("no message yet", find("Send to both").isEnabled());
        assertEquals("Send via MeshCore", find("MeshCore", 1).getContentDescription());
        type("Meet at the hut");
        click("Send to both");
        assertEquals(List.of("MESHTASTIC:Meet at the hut", "MESHCORE:Meet at the hut"), sent);
        assertEquals("", composer().getText().toString());

        List<Message> history = service.messages();
        assertEquals(2, history.size());
        assertTrue(history.get(1).sentTogetherWith(history.get(0)));
        // One card: the text once, and a line for each network.
        assertEquals(1, count("Meet at the hut"));
        assertTrue(shown("Meshtastic · # Hike · Sending…"));
        assertTrue(shown("MeshCore · Jo · DM · Sending…"));
        click("MeshCore");
        assertTrue(shown("MeshCore · Jo · DM · Sending…"));
        assertFalse(shown("Meshtastic · # Hike · Sending…"));
    }

    @Test public void aSingleSendStaysSingle() {
        choose(MESHTASTIC);
        choose(MESHCORE);
        type("Only here");
        find("Meshtastic", 1).performClick();
        idle();
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2));
        type("Only here");
        find("MeshCore", 1).performClick();
        idle();
        assertEquals(List.of("MESHTASTIC:Only here", "MESHCORE:Only here"), sent);
        assertEquals("two messages, two cards", 2, count("Only here"));
    }

    @Test public void aMessageOneNetworkCannotTakeIsSentOnNeither() {
        choose(MESHTASTIC);
        choose(MESHCORE);
        refuses.put(MESHCORE, "Too long.");
        type("Long story");
        click("Send to both");
        assertTrue(sent.isEmpty());
        assertTrue(service.messages().isEmpty());
        assertEquals("Long story", composer().getText().toString());
        assertEquals("Nothing was sent. MeshCore: Too long.", ShadowToast.getTextOfLatestToast());
    }

    @Test public void saysWhichNetworkTookItWhenTheOtherFailsAnyway() {
        choose(MESHTASTIC);
        choose(MESHCORE);
        breaks.put(MESHCORE, "Busy.");
        type("Hello");
        click("Send to both");
        assertEquals(List.of("MESHTASTIC:Hello"), sent);
        assertEquals("Hello", composer().getText().toString());
        assertEquals("Sent on Meshtastic only. MeshCore: Busy.", ShadowToast.getTextOfLatestToast());

        // The same text is not offered to both again: that would repeat the Meshtastic copy.
        breaks.clear();
        assertFalse(find("Send to both").isEnabled());
        assertTrue(find("MeshCore", 1).isEnabled());
        click("Send to both");
        assertEquals(1, sent.size());
        find("MeshCore", 1).performClick();
        idle();
        assertEquals(List.of("MESHTASTIC:Hello", "MESHCORE:Hello"), sent);
    }

    @Test public void saysThatNothingWentOutWhenTheFirstNetworkFails() {
        choose(MESHTASTIC);
        choose(MESHCORE);
        type("Hello");
        breaks.put(MESHTASTIC, "Queue full.");
        click("Send to both");
        assertTrue(sent.isEmpty());
        assertEquals("Nothing was sent. Meshtastic: Queue full.", ShadowToast.getTextOfLatestToast());
        assertTrue("can be tried again", find("Send to both").isEnabled());
    }

    @Test public void asksOnceForBothWhenChannelSendsAreConfirmed() {
        settings.edit().putBoolean("confirm_channel", true).commit();
        choose(MESHTASTIC);
        choose(MESHCORE);
        type("Hello");
        click("Send to both");
        assertTrue(sent.isEmpty());
        AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
        assertEquals("Meshtastic · # Hike\nMeshCore · Jo · DM",
                ((TextView) dialog.findViewById(android.R.id.message)).getText().toString());
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        idle();
        assertEquals(2, sent.size());
    }

    @Test public void anOpenConversationOffersOnlyItsOwnNetwork() {
        choose(MESHTASTIC);
        choose(MESHCORE);
        service.appendMessage(MESHTASTIC, HIKE, "node:12345678", "Pat", "Hi", 1, false, "AA:AA:AA:AA:AA:01", Message.UNKNOWN);
        idle();
        click("Conversations");
        click("Meshtastic · # Hike (1)");
        assertFalse(shown("Send to both"));
        assertTrue(shown("Send via Meshtastic"));
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test public void aLongDestinationNameDoesNotPushItsButtonDown() {
        ReflectionHelpers.setField(ReflectionHelpers.<Map<?, ?>>getField(service, "sessions").get(MESHCORE),
                "destinations", List.of(new Destination("c".repeat(64), "Jo of the far northern mountain hut", false)));
        choose(MESHTASTIC);
        choose(MESHCORE);
        View both = find("Send to both");
        ViewGroup sends = (ViewGroup) both.getParent();
        ViewGroup column = (ViewGroup) sends.getParent();
        ViewGroup picks = (ViewGroup) column.getChildAt(column.indexOfChild(sends) - 1);
        assertEquals(2, picks.getChildCount());
        assertTrue("the name wraps", ((TextView) picks.getChildAt(1)).getLineCount() > 1);
        assertEquals(picks.getChildAt(0).getTop(), picks.getChildAt(1).getTop());
    }

    private void choose(Network network) {
        activity.showDestinations(network, service.state(network));
        idle();
        AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
        shadowOf(dialog.getListView()).performItemClick(0);
        idle();
    }

    private void type(String text) {
        composer().setText(text);
        idle();
    }

    private EditText composer() {
        return ReflectionHelpers.getField(activity, "composer");
    }

    private void click(String text) {
        View view = find(text);
        assertNotNull(text, view);
        view.performClick();
        idle();
    }

    private boolean shown(String text) {
        return find(text) != null;
    }

    private int count(String text) {
        int count = 0;
        while (find(text, count) != null) count++;
        return count;
    }

    private View find(String text) {
        return find(text, 0);
    }

    /** The visible view with this text; skips the first ones, such as the filter chip of a network. */
    private View find(String text, int skip) {
        List<View> found = new ArrayList<>();
        collect(ReflectionHelpers.getField(activity, "content"), text, found);
        return skip < found.size() ? found.get(skip) : null;
    }

    private static void collect(View view, String text, List<View> found) {
        if (view.getVisibility() != View.VISIBLE) return;
        if (view instanceof TextView label && !(view instanceof EditText) && text.contentEquals(label.getText())) found.add(view);
        if (view instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) collect(group.getChildAt(index), text, found);
        }
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }
}
