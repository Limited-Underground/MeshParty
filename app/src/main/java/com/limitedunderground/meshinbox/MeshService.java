package com.limitedunderground.meshinbox;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import com.limitedunderground.meshinbox.MeshDiagnostics.Event;
import com.limitedunderground.meshinbox.MeshDiagnostics.Radio;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

public final class MeshService extends Service {
    public static final int CHAT_RULES_VERSION = 1;

    public enum Network {
        MESHTASTIC("Meshtastic", "alert_meshtastic", "meshtastic_messages", 20),
        MESHCORE("MeshCore", "alert_meshcore", "meshcore_messages", 21);

        private final String label;
        private final String alertPreference;
        private final String notificationChannel;
        private final int notificationId;

        Network(String label, String alertPreference, String notificationChannel,
                int notificationId) {
            this.label = label;
            this.alertPreference = alertPreference;
            this.notificationChannel = notificationChannel;
            this.notificationId = notificationId;
        }

        public String label() {
            return label;
        }
    }

    public record RadioState(String name, String address, String status, boolean active,
                             boolean ready, List<RadioProtocol.Destination> destinations,
                             List<RadioProtocol.Node> nodes, RadioProtocol.Health health) {}

    public record Message(long id, Network network, RadioProtocol.Destination replyTo,
                          String author, String body, long timestampMillis, boolean outgoing,
                          String radioAddress, String senderId, int delivery) {
        /** Delivery is not known: an incoming message, or one saved before 0.2.3. */
        public static final int UNKNOWN = -1;

        Message withDelivery(int state) {
            return new Message(id, network, replyTo, author, body, timestampMillis, outgoing, radioAddress,
                    senderId, state);
        }

        /** A message that was not confirmed can be sent again. */
        public boolean canResend() {
            return outgoing && delivery == RadioProtocol.FAILED && replyTo != null;
        }

        /** The other network's copy of a message sent to both at once (0.3.0). */
        public boolean sentTogetherWith(Message earlier) {
            return outgoing && earlier.outgoing && network != earlier.network && id == earlier.id + 1
                    && timestampMillis == earlier.timestampMillis && body.equals(earlier.body);
        }

        public boolean canBlockSender() {
            return !outgoing && senderId != null;
        }

        public boolean canBlockSenderName() {
            return ChatModeration.canBlockSenderName(this);
        }

        public boolean canMuteChannel() {
            return !outgoing && network == Network.MESHCORE && replyTo != null && replyTo.channel()
                    && ChatModeration.validChannel(radioAddress, replyTo.id());
        }
    }

    public record BlockedSender(Network network, String id, String label) {}

    public record BlockedSenderName(String radioAddress, String channelId, String channelLabel,
                                    String label) {}

    public record MutedChannel(Network network, String radioAddress, String id, String label) {}

    public final class LocalBinder extends Binder {
        public MeshService service() {
            return MeshService.this;
        }
    }

    private static final String ACTION_START_RADIOS =
            "com.limitedunderground.meshinbox.START_RADIOS";
    private static final String ACTION_DISCONNECT_RADIOS =
            "com.limitedunderground.meshinbox.DISCONNECT_RADIOS";
    private static final String CONNECTION_CHANNEL = "connected_radios";
    private static final int CONNECTION_NOTIFICATION_ID = 19;
    private static final int HISTORY_LIMIT = 300;
    // Includes Android's first protected GATT operation and the full radio configuration sync.
    private static final long SYNC_TIMEOUT_MS = 90_000;
    private static final int[] RECONNECT_SECONDS = {1, 2, 4, 8, 16};
    // After the quick tries Android waits for the radio itself (I-450). This is only the pause before
    // waiting again when that ends with an error.
    private static final int WAIT_AGAIN_SECONDS = 60;
    // A radio that answers but cannot start a session, or whose pairing was removed, is given up after
    // this many tries, so Android does not ask to pair again and again. A lost link does not count:
    // at the edge of its range a radio may drop out many times.
    private static final int SESSION_FAILURE_LIMIT = 5;
    private static final long SETUP_CONFIRM_TIMEOUT_MS = 120_000;
    private static final long SETUP_READBACK_DELAY_MS = 4_000;
    // Longer than Meshtastic's retries and MeshCore's own acknowledgement wait.
    private static final long DELIVERY_TIMEOUT_MS = 180_000;
    // Meshtastic firmware takes one traceroute in 30 seconds, counted from when it got the last one,
    // and stable versions drop another without an error. Bluetooth may deliver a request late, so the
    // wait starts again when a check ends: by then the radio had the request.
    static final long ROUTE_CHECK_INTERVAL_MS = 35_000;
    static final long ROUTE_CHECK_PAUSE_MS = 31_000;
    static final long ROUTE_CHECK_TIMEOUT_MS = 60_000;

    private final LocalBinder binder = new LocalBinder();
    private final Handler main = new Handler(Looper.getMainLooper());
    /** Keys for channels the user creates (0.2.7). */
    private final SecureRandom random = new SecureRandom();
    private final EnumMap<Network, Session> sessions = new EnumMap<>(Network.class);
    private final ArrayList<Message> history = new ArrayList<>();
    private final Set<Runnable> listeners = new LinkedHashSet<>();
    private final SharedPreferences.OnSharedPreferenceChangeListener preferenceListener =
            (prefs, key) -> {
                if ("reconnect".equals(key) && !prefs.getBoolean("reconnect", true)) {
                    for (Session session : sessions.values()) {
                        if (session.waitsToReconnect()) session.deactivate(() -> Text.t("text_status_offline", "Offline"));
                    }
                    publishRadioState();
                }
            };
    /** Android does not always report the end of a connection when Bluetooth is switched off (I-560). */
    private final BroadcastReceiver bluetoothReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) return;
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                for (Session session : sessions.values()) session.bluetoothOff();
            } else if (state == BluetoothAdapter.STATE_ON) {
                for (Session session : sessions.values()) session.bluetoothOn();
            } else {
                return;
            }
            publishRadioState();
        }
    };

    /** What a radio card shows while no radio is connected. */
    private record Card(String name, String address, Supplier<String> notice) {}

    /** The cards of a service that ended while the screen was being rebuilt, for the next one (I-561). */
    private static Map<Network, Card> keptCards = Map.of();

    private SharedPreferences settings;
    private SharedPreferences storage;
    private ChatModeration moderation;
    private UnreadCounts unread;
    private Message lastMeshCoreAlert;
    private NotificationManager notifications;
    private long nextMessageId = 1;
    private boolean foreground;
    private boolean startPending;
    private boolean keepCards;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        settings = getSharedPreferences("settings", MODE_PRIVATE);
        storage = getSharedPreferences("messages", MODE_PRIVATE);
        moderation = new ChatModeration(settings);
        notifications = getSystemService(NotificationManager.class);
        for (Network network : Network.values()) {
            Session session = new Session(network);
            Card card = keptCards.get(network);
            if (card != null) {
                session.name = card.name();
                session.address = card.address();
                session.notice = card.notice();
            }
            sessions.put(network, session);
        }
        loadHistory();
        // An upgrade has no saved counts. Existing history starts read.
        unread = UnreadCounts.read(storage.getString("unread", "[]"));
        createNotificationChannels();
        settings.registerOnSharedPreferenceChangeListener(preferenceListener);
        registerReceiver(bluetoothReceiver, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
    }

    /**
     * The screen is being rebuilt, for example for another language or theme. Without a radio in use
     * Android ends this service meanwhile, so what the radio cards show is handed to the next one.
     */
    void screenRebuilding() {
        keepCards = true;
    }

    /** A screen is attached: from here on, closing the app clears the cards again. */
    void screenAttached() {
        keepCards = false;
        keptCards = Map.of();
    }

    /**
     * Android 13 and newer apply a language choice as a configuration change. Android 12 does
     * not reach the service, so the settings screen calls {@link #languageChanged()} itself.
     */
    @Override
    public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        languageChanged();
    }

    /**
     * Renames the notification categories and redraws the connection notification in the app's
     * current language (I-387). Creating a category again with the same ID only renames it, and
     * keeps the settings the user gave it.
     */
    public void languageChanged() {
        createNotificationChannels();
        publishRadioState();
    }

    /**
     * A string in the app's language. On Android 12 this service's own context stays in the
     * language it started with, so a later choice is read through AppLanguage (I-387).
     */
    private String text(int id) {
        return AppLanguage.resources(getApplication()).getString(id);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_DISCONNECT_RADIOS.equals(action)) {
            for (Session session : sessions.values()) session.disconnectByUser();
            publishRadioState();
        } else if (ACTION_START_RADIOS.equals(action)) {
            startPending = false;
            // Even a connection cancelled while onStartCommand was queued must satisfy Android's
            // foreground start requirement before releasing the started service.
            try {
                startForeground(CONNECTION_NOTIFICATION_ID, connectionNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
                foreground = true;
            } catch (IllegalStateException | SecurityException error) {
                for (Session session : sessions.values()) {
                    if (session.active) {
                        MeshDiagnostics.record(Event.GATT_SETUP_FAILED, session.radio);
                        session.deactivate(() -> Text.t("text_status_service_unavailable", "Bluetooth service unavailable"));
                        session.notice = () -> Text.t("text_notice_check_permission", "Open MeshParty and check Nearby devices permission.");
                    }
                }
                publishRadioState();
                return START_NOT_STICKY;
            }
            for (Session session : sessions.values()) {
                if (session.active && session.transport == null && session.pendingRetry == null
                        && !session.waitingForBluetooth) {
                    session.beginConnection();
                }
            }
            publishRadioState();
        } else {
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        settings.unregisterOnSharedPreferenceChangeListener(preferenceListener);
        unregisterReceiver(bluetoothReceiver);
        if (keepCards) {
            EnumMap<Network, Card> cards = new EnumMap<>(Network.class);
            for (Session session : sessions.values()) {
                cards.put(session.network, new Card(session.name, session.address, session.notice));
            }
            keptCards = cards;
        }
        for (Session session : sessions.values()) session.deactivate(() -> Text.t("text_status_offline", "Offline"));
        listeners.clear();
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    public List<Message> messages() {
        List<Message> visible = new ArrayList<>();
        for (Message message : history) {
            if (!moderation.hides(message)) visible.add(message);
        }
        return List.copyOf(visible);
    }

    Map<String, UnreadCounts.Entry> unreadCounts() {
        return unread.visible(moderation);
    }

    void viewed(String key) {
        if (unread.viewed(key)) saveHistory();
    }

    public boolean chatRulesAccepted() {
        return moderation.rulesAccepted();
    }

    public void acceptChatRules() {
        moderation.acceptRules();
        publish();
    }

    public List<BlockedSender> blockedSenders() {
        return moderation.blockedSenders();
    }

    public List<BlockedSenderName> blockedSenderNames() {
        return moderation.blockedSenderNames();
    }

    public List<MutedChannel> mutedChannels() {
        return moderation.mutedChannels();
    }

    public boolean blockSender(Message message) {
        if (!moderation.block(message)) return false;
        notifications.cancel(message.network().notificationId);
        publish();
        return true;
    }

    public void unblockSender(BlockedSender sender) {
        if (moderation.unblock(sender)) publish();
    }

    public boolean blockSenderName(Message message) {
        if (!moderation.blockSenderName(message)) return false;
        if (lastMeshCoreAlert != null && moderation.hides(lastMeshCoreAlert)) {
            notifications.cancel(Network.MESHCORE.notificationId);
            lastMeshCoreAlert = null;
        }
        publish();
        return true;
    }

    public void unblockSenderName(BlockedSenderName sender) {
        if (moderation.unblockSenderName(sender)) publish();
    }

    public boolean muteChannel(Message message) {
        if (!moderation.mute(message)) return false;
        notifications.cancel(message.network().notificationId);
        publish();
        return true;
    }

    public void unmuteChannel(MutedChannel channel) {
        if (moderation.unmute(channel)) publish();
    }

    boolean isConnected(Network network) {
        return sessions.get(network).ready;
    }

    public RadioState state(Network network) {
        Session session = sessions.get(network);
        List<RadioProtocol.Destination> visible = new ArrayList<>();
        for (RadioProtocol.Destination target : session.destinations) {
            if (!moderation.blocksDestination(network, target)) visible.add(target);
        }
        return new RadioState(session.name, session.address, session.status.get(), session.active,
                session.ready, List.copyOf(visible), session.nodes, session.ready ? session.health : null);
    }

    public String notice(Network network) {
        return sessions.get(network).notice.get();
    }

    public void addListener(Runnable listener) {
        listeners.add(listener);
    }

    public void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    @SuppressLint("MissingPermission")
    public void connect(Network network, BluetoothDevice device) {
        Session session = sessions.get(network);
        MeshDiagnostics.record(Event.USER_CONNECT, session.radio);
        if (!hasConnectPermission()) {
            MeshDiagnostics.record(Event.GATT_SETUP_FAILED, session.radio);
            session.notice = () -> Text.t("text_notice_allow_nearby", "Allow Nearby devices to connect to this radio.");
            publish();
            return;
        }

        String address = device.getAddress();
        for (Session other : sessions.values()) {
            if (other != session && other.active && address.equals(other.address)) {
                Network assigned = other.network;
                session.notice = () -> Text.t("text_notice_already_assigned", "This radio is already assigned to %1$s.", assigned.label());
                publish();
                return;
            }
        }
        if (session.active && address.equals(session.address)) return;

        String deviceName;
        try {
            deviceName = device.getName();
        } catch (SecurityException error) {
            MeshDiagnostics.record(Event.GATT_SETUP_FAILED, session.radio);
            session.notice = () -> Text.t("text_notice_permission_removed", "Nearby devices permission was removed.");
            publish();
            return;
        }

        session.deactivate(() -> Text.t("text_status_offline", "Offline"));
        session.device = device;
        session.address = address;
        session.name = isBlank(deviceName) ? network.label() : deviceName;
        session.status = () -> Text.t("text_status_connecting", "Connecting…");
        session.notice = () -> "";
        session.active = true;
        if (foreground) {
            session.beginConnection();
        } else if (!startPending) {
            try {
                Intent start = new Intent(this, MeshService.class).setAction(ACTION_START_RADIOS);
                startForegroundService(start);
                startPending = true;
            } catch (IllegalStateException | SecurityException error) {
                MeshDiagnostics.record(Event.GATT_SETUP_FAILED, session.radio);
                session.deactivate(() -> Text.t("text_status_service_unavailable", "Bluetooth service unavailable"));
                session.notice = () -> Text.t("text_notice_keep_open", "Keep MeshParty open while starting a radio connection.");
            }
        }
        publishRadioState();
    }

    public void disconnect(Network network) {
        Session session = sessions.get(network);
        session.disconnectByUser();
        session.notice = () -> "";
        publishRadioState();
    }

    /** Sends a message on one network. Returns a problem, or null once the radio has it. */
    public String send(Network network, RadioProtocol.Destination destination, String body) {
        String problem = sendProblem(network, destination, body);
        if (problem == null) problem = queue(network, destination, body, System.currentTimeMillis());
        return problem == null ? null : sessions.get(network).rejectSend(problem);
    }

    /** The problem is null once both radios have the message; onlyOn is the network that took it when the other did not. */
    public record BothResult(Network onlyOn, String problem) {}

    /**
     * Sends one message on both networks, once each (0.3.0). Both are checked first, so a message
     * one of them cannot take is sent on neither.
     */
    public BothResult sendBoth(Map<Network, RadioProtocol.Destination> destinations, String body) {
        for (Network network : Network.values()) {
            String problem = sendProblem(network, destinations.get(network), body);
            if (problem != null) return nothingSent(network, problem);
        }
        // The same time marks the two copies as one message in the feed.
        long now = System.currentTimeMillis();
        Network sent = null;
        for (Network network : Network.values()) {
            String problem = queue(network, destinations.get(network), body, now);
            if (problem != null) {
                if (sent == null) return nothingSent(network, problem);
                sessions.get(network).rejectSend(problem);
                return new BothResult(sent, Text.t("text_both_partly", "Sent on %1$s only. %2$s: %3$s",
                        sent.label(), network.label(), problem));
            }
            sent = network;
        }
        return new BothResult(null, null);
    }

    private BothResult nothingSent(Network network, String problem) {
        sessions.get(network).rejectSend(problem);
        return new BothResult(null, Text.t("text_both_none", "Nothing was sent. %1$s: %2$s", network.label(), problem));
    }

    /** Why this message cannot be sent now, or null. Sends nothing. */
    private String sendProblem(Network network, RadioProtocol.Destination destination, String body) {
        Session session = sessions.get(network);
        if (!chatRulesAccepted()) return text(R.string.chat_rules_required_to_send);
        if (!session.ready) return Text.t("text_connect_radio_first", "Connect the %1$s radio first.", network.label());
        if (isBlank(body)) return Text.t("text_enter_message", "Enter a message.");
        if (destination == null) return Text.t("text_choose_destination_on", "Choose a destination on %1$s.", network.label());
        if (!session.destinations.contains(destination)) {
            return Text.t("text_choose_current_destination_on", "Choose a current destination on %1$s.", network.label());
        }
        if (moderation.blocksDestination(network, destination)) return text(R.string.chat_blocked_destination);
        try {
            session.protocol.checkSend(destination, body);
        } catch (IllegalArgumentException | IllegalStateException error) {
            return queueProblem(error);
        }
        return null;
    }

    private static String queueProblem(RuntimeException error) {
        return error.getMessage() == null ? Text.t("text_could_not_queue", "The radio could not queue this message.") : error.getMessage();
    }

    /** Hands a checked message to the radio and adds it to the history. Returns a problem, or null. */
    private String queue(Network network, RadioProtocol.Destination destination, String body, long now) {
        Session session = sessions.get(network);
        if (!session.ready) return Text.t("text_connect_radio_first", "Connect the %1$s radio first.", network.label());
        long generation = session.generation;
        String address = session.address;
        long sendId;
        try {
            sendId = session.protocol.send(destination, body);
        } catch (IllegalArgumentException | IllegalStateException error) {
            return queueProblem(error);
        }
        if (generation != session.generation) return Text.t("text_disconnected_during_send", "The radio disconnected during send.");
        MeshDiagnostics.record(Event.SEND_QUEUED, session.radio);
        Message sent = appendMessage(network, destination, null, "You", body, now, true, address,
                RadioProtocol.SENDING);
        if (sent != null) {
            long messageId = sent.id();
            session.deliveries.put(sendId, messageId);
            main.postDelayed(() -> deliveryTimedOut(session, sendId, messageId), DELIVERY_TIMEOUT_MS);
        }
        return null;
    }

    /** Sends a message that was not delivered again; the new copy replaces it (0.2.3). */
    public String resend(long messageId) {
        Message failed = findMessage(messageId);
        if (failed == null || !failed.canResend()) {
            return Text.t("text_could_not_queue", "The radio could not queue this message.");
        }
        String error = send(failed.network(), failed.replyTo(), failed.body());
        if (error == null) {
            history.removeIf(message -> message.id() == messageId);
            saveHistory();
            publish();
        }
        return error;
    }

    private Message findMessage(long messageId) {
        for (Message message : history) {
            if (message.id() == messageId) return message;
        }
        return null;
    }

    /** Moves a sent message forward: SENDING, then SENT, then DELIVERED or FAILED. */
    private void updateDelivery(long messageId, int state) {
        for (int index = 0; index < history.size(); index++) {
            Message message = history.get(index);
            if (message.id() != messageId) continue;
            int current = message.delivery();
            boolean open = current == RadioProtocol.SENDING || current == RadioProtocol.SENT;
            if (!open || state == current || state == RadioProtocol.SENDING) return;
            history.set(index, message.withDelivery(state));
            saveHistory();
            publish();
            return;
        }
    }

    private static boolean isChannel(Message message) {
        return message.replyTo() != null && message.replyTo().channel();
    }

    private static boolean deliveryFinal(Message message, int state) {
        return state == RadioProtocol.DELIVERED || state == RadioProtocol.FAILED
                || (isChannel(message) && state == RadioProtocol.SENT);
    }

    /** Nothing more will arrive: a channel message the radio took counts as sent, the rest failed. */
    private void settleDelivery(long messageId) {
        Message message = findMessage(messageId);
        if (message == null) return;
        if (!(isChannel(message) && message.delivery() == RadioProtocol.SENT)) {
            updateDelivery(messageId, RadioProtocol.FAILED);
        }
    }

    private void deliveryTimedOut(Session session, long sendId, long messageId) {
        if (expireDelivery(session.deliveries, sendId, messageId)) settleDelivery(messageId);
    }

    /**
     * Ends the wait for one send when its time limit runs out. A radio's send IDs start again
     * after a reconnect (MeshCore counts from 1), so the timer names the message it was started
     * for and leaves a later message that got the same send ID alone. Returns true if that
     * message was still waiting.
     */
    static boolean expireDelivery(Map<Long, Long> deliveries, long sendId, long messageId) {
        return deliveries.remove(sendId, messageId);
    }

    /** The Meshtastic radio's setup values, or null when it is not connected and synced. */
    public MeshtasticSetup.Current meshtasticSetup() {
        Session session = sessions.get(Network.MESHTASTIC);
        if (!session.ready || !(session.protocol instanceof MeshtasticProtocol meshtastic)) return null;
        return meshtastic.setupState();
    }

    /** True while MeshParty waits for the radio to confirm a setup change. */
    public boolean setupInProgress(Network network) {
        Session session = sessions.get(network);
        return session.expectedSetup != null || session.expectedMeshCore != null;
    }

    /** The MeshCore radio's preset values and name, or null when it is not connected and synced. */
    public MeshCoreSetup.Current meshCoreSetup() {
        Session session = sessions.get(Network.MESHCORE);
        if (!session.ready || !(session.protocol instanceof MeshCoreProtocol meshcore)) return null;
        return meshcore.setupState();
    }

    /** Sends the preset, name and optional advert to the MeshCore radio. Returns a problem, or null once started. */
    public String applyMeshCoreSetup(MeshCoreSetup.Request request) {
        Session session = sessions.get(Network.MESHCORE);
        if (!session.ready || !(session.protocol instanceof MeshCoreProtocol meshcore)) {
            return Text.t("text_connect_meshcore_first", "Connect the MeshCore radio first.");
        }
        if (session.expectedMeshCore != null) return Text.t("text_setup_running", "Radio setup is already running.");
        try {
            meshcore.applySetup(request);
        } catch (IllegalArgumentException | IllegalStateException error) {
            return error.getMessage() == null ? Text.t("text_setup_not_taken", "The radio could not take these settings.") : error.getMessage();
        }
        session.expectedMeshCore = request;
        session.notice = () -> Text.t("text_setup_sending", "Sending settings to the radio…");
        session.pendingSetupTimeout = () -> {
            session.pendingSetupTimeout = null;
            session.finishSetup(() -> Text.t("text_setup_not_confirmed", "MeshParty could not confirm the new settings. Open Set up radio to check them."));
        };
        main.postDelayed(session.pendingSetupTimeout, SETUP_CONFIRM_TIMEOUT_MS);
        publish();
        return null;
    }

    /** Sends region, preset and names to the Meshtastic radio. Returns a problem, or null once started. */
    public String applyMeshtasticSetup(MeshtasticSetup.Request request) {
        Session session = sessions.get(Network.MESHTASTIC);
        if (!session.ready || !(session.protocol instanceof MeshtasticProtocol meshtastic)) {
            return Text.t("text_connect_meshtastic_first", "Connect the Meshtastic radio first.");
        }
        if (session.expectedSetup != null) return Text.t("text_setup_running", "Radio setup is already running.");
        try {
            meshtastic.applySetup(request);
        } catch (IllegalArgumentException | IllegalStateException error) {
            return error.getMessage() == null ? Text.t("text_setup_not_taken", "The radio could not take these settings.") : error.getMessage();
        }
        session.expectedSetup = request;
        session.notice = () -> Text.t("text_setup_sending", "Sending settings to the radio…");
        session.pendingSetupTimeout = () -> {
            session.pendingSetupTimeout = null;
            session.finishSetup(() -> Text.t("text_setup_not_confirmed", "MeshParty could not confirm the new settings. Open Set up radio to check them."));
        };
        main.postDelayed(session.pendingSetupTimeout, SETUP_CONFIRM_TIMEOUT_MS);
        publish();
        return null;
    }

    /** How long a Meshtastic channel join may wait for the radio's answers. */
    private static final long JOIN_CONFIRM_TIMEOUT_MS = 20_000;

    /** The network a channel link belongs to. */
    public static Network network(ChannelLink.Offer offer) {
        return offer.network() == ChannelLink.Network.MESHTASTIC ? Network.MESHTASTIC : Network.MESHCORE;
    }

    /** The connected radio's named channels as share links (0.2.5); empty when it is not ready. */
    public List<ChannelLink.Share> channelShares(Network network) {
        Session session = sessions.get(network);
        if (!session.ready) return List.of();
        if (session.protocol instanceof MeshtasticProtocol meshtastic) return meshtastic.channelShares();
        if (session.protocol instanceof MeshCoreProtocol meshcore) return meshcore.channelShares();
        return List.of();
    }

    /** What joining the link would do. Throws IllegalArgumentException or IllegalStateException with a message. */
    public ChannelLink.Plan planChannelJoin(ChannelLink.Offer offer) {
        Network network = network(offer);
        Session session = sessions.get(network);
        if (!session.ready) throw new IllegalStateException(network == Network.MESHTASTIC
                ? Text.t("text_connect_meshtastic_first", "Connect the Meshtastic radio first.")
                : Text.t("text_connect_meshcore_first", "Connect the MeshCore radio first."));
        if (session.protocol instanceof MeshtasticProtocol meshtastic) return meshtastic.planJoin(offer);
        if (session.protocol instanceof MeshCoreProtocol meshcore) return meshcore.planJoin(offer);
        throw new IllegalStateException(Text.t("text_join_send_failed", "The channel could not be sent to the radio."));
    }

    /** Adds the link's channel to the radio. Returns a problem, or null once started; the result shows as the radio's notice. */
    public String joinChannel(ChannelLink.Offer offer) {
        Session session = sessions.get(network(offer));
        // Set before the radio is asked, so a failure the protocol reports at once is not overwritten.
        Supplier<String> previous = session.notice;
        session.notice = () -> Text.t("text_join_sending", "Adding the channel to your radio…");
        try {
            planChannelJoin(offer);
            if (session.protocol instanceof MeshtasticProtocol meshtastic) {
                meshtastic.joinChannels(offer);
                // MeshCore commands time out by themselves; a Meshtastic join needs its own limit.
                main.postDelayed(() -> {
                    if (session.protocol == meshtastic) meshtastic.expireJoin();
                }, JOIN_CONFIRM_TIMEOUT_MS);
            } else if (session.protocol instanceof MeshCoreProtocol meshcore) {
                meshcore.joinChannels(offer);
            }
        } catch (IllegalArgumentException | IllegalStateException error) {
            session.notice = previous;
            return error.getMessage() == null ? Text.t("text_join_send_failed", "The channel could not be sent to the radio.") : error.getMessage();
        }
        publish();
        return null;
    }

    /**
     * A new channel for the connected radio (0.2.7): the user's name and a random key, ready for
     * planChannelJoin and joinChannel. Nothing is sent. Throws IllegalArgumentException or
     * IllegalStateException with a message for the user.
     */
    public ChannelLink.Offer newChannel(Network network, String name) {
        ChannelLink.Network kind = network == Network.MESHTASTIC ? ChannelLink.Network.MESHTASTIC : ChannelLink.Network.MESHCORE;
        ChannelLink.Offer offer = ChannelLink.create(kind, name, random);
        String chosen = offer.channels().get(0).name();
        for (ChannelLink.Share share : channelShares(network)) {
            if (share.label().equalsIgnoreCase(chosen)) {
                throw new IllegalArgumentException(Text.t("text_create_name_used", "Your radio already has a channel called %1$s. Choose another name.", share.label()));
            }
        }
        planChannelJoin(offer);
        return offer;
    }

    /** The channels the user may leave (0.2.7); never the primary. Empty when the radio is not ready. */
    public List<ChannelLink.Leavable> leavableChannels(Network network) {
        Session session = sessions.get(network);
        if (!session.ready) return List.of();
        if (session.protocol instanceof MeshtasticProtocol meshtastic) return meshtastic.leavableChannels();
        if (session.protocol instanceof MeshCoreProtocol meshcore) return meshcore.leavableChannels();
        return List.of();
    }

    /** Removes the channel from the radio. Returns a problem, or null once started; the result shows as the radio's notice. */
    public String leaveChannel(Network network, ChannelLink.Leavable channel) {
        Session session = sessions.get(network);
        if (!session.ready) {
            return network == Network.MESHTASTIC ? Text.t("text_connect_meshtastic_first", "Connect the Meshtastic radio first.")
                    : Text.t("text_connect_meshcore_first", "Connect the MeshCore radio first.");
        }
        Supplier<String> previous = session.notice;
        session.notice = () -> Text.t("text_leave_sending", "Removing the channel from your radio…");
        try {
            if (session.protocol instanceof MeshtasticProtocol meshtastic) {
                long generation = meshtastic.leaveChannel(channel.slot(), channel.name());
                main.postDelayed(() -> {
                    if (session.protocol == meshtastic) meshtastic.expireLeave(generation);
                }, JOIN_CONFIRM_TIMEOUT_MS);
            } else if (session.protocol instanceof MeshCoreProtocol meshcore) {
                meshcore.leaveChannel(channel.slot(), channel.name());
            }
        } catch (IllegalArgumentException | IllegalStateException error) {
            session.notice = previous;
            return error.getMessage() == null ? Text.t("text_leave_send_failed", "The change could not be sent to the radio.") : error.getMessage();
        }
        publish();
        return null;
    }

    /** The network a contact link belongs to. */
    public static Network network(ContactLink.Contact contact) {
        return contact.network() == ContactLink.Network.MESHTASTIC ? Network.MESHTASTIC : Network.MESHCORE;
    }

    /** The connected radio's own contact link (0.2.6), or null when it is not ready or has not reported it. */
    public String contactShare(Network network) {
        Session session = sessions.get(network);
        if (!session.ready) return null;
        if (session.protocol instanceof MeshtasticProtocol meshtastic) return meshtastic.contactShare();
        if (session.protocol instanceof MeshCoreProtocol meshcore) return meshcore.contactShare();
        return null;
    }

    /** Checks the contact can be added. Throws IllegalArgumentException or IllegalStateException with a message. */
    public void checkContact(ContactLink.Contact contact) {
        Network network = network(contact);
        Session session = sessions.get(network);
        if (!session.ready) throw new IllegalStateException(network == Network.MESHTASTIC
                ? Text.t("text_connect_meshtastic_first", "Connect the Meshtastic radio first.")
                : Text.t("text_connect_meshcore_first", "Connect the MeshCore radio first."));
        if (session.protocol instanceof MeshtasticProtocol meshtastic) meshtastic.checkContact(contact);
        else if (session.protocol instanceof MeshCoreProtocol meshcore) meshcore.checkContact(contact);
        else throw new IllegalStateException(Text.t("text_contact_send_failed", "The contact could not be sent to the radio."));
    }

    /** Adds the contact to the radio. Returns a problem, or null once started; the result shows as the radio's notice. */
    public String addContact(ContactLink.Contact contact) {
        Session session = sessions.get(network(contact));
        // Set before the radio is asked, so a failure the protocol reports at once is not overwritten.
        Supplier<String> previous = session.notice;
        session.notice = () -> Text.t("text_contact_sending", "Adding the contact to your radio…");
        try {
            checkContact(contact);
            if (session.protocol instanceof MeshtasticProtocol meshtastic) {
                meshtastic.addContact(contact);
                // MeshCore commands time out by themselves; a Meshtastic add needs its own limit.
                main.postDelayed(() -> {
                    if (session.protocol == meshtastic) meshtastic.expireContact(contact);
                }, JOIN_CONFIRM_TIMEOUT_MS);
            } else if (session.protocol instanceof MeshCoreProtocol meshcore) {
                meshcore.addContact(contact);
            }
        } catch (IllegalArgumentException | IllegalStateException error) {
            session.notice = previous;
            return error.getMessage() == null ? Text.t("text_contact_send_failed", "The contact could not be sent to the radio.") : error.getMessage();
        }
        publish();
        return null;
    }

    /** The last route check on this connection, or null. */
    RadioProtocol.RouteCheck routeCheck(Network network) {
        return sessions.get(network).routeCheck;
    }

    /** Checks the route to a Meshtastic node (0.2.10), only when the user asks. Returns a problem, or null once sent. */
    String checkRoute(String nodeId) {
        Session session = sessions.get(Network.MESHTASTIC);
        if (!(session.protocol instanceof MeshtasticProtocol meshtastic)) return Text.t("text_mt_not_connected", "Meshtastic is not connected.");
        long now = SystemClock.elapsedRealtime();
        long wait = session.nextRouteCheck - now;
        try {
            if (wait > 0) {
                return Text.t("text_route_wait", "Your radio takes one route check every 30 seconds. Try again in %1$d s.", (int) ((wait + 999) / 1000));
            }
            long request = meshtastic.checkRoute(nodeId);
            session.nextRouteCheck = now + ROUTE_CHECK_INTERVAL_MS;
            main.postDelayed(() -> {
                if (session.protocol == meshtastic) meshtastic.expireRoute(request);
            }, ROUTE_CHECK_TIMEOUT_MS);
            return null;
        } catch (IllegalArgumentException | IllegalStateException error) {
            return error.getMessage() == null ? Text.t("text_route_send_failed", "The route check could not be sent to the radio.") : error.getMessage();
        }
    }

    private void publish() {
        for (Runnable listener : List.copyOf(listeners)) listener.run();
    }

    private void publishRadioState() {
        boolean hasActiveRadio = sessions.values().stream().anyMatch(session -> session.active);
        if (foreground && hasActiveRadio && canShowAlerts()) {
            notifications.notify(CONNECTION_NOTIFICATION_ID, connectionNotification());
        } else if (!hasActiveRadio && !startPending) {
            if (foreground) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                foreground = false;
            }
            stopSelf();
        }
        publish();
    }

    private boolean hasConnectPermission() {
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean canShowAlerts() {
        return Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static boolean isBlank(String value) {
        return value == null || value.codePoints().allMatch(Character::isWhitespace);
    }

    private void createNotificationChannels() {
        NotificationChannel connection = new NotificationChannel(CONNECTION_CHANNEL,
                Text.t("text_channel_connections", "Radio connections"), NotificationManager.IMPORTANCE_LOW);
        connection.setShowBadge(false);
        notifications.createNotificationChannel(connection);
        for (Network network : Network.values()) {
            notifications.createNotificationChannel(new NotificationChannel(
                    network.notificationChannel, Text.t("text_channel_messages", "%1$s messages", network.label()),
                    NotificationManager.IMPORTANCE_DEFAULT));
        }
    }

    private Notification connectionNotification() {
        List<String> connected = new ArrayList<>();
        for (Session session : sessions.values()) {
            if (session.ready) connected.add(session.network.label());
        }
        List<String> waiting = new ArrayList<>();
        for (Session session : sessions.values()) {
            if (session.waitsToReconnect()) waiting.add(session.network.label() + " · " + session.status.get());
        }
        String text = connected.isEmpty() && !waiting.isEmpty() ? String.join(", ", waiting)
                : connected.isEmpty() ? Text.t("text_notification_active", "Bluetooth radio connections active")
                : connected.size() == 1 ? Text.t("text_notification_connected_one", "Connected to %1$s", connected.get(0))
                : Text.t("text_notification_connected_two", "Connected to %1$s and %2$s", connected.get(0), connected.get(1));
        return new Notification.Builder(this, CONNECTION_CHANNEL)
                .setSmallIcon(R.drawable.ic_radio_status)
                .setContentTitle("MeshParty")
                .setContentText(text)
                .setContentIntent(openAppIntent())
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(new Notification.Action.Builder(null, Text.t("text_notification_disconnect", "Disconnect radios"),
                        PendingIntent.getService(this, 1,
                                new Intent(this, MeshService.class).setAction(ACTION_DISCONNECT_RADIOS),
                                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                        .build())
                .build();
    }

    private PendingIntent openAppIntent() {
        Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (launch == null) return null;
        return PendingIntent.getActivity(this, 0, launch,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private void notifyMessage(Message message) {
        Network network = message.network();
        if (!settings.getBoolean(network.alertPreference, true) || !canShowAlerts()) return;
        Notification notification = new Notification.Builder(this, network.notificationChannel)
                .setSmallIcon(R.drawable.ic_radio_status)
                .setContentTitle(network.label() + " · " + message.author())
                .setContentText(message.body())
                .setContentIntent(openAppIntent())
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .build();
        notifications.notify(network.notificationId, notification);
        if (network == Network.MESHCORE) lastMeshCoreAlert = message;
    }

    Message appendMessage(Network network, RadioProtocol.Destination replyTo, String senderId,
                                  String author, String body, long timestampMillis, boolean outgoing,
                                  String radioAddress, int delivery) {
        String id = ChatModeration.senderId(network, senderId);
        if (!outgoing && moderation.hidesIncoming(network, id, replyTo, radioAddress, author)) return null;
        long timestamp = timestampMillis > 0 ? timestampMillis : System.currentTimeMillis();
        Message message = new Message(nextMessageId++, network, replyTo, author, body, timestamp,
                outgoing, radioAddress, id, delivery);
        history.add(message);
        unread.received(message);
        if (history.size() > HISTORY_LIMIT) history.remove(0);
        saveHistory();
        if (!outgoing) notifyMessage(message);
        publish();
        return message;
    }

    private void loadHistory() {
        try {
            JSONArray records = new JSONArray(storage.getString("history", "[]"));
            for (int index = Math.max(0, records.length() - HISTORY_LIMIT);
                 index < records.length(); index++) {
                JSONObject record = records.optJSONObject(index);
                if (record == null) continue;
                try {
                    JSONObject target = record.optJSONObject("target");
                    RadioProtocol.Destination reply = target == null ? null
                            : new RadioProtocol.Destination(target.getString("id"),
                                    target.getString("label"), target.getBoolean("channel"));
                    long id = record.getLong("id");
                    Network network = Network.valueOf(record.getString("network"));
                    boolean outgoing = record.getBoolean("outgoing");
                    String sender = outgoing ? null
                            : ChatModeration.senderId(network, record.optString("senderId", null));
                    if (!outgoing && !record.has("senderId")) {
                        sender = ChatModeration.directSenderId(network, reply);
                    }
                    int delivery = outgoing ? record.optInt("delivery", Message.UNKNOWN) : Message.UNKNOWN;
                    boolean channel = reply != null && reply.channel();
                    // Nothing tracks a send across an app restart: settle what was still open.
                    if (delivery == RadioProtocol.SENDING || (delivery == RadioProtocol.SENT && !channel)) {
                        delivery = RadioProtocol.FAILED;
                    }
                    history.add(new Message(id, network, reply,
                            record.getString("author"), record.getString("body"),
                            record.getLong("time"), outgoing,
                            record.optString("radioAddress", null), sender, delivery));
                    nextMessageId = Math.max(nextMessageId, id + 1);
                } catch (JSONException | IllegalArgumentException malformedRecord) {
                    // Keep any other readable messages.
                }
            }
        } catch (JSONException malformedHistory) {
            // A damaged local history must not prevent a radio from connecting.
        }
    }

    private void saveHistory() {
        JSONArray records = new JSONArray();
        try {
            for (Message message : history) {
                JSONObject record = new JSONObject()
                        .put("id", message.id())
                        .put("network", message.network().name())
                        .put("author", message.author())
                        .put("body", message.body())
                        .put("time", message.timestampMillis())
                        .put("outgoing", message.outgoing())
                        .put("delivery", message.delivery())
                        .put("radioAddress", message.radioAddress())
                        .put("senderId", message.senderId() == null ? JSONObject.NULL : message.senderId());
                RadioProtocol.Destination reply = message.replyTo();
                if (reply != null) {
                    record.put("target", new JSONObject().put("id", reply.id())
                            .put("label", reply.label()).put("channel", reply.channel()));
                }
                records.put(record);
            }
            storage.edit().putString("history", records.toString()).putString("unread", unread.write()).apply();
        } catch (JSONException encodingError) {
            return;
        }
    }

    private final class Session {
        private final Network network;
        private final Radio radio;
        private String name = "";
        private String address = "";
        private Supplier<String> status = () -> Text.t("text_status_offline", "Offline");
        // A supplier, not text: shown in the language in use when it is read (I-451).
        private Supplier<String> notice = () -> "";
        private boolean active;
        private boolean ready;
        private boolean previouslyReady;
        private boolean paired;
        private int retryAttempt;
        private int sessionFailures;
        private boolean waitingForBluetooth;
        private long generation;
        private BluetoothDevice device;
        private BleTransport transport;
        private RadioProtocol protocol;
        private Runnable pendingRetry;
        private Runnable pendingSyncTimeout;
        private Runnable pendingSetupTimeout;
        private Runnable pendingSetupReadback;
        private MeshtasticSetup.Request expectedSetup;
        private MeshCoreSetup.Request expectedMeshCore;
        private List<RadioProtocol.Destination> destinations = List.of();
        private List<RadioProtocol.Node> nodes = List.of();
        private RadioProtocol.Health health;
        private RadioProtocol.RouteCheck routeCheck;
        /** Kept across reconnects; firmware starts counting anew then, so at worst this waits longer than needed. */
        private long nextRouteCheck;
        /** Send ID from the protocol to the message it belongs to, until delivery is final. */
        private final Map<Long, Long> deliveries = new HashMap<>();

        Session(Network network) {
            this.network = network;
            this.radio = switch (network) {
                case MESHTASTIC -> Radio.MESHTASTIC;
                case MESHCORE -> Radio.MESHCORE;
            };
        }

        private void beginConnection() {
            long token = ++generation;
            boolean waiting = waitsForRadio();
            if (waiting) status = () -> Text.t("text_status_waiting_radio", "Waiting for radio…");
            else status = retryAttempt == 0 ? () -> Text.t("text_status_connecting", "Connecting…") : () -> Text.t("text_status_reconnecting", "Reconnecting…");
            protocol = network == Network.MESHTASTIC
                    ? new MeshtasticProtocol() : new MeshCoreProtocol();
            transport = new BleTransport(MeshService.this, protocol, radio, new BleTransport.Listener() {
                @Override
                public void onReady() {
                    if (!isCurrent(token)) return;
                    status = () -> Text.t("text_status_syncing", "Syncing radio…");
                    MeshDiagnostics.record(Event.PROTOCOL_SYNC_STARTED, radio);
                    pendingSyncTimeout = () -> fail(token, () -> Text.t("text_sync_timeout", "Radio setup timed out."), Event.PROTOCOL_SYNC_TIMEOUT);
                    main.postDelayed(pendingSyncTimeout, SYNC_TIMEOUT_MS);
                    publishRadioState();
                    try {
                        protocol.open(transport, protocolEvents(token));
                    } catch (IllegalArgumentException | IllegalStateException error) {
                        fail(token, () -> Text.t("text_session_failed", "The radio could not start its messaging session."), Event.PROTOCOL_FAILED);
                    }
                }

                @Override
                public void onBytes(byte[] bytes) {
                    if (!isCurrent(token)) return;
                    try {
                        protocol.onBytes(bytes);
                    } catch (IllegalArgumentException | IllegalStateException error) {
                        fail(token, error::getMessage, Event.PROTOCOL_FAILED);
                    }
                }

                @Override
                public void onAvailable() {
                    if (!isCurrent(token)) return;
                    try {
                        protocol.onAvailable();
                    } catch (IllegalArgumentException | IllegalStateException error) {
                        fail(token, error::getMessage, Event.PROTOCOL_FAILED);
                    }
                }

                @Override
                public void onClosed(Supplier<String> reason) {
                    fail(token, reason, null);
                }
            });
            transport.connect(device, waiting);
            publishRadioState();
        }

        private RadioProtocol.Events protocolEvents(long token) {
            return new RadioProtocol.Events() {
                @Override
                public void ready() {
                    if (!isCurrent(token)) return;
                    cancelSyncTimeout();
                    MeshDiagnostics.record(Event.PROTOCOL_READY, radio);
                    ready = true;
                    previouslyReady = true;
                    paired = isPaired();
                    retryAttempt = 0;
                    sessionFailures = 0;
                    status = () -> Text.t("text_status_connected", "Connected");
                    notice = () -> "";
                    if (protocol instanceof MeshtasticProtocol meshtastic && expectedSetup == null) {
                        MeshtasticSetup.Current setup = meshtastic.setupState();
                        if (setup != null && !setup.regionSet()) {
                            notice = () -> Text.t("text_region_missing_notice", "No region set: this radio cannot transmit yet. Open Radios and tap Set up radio.");
                        }
                    }
                    checkSetup();
                    publishRadioState();
                }

                @Override
                public void health(RadioProtocol.Health reported) {
                    if (!isCurrent(token)) return;
                    health = reported;
                    publish();
                }

                @Override
                public void delivery(long sendId, int state) {
                    if (!isCurrent(token)) return;
                    Long messageId = deliveries.get(sendId);
                    if (messageId == null) return;
                    Message message = findMessage(messageId);
                    if (message == null || deliveryFinal(message, state)) deliveries.remove(sendId);
                    if (message != null) updateDelivery(messageId, state);
                }

                @Override
                public void destinations(List<RadioProtocol.Destination> available) {
                    if (!isCurrent(token)) return;
                    destinations = List.copyOf(available);
                    // A muted slot that now holds another channel loses its mute (I-356).
                    moderation.forgetReplacedChannels(network, address, destinations);
                    publish();
                }

                @Override
                public void channelRemoved(String channelId) {
                    if (!isCurrent(token)) return;
                    // A MeshCore mute is kept by slot; it must not carry over to a channel added
                    // there later. It goes only when the radio itself shows the slot empty: a
                    // removal the radio refuses or does not answer leaves the channel muted.
                    if (moderation.forgetChannel(network, address, channelId)) publish();
                }

                @Override
                public void nodes(List<RadioProtocol.Node> heard) {
                    if (!isCurrent(token)) return;
                    nodes = List.copyOf(heard);
                    publish();
                }

                @Override
                public void message(RadioProtocol.Destination replyTo, String senderId, String author,
                                    String body, long timestampMillis) {
                    if (!isCurrent(token)) return;
                    appendMessage(network, replyTo, senderId, author, body, timestampMillis, false, address,
                            Message.UNKNOWN);
                }

                @Override
                public void notice(Supplier<String> information) {
                    if (!isCurrent(token)) return;
                    notice = information;
                    publish();
                }

                @Override
                public void failed(Supplier<String> information) {
                    fail(token, information, Event.PROTOCOL_FAILED);
                }

                @Override
                public void routeCheck(RadioProtocol.RouteCheck check) {
                    if (!isCurrent(token)) return;
                    routeCheck = check;
                    if (check.state() != RadioProtocol.RouteCheck.WAITING) {
                        nextRouteCheck = Math.max(nextRouteCheck, SystemClock.elapsedRealtime() + ROUTE_CHECK_PAUSE_MS);
                    }
                    publish();
                }

                @Override
                public void setupChanged() {
                    if (!isCurrent(token)) return;
                    checkSetup();
                    publish();
                }

                @Override
                public void setupApplied() {
                    if (!isCurrent(token) || expectedSetup == null) return;
                    notice = () -> Text.t("text_setup_sent", "Settings sent. The radio may restart; MeshParty reconnects and checks them.");
                    cancelSetupReadback();
                    pendingSetupReadback = () -> {
                        pendingSetupReadback = null;
                        if (isCurrent(token) && ready && protocol instanceof MeshtasticProtocol meshtastic) {
                            try {
                                meshtastic.refreshSetup();
                            } catch (IllegalArgumentException | IllegalStateException ignored) {
                                // The link dropped; the reconnect handshake reads the settings instead.
                            }
                        }
                    };
                    main.postDelayed(pendingSetupReadback, SETUP_READBACK_DELAY_MS);
                    publish();
                }

                @Override
                public void setupFailed(Supplier<String> information) {
                    if (!isCurrent(token)) return;
                    finishSetup(information);
                }
            };
        }

        private boolean isCurrent(long token) {
            return active && token == generation;
        }

        private void fail(long token, Supplier<String> reason, Event failureEvent) {
            if (!isCurrent(token)) return;
            if (failureEvent != null) MeshDiagnostics.record(failureEvent, radio);
            notice = () -> {
                String text = reason.get();
                return isBlank(text) ? Text.t("text_connection_lost", "Bluetooth connection lost.") : text;
            };
            boolean answered = transport != null && transport.linked() && !transport.lost();
            if (previouslyReady && !ready && (answered || (paired && !isPaired()))) sessionFailures++;
            closeLink();
            if (mayReconnect() && sessionFailures < SESSION_FAILURE_LIMIT) {
                scheduleRetry();
            } else {
                active = false;
                status = () -> Text.t("text_status_offline", "Offline");
            }
            publishRadioState();
        }

        private boolean mayReconnect() {
            return previouslyReady && settings.getBoolean("reconnect", true) && hasConnectPermission();
        }

        private boolean isPaired() {
            try {
                return device != null && device.getBondState() == BluetoothDevice.BOND_BONDED;
            } catch (SecurityException error) {
                return false;
            }
        }

        /** The quick tries are used up: the next connection waits until the radio is in reach. */
        private boolean waitsForRadio() {
            return retryAttempt > RECONNECT_SECONDS.length;
        }

        /** Not connected, and nothing under way except waiting for a retry, the radio or Bluetooth. */
        private boolean waitsToReconnect() {
            return active && !ready && (pendingRetry != null || waitingForBluetooth
                    || (waitsForRadio() && transport != null && !transport.linked()));
        }

        private void scheduleRetry() {
            if (!waitsForRadio() && !getSystemService(PowerManager.class).isInteractive()) {
                // The phone may sleep before a quick try's timer runs. Android's own waiting works
                // while it sleeps, so start that straight away.
                retryAttempt = RECONNECT_SECONDS.length + 1;
                beginConnection();
                return;
            }
            int delaySeconds;
            if (retryAttempt < RECONNECT_SECONDS.length) delaySeconds = RECONNECT_SECONDS[retryAttempt];
            else delaySeconds = waitsForRadio() ? WAIT_AGAIN_SECONDS : 1;
            if (!waitsForRadio()) retryAttempt++;
            status = () -> Text.t("text_status_reconnect_in", "Reconnecting in %1$d s", delaySeconds);
            MeshDiagnostics.record(Event.RECONNECT_SCHEDULED, radio, delaySeconds);
            pendingRetry = () -> {
                pendingRetry = null;
                beginConnection();
            };
            main.postDelayed(pendingRetry, delaySeconds * 1_000L);
        }

        private void cancelRetry() {
            if (pendingRetry == null) return;
            main.removeCallbacks(pendingRetry);
            pendingRetry = null;
        }

        /** The phone's Bluetooth goes off: every link is gone, whether or not Android reports it. */
        private void bluetoothOff() {
            if (!active || waitingForBluetooth) return;
            MeshDiagnostics.record(Event.BLUETOOTH_OFF, radio);
            if (!mayReconnect()) {
                deactivate(() -> Text.t("text_status_offline", "Offline"));
                notice = () -> Text.t("text_notice_bluetooth_off", "Bluetooth was turned off on this phone.");
                return;
            }
            cancelRetry();
            closeLink();
            waitingForBluetooth = true;
            status = () -> Text.t("text_status_bluetooth_off", "Bluetooth is off");
            notice = () -> Text.t("text_notice_bluetooth_wait", "MeshParty reconnects when Bluetooth is on again.");
        }

        private void bluetoothOn() {
            if (!waitingForBluetooth) return;
            MeshDiagnostics.record(Event.BLUETOOTH_ON, radio);
            waitingForBluetooth = false;
            retryAttempt = 0;
            sessionFailures = 0;
            notice = () -> "";
            if (mayReconnect()) scheduleRetry();
            else deactivate(() -> Text.t("text_status_offline", "Offline"));
        }

        private String rejectSend(String userNotice) {
            MeshDiagnostics.record(Event.SEND_REJECTED, radio);
            return userNotice;
        }

        private void disconnectByUser() {
            if (active) MeshDiagnostics.record(Event.USER_DISCONNECT, radio);
            deactivate(() -> Text.t("text_status_offline", "Offline"));
        }

        private void checkSetup() {
            if (expectedMeshCore != null && protocol instanceof MeshCoreProtocol meshcore) {
                MeshCoreSetup.Current current = meshcore.setupState();
                if (!MeshCoreSetup.matches(current, expectedMeshCore)) {
                    finishSetup(() -> Text.t("text_setup_not_kept", "The radio did not keep the new settings. Open Set up radio to check them."));
                    return;
                }
                finishSetup(() -> Text.t("text_setup_done_meshcore", "Radio set up: %1$s, name %2$s.", MeshCoreSetup.describe(current), current.name()));
                return;
            }
            if (expectedSetup == null || !(protocol instanceof MeshtasticProtocol meshtastic)) return;
            MeshtasticSetup.Current current = meshtastic.setupState();
            if (!MeshtasticSetup.matches(current, expectedSetup)) return;
            finishSetup(() -> Text.t("text_setup_done_meshtastic", "Radio set up: %1$s, %2$s.", MeshtasticSetup.regionLabel(current.region()),
                    current.usePreset() ? MeshtasticSetup.presetLabel(current.preset()) : Text.t("text_setup_custom_settings", "custom settings")));
        }

        private void finishSetup(Supplier<String> result) {
            expectedSetup = null;
            expectedMeshCore = null;
            cancelSetupReadback();
            if (pendingSetupTimeout != null) {
                main.removeCallbacks(pendingSetupTimeout);
                pendingSetupTimeout = null;
            }
            notice = result;
            publish();
        }

        private void cancelSetupReadback() {
            if (pendingSetupReadback != null) {
                main.removeCallbacks(pendingSetupReadback);
                pendingSetupReadback = null;
            }
        }

        private void deactivate(Supplier<String> newStatus) {
            if (expectedSetup != null || expectedMeshCore != null) finishSetup(() -> "");
            active = false;
            previouslyReady = false;
            retryAttempt = 0;
            sessionFailures = 0;
            waitingForBluetooth = false;
            status = newStatus;
            cancelRetry();
            closeLink();
        }

        private void closeLink() {
            ++generation;
            cancelSyncTimeout();
            ready = false;
            destinations = List.of();
            nodes = List.of();
            health = null;
            routeCheck = null;
            // The link is gone: nothing more will arrive for messages still waiting.
            for (Long messageId : List.copyOf(deliveries.values())) settleDelivery(messageId);
            deliveries.clear();
            if (protocol != null) protocol.close();
            if (transport != null) transport.disconnect();
            protocol = null;
            transport = null;
        }

        private void cancelSyncTimeout() {
            if (pendingSyncTimeout != null) {
                main.removeCallbacks(pendingSyncTimeout);
                pendingSyncTimeout = null;
            }
        }
    }
}
