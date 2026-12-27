package com.limitedunderground.meshinbox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.AlertDialog;
import android.content.ComponentName;
import android.os.Looper;
import android.text.Layout;
import android.util.DisplayMetrics;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.ParameterizedRobolectricTestRunner;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowDialog;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Renders MeshParty's screens and setup forms in every language on a 360 dp phone and fails if
 * text is cut off, runs off the screen, or a tab or filter label wraps (D-197).
 */
@RunWith(ParameterizedRobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w360dp-h640dp-port-xxhdpi")
// Real text measurement; the legacy graphics mode does not measure text width.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class LanguageLayoutTest {
    private final String qualifier;
    private MainActivity activity;
    private int screenWidth;
    private int screenHeight;

    public LanguageLayoutTest(String qualifier) {
        this.qualifier = qualifier;
    }

    @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
    public static List<Object[]> languages() {
        List<Object[]> values = new ArrayList<>();
        for (String tag : List.of("en", "es", "it", "fr", "de", "hr", "b+sr+Latn", "b+sr+Cyrl", "ru", "uk")) {
            values.add(new Object[]{tag});
        }
        return values;
    }

    @Before
    public void startInLanguage() {
        RuntimeEnvironment.setQualifiers("+" + qualifier);
        // The screens render as they do before the radio service connects.
        shadowOf(RuntimeEnvironment.getApplication()).declareComponentUnbindable(
                new ComponentName(RuntimeEnvironment.getApplication(), MeshService.class));
        activity = Robolectric.buildActivity(MainActivity.class).setup().get();
        DisplayMetrics metrics = activity.getResources().getDisplayMetrics();
        screenWidth = metrics.widthPixels;
        screenHeight = metrics.heightPixels;
    }

    @Test
    public void mainScreensFit() {
        Set<String> oneLine = Set.of(activity.getString(R.string.tab_messages), activity.getString(R.string.tab_radios),
                activity.getString(R.string.tab_settings), activity.getString(R.string.filter_all));
        View root = activity.getWindow().getDecorView();
        checkScreen(root, oneLine, "messages");
        open(root, R.string.tab_radios);
        checkScreen(root, oneLine, "radios");
        open(root, R.string.tab_settings);
        checkScreen(root, oneLine, "settings");
    }

    @Test
    public void favouritesAndUnreadFit() {
        View root = activity.getWindow().getDecorView();
        Set<String> filters = Set.of(activity.getString(R.string.favourites), activity.getString(R.string.conversations),
                activity.getString(R.string.back_to_inbox), "Meshtastic", "MeshCore");
        open(root, R.string.favourites);
        checkScreen(root, filters, "favourites filter");
        open(root, R.string.conversations);
        checkScreen(root, filters, "conversation list");
        activity.updateMessagesTab(350);
        String counted = activity.getString(R.string.unread_count, activity.getString(R.string.tab_messages), 350);
        assertNotNull(qualifier + ": unread total", find(root, counted));
        checkScreen(root, Set.of(counted), "unread total");
        open(root, R.string.back_to_inbox);
        open(root, R.string.tab_settings);
        open(root, R.string.favourites);
        checkDialog((AlertDialog) ShadowDialog.getLatestDialog(), "empty favourites");

        MeshService.Network network = MeshService.Network.MESHTASTIC;
        RadioProtocol.Destination channel = new RadioProtocol.Destination("channel:1", "Hike Club", true);
        RadioProtocol.Destination contact = new RadioProtocol.Destination("node:01020304", "Jo", false);
        String address = "01:23:45:67:89:AB";
        activity.showFavourites(List.of(Conversation.of(network, address, channel), Conversation.of(network, address, contact)));
        checkDialog((AlertDialog) ShadowDialog.getLatestDialog(), "choose favourites");
        activity.showDestinations(network, new MeshService.RadioState("Radio", address, "", true, true,
                List.of(channel, contact), List.of(), null));
        checkDialog((AlertDialog) ShadowDialog.getLatestDialog(), "destination picker");
    }

    @Test
    public void sendToBothFits() {
        // 0.3.0: three buttons share the send row; the network names must stay on one line.
        View root = activity.getWindow().getDecorView();
        int before = heightOfSendRow(root);
        activity.showSendBoth(true, true);
        checkScreen(root, Set.of("Meshtastic", "MeshCore"), "send to both");
        assertTrue(qualifier + ": the send row grew", heightOfSendRow(root) <= before);
    }

    private int heightOfSendRow(View root) {
        checkScreen(root, Set.of(), "send row");
        View both = org.robolectric.util.ReflectionHelpers.getField(activity, "sendBoth");
        return ((View) both.getParent()).getHeight();
    }

    @Test
    public void setupFormsFit() {
        MeshtasticSetup.Current meshtastic = new MeshtasticSetup.Current(0, true, 0, "Meshtastic 1a2b", "1a2b",
                true, Map.of());
        checkDialog(RadioSetupDialog.create(activity, meshtastic, request -> null), "Meshtastic setup");
        MeshCoreSetup.Current meshcore = new MeshCoreSetup.Current(869_618, 62_500, 8, 8, "a1b2c3d4", Boolean.FALSE);
        checkDialog(MeshCoreSetupDialog.create(activity, meshcore, request -> null), "MeshCore setup");
    }

    @Test
    public void startupWindowsFit() {
        // A fresh install opens on the chat rules window (D-205).
        AlertDialog rules = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(qualifier + ": chat rules window at start", rules);
        assertTrue(qualifier + ": chat rules window showing", rules.isShowing());
        checkDialog(rules, "chat rules");
        // What's new from Settings › About lists the 0.2.x releases (D-207).
        ChatModeration.acceptRules(activity.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE));
        View root = activity.getWindow().getDecorView();
        open(root, R.string.tab_settings);
        open(root, R.string.whats_new_button);
        AlertDialog news = (AlertDialog) ShadowDialog.getLatestDialog();
        assertTrue(qualifier + ": What's new opens", news != rules && news.isShowing());
        checkDialog(news, "what's new");
    }

    @Test
    public void channelWindowsFit() {
        // 0.2.5 channel QR: the Join window and a channel's code.
        activity.showChannelJoin();
        checkDialog((AlertDialog) ShadowDialog.getLatestDialog(), "join a channel");
        activity.showChannelCode(new ChannelLink.Share("Hike Club",
                ChannelLink.meshCore("Hike Club", ChannelLink.parseHex("00112233445566778899aabbccddeeff"))));
        checkDialog((AlertDialog) ShadowDialog.getLatestDialog(), "channel code");
    }

    @Test
    public void createAndLeaveWindowsFit() {
        // 0.2.7: the Create a channel window and both confirmations, with the longest names each network allows.
        activity.showChannelCreate(MeshService.Network.MESHCORE);
        checkDialog((AlertDialog) ShadowDialog.getLatestDialog(), "create a channel");
        activity.confirmChannelCreate(MeshService.Network.MESHTASTIC, ChannelLink.create(ChannelLink.Network.MESHTASTIC,
                "Hike Club 7", new java.security.SecureRandom()));
        checkDialog((AlertDialog) ShadowDialog.getLatestDialog(), "confirm create");
        activity.confirmChannelLeave(MeshService.Network.MESHCORE,
                new ChannelLink.Leavable(3, "Weekend hikers, Velebit 2026"));
        checkDialog((AlertDialog) ShadowDialog.getLatestDialog(), "confirm leave");
    }

    @Test
    public void quickReplyWindowsFit() {
        // 0.2.8 quick replies: the list to pick from, the list to edit and the form for one reply.
        activity.showQuickReplies();
        checkDialog((AlertDialog) ShadowDialog.getLatestDialog(), "quick replies");
        activity.showQuickReplyList();
        checkDialog((AlertDialog) ShadowDialog.getLatestDialog(), "edit quick replies");
        activity.editQuickReply(-1);
        checkDialog((AlertDialog) ShadowDialog.getLatestDialog(), "new quick reply");
        activity.editQuickReply(0);
        checkDialog((AlertDialog) ShadowDialog.getLatestDialog(), "change quick reply");
    }

    @Test
    public void contactWindowsFit() {
        // 0.2.6 contact QR: the Add a contact window and a contact's code.
        activity.showContactAdd();
        checkDialog((AlertDialog) ShadowDialog.getLatestDialog(), "add a contact");
        activity.showContactCode("Base Camp", ContactLink.meshCore("Base Camp", ContactLinkTest.KEY, 1));
        checkDialog((AlertDialog) ShadowDialog.getLatestDialog(), "contact code");
    }

    @Test
    public void routeWindowsFit() {
        // 0.2.10 route check: every state of the window, on both networks.
        RadioProtocol.Node node = new RadioProtocol.Node("node:11223344", "Weekend hikers, Velebit 2026", "!11223344",
                RadioProtocol.Node.MESHTASTIC, 0, 6.5f, 2);
        List<RadioProtocol.Hop> hops = List.of(new RadioProtocol.Hop("Hilltop repeater above the lake", 6.5f),
                new RadioProtocol.Hop(null, null), new RadioProtocol.Hop("Weekend hikers, Velebit 2026", -12.5f));
        checkRoute(MeshService.Network.MESHTASTIC, node, null);
        for (int state = RadioProtocol.RouteCheck.WAITING; state <= RadioProtocol.RouteCheck.REFUSED; state++) {
            boolean done = state == RadioProtocol.RouteCheck.DONE;
            checkRoute(MeshService.Network.MESHTASTIC, node, new RadioProtocol.RouteCheck(node.id(), state,
                    done ? hops : List.of(), List.of(), 6));
        }
        checkRoute(MeshService.Network.MESHTASTIC, node, new RadioProtocol.RouteCheck(node.id(),
                RadioProtocol.RouteCheck.DONE, hops, hops, 0));
        for (Integer count : new Integer[] {null, 0, 3}) {
            checkRoute(MeshService.Network.MESHCORE, new RadioProtocol.Node("aa", "Hilltop", "aaaaaaaa",
                    RadioProtocol.Node.REPEATER, 0, null, count), null);
        }
    }

    private void checkRoute(MeshService.Network network, RadioProtocol.Node node, RadioProtocol.RouteCheck check) {
        activity.showRoute(network, node);
        activity.renderRoute(true, check);
        checkDialog((AlertDialog) ShadowDialog.getLatestDialog(), "route " + network + " " + check);
        shadowOf(Looper.getMainLooper()).idle();
    }

    @Test
    public void languageChoiceShowsEachLanguageOnOneLine() {
        int width = dialogWidth();
        for (AppLanguage language : AppLanguage.values()) {
            TextView row = (TextView) LayoutInflater.from(activity)
                    .inflate(android.R.layout.simple_list_item_single_choice, null, false);
            row.setText(language.label(activity));
            row.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            row.layout(0, 0, row.getMeasuredWidth(), row.getMeasuredHeight());
            assertFits(row, width, true, "language list");
        }
    }

    private void open(View root, int tab) {
        String title = activity.getString(tab);
        View button = find(root, title);
        assertNotNull(qualifier + ": tab " + title, button);
        button.performClick();
        shadowOf(Looper.getMainLooper()).idle();
    }

    private void checkScreen(View root, Set<String> oneLine, String screen) {
        shadowOf(Looper.getMainLooper()).idle();
        root.measure(View.MeasureSpec.makeMeasureSpec(screenWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(screenHeight, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, screenWidth, screenHeight);
        walk(root, oneLine, screen);
    }

    private void checkDialog(AlertDialog dialog, String name) {
        dialog.show();
        shadowOf(Looper.getMainLooper()).idle();
        View root = dialog.getWindow().getDecorView();
        int width = dialogWidth();
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        root.layout(0, 0, width, root.getMeasuredHeight());
        walkWithin(root, width, name);
        dialog.dismiss();
    }

    /** A phone dialog is narrower than the screen; 24 dp each side is a conservative width. */
    private int dialogWidth() {
        return screenWidth - Math.round(48 * activity.getResources().getDisplayMetrics().density);
    }

    private void walk(View view, Set<String> oneLine, String where) {
        if (view.getVisibility() != View.VISIBLE) return;
        if (view instanceof TextView text && text.getText().length() > 0 && text.getWidth() > 0) {
            assertFits(text, screenWidth, oneLine.contains(text.getText().toString()), where);
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) walk(group.getChildAt(i), oneLine, where);
        }
    }

    private void walkWithin(View view, int width, String where) {
        if (view.getVisibility() != View.VISIBLE) return;
        if (view instanceof TextView text && text.getText().length() > 0 && text.getWidth() > 0) {
            assertFits(text, width, false, where);
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) walkWithin(group.getChildAt(i), width, where);
        }
    }

    private void assertFits(TextView view, int width, boolean singleLine, String where) {
        String text = view.getText().toString();
        String label = qualifier + " " + where + ": '" + text + "'";
        Layout layout = view.getLayout();
        assertNotNull(label + " has no layout", layout);
        int lines = layout.getLineCount();
        float widest = 0;
        for (int i = 0; i < lines; i++) {
            assertEquals(label + " is ellipsized", 0, layout.getEllipsisCount(i));
            widest = Math.max(widest, layout.getLineWidth(i));
        }
        // Wrapped text was broken to fit by Android itself; a single line can still overflow a fixed box.
        // Native glyph measurement runs about 1% over the layout's own width, hence the small allowance.
        int available = view.getWidth() - view.getCompoundPaddingLeft() - view.getCompoundPaddingRight();
        if (lines == 1) {
            assertTrue(label + " is wider than its box (" + widest + " > " + available + ")",
                    widest <= available + Math.max(2, available * 0.02f));
        }
        assertTrue(label + " has more lines than it may show", lines <= view.getMaxLines());
        int needed = layout.getHeight() + view.getCompoundPaddingTop() + view.getCompoundPaddingBottom();
        assertTrue(label + " is cut off at the bottom (" + needed + " > " + view.getHeight() + ")",
                needed <= view.getHeight() + 1);
        int[] location = new int[2];
        view.getLocationInWindow(location);
        // Chips in a sideways-scrolling row (the Messages filters, D-365) may start past the edge.
        if (!insideHorizontalScroll(view)) {
            assertTrue(label + " runs off the screen", location[0] >= 0 && location[0] + view.getWidth() <= width + 1);
        } else {
            assertTrue(label + " is wider than the screen", view.getWidth() <= width + 1);
        }
        if (singleLine) assertEquals(label + " wraps", 1, lines);
    }

    private static boolean insideHorizontalScroll(View view) {
        for (android.view.ViewParent parent = view.getParent(); parent != null; parent = parent.getParent()) {
            if (parent instanceof android.widget.HorizontalScrollView) return true;
        }
        return false;
    }

    private static View find(View view, String text) {
        if (view instanceof TextView label && text.contentEquals(label.getText())) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), text);
                if (found != null) return found;
            }
        }
        return null;
    }
}
