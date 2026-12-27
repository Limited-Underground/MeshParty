package com.limitedunderground.meshinbox;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.WriterException;
import com.limitedunderground.meshinbox.MeshService.BlockedSender;
import com.limitedunderground.meshinbox.MeshService.BlockedSenderName;
import com.limitedunderground.meshinbox.MeshService.Message;
import com.limitedunderground.meshinbox.MeshService.MutedChannel;
import com.limitedunderground.meshinbox.MeshService.Network;
import com.limitedunderground.meshinbox.MeshService.RadioState;
import com.limitedunderground.meshinbox.RadioProtocol.Destination;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

public final class MainActivity extends Activity {
    private enum Screen { MESSAGES, RADIOS, SETTINGS }
    private record Target(String address, Destination destination) {}
    private record Route(Button pick, Button send) {}

    private enum ReportReason {
        HARASSMENT(R.string.report_reason_harassment),
        THREAT(R.string.report_reason_threat),
        HATE(R.string.report_reason_hate),
        SEXUAL(R.string.report_reason_sexual),
        SPAM(R.string.report_reason_spam),
        ILLEGAL(R.string.report_reason_illegal),
        PRIVACY(R.string.report_reason_privacy),
        OTHER(R.string.report_reason_other);

        final int label;

        ReportReason(int label) {
            this.label = label;
        }

        String code() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private static final class ReportReview {
        final Message message;
        final boolean reportSender;
        final ReportReason reason;
        final String id = UUID.randomUUID().toString();
        boolean includeExtra;
        boolean submitting;
        AbuseReports.Result result;
        Runnable update;

        ReportReview(Message message, boolean reportSender, ReportReason reason) {
            this.message = message;
            this.reportSender = reportSender;
            this.reason = reason;
        }
    }

    private static final int BLUETOOTH_PERMISSIONS = 1;
    private static final int ENABLE_BLUETOOTH = 2;
    private static final int NOTIFICATION_PERMISSION = 3;
    private static final int EXPORT_DIAGNOSTICS = 4;
    private static final int SCAN_CHANNEL = 5;
    private static final int SCAN_CONTACT = 6;
    private static final String WHATS_NEW_SEEN = "whats_new_seen";
    private static final String NOTIFICATIONS_ASKED = "notifications_asked";
    private static final String ABOUT_MESHTASTIC = "https://meshtastic.org/downloads/#apps";
    private static final String ABOUT_MESHCORE = "https://play.google.com/store/apps/details?id=com.liamcottle.meshcore.android";
    private static final DateFormat MESSAGE_DATE = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);

    private final EnumMap<Network, TextView> statuses = new EnumMap<>(Network.class);
    private final EnumMap<Network, Target> targets = new EnumMap<>(Network.class);
    private final EnumMap<Network, Route> routes = new EnumMap<>(Network.class);
    private final Runnable onServiceChanged = this::refresh;
    private final ServiceConnection binding = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((MeshService.LocalBinder) binder).service();
            service.screenAttached();
            service.addListener(onServiceChanged);
            refresh();
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            releaseService();
            refresh();
        }
    };

    private SharedPreferences preferences;
    private MeshService service;
    private boolean bound;
    private RadioPicker radioPicker;
    private Network pendingPicker;
    private ReportReview activeReport;
    private AlertDialog reportDialog;
    private AlertDialog feedbackDialog;
    private AlertDialog setupDialog;
    private AlertDialog startupDialog;
    /** The open route window (0.2.10), what it shows and for whom. */
    private AlertDialog routeDialog;
    private LinearLayout routeBody;
    private Network routeNetwork;
    private RadioProtocol.Node routeNode;
    /** A channel (0.2.5) or contact (0.2.6) link that was scanned or opened from another app, waiting for its radio. */
    private String pendingLink;
    private boolean pendingLinkAnnounced;
    /** A channel the user just created (0.2.7): offered for sharing once the radio has it, until the deadline. */
    private record CreatedChannel(Network network, ChannelLink.Channel channel, long deadline) {}
    private CreatedChannel createdChannel;
    /** Longer than a Meshtastic join may wait (20 s) or the three MeshCore commands of a join may take (3 × 8 s). */
    private static final long CREATED_SHARE_WAIT_MS = 30_000;
    private final EnumSet<Network> allNodes = EnumSet.noneOf(Network.class);
    private Screen screen = Screen.MESSAGES;
    private static final String FAVOURITES = "Favourites";
    private String filter;
    private boolean browsing;
    // The filter chips hide while the keyboard is open, so more messages show above it (D-365).
    private View filterBar;
    // Where the chip row was scrolled, so a tap (which redraws the screen) keeps the tapped chip in view.
    private int filterScroll;
    private boolean typing;
    private String threadKey;
    private boolean resumed;
    private Button messagesTab;
    private LinearLayout threadHeader;
    private String draft = "";
    // A draft that Send to both got out on one network only: not offered for both again until it changes.
    private String sentOnOne;
    private LinearLayout root;
    private LinearLayout content;
    private LinearLayout messages;
    private ScrollView feed;
    private LinearLayout radioCards;
    private EditText composer;
    // Between the two send buttons, only while both networks have a destination (0.3.0). Not a row of its own (D-365).
    private Button sendBoth;
    private int canvas;
    private int surface;
    private int ink;
    private int muted;
    private int border;
    private int tint;
    private boolean dark;

    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

    @Override protected void onCreate(Bundle state) {
        MeshDiagnostics.record(MeshDiagnostics.Event.ACTIVITY_START);
        preferences = getSharedPreferences("settings", MODE_PRIVATE);
        String theme = preferences.getString("theme", "System");
        dark = "Dark".equals(theme) || ("System".equals(theme)
                && (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES);
        setTheme(dark ? R.style.AppThemeDark : R.style.AppTheme);
        super.onCreate(state);
        filter = preferences.getString("inbox", "All");
        if (state == null) pendingLink = linkFrom(getIntent());
        if (state != null) {
            screen = Screen.valueOf(state.getString("screen", Screen.MESSAGES.name()));
            filter = state.getString("filter", filter);
            browsing = state.getBoolean("browsing");
            threadKey = state.getString("thread");
            draft = state.getString("draft", "");
            sentOnOne = state.getString("sent_on_one");
            pendingLink = state.getString("pendingLink");
            String choosing = state.getString("pendingPicker");
            if (choosing != null) pendingPicker = Network.valueOf(choosing);
            for (Network network : Network.values()) {
                String prefix = network.name();
                String id = state.getString(prefix + "_targetId");
                if (id != null) {
                    Destination destination = new Destination(id, state.getString(prefix + "_targetLabel"),
                            state.getBoolean(prefix + "_targetChannel"));
                    targets.put(network, new Target(state.getString(prefix + "_targetAddress"), destination));
                }
            }
        }
        canvas = color(dark ? "#101817" : "#f4f7f5");
        surface = color(dark ? "#192421" : "#ffffff");
        ink = color(dark ? "#eaf8f2" : "#142c27");
        muted = color(dark ? "#b0c3ba" : "#48645a");
        border = color(dark ? "#374840" : "#d4e2db");
        tint = color(dark ? "#2b4439" : "#dcece5");

        getWindow().setDecorFitsSystemWindows(false);
        root = vertical();
        root.setBackgroundColor(canvas);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            // The root already has a window when Android dispatches its insets.
            WindowInsetsController bars = view.getWindowInsetsController();
            if (bars != null) {
                int lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                bars.setSystemBarsAppearance(dark ? 0 : lightBars, lightBars);
            }
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            int keyboard = insets.getInsets(WindowInsets.Type.ime()).bottom;
            view.setPadding(safe.left, safe.top, safe.right, Math.max(safe.bottom, keyboard));
            typing = keyboard > 0;
            if (filterBar != null) {
                filterBar.setVisibility(typing ? View.GONE : View.VISIBLE);
                View shown = filterBar;
                if (!typing) shown.post(() -> shown.scrollTo(filterScroll, 0));
            }
            return insets;
        });
        root.setFocusableInTouchMode(true);
        setContentView(root);
        render();
        MeshDiagnostics.record(MeshDiagnostics.Event.ACTIVITY_READY);
        if (getLastNonConfigurationInstance() instanceof ReportReview review) showReportReview(review);
        else showStartupWindows();
    }

    /**
     * On start: the chat rules until they are accepted (D-205), then the Android notification
     * prompt once (I-131), then What's new after an update (D-207).
     */
    private void showStartupWindows() {
        if (startupDialog != null || isFinishing()) return;
        if (!ChatModeration.rulesAccepted(preferences)) {
            startupDialog = new AlertDialog.Builder(this)
                    .setTitle(getString(R.string.chat_rules_version, MeshService.CHAT_RULES_VERSION))
                    .setMessage(R.string.chat_rules_text)
                    .setCancelable(false)
                    .setNegativeButton(R.string.chat_rules_close, (window, choice) -> finish())
                    .setPositiveButton(R.string.chat_rules_accept, (window, choice) -> {
                        if (service != null) service.acceptChatRules();
                        else ChatModeration.acceptRules(preferences);
                        // A new install starts on this version, so What's new waits for the next update.
                        preferences.edit().putString(WHATS_NEW_SEEN, BuildConfig.VERSION_NAME).apply();
                        if (screen == Screen.MESSAGES && !browsing) refreshRoutes();
                    })
                    .create();
            startupDialog.setOnDismissListener(closed -> {
                startupDialog = null;
                if (ChatModeration.rulesAccepted(preferences)) showStartupWindows();
                handlePendingLink();
            });
            startupDialog.show();
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && !preferences.getBoolean(NOTIFICATIONS_ASKED, false)
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            preferences.edit().putBoolean(NOTIFICATIONS_ASKED, true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_PERMISSION);
            return;
        }
        if (!BuildConfig.VERSION_NAME.equals(preferences.getString(WHATS_NEW_SEEN, ""))) {
            preferences.edit().putString(WHATS_NEW_SEEN, BuildConfig.VERSION_NAME).apply();
            showWhatsNew();
        }
    }

    /** The changes in this version series (for 0.2.x every 0.2 release), newest first (D-207). */
    private void showWhatsNew() {
        if (startupDialog != null) return;
        String series = series(BuildConfig.VERSION_NAME);
        StringBuilder text = new StringBuilder();
        for (WhatsNew.Release release : WhatsNew.RELEASES) {
            if (!series.equals(series(release.version()))) continue;
            if (text.length() > 0) text.append("\n\n");
            text.append(getString(R.string.whats_new_version, release.version())).append('\n')
                    .append(getString(release.text()));
        }
        startupDialog = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.whats_new_title, series + ".x"))
                .setMessage(text)
                .setPositiveButton(R.string.dialog_ok, null)
                .create();
        startupDialog.setOnDismissListener(closed -> {
            startupDialog = null;
            handlePendingLink();
        });
        startupDialog.show();
    }

    private static String series(String version) {
        int second = version.indexOf('.', version.indexOf('.') + 1);
        return second < 0 ? version : version.substring(0, second);
    }

    @Override protected void onStart() {
        super.onStart();
        bound = bindService(new Intent(this, MeshService.class), binding, BIND_AUTO_CREATE);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (threadKey != null && hasWindowFocus()) refresh();
    }

    @Override protected void onPause() {
        resumed = false;
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && threadKey != null && resumed) refresh();
    }

    @Override protected void onStop() {
        if (radioPicker != null) {
            radioPicker.close();
            radioPicker = null;
        }
        if (service != null && isChangingConfigurations()) service.screenRebuilding();
        releaseService();
        if (bound) unbindService(binding);
        bound = false;
        super.onStop();
    }

    @Override public Object onRetainNonConfigurationInstance() {
        return activeReport;
    }

    @Override protected void onDestroy() {
        if (feedbackDialog != null) feedbackDialog.dismiss();
        if (setupDialog != null) setupDialog.dismiss();
        if (routeDialog != null) routeDialog.dismiss();
        if (startupDialog != null) {
            startupDialog.setOnDismissListener(null);
            startupDialog.dismiss();
        }
        if (activeReport != null) activeReport.update = null;
        if (reportDialog != null) {
            reportDialog.setOnDismissListener(null);
            reportDialog.dismiss();
        }
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("screen", screen.name());
        state.putString("filter", filter);
        state.putBoolean("browsing", browsing);
        state.putString("thread", threadKey);
        state.putString("draft", draft);
        state.putString("sent_on_one", sentOnOne);
        if (pendingPicker != null) state.putString("pendingPicker", pendingPicker.name());
        if (pendingLink != null) state.putString("pendingLink", pendingLink);
        for (Network network : targets.keySet()) {
            Target target = targets.get(network);
            String prefix = network.name();
            state.putString(prefix + "_targetId", target.destination().id());
            state.putString(prefix + "_targetLabel", target.destination().label());
            state.putBoolean(prefix + "_targetChannel", target.destination().channel());
            state.putString(prefix + "_targetAddress", target.address());
        }
        super.onSaveInstanceState(state);
    }

    private void releaseService() {
        if (service != null) service.removeListener(onServiceChanged);
        service = null;
    }

    private void render() {
        root.removeAllViews();
        statuses.clear();
        routes.clear();
        composer = null;
        sendBoth = null;
        filterBar = null;
        LinearLayout header = vertical();
        padding(header, 16, 10, 16, 0);
        root.addView(header);
        LinearLayout brand = horizontal();
        brand.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_meshparty);
        brand.addView(icon, new LinearLayout.LayoutParams(dp(43), dp(43)));
        LinearLayout titles = vertical();
        padding(titles, 11, 0, 0, 0);
        titles.addView(label(getString(R.string.app_name), 25, ink, true));
        TextView wordmark = label(getString(R.string.brand_name), 12, muted, true);
        titles.addView(wordmark);
        brand.addView(titles, new LinearLayout.LayoutParams(0, -2, 1));
        Button feedback = button(getString(R.string.feedback_shortcut), tint, ink);
        feedback.setContentDescription(getString(R.string.feedback_title));
        feedback.setOnClickListener(view -> showFeedback());
        brand.addView(feedback);
        header.addView(brand);

        // One line of radio status instead of two cards gives the chat its room back (D-365).
        LinearLayout overview = horizontal();
        overview.setBaselineAligned(false);
        for (Network network : Network.values()) {
            LinearLayout pair = horizontal();
            pair.setGravity(Gravity.CENTER_VERTICAL);
            pair.addView(label(network.label() + " · ", 12, networkInk(network), true));
            TextView status = label(getString(R.string.text_status_offline), 12, muted, false);
            status.setSingleLine(false);
            // Longer statuses in some languages wrap rather than lose a line.
            status.setMaxLines(4);
            pair.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
            statuses.put(network, status);
            addEqual(overview, pair, network == Network.MESHCORE ? 8 : 0);
        }
        header.addView(overview, withTop(6));

        LinearLayout navigation = horizontal();
        for (Screen tab : Screen.values()) {
            String title = switch (tab) {
                case MESSAGES -> getString(R.string.tab_messages);
                case RADIOS -> getString(R.string.tab_radios);
                case SETTINGS -> getString(R.string.tab_settings);
            };
            Button button = button(title, tab == screen ? tint : canvas, ink);
            if (tab == Screen.MESSAGES) {
                messagesTab = button;
                button.setMaxLines(1);
                button.setAutoSizeTextTypeUniformWithConfiguration(10, 13, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
            }
            button.setSelected(tab == screen);
            button.setOnClickListener(view -> {
                if (tab != screen) {
                    WindowInsetsController controller = root.getWindowInsetsController();
                    if (controller != null) controller.hide(WindowInsets.Type.ime());
                    screen = tab;
                    render();
                }
            });
            addEqual(navigation, button, tab == Screen.MESSAGES ? 0 : 4);
        }
        header.addView(navigation, withTop(7));
        content = vertical();
        root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        switch (screen) {
            case MESSAGES -> buildMessages();
            case RADIOS -> buildRadios();
            case SETTINGS -> buildSettings();
        }
        refresh();
    }

    private Button inboxFilter(String name, String label) {
        Button button = button(label, name.equals(filter) ? tint : surface, ink);
        button.setSelected(name.equals(filter));
        button.setOnClickListener(view -> {
            if (name.equals(filter)) return;
            filter = name;
            render();
        });
        return button;
    }

    private void chip(LinearLayout row, Button button, int start) {
        padding(button, 12, 3, 12, 3);
        button.setMaxLines(1);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
        params.setMarginStart(dp(start));
        row.addView(button, params);
    }

    private void buildMessages() {
        if (threadKey == null) {
            // All filters in one row that scrolls sideways, instead of two rows of buttons (D-365, I-448).
            HorizontalScrollView bar = new HorizontalScrollView(this);
            bar.setHorizontalScrollBarEnabled(false);
            LinearLayout chips = horizontal();
            padding(chips, 16, 5, 16, 4);
            chip(chips, inboxFilter("All", getString(R.string.filter_all)), 0);
            for (Network network : Network.values()) chip(chips, inboxFilter(network.label(), network.label()), 6);
            chip(chips, inboxFilter(FAVOURITES, getString(R.string.favourites)), 6);
            Button conversations = button(getString(browsing ? R.string.back_to_inbox : R.string.conversations),
                    browsing ? tint : surface, ink);
            conversations.setSelected(browsing);
            conversations.setOnClickListener(view -> {
                browsing = !browsing;
                render();
            });
            chip(chips, conversations, 6);
            bar.addView(chips);
            // A hidden row (keyboard open) is not laid out and reports 0; keep the last real position.
            bar.setOnScrollChangeListener((view, x, y, oldX, oldY) -> {
                if (view.isShown()) filterScroll = x;
            });
            int restore = filterScroll;
            bar.post(() -> bar.scrollTo(restore, 0));
            content.addView(bar, new LinearLayout.LayoutParams(-1, -2));
            filterBar = bar;
            if (typing) bar.setVisibility(View.GONE);
        } else {
            threadHeader = vertical();
            padding(threadHeader, 16, 5, 16, 4);
            content.addView(threadHeader);
        }

        feed = new ScrollView(this);
        feed.setFillViewport(true);
        messages = vertical();
        padding(messages, 16, 4, 16, 9);
        feed.addView(messages);
        content.addView(feed, new LinearLayout.LayoutParams(-1, 0, 1));

        if (browsing) return;
        LinearLayout compose = vertical();
        padding(compose, 16, 8, 16, 10);
        compose.setBackgroundColor(surface);
        composer = new EditText(this);
        composer.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        composer.setSingleLine(false);
        composer.setMinLines(1);
        composer.setMaxLines(3);
        composer.setMinHeight(dp(46));
        composer.setTextSize(16);
        composer.setTextColor(ink);
        composer.setHintTextColor(muted);
        composer.setHint(R.string.composer_hint);
        composer.setBackground(box(canvas, border, 10));
        padding(composer, 10, 7, 10, 7);
        composer.setText(draft);
        composer.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                draft = text.toString();
                if (!draft.equals(sentOnOne)) sentOnOne = null;
                refreshRoutes();
            }
            @Override public void afterTextChanged(Editable text) {}
        });
        // Quick replies (0.2.8) sit beside the message box and stay at its foot as it grows.
        LinearLayout entry = horizontal();
        // Not by text baseline: a two-line button label would push the message box out of line.
        entry.setBaselineAligned(false);
        entry.setGravity(Gravity.BOTTOM);
        entry.addView(composer, new LinearLayout.LayoutParams(0, -2, 1));
        Button quick = button(getString(R.string.quick_replies), tint, ink);
        quick.setMinHeight(dp(46));
        quick.setMinimumHeight(dp(46));
        // A longer label in another language wraps to two lines and leaves the box its room.
        quick.setMaxWidth(dp(104));
        quick.setOnClickListener(view -> showQuickReplies());
        LinearLayout.LayoutParams beside = new LinearLayout.LayoutParams(-2, -2);
        beside.setMarginStart(dp(6));
        entry.addView(quick, beside);
        compose.addView(entry, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout picks = horizontal();
        LinearLayout sends = horizontal();
        // Not by text baseline: a long destination name on two lines would push its button down.
        picks.setBaselineAligned(false);
        sends.setBaselineAligned(false);
        for (Network network : Network.values()) {
            if (network == Network.MESHCORE) {
                sendBoth = button(getString(R.string.send_to_both), tint, ink);
                sendBoth.setOnClickListener(view -> requestSendBoth());
                sendBoth.setVisibility(View.GONE);
                addEqual(sends, sendBoth, 8);
            }
            Button pick = button(getString(R.string.choose_destination), canvas, muted);
            pick.setOnClickListener(view -> pickDestination(network));
            addEqual(picks, pick, network == Network.MESHCORE ? 8 : 0);
            Button send = button(getString(R.string.send_via, network.label()), networkFill(network), networkInk(network));
            send.setOnClickListener(view -> requestSend(network));
            addEqual(sends, send, network == Network.MESHCORE ? 8 : 0);
            routes.put(network, new Route(pick, send));
        }
        compose.addView(picks, withTop(6));
        compose.addView(sends, withTop(4));
        content.addView(compose);
    }

    private boolean matchesFilter(Conversation thread, Set<String> favourites) {
        return filter.equals("All") || filter.equals(thread.network().label())
                || (filter.equals(FAVOURITES) && favourites.contains(thread.key()));
    }

    void updateMessagesTab(int count) {
        String title = getString(R.string.tab_messages);
        messagesTab.setText(count == 0 ? title : getString(R.string.unread_count, title, count));
        messagesTab.setContentDescription(count == 0 ? title : getString(R.string.unread_description, title, count));
    }

    private String threadLabel(Conversation thread) {
        String label = thread.target() == null ? thread.fallback() : destinationLabel(thread.target());
        return thread.network().label() + " · " + label;
    }

    private void renderConversations(List<Message> history, Map<String, UnreadCounts.Entry> unread,
                                     Set<String> favourites) {
        // Newest first within each group. Also offer unread threads whose messages aged out.
        Map<String, Conversation> threads = new LinkedHashMap<>();
        for (int i = history.size() - 1; i >= 0; i--) {
            Conversation thread = Conversation.of(history.get(i));
            threads.putIfAbsent(thread.key(), thread);
        }
        unread.forEach((key, entry) -> threads.putIfAbsent(key, entry.thread()));
        List<Conversation> sorted = new ArrayList<>(threads.values());
        sorted.sort(Conversation.favouritesFirst(favourites));
        for (Conversation thread : sorted) {
            if (!matchesFilter(thread, favourites)) continue;
            String key = thread.key();
            String label = (favourites.contains(key) ? "★ " : "") + threadLabel(thread);
            UnreadCounts.Entry entry = unread.get(key);
            Button row = button(entry == null ? label : getString(R.string.unread_count, label, entry.count()),
                    entry == null ? surface : tint, ink);
            if (entry != null) row.setContentDescription(getString(R.string.unread_description, label, entry.count()));
            row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            row.setOnClickListener(view -> {
                threadKey = key;
                browsing = false;
                render();
            });
            messages.addView(row, withTop(5));
        }
        if (messages.getChildCount() == 0) {
            messages.addView(label(getString(filter.equals(FAVOURITES) ? R.string.favourites_hint
                    : R.string.no_conversations), 14, muted, false), withTop(8));
        }
    }

    private void renderThreadHeader(Conversation thread, Set<String> favourites) {
        threadHeader.removeAllViews();
        LinearLayout actions = horizontal();
        Button back = button(getString(R.string.back_to_inbox), tint, ink);
        back.setOnClickListener(view -> {
            threadKey = null;
            render();
        });
        addEqual(actions, back, 0);
        if (thread != null && thread.target() != null) {
            boolean favourite = favourites.contains(thread.key());
            Button star = button(getString(favourite ? R.string.remove_favourite : R.string.add_favourite), surface, ink);
            star.setOnClickListener(view -> {
                thread.setFavourite(preferences, !favourite);
                refresh();
            });
            addEqual(actions, star, 6);
        }
        threadHeader.addView(actions);
        if (thread != null) threadHeader.addView(label(threadLabel(thread), 14, ink, true), withTop(4));
    }

    private void renderFeed(Map<String, UnreadCounts.Entry> unread) {
        boolean follow = !feed.canScrollVertically(1);
        messages.removeAllViews();
        List<Message> history = service == null ? List.of() : service.messages();
        Set<String> favourites = Conversation.favourites(preferences);
        if (browsing) {
            renderConversations(history, unread, favourites);
            return;
        }
        Conversation current = null;
        int visible = 0;
        Message previous = null;
        LinearLayout previousCard = null;
        for (Message message : history) {
            Conversation thread = Conversation.of(message);
            if (threadKey != null) {
                if (!threadKey.equals(thread.key())) continue;
                current = thread;
            } else if (!matchesFilter(thread, favourites)) continue;
            visible++;
            if (previous != null && message.sentTogetherWith(previous)) {
                // Sent to both networks at once: one card, with a line for each network.
                addDetails(previousCard, message);
                previous = null;
                continue;
            }
            LinearLayout card = vertical();
            padding(card, 10, 8, 10, 6);
            card.setBackground(box(surface, border, 11));
            LinearLayout row = horizontal();
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView author = label(message.outgoing() ? getString(R.string.author_you) : message.author(), 14, ink, true);
            row.addView(author, new LinearLayout.LayoutParams(0, -2, 1));
            TextView time = label(MESSAGE_DATE.format(new Date(message.timestampMillis())), 11, muted, false);
            row.addView(time);
            card.addView(row);
            TextView body = label(message.body(), 15, ink, false);
            body.setTextIsSelectable(true);
            card.addView(body, withTop(3));
            addDetails(card, message);
            messages.addView(card, withTop(6));
            previous = message;
            previousCard = card;
        }
        if (threadKey != null) renderThreadHeader(current, favourites);
        if (visible == 0) {
            TextView empty = label(getString(R.string.no_messages), 17, ink, true);
            messages.addView(empty, withTop(18));
            if (threadKey == null) messages.addView(label(getString(filter.equals(FAVOURITES)
                    ? R.string.favourites_hint : R.string.no_messages_hint), 14, muted, false), withTop(5));
        }
        ScrollView scroller = feed;
        if (follow) scroller.post(() -> scroller.scrollTo(0, messages.getHeight()));
    }

    /** Where a message came from or went, its delivery, and its buttons. */
    private void addDetails(LinearLayout card, Message message) {
        Destination target = message.replyTo();
        String context = message.network().label();
        if (target != null) context += " · " + destinationLabel(target);
        if (message.outgoing()) context += " · " + deliveryLabel(message);
        LinearLayout details = horizontal();
        details.setGravity(Gravity.CENTER_VERTICAL);
        details.addView(label(context, 12, networkInk(message.network()), true),
                new LinearLayout.LayoutParams(0, -2, 1));
        RadioState state = radioState(message.network());
        if (!message.outgoing() && target != null && state.ready()
                && message.radioAddress() != null && Objects.equals(state.address(), message.radioAddress())
                && state.destinations().contains(target)) {
            Button reply = button(getString(R.string.reply), networkFill(message.network()), networkInk(message.network()));
            reply.setContentDescription(getString(R.string.reply_description, message.network().label(), destinationLabel(target)));
            reply.setOnClickListener(view -> chooseTarget(message.network(), state.address(), target));
            details.addView(reply);
        }
        if (message.canResend() && state.ready() && Objects.equals(state.address(), message.radioAddress())
                && state.destinations().contains(target)) {
            Button resend = button(getString(R.string.resend), networkFill(message.network()), networkInk(message.network()));
            resend.setContentDescription(getString(R.string.resend_description,
                    message.network().label() + " · " + destinationLabel(target)));
            resend.setOnClickListener(view -> {
                if (service == null) return;
                String error = service.resend(message.id());
                if (error != null) notifyUser(error);
            });
            details.addView(resend);
        }
        if (!message.outgoing()) {
            Button more = button(getString(R.string.message_options), canvas, ink);
            more.setContentDescription(getString(R.string.message_options_a11y, message.author()));
            more.setOnClickListener(view -> showMessageActions(message));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
            params.setMarginStart(dp(4));
            details.addView(more, params);
        }
        card.addView(details, withTop(4));
    }

    /** Sending…, Sent, Delivered ✓ or Not delivered for a sent message (0.2.3). */
    private String deliveryLabel(Message message) {
        return switch (message.delivery()) {
            case RadioProtocol.SENDING -> getString(R.string.delivery_sending);
            case RadioProtocol.SENT -> getString(R.string.delivery_sent);
            case RadioProtocol.DELIVERED -> getString(R.string.delivery_delivered);
            case RadioProtocol.FAILED -> getString(R.string.delivery_failed);
            default -> getString(R.string.send_requested);
        };
    }

    private void refreshRoutes() {
        boolean canWrite = service != null && service.chatRulesAccepted();
        boolean both = true;
        for (Network network : routes.keySet()) both &= currentTarget(network, radioState(network)) != null;
        showSendBoth(both, canWrite && !draft.trim().isEmpty() && sentOnOne == null);
        for (Network network : routes.keySet()) {
            Route controls = routes.get(network);
            RadioState state = radioState(network);
            Target target = currentTarget(network, state);
            String heading = target == null ? getString(R.string.choose_destination) : destinationLabel(target.destination());
            controls.pick().setText(heading);
            controls.pick().setContentDescription(getString(R.string.destination_description, network.label(), heading));
            controls.pick().setEnabled(state.ready() && !state.destinations().isEmpty());
            String action = getString(state.ready() ? R.string.send_via : R.string.network_unavailable, network.label());
            controls.send().setText(both ? network.label() : action);
            controls.send().setContentDescription(action);
            controls.send().setEnabled(canWrite && target != null && !draft.trim().isEmpty());
        }
    }

    /** Three buttons share the send row, so the outer two then show just the network's name. */
    void showSendBoth(boolean shown, boolean enabled) {
        if (sendBoth == null) return;
        sendBoth.setVisibility(shown ? View.VISIBLE : View.GONE);
        sendBoth.setEnabled(enabled);
        if (shown) for (Network network : routes.keySet()) routes.get(network).send().setText(network.label());
    }

    /** The saved quick replies, or the starter ones in the app's language until the user changes the list (0.2.8). */
    private List<String> quickReplies() {
        List<String> saved = QuickReplies.read(preferences.getString(QuickReplies.KEY, null));
        if (saved != null) return saved;
        return QuickReplies.valid(List.of(getString(R.string.quick_reply_default_1), getString(R.string.quick_reply_default_2),
                getString(R.string.quick_reply_default_3), getString(R.string.quick_reply_default_4),
                getString(R.string.quick_reply_default_5), getString(R.string.quick_reply_default_6)));
    }

    private void saveQuickReplies(List<String> replies) {
        preferences.edit().putString(QuickReplies.KEY, QuickReplies.write(replies)).apply();
    }

    /** Lists the quick replies; the one picked goes into the message box and is sent like any typed message. */
    void showQuickReplies() {
        List<String> replies = quickReplies();
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.quick_replies)
                .setNegativeButton(R.string.dialog_cancel, null)
                .setNeutralButton(R.string.quick_replies_edit, (window, choice) -> showQuickReplyList());
        if (replies.isEmpty()) {
            dialog.setMessage(R.string.quick_replies_empty);
        } else {
            dialog.setItems(replies.toArray(new CharSequence[0]), (window, position) -> {
                if (composer == null) return;
                composer.setText(QuickReplies.insert(draft, replies.get(position)));
                composer.setSelection(composer.getText().length());
            });
        }
        dialog.show();
    }

    /** The quick replies to add to, change or delete; also opened from Settings. */
    void showQuickReplyList() {
        List<String> replies = quickReplies();
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.quick_replies_edit_title)
                .setNegativeButton(R.string.dialog_ok, null)
                .setPositiveButton(R.string.quick_reply_add, (window, choice) -> editQuickReply(-1));
        if (replies.isEmpty()) dialog.setMessage(R.string.quick_replies_none);
        else dialog.setItems(replies.toArray(new CharSequence[0]), (window, position) -> editQuickReply(position));
        dialog.show();
    }

    /** The form for one quick reply: a new one (index -1) or the saved one at {@code index}. */
    void editQuickReply(int index) {
        List<String> replies = quickReplies();
        if (index >= replies.size()) return;
        if (index < 0 && replies.size() >= QuickReplies.MAX_REPLIES) {
            notifyUser(getString(R.string.quick_replies_full, QuickReplies.MAX_REPLIES));
            showQuickReplyList();
            return;
        }
        LinearLayout body = vertical();
        padding(body, 20, 4, 20, 0);
        TextView help = new TextView(this);
        help.setText(R.string.quick_reply_help);
        help.setTextSize(14);
        body.addView(help);
        EditText input = new EditText(this);
        input.setHint(R.string.quick_reply_hint);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        if (index >= 0) {
            input.setText(replies.get(index));
            input.setSelection(input.getText().length());
        }
        body.addView(input, withTop(8));
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(index < 0 ? R.string.quick_reply_new : R.string.quick_reply_change)
                .setView(body)
                .setNegativeButton(R.string.dialog_cancel, (window, choice) -> showQuickReplyList())
                .setPositiveButton(R.string.quick_reply_save, null);
        if (index >= 0) {
            builder.setNeutralButton(R.string.quick_reply_delete, (window, choice) -> {
                saveQuickReplies(QuickReplies.without(replies, index));
                showQuickReplyList();
            });
        }
        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(shown -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String text = QuickReplies.clean(input.getText().toString());
            QuickReplies.Problem problem = QuickReplies.check(replies, index, text);
            if (problem != null) {
                input.setError(switch (problem) {
                    case EMPTY -> getString(R.string.text_enter_message);
                    case TOO_LONG -> getString(R.string.quick_reply_too_long, QuickReplies.MAX_BYTES);
                    case DUPLICATE -> getString(R.string.quick_reply_duplicate);
                    case FULL -> getString(R.string.quick_replies_full, QuickReplies.MAX_REPLIES);
                });
                return;
            }
            saveQuickReplies(QuickReplies.with(replies, index, text));
            dialog.dismiss();
            showQuickReplyList();
        }));
        dialog.show();
    }

    private List<Conversation> favouriteOptions() {
        Map<String, Conversation> options = new LinkedHashMap<>();
        if (service != null) {
            for (Message message : service.messages()) {
                Conversation thread = Conversation.of(message);
                if (thread.target() != null) options.put(thread.key(), thread);
            }
        }
        for (Network network : Network.values()) {
            RadioState state = radioState(network);
            for (Destination target : state.destinations()) {
                Conversation thread = Conversation.of(network, state.address(), target);
                options.put(thread.key(), thread);
            }
        }
        return new ArrayList<>(options.values());
    }

    void showFavourites(List<Conversation> options) {
        Set<String> favourites = Conversation.favourites(preferences);
        List<Conversation> items = new ArrayList<>(options);
        items.sort(Conversation.favouritesFirst(favourites));
        AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle(R.string.favourites);
        if (items.isEmpty()) {
            dialog.setMessage(R.string.favourites_empty);
        } else {
            String[] names = new String[items.size()];
            boolean[] checked = new boolean[items.size()];
            for (int i = 0; i < items.size(); i++) {
                names[i] = threadLabel(items.get(i));
                checked[i] = favourites.contains(items.get(i).key());
            }
            // Keep the list still under the user's finger. Re-sort only when it is opened again.
            dialog.setMultiChoiceItems(names, checked, (window, index, selected) -> {
                items.get(index).setFavourite(preferences, selected);
                refresh();
            });
        }
        dialog.setPositiveButton(R.string.dialog_ok, null).show();
    }

    private void pickDestination(Network network) {
        RadioState state = radioState(network);
        if (!state.ready() || state.destinations().isEmpty()) return;
        showDestinations(network, state);
    }

    void showDestinations(Network network, RadioState state) {
        Set<String> favourites = Conversation.favourites(preferences);
        List<Conversation> items = new ArrayList<>();
        for (Destination target : state.destinations()) {
            items.add(Conversation.of(network, state.address(), target));
        }
        items.sort(Conversation.favouritesFirst(favourites));
        String[] names = items.stream().map(item -> (favourites.contains(item.key()) ? "★ " : "")
                + destinationLabel(item.target())).toArray(String[]::new);
        new AlertDialog.Builder(this).setTitle(getString(R.string.destination_title, network.label()))
                .setItems(names, (dialog, position) -> chooseTarget(network, state.address(), items.get(position).target()))
                .setNeutralButton(R.string.favourites, (dialog, which) -> showFavourites(items))
                .setNegativeButton(R.string.dialog_cancel, null).show();
    }

    private void chooseTarget(Network network, String address, Destination destination) {
        RadioState state = radioState(network);
        if (!state.ready() || !Objects.equals(state.address(), address) || !state.destinations().contains(destination)) {
            notifyUser(getString(R.string.destination_gone));
            return;
        }
        targets.put(network, new Target(address, destination));
        if (threadKey != null && !threadKey.equals(Conversation.of(network, address, destination).key())) {
            threadKey = null;
            render();
        } else {
            refreshRoutes();
        }
    }

    private Target currentTarget(Network network, RadioState state) {
        Target target = targets.get(network);
        // Opening a thread never redirects a draft or enables sending it to a different thread.
        if (target != null && threadKey != null
                && !threadKey.equals(Conversation.of(network, target.address(), target.destination()).key())) return null;
        if (target == null || !state.ready() || !Objects.equals(target.address(), state.address())
                || !state.destinations().contains(target.destination())) return null;
        return target;
    }

    private void requestSend(Network network) {
        Target target = currentTarget(network, radioState(network));
        String text = draft;
        if (service == null || target == null || text.trim().isEmpty()) return;
        if (!service.chatRulesAccepted()) {
            showStartupWindows();
            return;
        }
        if (target.destination().channel() && preferences.getBoolean("confirm_channel", false)) {
            new AlertDialog.Builder(this).setTitle(getString(R.string.send_to_confirm, destinationLabel(target.destination())))
                    .setMessage(network.label()).setNegativeButton(R.string.dialog_cancel, null)
                    .setPositiveButton(R.string.send, (dialog, which) -> send(network, target, text)).show();
        } else {
            send(network, target, text);
        }
    }

    /** One message to the chosen destination on each network (0.3.0). */
    private void requestSendBoth() {
        EnumMap<Network, Target> chosen = new EnumMap<>(Network.class);
        boolean channel = false;
        StringBuilder where = new StringBuilder();
        for (Network network : Network.values()) {
            Target target = currentTarget(network, radioState(network));
            if (target == null) return;
            chosen.put(network, target);
            channel |= target.destination().channel();
            if (where.length() > 0) where.append('\n');
            where.append(network.label()).append(" · ").append(destinationLabel(target.destination()));
        }
        String text = draft;
        if (service == null || text.trim().isEmpty() || sentOnOne != null) return;
        if (!service.chatRulesAccepted()) {
            showStartupWindows();
            return;
        }
        if (channel && preferences.getBoolean("confirm_channel", false)) {
            new AlertDialog.Builder(this).setTitle(R.string.send_both_confirm)
                    .setMessage(where).setNegativeButton(R.string.dialog_cancel, null)
                    .setPositiveButton(R.string.send, (dialog, which) -> sendBoth(chosen, text)).show();
        } else {
            sendBoth(chosen, text);
        }
    }

    private void sendBoth(EnumMap<Network, Target> chosen, String text) {
        EnumMap<Network, Destination> destinations = new EnumMap<>(Network.class);
        for (Network network : chosen.keySet()) {
            if (service == null || !chosen.get(network).equals(currentTarget(network, radioState(network)))) {
                notifyUser(getString(R.string.destination_gone_draft));
                return;
            }
            destinations.put(network, chosen.get(network).destination());
        }
        MeshService.BothResult result = service.sendBoth(destinations, text);
        if (result.problem() != null) {
            // The text stays in the box, also when one network took it: the other can be tried alone.
            if (result.onlyOn() != null && draft.equals(text)) sentOnOne = text;
            refreshRoutes();
            notifyUser(result.problem());
            return;
        }
        if (draft.equals(text) && composer != null) composer.setText("");
        Set<String> favourites = Conversation.favourites(preferences);
        for (Network network : chosen.keySet()) {
            Target target = chosen.get(network);
            if (matchesFilter(Conversation.of(network, target.address(), target.destination()), favourites)) continue;
            filter = "All";
            render();
            return;
        }
    }

    private void send(Network network, Target target, String text) {
        if (service == null || !target.equals(currentTarget(network, radioState(network)))) {
            notifyUser(getString(R.string.destination_gone_draft));
            return;
        }
        String error = service.send(network, target.destination(), text);
        if (error != null) {
            notifyUser(error);
            return;
        }
        if (draft.equals(text) && composer != null) composer.setText("");
        Conversation sent = Conversation.of(network, target.address(), target.destination());
        if (threadKey == null && !matchesFilter(sent, Conversation.favourites(preferences))) {
            filter = "All";
            render();
        }
    }

    private void buildRadios() {
        ScrollView scroller = new ScrollView(this);
        radioCards = vertical();
        padding(radioCards, 16, 16, 16, 16);
        scroller.addView(radioCards);
        content.addView(scroller);
    }

    private void renderRadioCards() {
        radioCards.removeAllViews();
        radioCards.addView(label(getString(R.string.radios_title), 19, ink, true));
        for (Network network : Network.values()) {
            RadioState state = radioState(network);
            LinearLayout card = vertical();
            padding(card, 12, 10, 12, 10);
            card.setBackground(box(surface, border, 12));
            card.addView(label(network.label(), 16, networkInk(network), true));
            String device = state.name() == null || state.name().trim().isEmpty() ? getString(R.string.choose_your_radio) : state.name();
            card.addView(label(device + " · " + state.status(), 13, muted, false), withTop(4));
            String notice = service == null ? null : service.notice(network);
            if (notice != null && !notice.trim().isEmpty()) card.addView(label(notice, 13, ink, false), withTop(5));
            Button action = button(state.active() ? getString(R.string.disconnect) : getString(R.string.choose_radio), networkFill(network), networkInk(network));
            action.setContentDescription(getString(state.active() ? R.string.disconnect_description : R.string.choose_radio_description, network.label()));
            action.setEnabled(service != null);
            action.setOnClickListener(view -> {
                if (service == null) return;
                if (state.active()) service.disconnect(network);
                else beginRadioSelection(network);
            });
            card.addView(action, withTop(8));
            MeshtasticSetup.Current setup = network == Network.MESHTASTIC && service != null && state.ready()
                    ? service.meshtasticSetup() : null;
            if (setup != null) {
                boolean noticeShown = notice != null && !notice.trim().isEmpty();
                if (!setup.regionSet() && !noticeShown) {
                    card.addView(label(getString(R.string.setup_region_missing), 13, ink, true), withTop(6));
                }
                Button configure = button(getString(setup.regionSet() ? R.string.setup_button_change
                        : R.string.setup_button), tint, ink);
                configure.setEnabled(!service.setupInProgress(network));
                configure.setOnClickListener(view -> showRadioSetup());
                card.addView(configure, withTop(4));
            }
            MeshCoreSetup.Current meshcore = network == Network.MESHCORE && service != null && state.ready()
                    ? service.meshCoreSetup() : null;
            if (meshcore != null) {
                Button configure = button(getString(R.string.setup_button_change), tint, ink);
                configure.setEnabled(!service.setupInProgress(network));
                configure.setOnClickListener(view -> showMeshCoreSetup());
                card.addView(configure, withTop(4));
            }
            if (state.ready() && service != null) {
                LinearLayout channelRow = horizontal();
                Button share = button(getString(R.string.channel_share), tint, ink);
                share.setOnClickListener(view -> showChannelShare(network));
                Button join = button(getString(R.string.channel_join), tint, ink);
                join.setOnClickListener(view -> showChannelJoin());
                addEqual(channelRow, share, 0);
                addEqual(channelRow, join, 6);
                card.addView(channelRow, withTop(4));
                LinearLayout manageRow = horizontal();
                Button create = button(getString(R.string.channel_create), tint, ink);
                create.setOnClickListener(view -> showChannelCreate(network));
                Button leave = button(getString(R.string.channel_leave), tint, ink);
                leave.setOnClickListener(view -> showChannelLeave(network));
                addEqual(manageRow, create, 0);
                addEqual(manageRow, leave, 6);
                card.addView(manageRow, withTop(4));
                LinearLayout contactRow = horizontal();
                Button shareContact = button(getString(R.string.contact_share), tint, ink);
                shareContact.setOnClickListener(view -> showContactShare(network));
                Button addContact = button(getString(R.string.contact_add), tint, ink);
                addContact.setOnClickListener(view -> showContactAdd());
                addEqual(contactRow, shareContact, 0);
                addEqual(contactRow, addContact, 6);
                card.addView(contactRow, withTop(4));
            }
            if (state.ready() && state.health() != null) addHealth(card, state.health());
            if (state.ready()) addNodes(card, network, state.nodes());
            radioCards.addView(card, withTop(10));
        }
        radioCards.addView(label(getString(R.string.radios_hint),
                13, muted, false), withTop(14));
    }

    /** Battery, power, airtime, uptime and storage the radio reports (0.2.4). */
    private void addHealth(LinearLayout card, RadioProtocol.Health health) {
        List<String> power = new ArrayList<>();
        if (health.powered()) power.add(getString(R.string.health_powered));
        else if (health.batteryPercent() != null) power.add(getString(R.string.health_battery_percent, health.batteryPercent()));
        if (health.millivolts() != null) {
            power.add(getString(R.string.health_voltage, String.format(Locale.getDefault(), "%.2f", health.millivolts() / 1000f)));
        }
        if (health.uptimeSeconds() != null) power.add(getString(R.string.health_uptime, uptime(health.uptimeSeconds())));
        List<String> air = new ArrayList<>();
        if (health.channelUtilization() != null) {
            air.add(getString(R.string.health_channel_use, String.format(Locale.getDefault(), "%.1f", health.channelUtilization())));
        }
        if (health.airUtilTx() != null) {
            air.add(getString(R.string.health_air_use, String.format(Locale.getDefault(), "%.1f", health.airUtilTx())));
        }
        if (health.storageUsedKb() != null && health.storageTotalKb() != null) {
            air.add(getString(R.string.health_storage, health.storageUsedKb(), health.storageTotalKb()));
        }
        if (power.isEmpty() && air.isEmpty()) return;
        card.addView(label(getString(R.string.health_title), 14, ink, true), withTop(12));
        if (!power.isEmpty()) card.addView(label(String.join(" · ", power), 13, muted, false), withTop(3));
        if (!air.isEmpty()) card.addView(label(String.join(" · ", air), 13, muted, false), withTop(2));
    }

    private String uptime(long seconds) {
        long minutes = seconds / 60;
        if (minutes < 60) return getString(R.string.health_minutes, (int) minutes);
        long hours = minutes / 60;
        if (hours < 48) return getString(R.string.health_hours, (int) hours);
        return getString(R.string.health_days, (int) (hours / 24));
    }

    private static final int NODES_SHOWN = 8;

    /** Nodes the radio heard or keeps as contacts, most recently heard first (0.2.2). */
    private void addNodes(LinearLayout card, Network network, List<RadioProtocol.Node> nodes) {
        List<RadioProtocol.Node> sorted = new ArrayList<>(nodes);
        sorted.sort(Comparator.comparingLong(RadioProtocol.Node::lastHeardMillis).reversed()
                .thenComparing(node -> node.name().toLowerCase(Locale.ROOT)));
        card.addView(label(getString(R.string.nodes_heard, sorted.size()), 14, ink, true), withTop(12));
        if (sorted.isEmpty()) {
            card.addView(label(getString(R.string.nodes_none), 13, muted, false), withTop(4));
            return;
        }
        card.addView(label(getString(R.string.nodes_route_hint), 13, muted, false), withTop(2));
        boolean all = allNodes.contains(network);
        long now = System.currentTimeMillis();
        int shown = all ? sorted.size() : Math.min(NODES_SHOWN, sorted.size());
        for (int i = 0; i < shown; i++) {
            RadioProtocol.Node node = sorted.get(i);
            LinearLayout row = vertical();
            padding(row, 0, 6, 0, 6);
            row.addView(label(node.name(), 14, ink, false));
            row.addView(label(nodeDetails(node, now), 12, muted, false));
            row.setOnClickListener(view -> showRoute(network, node));
            card.addView(row);
        }
        if (sorted.size() > NODES_SHOWN) {
            Button more = button(all ? getString(R.string.nodes_show_fewer)
                    : getString(R.string.nodes_show_all, sorted.size()), tint, ink);
            more.setOnClickListener(view -> {
                if (!allNodes.remove(network)) allNodes.add(network);
                renderRadioCards();
            });
            card.addView(more, withTop(4));
        }
    }

    private String nodeDetails(RadioProtocol.Node node, long now) {
        List<String> parts = new ArrayList<>();
        switch (node.kind()) {
            case RadioProtocol.Node.COMPANION -> parts.add(getString(R.string.node_kind_companion));
            case RadioProtocol.Node.REPEATER -> parts.add(getString(R.string.node_kind_repeater));
            case RadioProtocol.Node.ROOM -> parts.add(getString(R.string.node_kind_room));
            case RadioProtocol.Node.SENSOR -> parts.add(getString(R.string.node_kind_sensor));
            default -> { }
        }
        parts.add(node.shortId());
        Integer hops = node.hops();
        if (hops != null) parts.add(hops == 0 ? getString(R.string.node_direct) : getString(R.string.node_hops, hops));
        Float snr = node.snr();
        if (snr != null) parts.add(getString(R.string.node_snr, String.format(Locale.getDefault(), "%.1f", snr)));
        parts.add(heardText(node.lastHeardMillis(), now));
        return String.join(" · ", parts);
    }

    /** The route to a node: checked over the mesh on Meshtastic, as the radio keeps it on MeshCore (0.2.10). */
    void showRoute(Network network, RadioProtocol.Node node) {
        if (routeDialog != null) return;
        routeNetwork = network;
        routeNode = node;
        routeBody = vertical();
        padding(routeBody, 24, 8, 24, 8);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(routeBody);
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.route_title, node.name()))
                .setView(scroll)
                .setNegativeButton(R.string.dialog_ok, null);
        if (network == Network.MESHTASTIC) builder.setPositiveButton(R.string.route_check, null);
        routeDialog = builder.create();
        routeDialog.setOnDismissListener(closed -> {
            routeDialog = null;
            routeBody = null;
        });
        refreshRoute();
        routeDialog.show();
        // Set here, so a tap keeps the window open for the answer.
        Button check = routeDialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (check != null) check.setOnClickListener(view -> {
            String problem = service == null ? getString(R.string.service_starting) : service.checkRoute(node.id());
            if (problem != null) notifyUser(problem);
        });
    }

    private void refreshRoute() {
        if (routeDialog == null) return;
        RadioState state = radioState(routeNetwork);
        for (RadioProtocol.Node node : state.nodes()) if (node.id().equals(routeNode.id())) routeNode = node;
        RadioProtocol.RouteCheck check = service == null ? null : service.routeCheck(routeNetwork);
        renderRoute(state.ready(), check != null && check.nodeId().equals(routeNode.id()) ? check : null);
    }

    void renderRoute(boolean connected, RadioProtocol.RouteCheck check) {
        routeBody.removeAllViews();
        if (!connected) {
            routeLine(getString(R.string.route_disconnected), ink);
            return;
        }
        Integer hops = routeNode.hops();
        if (routeNetwork == Network.MESHCORE) {
            routeLine(hops == null ? getString(R.string.route_meshcore_unknown) : hops == 0
                    ? getString(R.string.route_meshcore_direct) : getString(R.string.route_meshcore_hops, hops), ink);
            routeLine(getString(R.string.route_meshcore_note), muted);
            return;
        }
        routeLine(hops == null ? getString(R.string.route_last_unknown) : hops == 0
                ? getString(R.string.route_last_direct) : getString(R.string.route_last_hops, hops), ink);
        if (check == null) {
            routeLine(getString(R.string.route_help), muted);
            return;
        }
        switch (check.state()) {
            case RadioProtocol.RouteCheck.WAITING -> routeLine(getString(R.string.route_waiting), ink);
            case RadioProtocol.RouteCheck.DONE -> {
                addRoute(R.string.route_there, getString(R.string.route_you), check.there(), routeNode.name());
                addRoute(R.string.route_back, routeNode.name(), check.back(), getString(R.string.route_you));
            }
            case RadioProtocol.RouteCheck.REFUSED ->
                    routeLine(getString(R.string.route_refused, (int) check.error()), ink);
            default -> routeLine(getString(R.string.route_no_answer), ink);
        }
    }

    private void routeLine(String text, int color) {
        routeBody.addView(label(text, 14, color, false), withTop(6));
    }

    /** One direction of a checked route: a line for each radio, with the signal it received. */
    private void addRoute(int heading, String start, List<RadioProtocol.Hop> hops, String end) {
        if (hops.isEmpty()) {
            routeBody.addView(label(getString(heading), 14, ink, true), withTop(12));
            routeLine(getString(R.string.route_not_reported), muted);
            return;
        }
        int relays = hops.size() - 1;
        routeBody.addView(label(getString(heading) + " · " + (relays == 0 ? getString(R.string.node_direct)
                : getString(R.string.node_hops, relays)), 14, ink, true), withTop(12));
        routeLine(start, ink);
        for (int i = 0; i < hops.size(); i++) {
            RadioProtocol.Hop hop = hops.get(i);
            String name = i == relays ? end : hop.name() == null ? getString(R.string.route_unknown_radio) : hop.name();
            routeLine("→ " + name + (hop.snr() == null ? "" : " · " + getString(R.string.node_snr,
                    String.format(Locale.getDefault(), "%.1f", hop.snr()))), ink);
        }
    }

    /** The sender of a message as a node its radio knows now, or null. */
    private RadioProtocol.Node senderNode(Message message) {
        if (message.outgoing() || message.senderId() == null) return null;
        for (RadioProtocol.Node node : radioState(message.network()).nodes()) {
            if (node.id().equals(message.senderId())) return node;
        }
        return null;
    }

    private String heardText(long when, long now) {
        if (when <= 0) return getString(R.string.node_heard_unknown);
        long minutes = Math.max(0, (now - when) / 60_000);
        if (minutes < 1) return getString(R.string.node_heard_now);
        if (minutes < 60) return getString(R.string.node_heard_minutes, (int) minutes);
        long hours = minutes / 60;
        if (hours < 48) return getString(R.string.node_heard_hours, (int) hours);
        return getString(R.string.node_heard_days, (int) (hours / 24));
    }

    private void beginRadioSelection(Network network) {
        pendingPicker = network;
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT},
                    BLUETOOTH_PERMISSIONS);
            return;
        }
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) {
            pendingPicker = null;
            notifyUser(getString(R.string.bluetooth_unavailable));
        } else if (!adapter.isEnabled()) {
            startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), ENABLE_BLUETOOTH);
        } else {
            showRadioPicker();
        }
    }

    private void showRadioPicker() {
        Network network = pendingPicker;
        pendingPicker = null;
        if (network == null) return;
        if (radioPicker != null) radioPicker.close();
        radioPicker = new RadioPicker(this, network, device -> {
            if (service == null) {
                notifyUser(getString(R.string.service_starting));
                return;
            }
            service.connect(network, device);
        });
        radioPicker.show();
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request == NOTIFICATION_PERMISSION) {
            if (screen == Screen.SETTINGS) render();
            showStartupWindows();
            return;
        }
        if (request != BLUETOOTH_PERMISSIONS || pendingPicker == null) return;
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            beginRadioSelection(pendingPicker);
        } else {
            pendingPicker = null;
            notifyUser(getString(R.string.allow_nearby_settings));
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == EXPORT_DIAGNOSTICS && result == RESULT_OK && data != null && data.getData() != null) {
            writeDiagnosticReport(data.getData());
            return;
        }
        if (request == SCAN_CHANNEL || request == SCAN_CONTACT) {
            // Either kind of code is taken from either scan: a channel code goes to Join a channel.
            String link = result == RESULT_OK && data != null ? data.getStringExtra(ChannelScanActivity.EXTRA_LINK) : null;
            if (link != null) {
                // The service may not be bound again yet; the link waits for it.
                pendingLink = link;
                pendingLinkAnnounced = false;
                handlePendingLink();
            }
            return;
        }
        if (request != ENABLE_BLUETOOTH) return;
        if (result == RESULT_OK) showRadioPicker();
        else pendingPicker = null;
    }

    private void buildSettings() {
        ScrollView scroller = new ScrollView(this);
        LinearLayout inner = vertical();
        padding(inner, 16, 12, 16, 16);
        scroller.addView(inner);
        content.addView(scroller);

        TextView version = label(getString(R.string.app_version, BuildConfig.VERSION_NAME),
                15, ink, true);
        inner.addView(version);
        Button feedback = button(getString(R.string.feedback_title), tint, ink);
        feedback.setOnClickListener(view -> showFeedback());
        inner.addView(feedback, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout display = settingsGroup(inner, getString(R.string.settings_display));
        addLanguageChoice(display);
        addChoice(display, getString(R.string.settings_appearance), "theme", "System", List.of("System", "Light", "Dark"),
                List.of(getString(R.string.theme_system), getString(R.string.theme_light), getString(R.string.theme_dark)), this::recreate);
        addChoice(display, getString(R.string.settings_default_inbox), "inbox", "All",
                List.of("All", "Meshtastic", "MeshCore", FAVOURITES),
                List.of(getString(R.string.filter_all), "Meshtastic", "MeshCore", getString(R.string.favourites)), () -> {
            filter = preferences.getString("inbox", "All");
            threadKey = null;
            browsing = false;
            render();
        });
        Button favourites = button(getString(R.string.favourites), surface, ink);
        favourites.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        favourites.setOnClickListener(view -> showFavourites(favouriteOptions()));
        display.addView(favourites, withTop(4));
        LinearLayout alerts = settingsGroup(inner, getString(R.string.settings_alerts));
        boolean notificationsAllowed = Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        addAlertSwitch(alerts, getString(R.string.settings_alerts_network, "Meshtastic"), "alert_meshtastic", notificationsAllowed);
        addAlertSwitch(alerts, getString(R.string.settings_alerts_network, "MeshCore"), "alert_meshcore", notificationsAllowed);
        if (!notificationsAllowed) {
            alerts.addView(label(getString(R.string.settings_notifications_off), 14, ink, false), withTop(3));
            Button permission = button(getString(R.string.settings_allow_notifications), tint, ink);
            permission.setOnClickListener(view -> requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    NOTIFICATION_PERMISSION));
            alerts.addView(permission, withTop(3));
        }
        LinearLayout link = settingsGroup(inner, getString(R.string.settings_bluetooth));
        addSwitch(link, getString(R.string.settings_reconnect), "reconnect", true);
        LinearLayout sending = settingsGroup(inner, getString(R.string.settings_sending));
        addSwitch(sending, getString(R.string.settings_confirm_channel), "confirm_channel", false);
        Button quickReplies = button(getString(R.string.quick_replies), surface, ink);
        quickReplies.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        quickReplies.setOnClickListener(view -> showQuickReplyList());
        sending.addView(quickReplies, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout safety = settingsGroup(inner, getString(R.string.chat_safety));
        safety.addView(label(getString(R.string.chat_safety_summary), 14, ink, false));
        Button rules = button(getString(R.string.chat_rules), tint, ink);
        rules.setOnClickListener(view -> showChatRules());
        safety.addView(rules, withTop(7));
        Button blocked = button(getString(R.string.blocked_senders), surface, ink);
        blocked.setOnClickListener(view -> showBlockedSenders());
        safety.addView(blocked, withTop(4));
        Button mutedChannels = button(getString(R.string.muted_channels), surface, ink);
        mutedChannels.setOnClickListener(view -> showMutedChannels());
        safety.addView(mutedChannels, withTop(4));

        LinearLayout diagnostics = settingsGroup(inner, getString(R.string.diagnostics));
        diagnostics.addView(label(getString(R.string.diagnostics_summary), 14, ink, false));
        Button export = button(getString(R.string.export_diagnostics), tint, ink);
        export.setOnClickListener(view -> chooseDiagnosticFile());
        diagnostics.addView(export, withTop(7));
        Button clear = button(getString(R.string.clear_diagnostics), surface, ink);
        clear.setOnClickListener(view -> new AlertDialog.Builder(this)
                .setTitle(R.string.clear_diagnostics)
                .setMessage(R.string.clear_diagnostics_confirmation)
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.clear_diagnostics_action, (dialog, action) -> {
                    MeshDiagnostics.clear();
                    notifyUser(getString(R.string.diagnostics_cleared));
                }).show());
        diagnostics.addView(clear, withTop(4));

        LinearLayout about = settingsGroup(inner, getString(R.string.settings_about));
        about.addView(label(getString(R.string.app_version, BuildConfig.VERSION_NAME),
                14, ink, true));
        about.addView(label(getString(R.string.independent_app), 14, ink, false), withTop(4));
        about.addView(label(getString(R.string.not_affiliated), 14, ink, false), withTop(4));
        // Meshtastic LLC's attribution statement, word for word and in English in every language.
        about.addView(label(getString(R.string.meshtastic_trademark), 13, muted, false), withTop(4));
        Button whatsNew = button(getString(R.string.whats_new_button), tint, ink);
        whatsNew.setOnClickListener(view -> showWhatsNew());
        about.addView(whatsNew, withTop(7));
        Button privacy = button(getString(R.string.privacy_policy), tint, ink);
        privacy.setOnClickListener(view -> showPrivacyPolicy());
        about.addView(privacy, withTop(4));
        Button meshtastic = button(getString(R.string.official_app, "Meshtastic"), networkFill(Network.MESHTASTIC), networkInk(Network.MESHTASTIC));
        meshtastic.setOnClickListener(view -> openWebsite(ABOUT_MESHTASTIC));
        about.addView(meshtastic, withTop(4));
        Button meshcore = button(getString(R.string.official_app, "MeshCore"), networkFill(Network.MESHCORE), networkInk(Network.MESHCORE));
        meshcore.setOnClickListener(view -> openWebsite(ABOUT_MESHCORE));
        about.addView(meshcore, withTop(4));
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String link = linkFrom(intent);
        if (link == null) return;
        pendingLink = link;
        pendingLinkAnnounced = false;
        handlePendingLink();
    }

    /** A channel or contact link this activity was opened with (a scanned code or a shared link), or null. */
    private static String linkFrom(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction()) || intent.getData() == null) return null;
        // Reopening from Recents delivers the old link again; it was handled then.
        if ((intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null;
        String link = intent.getData().toString();
        return ChannelLink.looksLikeChannelLink(link) || ContactLink.looksLikeContactLink(link) ? link : null;
    }

    /**
     * Asks to add a waiting channel or contact link once the chat rules are accepted, the service
     * is bound and the link's radio is connected. Until then the link waits, and the user is told once.
     */
    private void handlePendingLink() {
        if (pendingLink == null || service == null || startupDialog != null || isFinishing()
                || !ChatModeration.rulesAccepted(preferences)) return;
        if (ContactLink.looksLikeContactLink(pendingLink)) {
            handlePendingContact();
            return;
        }
        ChannelLink.Offer offer;
        try {
            offer = ChannelLink.parse(pendingLink);
        } catch (IllegalArgumentException invalid) {
            pendingLink = null;
            notifyUser(invalid.getMessage());
            return;
        }
        Network network = MeshService.network(offer);
        if (!radioState(network).ready()) {
            if (!pendingLinkAnnounced) notifyUser(getString(R.string.channel_join_waiting, network.label()));
            pendingLinkAnnounced = true;
            return;
        }
        String link = pendingLink;
        pendingLink = null;
        pendingLinkAnnounced = false;
        if (screen != Screen.RADIOS) {
            screen = Screen.RADIOS;
            render();
        }
        confirmChannelJoin(link);
    }

    private void handlePendingContact() {
        ContactLink.Contact contact;
        try {
            contact = ContactLink.parse(pendingLink);
        } catch (IllegalArgumentException invalid) {
            pendingLink = null;
            notifyUser(invalid.getMessage());
            return;
        }
        Network network = MeshService.network(contact);
        if (!radioState(network).ready()) {
            if (!pendingLinkAnnounced) notifyUser(getString(R.string.contact_add_waiting, network.label()));
            pendingLinkAnnounced = true;
            return;
        }
        String link = pendingLink;
        pendingLink = null;
        pendingLinkAnnounced = false;
        if (screen != Screen.RADIOS) {
            screen = Screen.RADIOS;
            render();
        }
        confirmContactAdd(link);
    }

    /** Shows this radio's own contact as a QR code (0.2.6). */
    private void showContactShare(Network network) {
        String link = service == null ? null : service.contactShare(network);
        if (link == null) {
            notifyUser(getString(R.string.contact_share_none));
            return;
        }
        String name;
        try {
            name = ContactLink.parse(link).label();
        } catch (IllegalArgumentException unusable) {
            notifyUser(getString(R.string.channel_share_failed));
            return;
        }
        showContactCode(name, link);
    }

    void showContactCode(String name, String link) {
        showCode(name, link, getString(R.string.contact_code_description, name), getString(R.string.contact_share_note));
    }

    /** Asks for a contact code: scan it with the camera, or paste its link (0.2.6). */
    void showContactAdd() {
        showLinkInput(R.string.contact_add, R.string.contact_add_help, R.string.contact_add_hint, SCAN_CONTACT,
                R.string.contact_scan_no_camera, link -> ContactLink.parse(link));
    }

    /** Shows who would be added, and adds the contact on the user's OK. */
    private void confirmContactAdd(String link) {
        if (service == null) return;
        ContactLink.Contact contact;
        try {
            contact = ContactLink.parse(link);
            service.checkContact(contact);
        } catch (IllegalArgumentException | IllegalStateException problem) {
            notifyUser(problem.getMessage());
            return;
        }
        Network network = MeshService.network(contact);
        new AlertDialog.Builder(this)
                .setTitle(R.string.contact_add)
                .setMessage(getString(R.string.contact_add_confirm, contact.label(), network.label()))
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.contact_add_button, (dialog, which) -> {
                    String problem = service == null ? getString(R.string.service_starting) : service.addContact(contact);
                    if (problem != null) notifyUser(problem);
                    refresh();
                })
                .show();
    }

    /** Shows a channel of this radio as a QR code; asks which channel first when there are several (0.2.5). */
    private void showChannelShare(Network network) {
        List<ChannelLink.Share> shares = service == null ? List.of() : service.channelShares(network);
        if (shares.isEmpty()) {
            notifyUser(getString(R.string.channel_share_none));
            return;
        }
        if (shares.size() == 1) {
            showChannelCode(shares.get(0));
            return;
        }
        String[] names = shares.stream().map(ChannelLink.Share::label).toArray(String[]::new);
        new AlertDialog.Builder(this)
                .setTitle(R.string.channel_share_choose)
                .setItems(names, (dialog, which) -> showChannelCode(shares.get(which)))
                .setNegativeButton(R.string.dialog_cancel, null)
                .show();
    }

    void showChannelCode(ChannelLink.Share share) {
        showCode(share.label(), share.link(), getString(R.string.channel_code_description, share.label()),
                getString(R.string.channel_share_warning));
    }

    /** A QR code window for a channel or contact link, with a note under the code and Share link. */
    private void showCode(String title, String link, String description, String note) {
        Bitmap code;
        try {
            code = ChannelQr.bitmap(link, dp(280));
        } catch (WriterException | IllegalArgumentException error) {
            notifyUser(getString(R.string.channel_share_failed));
            return;
        }
        LinearLayout body = vertical();
        padding(body, 20, 8, 20, 0);
        ImageView image = new ImageView(this);
        image.setImageBitmap(code);
        image.setAdjustViewBounds(true);
        image.setContentDescription(description);
        body.addView(image, new LinearLayout.LayoutParams(-1, dp(280)));
        TextView warning = new TextView(this);
        warning.setText(note);
        warning.setTextSize(14);
        body.addView(warning, withTop(10));
        ScrollView scroller = new ScrollView(this);
        scroller.addView(body);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(scroller)
                .setNegativeButton(R.string.dialog_ok, null)
                .setPositiveButton(R.string.channel_share_link, (dialog, which) -> {
                    Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, link);
                    try {
                        startActivity(Intent.createChooser(send, getString(R.string.channel_share_link)));
                    } catch (android.content.ActivityNotFoundException unavailable) {
                        notifyUser(getString(R.string.channel_share_failed));
                    }
                })
                .show();
    }

    /** Asks for a channel code: scan it with the camera, or paste its link (0.2.5). */
    void showChannelJoin() {
        showLinkInput(R.string.channel_join, R.string.channel_join_help, R.string.channel_join_hint, SCAN_CHANNEL,
                R.string.channel_scan_no_camera, link -> ChannelLink.parse(link));
    }

    /** Checks a pasted link; throws IllegalArgumentException with a message for the user. */
    private interface LinkCheck {
        void check(String link);
    }

    /** A window that scans a code with the camera or takes a pasted link, then hands it on. */
    private void showLinkInput(int title, int helpText, int hint, int scanRequest, int noCamera, LinkCheck checker) {
        LinearLayout body = vertical();
        padding(body, 20, 4, 20, 0);
        TextView help = new TextView(this);
        help.setText(helpText);
        help.setTextSize(14);
        body.addView(help);
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        body.addView(input, withTop(8));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(body)
                .setNeutralButton(R.string.channel_scan, null)
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.channel_join_next, null)
                .create();
        dialog.setOnShowListener(shown -> {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
                dialog.dismiss();
                try {
                    startActivityForResult(new Intent(this, ChannelScanActivity.class)
                            .putExtra(ChannelScanActivity.EXTRA_CONTACT, scanRequest == SCAN_CONTACT), scanRequest);
                } catch (android.content.ActivityNotFoundException unavailable) {
                    notifyUser(getString(noCamera));
                }
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                String link = input.getText().toString();
                try {
                    checker.check(link);
                } catch (IllegalArgumentException invalid) {
                    input.setError(invalid.getMessage());
                    return;
                }
                dialog.dismiss();
                pendingLink = link.trim();
                pendingLinkAnnounced = false;
                handlePendingLink();
            });
        });
        dialog.show();
    }

    /** Shows what joining would add, with any settings warning, and adds it on the user's OK. */
    private void confirmChannelJoin(String link) {
        if (service == null) return;
        ChannelLink.Offer offer;
        ChannelLink.Plan plan;
        try {
            offer = ChannelLink.parse(link);
            plan = service.planChannelJoin(offer);
        } catch (IllegalArgumentException | IllegalStateException problem) {
            notifyUser(problem.getMessage());
            return;
        }
        Network network = MeshService.network(offer);
        String names = plan.add().stream().map(ChannelLink.Channel::name).collect(Collectors.joining(", "));
        StringBuilder message = new StringBuilder(getString(R.string.channel_join_confirm, names, network.label()));
        if (plan.warning() != null) message.append("\n\n").append(plan.warning());
        new AlertDialog.Builder(this)
                .setTitle(R.string.channel_join)
                .setMessage(message)
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.channel_join_add, (dialog, which) -> {
                    String problem = service == null ? getString(R.string.service_starting) : service.joinChannel(offer);
                    if (problem != null) notifyUser(problem);
                    refresh();
                })
                .show();
    }


    /** Asks for a name for a new channel (0.2.7); the key is made at random. */
    void showChannelCreate(Network network) {
        LinearLayout body = vertical();
        padding(body, 20, 4, 20, 0);
        TextView help = new TextView(this);
        help.setText(R.string.channel_create_help);
        help.setTextSize(14);
        body.addView(help);
        EditText input = new EditText(this);
        input.setHint(R.string.channel_create_hint);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        body.addView(input, withTop(8));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.channel_create)
                .setView(body)
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.channel_join_next, null)
                .create();
        dialog.setOnShowListener(shown -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            ChannelLink.Offer offer;
            try {
                if (service == null) throw new IllegalStateException(getString(R.string.service_starting));
                offer = service.newChannel(network, input.getText().toString());
            } catch (IllegalArgumentException | IllegalStateException problem) {
                input.setError(problem.getMessage());
                return;
            }
            dialog.dismiss();
            confirmChannelCreate(network, offer);
        }));
        dialog.show();
    }

    /** Shows what creating would do and writes the channel on the user's OK. */
    void confirmChannelCreate(Network network, ChannelLink.Offer offer) {
        ChannelLink.Channel channel = offer.channels().get(0);
        new AlertDialog.Builder(this)
                .setTitle(R.string.channel_create)
                .setMessage(getString(R.string.channel_create_confirm, channel.name(), network.label()))
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.channel_create_button, (dialog, which) -> {
                    String problem = service == null ? getString(R.string.service_starting) : service.joinChannel(offer);
                    if (problem != null) {
                        notifyUser(problem);
                    } else {
                        createdChannel = new CreatedChannel(network, channel, SystemClock.elapsedRealtime() + CREATED_SHARE_WAIT_MS);
                    }
                    refresh();
                })
                .show();
    }

    /** Once the radio reports the channel the user just created, offers to share it (0.2.7). */
    private void offerCreatedChannel() {
        CreatedChannel created = createdChannel;
        if (created == null || service == null || isFinishing()) return;
        if (SystemClock.elapsedRealtime() > created.deadline()) {
            createdChannel = null;
            return;
        }
        for (ChannelLink.Share share : service.channelShares(created.network())) {
            ChannelLink.Channel stored;
            try {
                stored = ChannelLink.parse(share.link()).channels().get(0);
            } catch (IllegalArgumentException unreadable) {
                continue;
            }
            if (!stored.same(created.channel().name(), created.channel().key())) continue;
            createdChannel = null;
            new AlertDialog.Builder(this)
                    .setTitle(R.string.channel_create)
                    .setMessage(getString(R.string.channel_created_share, share.label()))
                    .setNegativeButton(R.string.channel_created_later, null)
                    .setPositiveButton(R.string.channel_share, (dialog, which) -> showChannelCode(share))
                    .show();
            return;
        }
    }

    /** Lists the channels the user may remove, never the primary, and removes the one picked after a confirm (0.2.7). */
    private void showChannelLeave(Network network) {
        List<ChannelLink.Leavable> channels = service == null ? List.of() : service.leavableChannels(network);
        if (channels.isEmpty()) {
            notifyUser(getString(R.string.channel_leave_none));
            return;
        }
        String[] names = channels.stream().map(ChannelLink.Leavable::name).toArray(String[]::new);
        new AlertDialog.Builder(this)
                .setTitle(R.string.channel_leave_choose)
                .setItems(names, (dialog, which) -> confirmChannelLeave(network, channels.get(which)))
                .setNegativeButton(R.string.dialog_cancel, null)
                .show();
    }

    void confirmChannelLeave(Network network, ChannelLink.Leavable channel) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.channel_leave)
                .setMessage(getString(R.string.channel_leave_confirm, channel.name(), network.label()))
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.channel_leave_button, (dialog, which) -> {
                    String problem = service == null ? getString(R.string.service_starting) : service.leaveChannel(network, channel);
                    if (problem != null) notifyUser(problem);
                    refresh();
                })
                .show();
    }

    private void showRadioSetup() {
        if (setupDialog != null || service == null) return;
        MeshtasticSetup.Current setup = service.meshtasticSetup();
        if (setup == null) {
            notifyUser(getString(R.string.text_connect_meshtastic_first));
            return;
        }
        setupDialog = RadioSetupDialog.create(this, setup, request -> {
            String problem = service == null ? getString(R.string.text_connect_meshtastic_first)
                    : service.applyMeshtasticSetup(request);
            if (problem == null) refresh();
            return problem;
        });
        setupDialog.setOnDismissListener(closed -> setupDialog = null);
        setupDialog.show();
    }

    private void showMeshCoreSetup() {
        if (setupDialog != null || service == null) return;
        MeshCoreSetup.Current setup = service.meshCoreSetup();
        if (setup == null) {
            notifyUser(getString(R.string.text_connect_meshcore_first));
            return;
        }
        setupDialog = MeshCoreSetupDialog.create(this, setup, request -> {
            String problem = service == null ? getString(R.string.text_connect_meshcore_first)
                    : service.applyMeshCoreSetup(request);
            if (problem == null) refresh();
            return problem;
        });
        setupDialog.setOnDismissListener(closed -> setupDialog = null);
        setupDialog.show();
    }

    private void showFeedback() {
        if (feedbackDialog != null) return;
        feedbackDialog = FeedbackDialog.create(this, () -> new FeedbackEmail.Details(
                BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, Build.VERSION.RELEASE,
                Build.MANUFACTURER, Build.MODEL,
                service != null && service.isConnected(Network.MESHTASTIC),
                service != null && service.isConnected(Network.MESHCORE)));
        feedbackDialog.setOnDismissListener(closed -> feedbackDialog = null);
        feedbackDialog.show();
    }

    private void showChatRules() {
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.chat_rules_version, MeshService.CHAT_RULES_VERSION))
                .setMessage(R.string.chat_rules_text);
        if (service == null || service.chatRulesAccepted()) {
            dialog.setPositiveButton(R.string.dialog_ok, null);
        } else {
            dialog.setNegativeButton(R.string.dialog_cancel, null);
            dialog.setPositiveButton(R.string.chat_rules_accept, (window, choice) -> {
                if (service == null) {
                    notifyUser(getString(R.string.chat_safety_unavailable));
                    return;
                }
                service.acceptChatRules();
                if (screen == Screen.MESSAGES) refreshRoutes();
            });
        }
        dialog.show();
    }

    private void showMessageActions(Message message) {
        List<Integer> actions = new ArrayList<>();
        RadioProtocol.Node sender = senderNode(message);
        if (sender != null) actions.add(R.string.route_sender);
        actions.add(R.string.report_message);
        if (message.canBlockSender() || message.canBlockSenderName()) actions.add(R.string.report_sender);
        if (message.canBlockSender()) actions.add(R.string.block_sender);
        else if (message.canBlockSenderName()) actions.add(R.string.block_channel_sender_name);
        if (message.canMuteChannel()) actions.add(R.string.mute_channel);
        CharSequence[] labels = actions.stream().map(this::getString).toArray(CharSequence[]::new);
        new AlertDialog.Builder(this)
                .setTitle(R.string.message_actions)
                .setItems(labels, (dialog, position) -> {
                    int action = actions.get(position);
                    if (action == R.string.route_sender) showRoute(message.network(), sender);
                    else if (action == R.string.block_sender) confirmBlockSender(message);
                    else if (action == R.string.block_channel_sender_name) confirmBlockSenderName(message);
                    else if (action == R.string.mute_channel) confirmMuteChannel(message);
                    else chooseReportReason(message, action == R.string.report_sender);
                })
                .setNegativeButton(R.string.dialog_cancel, null)
                .show();
    }

    private void confirmBlockSender(Message message) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.block_sender)
                .setMessage(getString(R.string.block_sender_confirm, message.author(), message.network().label()))
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.block_sender, (dialog, choice) -> {
                    if (service == null || !service.blockSender(message)) {
                        notifyUser(getString(R.string.chat_safety_unavailable));
                    }
                })
                .show();
    }

    private void confirmBlockSenderName(Message message) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.block_channel_sender_name)
                .setMessage(getString(R.string.block_channel_sender_name_confirm,
                        message.author(), message.replyTo().label()))
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.block_sender, (dialog, choice) -> {
                    if (service == null || !service.blockSenderName(message)) {
                        notifyUser(getString(R.string.chat_safety_unavailable));
                    }
                })
                .show();
    }

    private void confirmMuteChannel(Message message) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.mute_channel)
                .setMessage(getString(R.string.mute_channel_confirm,
                        message.replyTo().label(), message.network().label()))
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.mute_channel, (dialog, choice) -> {
                    if (service == null || !service.muteChannel(message)) {
                        notifyUser(getString(R.string.chat_safety_unavailable));
                    }
                })
                .show();
    }

    private void showBlockedSenders() {
        if (service == null) {
            notifyUser(getString(R.string.chat_safety_unavailable));
            return;
        }
        List<BlockedSender> senders = service.blockedSenders();
        List<BlockedSenderName> names = service.blockedSenderNames();
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.blocked_senders)
                .setNegativeButton(R.string.dialog_ok, null);
        if (senders.isEmpty() && names.isEmpty()) {
            dialog.setMessage(R.string.blocked_senders_empty);
        } else {
            List<CharSequence> labels = new ArrayList<>();
            for (BlockedSender sender : senders) {
                labels.add(getString(R.string.chat_safety_entry_label, sender.label(), sender.network().label()));
            }
            for (BlockedSenderName name : names) {
                labels.add(getString(R.string.blocked_sender_name_entry, name.label(), name.channelLabel()));
            }
            dialog.setItems(labels.toArray(new CharSequence[0]), (window, position) -> {
                if (position < senders.size()) confirmUnblockSender(senders.get(position));
                else confirmUnblockSenderName(names.get(position - senders.size()));
            });
        }
        dialog.show();
    }

    private void confirmUnblockSender(BlockedSender sender) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.unblock_sender)
                .setMessage(getString(R.string.unblock_sender_confirm, sender.label(), sender.network().label()))
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.unblock_sender, (dialog, choice) -> {
                    if (service == null) notifyUser(getString(R.string.chat_safety_unavailable));
                    else service.unblockSender(sender);
                })
                .show();
    }

    private void confirmUnblockSenderName(BlockedSenderName sender) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.unblock_sender)
                .setMessage(getString(R.string.unblock_channel_sender_name_confirm,
                        sender.label(), sender.channelLabel()))
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.unblock_sender, (dialog, choice) -> {
                    if (service == null) notifyUser(getString(R.string.chat_safety_unavailable));
                    else service.unblockSenderName(sender);
                })
                .show();
    }

    private void showMutedChannels() {
        if (service == null) {
            notifyUser(getString(R.string.chat_safety_unavailable));
            return;
        }
        List<MutedChannel> channels = service.mutedChannels();
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.muted_channels)
                .setNegativeButton(R.string.dialog_ok, null);
        if (channels.isEmpty()) {
            dialog.setMessage(R.string.muted_channels_empty);
        } else {
            CharSequence[] labels = channels.stream()
                    .map(channel -> getString(R.string.chat_safety_entry_label,
                            channel.label(), channel.network().label()))
                    .toArray(CharSequence[]::new);
            dialog.setItems(labels, (window, position) -> confirmUnmuteChannel(channels.get(position)));
        }
        dialog.show();
    }

    private void confirmUnmuteChannel(MutedChannel channel) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.unmute_channel)
                .setMessage(getString(R.string.unmute_channel_confirm, channel.label(), channel.network().label()))
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.unmute_channel, (dialog, choice) -> {
                    if (service == null) notifyUser(getString(R.string.chat_safety_unavailable));
                    else service.unmuteChannel(channel);
                })
                .show();
    }

    private void chooseReportReason(Message message, boolean reportSender) {
        if (!AbuseReports.isConfigured()) {
            notifyUser(getString(R.string.report_service_unconfigured));
            return;
        }
        ReportReason[] reasons = ReportReason.values();
        CharSequence[] labels = new CharSequence[reasons.length];
        for (int index = 0; index < reasons.length; index++) labels[index] = getString(reasons[index].label);
        new AlertDialog.Builder(this)
                .setTitle(R.string.report_reason_title)
                .setItems(labels, (dialog, position) ->
                        showReportReview(new ReportReview(message, reportSender, reasons[position])))
                .setNegativeButton(R.string.dialog_cancel, null)
                .show();
    }

    private void showReportReview(ReportReview review) {
        activeReport = review;
        Message message = review.message;
        String senderId = message.canBlockSender() ? message.senderId() : null;
        String senderName = senderId == null && message.canBlockSenderName() ? message.author() : null;
        String identity = senderId != null ? senderId : senderName;
        boolean hasIdentity = identity != null;
        LinearLayout details = vertical();
        padding(details, 24, 8, 24, 4);
        details.addView(label(getString(R.string.report_review_summary), 16, ink, false));
        int type = review.reportSender ? R.string.report_sender : R.string.report_message;
        details.addView(label(getString(R.string.report_review_type, getString(type),
                getString(review.reason.label), message.network().label()), 14, ink, true), withTop(8));
        CheckBox includeExtra = new CheckBox(this);
        if (review.reportSender) {
            int required = senderId != null ? R.string.report_sender_id : R.string.report_sender_name;
            details.addView(label(getString(required, identity), 14, ink, false), withTop(8));
            includeExtra.setText(getString(R.string.report_extra_message, message.body()));
        } else {
            details.addView(label(getString(R.string.report_selected_message, message.body()),
                    14, ink, false), withTop(8));
            int optional = senderId != null ? R.string.report_extra_sender_id : R.string.report_extra_sender_name;
            if (hasIdentity) includeExtra.setText(getString(optional, identity));
        }
        if (review.reportSender || hasIdentity) details.addView(includeExtra, withTop(8));
        includeExtra.setChecked(review.includeExtra);
        includeExtra.setOnCheckedChangeListener((view, checked) -> review.includeExtra = checked);
        TextView status = label("", 14, ink, true);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        details.addView(status, withTop(8));
        ScrollView scroller = new ScrollView(this);
        scroller.addView(details);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.report_review_title)
                .setView(scroller)
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.report_submit, null)
                .create();
        reportDialog = dialog;
        review.update = () -> updateReportReview(review, dialog, includeExtra, status);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnDismissListener(window -> {
            review.update = null;
            if (activeReport == review) activeReport = null;
            if (reportDialog == dialog) reportDialog = null;
        });
        dialog.setOnShowListener(window -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    .setOnClickListener(view -> submitReport(review, senderId, senderName));
            review.update.run();
        });
        dialog.show();
    }

    private void updateReportReview(ReportReview review, AlertDialog dialog, CheckBox includeExtra, TextView status) {
        AbuseReports.Result result = review.result;
        if (result != null && result.status() == AbuseReports.Status.SENT
                && result.receipt() != null && !result.receipt().isEmpty()) {
            dialog.dismiss();
            new AlertDialog.Builder(this)
                    .setTitle(R.string.report_sent_title)
                    .setMessage(getString(R.string.report_sent_receipt, result.receipt()))
                    .setPositiveButton(R.string.dialog_ok, null)
                    .show();
            return;
        }
        dialog.setCancelable(!review.submitting);
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(!review.submitting);
        Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        positive.setEnabled(!review.submitting && (result == null || result.status() != AbuseReports.Status.REJECTED));
        positive.setText(result == null ? R.string.report_submit : R.string.report_retry);
        includeExtra.setEnabled(!review.submitting && result == null);
        int feedback = 0;
        if (review.submitting) feedback = R.string.report_sending;
        else if (result != null) {
            feedback = switch (result.status()) {
                case UNAVAILABLE -> R.string.report_service_unavailable;
                case OFFLINE -> R.string.report_offline;
                case REJECTED -> R.string.report_rejected;
                case FAILED, SENT -> R.string.report_delivery_unconfirmed;
            };
        }
        status.setVisibility(feedback == 0 ? View.GONE : View.VISIBLE);
        if (feedback != 0) status.setText(feedback);
    }

    private void submitReport(ReportReview review, String senderId, String senderName) {
        if (review.submitting) return;
        boolean sendIdentity = review.reportSender || review.includeExtra;
        String selectedMessage = !review.reportSender || review.includeExtra ? review.message.body() : null;
        String kind = review.reportSender ? "sender" : "message";
        String network = review.message.network().name().toLowerCase(Locale.ROOT);
        review.submitting = true;
        review.result = null;
        review.update.run();
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            AbuseReports.Result result;
            try {
                result = AbuseReports.submit(review.id, kind, review.reason.code(), network,
                        selectedMessage, sendIdentity ? senderId : null, sendIdentity ? senderName : null);
            } catch (RuntimeException error) {
                result = new AbuseReports.Result(AbuseReports.Status.FAILED, null);
            }
            AbuseReports.Result outcome = result;
            main.post(() -> {
                review.submitting = false;
                review.result = outcome;
                if (review.update != null) review.update.run();
            });
        }, "MeshParty abuse report").start();
    }

    private void chooseDiagnosticFile() {
        Intent save = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TITLE, "MeshParty-diagnostics.txt");
        try {
            startActivityForResult(save, EXPORT_DIAGNOSTICS);
        } catch (android.content.ActivityNotFoundException unavailable) {
            notifyUser(getString(R.string.diagnostics_picker_unavailable));
        }
    }

    private void writeDiagnosticReport(Uri destination) {
        if (!ContentResolver.SCHEME_CONTENT.equals(destination.getScheme())) {
            notifyUser(getString(R.string.diagnostics_save_failed));
            return;
        }
        Context app = getApplicationContext();
        byte[] report = MeshDiagnostics.exportReport(app).getBytes(StandardCharsets.UTF_8);
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            int message;
            try (OutputStream output = app.getContentResolver().openOutputStream(destination, "wt")) {
                if (output == null) throw new IOException("No output stream");
                output.write(report);
                message = R.string.diagnostics_saved;
            } catch (IOException | RuntimeException error) {
                message = R.string.diagnostics_save_failed;
            }
            int result = message;
            main.post(() -> Toast.makeText(app, result, Toast.LENGTH_LONG).show());
        }, "MeshParty diagnostics export").start();
    }

    private void showPrivacyPolicy() {
        StringBuilder html = new StringBuilder();
        try (InputStreamReader reader = new InputStreamReader(
                getAssets().open("privacy-policy.html"), StandardCharsets.UTF_8)) {
            char[] buffer = new char[2048];
            int count;
            while ((count = reader.read(buffer)) != -1) html.append(buffer, 0, count);
        } catch (IOException error) {
            notifyUser(getString(R.string.privacy_policy_unavailable));
            return;
        }

        WebView policy = new WebView(this);
        policy.getSettings().setBlockNetworkLoads(true);
        policy.getSettings().setAllowFileAccess(false);
        policy.getSettings().setAllowContentAccess(false);
        policy.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri destination = request.getUrl();
                if (request.isForMainFrame() && request.hasGesture()
                        && ("https".equals(destination.getScheme()) || "mailto".equals(destination.getScheme()))) {
                    openWebsite(destination.toString());
                }
                return true;
            }
        });
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.privacy_policy)
                .setView(policy)
                .setPositiveButton(R.string.dialog_ok, null)
                .create();
        dialog.setOnDismissListener(closed -> policy.destroy());
        policy.loadDataWithBaseURL(null, html.toString(), "text/html", "UTF-8", null);
        dialog.show();
    }

    private LinearLayout settingsGroup(LinearLayout parent, String heading) {
        parent.addView(label(heading, 13, muted, true), withTop(parent.getChildCount() == 0 ? 0 : 12));
        LinearLayout group = vertical();
        padding(group, 10, 6, 10, 6);
        group.setBackground(box(surface, border, 11));
        parent.addView(group, withTop(5));
        return group;
    }

    private void addChoice(LinearLayout group, String title, String key, String fallback,
                           List<String> options, List<String> labels, Runnable changed) {
        String selected = preferences.getString(key, fallback);
        int index = Math.max(0, options.indexOf(selected));
        Button row = button(title + " · " + labels.get(index), surface, ink);
        row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        row.setOnClickListener(view -> new AlertDialog.Builder(this).setTitle(title)
                .setSingleChoiceItems(labels.toArray(new String[0]), options.indexOf(selected), (dialog, which) -> {
                    preferences.edit().putString(key, options.get(which)).apply();
                    dialog.dismiss();
                    changed.run();
                }).setNegativeButton(R.string.dialog_cancel, null).show());
        group.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }

    private void addLanguageChoice(LinearLayout group) {
        AppLanguage current = AppLanguage.current(this);
        Button row = button(getString(R.string.settings_language) + " · " + current.label(this), surface, ink);
        row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        row.setOnClickListener(view -> {
            AppLanguage[] languages = AppLanguage.values();
            String[] labels = new String[languages.length];
            for (int i = 0; i < languages.length; i++) labels[i] = languages[i].label(this);
            new AlertDialog.Builder(this).setTitle(R.string.settings_language_choose)
                    .setSingleChoiceItems(labels, current.ordinal(), (dialog, which) -> {
                        dialog.dismiss();
                        if (languages[which] == current) return;
                        AppLanguage.choose(this, languages[which]);
                        // Android 12 gives the radio service no configuration change (I-387).
                        if (service != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                            service.languageChanged();
                        }
                    }).setNegativeButton(R.string.dialog_cancel, null).show();
        });
        group.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }

    /** Without the Android permission the alert switches read off and wait for Allow (I-131). */
    private void addAlertSwitch(LinearLayout group, String title, String key, boolean allowed) {
        addSwitch(group, title, key, true);
        Switch toggle = (Switch) group.getChildAt(group.getChildCount() - 1);
        if (!allowed) {
            toggle.setOnCheckedChangeListener(null);
            toggle.setChecked(false);
            toggle.setEnabled(false);
        }
    }

    private void addSwitch(LinearLayout group, String title, String key, boolean fallback) {
        Switch toggle = new Switch(this);
        toggle.setText(title);
        toggle.setTextSize(14);
        toggle.setTextColor(ink);
        toggle.setMinHeight(dp(46));
        toggle.setChecked(preferences.getBoolean(key, fallback));
        toggle.setOnCheckedChangeListener((view, checked) -> preferences.edit().putBoolean(key, checked).apply());
        group.addView(toggle, new LinearLayout.LayoutParams(-1, -2));
    }

    private void refresh() {
        for (Network network : statuses.keySet()) statuses.get(network).setText(radioState(network).status());
        // A picker, a combined feed or a thread covered by a dialog is not a view of the thread.
        if (service != null && screen == Screen.MESSAGES && threadKey != null && resumed && hasWindowFocus()) {
            service.viewed(threadKey);
        }
        Map<String, UnreadCounts.Entry> unread = service == null ? Map.of() : service.unreadCounts();
        updateMessagesTab(unread.values().stream().mapToInt(UnreadCounts.Entry::count).sum());
        if (screen == Screen.MESSAGES) {
            renderFeed(unread);
            if (!browsing) refreshRoutes();
        } else if (screen == Screen.RADIOS) {
            renderRadioCards();
        }
        refreshRoute();
        handlePendingLink();
        offerCreatedChannel();
    }

    private RadioState radioState(Network network) {
        if (service != null) return service.state(network);
        return new RadioState(null, null, getString(R.string.text_status_offline), false, false, List.of(), List.of(), null);
    }

    private String destinationLabel(Destination destination) {
        return destination.channel() ? "# " + destination.label() : getString(R.string.destination_dm, destination.label());
    }

    private Button button(String text, int fill, int foreground) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextSize(13);
        button.setAllCaps(false);
        button.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{muted, foreground}));
        button.setMinHeight(dp(44));
        button.setMinimumHeight(dp(44));
        button.setMinimumWidth(0);
        button.setMinWidth(0);
        button.setStateListAnimator(null);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(border), box(fill, 0, 9), null));
        padding(button, 6, 3, 6, 3);
        return button;
    }

    private TextView label(String text, int size, int foreground, boolean bold) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(foreground);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private LinearLayout vertical() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout horizontal() {
        return new LinearLayout(this);
    }

    private void addEqual(LinearLayout parent, View child, int start) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        params.setMarginStart(dp(start));
        parent.addView(child, params);
    }

    private LinearLayout.LayoutParams withTop(int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(margin);
        return params;
    }

    private void padding(View view, int left, int top, int right, int bottom) {
        view.setPadding(dp(left), dp(top), dp(right), dp(bottom));
    }

    private GradientDrawable box(int background, int stroke, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(background);
        shape.setCornerRadius(dp(radius));
        if (stroke != 0) shape.setStroke(dp(1), stroke);
        return shape;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static int color(String value) { return Color.parseColor(value); }

    private int networkFill(Network network) {
        return color(network == Network.MESHTASTIC ? (dark ? "#214d3e" : "#d6efe2")
                : (dark ? "#4a371d" : "#fae9cc"));
    }

    private int networkInk(Network network) {
        return color(network == Network.MESHTASTIC ? (dark ? "#b4f1d0" : "#095743")
                : (dark ? "#ffdc9f" : "#684211"));
    }

    private void openWebsite(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (android.content.ActivityNotFoundException unavailable) {
            notifyUser(getString(R.string.no_browser));
        }
    }

    private void notifyUser(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
}
