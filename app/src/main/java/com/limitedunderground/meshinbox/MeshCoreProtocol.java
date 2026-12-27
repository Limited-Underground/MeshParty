package com.limitedunderground.meshinbox;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Supplier;

/** MeshCore Companion Protocol text messaging and first-time setup over the Nordic UART BLE service. */
public final class MeshCoreProtocol implements RadioProtocol {
    static final String UNKNOWN_CHANNEL_SENDER = "MeshCore sender";
    private static final UUID SERVICE = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e");
    private static final UUID WRITE = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e");
    private static final UUID NOTIFY = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e");

    private static final byte APP_START = 1;
    private static final byte SEND_DIRECT = 2;
    private static final byte SEND_CHANNEL = 3;
    private static final byte GET_CONTACTS = 4;
    private static final byte SYNC_NEXT_MESSAGE = 10;
    private static final byte DEVICE_QUERY = 22;
    private static final byte GET_CHANNEL = 31;
    private static final byte SET_CHANNEL = 32;
    private static final byte ADD_UPDATE_CONTACT = 9;
    private static final byte GET_BATTERY_AND_STORAGE = 20;
    private static final byte PROTOCOL_VERSION = 3;

    private static final int OK = 0;
    private static final int ERROR = 1;
    private static final int CONTACTS_START = 2;
    private static final int CONTACT = 3;
    private static final int CONTACTS_END = 4;
    private static final int SELF_INFO = 5;
    private static final int SENT = 6;
    private static final int DIRECT_MESSAGE = 7;
    private static final int CHANNEL_MESSAGE = 8;
    private static final int NO_MORE_MESSAGES = 10;
    private static final int DEVICE_INFO = 13;
    private static final int DIRECT_MESSAGE_V3 = 16;
    private static final int CHANNEL_MESSAGE_V3 = 17;
    private static final int CHANNEL_INFO = 18;
    private static final int CHANNEL_DATA = 27;
    private static final int BATTERY_AND_STORAGE = 12;
    // Ask for battery and storage at connect, then every 10 polls (5 minutes).
    private static final int BATTERY_EVERY_POLLS = 10;
    private static final int SEND_CONFIRMED = 0x82;
    private static final int MESSAGES_WAITING = 0x83;
    private static final int NEW_CONTACT = 0x8A;
    private static final int CONTACT_DELETED = 0x8F;
    private static final int NOT_FOUND = 2;
    private static final int TABLE_FULL = 3;
    private static final int CHAT_CONTACT = 1;

    private static final int PUBLIC_KEY_BYTES = 32;
    private static final int KEY_PREFIX_BYTES = 6;
    private static final int ADVERT_NAME_BYTES = 32;
    private static final int SELF_NAME_OFFSET = 58;
    private static final int CONTACT_NAME_OFFSET = 1 + PUBLIC_KEY_BYTES + 3 + 64;
    private static final int CONTACT_ADVERT_TIME_OFFSET = CONTACT_NAME_OFFSET + ADVERT_NAME_BYTES;
    private static final int CONTACT_UPDATED_OFFSET = CONTACT_ADVERT_TIME_OFFSET + 12;
    /** CMD_ADD_UPDATE_CONTACT up to last_advert_timestamp: the contact record layout without the optional fields. */
    static final int ADD_CONTACT_BYTES = CONTACT_ADVERT_TIME_OFFSET + 4;
    private static final int MAX_TEXT_BYTES = 160;
    private static final long COMMAND_TIMEOUT_MS = 8_000;
    private static final long POLL_INTERVAL_MS = 30_000;
    private static final long MAX_ACK_WAIT_MS = 120_000;

    /** Bytes before the text: command, two bytes, time, and for a contact the start of its key. */
    private static final int CHANNEL_TEXT_HEADER = 7;
    private static final int DIRECT_TEXT_HEADER = CHANNEL_TEXT_HEADER + KEY_PREFIX_BYTES;

    private enum Operation { START, DEVICE, CONTACTS, CHANNEL, DRAIN, BATTERY, SEND_DIRECT, SEND_CHANNEL,
        SETUP_RADIO, SETUP_NAME, SETUP_ADVERT, SETUP_READ, JOIN_CHECK, JOIN_SET, JOIN_READ,
        LEAVE_CHECK, LEAVE_SET, LEAVE_READ, CONTACT_ADD }

    private record SetupStep(Operation operation, byte[] frame) {}

    private record Contact(Destination destination, String prefix, byte[] wirePrefix, boolean chat) {}
    private record Outgoing(Destination destination, byte[] text, long sendId) {}
    private record AckWait(long expiresAt, long sendId) {}

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable deadline = this::commandTimedOut;
    private final Runnable poll = this::pollMessages;
    private final Map<Integer, Destination> channels = new LinkedHashMap<>();
    /** Each named channel's 16-byte secret, by slot (0.2.5 channel QR). */
    private final Map<Integer, byte[]> channelSecrets = new HashMap<>();
    /** Slots with no name and an all-zero secret, which a joined channel may take. */
    private final TreeSet<Integer> freeSlots = new TreeSet<>();
    /** The channel being added and the slot it goes to. */
    private String joining;
    private int joiningSlot = -1;
    /** The channel being removed (0.2.7): its name, slot and secret as the user picked it. */
    private String leaving;
    private int leavingSlot = -1;
    private byte[] leavingSecret;
    /** The contact frame being added (0.2.6); recorded here once the radio says OK. */
    private byte[] addingContact;
    private final Map<String, Contact> contacts = new LinkedHashMap<>();
    private final Map<String, Node> nodes = new LinkedHashMap<>();
    private final Map<Integer, AckWait> expectedAcks = new HashMap<>();
    private final Runnable ackExpiry = this::removeExpiredAcks;
    private long nextSendId;
    private boolean batteryDue;
    private boolean batteryUnsupported;
    private int pollsSinceBattery;
    private long sendingId;
    private final ArrayDeque<SetupStep> setupSteps = new ArrayDeque<>();
    private MeshCoreSetup.Current radioSetup;
    private Boolean repeat;
    private Link link;
    private Events events;
    private Operation operation;
    private Outgoing queuedSend;
    private boolean ready;
    private boolean waitingMessages;
    private boolean contactsStarted;
    private int nextChannel;
    private int channelCount;
    private int maxChannelTextBytes;
    private long lastSendTimestamp;

    @Override public UUID serviceId() { return SERVICE; }
    @Override public UUID writeId() { return WRITE; }
    @Override public UUID readId() { return NOTIFY; }
    @Override public UUID notifyId() { return NOTIFY; }
    @Override public boolean framesInNotifications() { return true; }

    @Override
    public void open(Link link, Events events) {
        close();
        this.link = link;
        this.events = events;
        command(Operation.START, appStart());
    }

    private static byte[] appStart() {
        byte[] appName = "MeshParty".getBytes(StandardCharsets.UTF_8);
        byte[] frame = new byte[8 + appName.length];
        frame[0] = APP_START;
        System.arraycopy(appName, 0, frame, 8, appName.length);
        return frame;
    }

    @Override
    public void close() {
        handler.removeCallbacks(deadline);
        handler.removeCallbacks(poll);
        handler.removeCallbacks(ackExpiry);
        link = null;
        events = null;
        operation = null;
        queuedSend = null;
        ready = false;
        waitingMessages = false;
        batteryDue = false;
        batteryUnsupported = false;
        pollsSinceBattery = 0;
        contactsStarted = false;
        nextChannel = 0;
        channelCount = 0;
        maxChannelTextBytes = MAX_TEXT_BYTES - ADVERT_NAME_BYTES - 2;
        channels.clear();
        channelSecrets.clear();
        freeSlots.clear();
        joining = null;
        joiningSlot = -1;
        leaving = null;
        leavingSlot = -1;
        leavingSecret = null;
        addingContact = null;
        contacts.clear();
        nodes.clear();
        expectedAcks.clear();
        setupSteps.clear();
        radioSetup = null;
        repeat = null;
        selfInfo = new byte[0];
    }

    /** The radio's preset values and name, or null before the connection is ready. */
    MeshCoreSetup.Current setupState() {
        return ready ? radioSetup : null;
    }

    /**
     * Queues the radio preset (if any), the name, a read-back and the optional advert. Each
     * command waits for the radio's reply before the next one goes out.
     */
    void applySetup(MeshCoreSetup.Request request) {
        if (!ready || link == null) throw new IllegalStateException(Text.t("text_mc_connecting", "The MeshCore radio is still connecting."));
        if (!setupSteps.isEmpty() || isSetup(operation)) throw new IllegalStateException(Text.t("text_setup_running", "Radio setup is already running."));
        String problem = MeshCoreSetup.validate(request, radioSetup);
        if (problem != null) throw new IllegalArgumentException(problem);
        if (request.preset() != null && (radioSetup == null || !radioSetup.matches(request.preset()))) {
            setupSteps.add(new SetupStep(Operation.SETUP_RADIO, MeshCoreSetup.setRadio(request.preset(), repeat)));
        }
        if (radioSetup == null || !radioSetup.name().equals(request.name().trim())) {
            setupSteps.add(new SetupStep(Operation.SETUP_NAME, MeshCoreSetup.setName(request.name())));
        }
        setupSteps.add(new SetupStep(Operation.SETUP_READ, appStart()));
        if (request.advert() != MeshCoreSetup.Advert.NONE) {
            setupSteps.add(new SetupStep(Operation.SETUP_ADVERT, MeshCoreSetup.advert(request.advert())));
        }
        runWork();
    }

    private static boolean isSetup(Operation value) {
        return value == Operation.SETUP_RADIO || value == Operation.SETUP_NAME
                || value == Operation.SETUP_ADVERT || value == Operation.SETUP_READ;
    }

    private void setupFailed(Supplier<String> reason) {
        setupSteps.clear();
        finishCommand();
        if (events != null) events.setupFailed(reason);
        runWork();
    }

    @Override
    public void onAvailable() {
        // Companion responses are the notification payload. No characteristic read is needed.
    }

    @Override
    public void onBytes(byte[] frame) {
        if (link == null || frame.length == 0) return;
        int code = unsigned(frame[0]);
        switch (code) {
            case MESSAGES_WAITING -> {
                waitingMessages = true;
                runWork();
            }
            case SEND_CONFIRMED -> acknowledge(frame);
            case NEW_CONTACT -> {
                if (readContact(frame) && ready) publishDestinations();
            }
            case CONTACT_DELETED -> {
                if (frame.length >= 1 + PUBLIC_KEY_BYTES) {
                    String key = hex(frame, 1, PUBLIC_KEY_BYTES);
                    boolean removed = contacts.remove(key) != null;
                    if (nodes.remove(key) != null) removed = true;
                    if (removed && ready) publishDestinations();
                }
            }
            default -> acceptResponse(code, frame);
        }
    }

    @Override
    public void checkSend(Destination destination, String text) {
        if (!ready) throw new IllegalStateException(Text.t("text_mc_connecting", "The MeshCore radio is still connecting."));
        if (text == null || text.trim().isEmpty() || text.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(Text.t("text_mc_no_null", "Enter a text message without null characters."));
        }
        if (destination == null) throw new IllegalArgumentException(Text.t("text_mc_choose_destination", "Choose a MeshCore destination."));
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        int limit = destination.channel() ? maxChannelTextBytes : MAX_TEXT_BYTES;
        if (bytes.length > limit) {
            throw new IllegalArgumentException(Text.t("text_mc_limit", "MeshCore allows %1$d UTF-8 bytes for this destination.", limit));
        }
        validateDestination(destination);
        if (queuedSend != null || !setupSteps.isEmpty()
                || (operation != null && operation != Operation.DRAIN && operation != Operation.BATTERY)) {
            throw new IllegalStateException(Text.t("text_mc_busy", "MeshCore is still processing a message. Try again shortly."));
        }
        // Refused here, a message too long for this connection does not drop it, as a failed command does.
        link.checkWrite((destination.channel() ? CHANNEL_TEXT_HEADER : DIRECT_TEXT_HEADER) + bytes.length);
    }

    @Override
    public long send(Destination destination, String text) {
        checkSend(destination, text);
        long sendId = ++nextSendId;
        queuedSend = new Outgoing(destination, text.getBytes(StandardCharsets.UTF_8), sendId);
        runWork();
        return sendId;
    }

    private void acceptResponse(int code, byte[] frame) {
        if (operation == null || code >= 0x80) return;
        if (code == ERROR) {
            commandRejected(frame.length >= 2 ? unsigned(frame[1]) : 0);
            return;
        }
        switch (operation) {
            case START -> {
                if (code != SELF_INFO || frame.length < 4 + PUBLIC_KEY_BYTES) return;
                readSelfInfo(frame);
                finishCommand();
                command(Operation.DEVICE, new byte[] { DEVICE_QUERY, PROTOCOL_VERSION });
            }
            case DEVICE -> {
                if (code != DEVICE_INFO) return;
                if (frame.length < 4 || unsigned(frame[1]) < PROTOCOL_VERSION) {
                    fail(() -> Text.t("text_mc_version", "MeshCore Companion protocol version 3 or later is required."));
                    return;
                }
                channelCount = unsigned(frame[3]);
                repeat = MeshCoreSetup.parseRepeat(frame);
                if (radioSetup != null) radioSetup = MeshCoreSetup.parseSelfInfo(selfInfo, repeat);
                finishCommand();
                command(Operation.CONTACTS, new byte[] { GET_CONTACTS });
            }
            case CONTACTS -> {
                if (code == CONTACTS_START && frame.length >= 5) {
                    contactsStarted = true;
                    refreshDeadline();
                } else if (contactsStarted && code == CONTACT && readContact(frame)) {
                    refreshDeadline();
                } else if (contactsStarted && code == CONTACTS_END && frame.length >= 5) {
                    finishCommand();
                    queryNextChannel();
                }
            }
            case CHANNEL -> {
                if (code != CHANNEL_INFO || frame.length < CHANNEL_INFO_BYTES || unsigned(frame[1]) != nextChannel) return;
                readChannel(frame);
                finishCommand();
                nextChannel++;
                queryNextChannel();
            }
            case DRAIN -> receiveQueuedMessage(code, frame);
            case BATTERY -> {
                if (code != BATTERY_AND_STORAGE || frame.length < 3) return;
                finishCommand();
                events.health(batteryAndStorage(frame));
                runWork();
            }
            case SEND_DIRECT -> {
                if (code != SENT || frame.length < 10) return;
                int ack = readInt(frame, 2);
                long suggestedTimeout = Integer.toUnsignedLong(readInt(frame, 6));
                removeExpiredAcks();
                long sendId = sendingId;
                if (ack != 0) {
                    long wait = Math.min(MAX_ACK_WAIT_MS, Math.max(1_000, suggestedTimeout));
                    expectedAcks.put(ack, new AckWait(SystemClock.elapsedRealtime() + wait, sendId));
                    handler.postDelayed(ackExpiry, wait + 500);
                }
                finishCommand();
                events.notice(() -> Text.t("text_mc_direct_accepted", "MeshCore radio accepted the direct message."));
                events.delivery(sendId, ack != 0 ? SENT : FAILED);
                runWork();
            }
            case SEND_CHANNEL -> {
                if (code != OK) return;
                finishCommand();
                events.notice(() -> Text.t("text_mc_channel_accepted", "MeshCore radio accepted the channel message."));
                events.delivery(sendingId, SENT);
                runWork();
            }
            case SETUP_RADIO, SETUP_NAME -> {
                if (code != OK) return;
                finishCommand();
                runWork();
            }
            case SETUP_READ -> {
                if (code != SELF_INFO || frame.length < 4 + PUBLIC_KEY_BYTES) return;
                readSelfInfo(frame);
                finishCommand();
                if (events != null) events.setupChanged();
                runWork();
            }
            case JOIN_CHECK -> {
                if (code != CHANNEL_INFO || frame.length < CHANNEL_INFO_BYTES || unsigned(frame[1]) != joiningSlot) return;
                readChannel(frame);
                if (!freeSlots.contains(joiningSlot)) {
                    // Something took the slot since the channels were last read: write nothing.
                    publishDestinations();
                    endJoin(() -> Text.t("text_join_slot_changed", "The channels on your radio changed. Try again."));
                    return;
                }
                // The radio shows the slot empty: nothing kept for an earlier channel there applies to the new one.
                if (events != null) events.channelRemoved("channel:" + joiningSlot);
                finishCommand();
                runWork();
            }
            case JOIN_SET -> {
                if (code != OK) return;
                finishCommand();
                runWork();
            }
            case JOIN_READ -> {
                if (code != CHANNEL_INFO || frame.length < CHANNEL_INFO_BYTES || unsigned(frame[1]) != joiningSlot) return;
                int slot = readChannel(frame);
                finishCommand();
                String name = joining;
                joining = null;
                joiningSlot = -1;
                publishDestinations();
                Destination added = channels.get(slot);
                if (events != null) {
                    events.notice(() -> added != null && added.label().equals(name)
                            ? Text.t("text_join_added", "Channel %1$s added to your radio.", name)
                            : Text.t("text_join_not_kept", "The radio did not keep the channel %1$s.", name));
                }
                runWork();
            }
            case LEAVE_CHECK -> {
                if (code != CHANNEL_INFO || frame.length < CHANNEL_INFO_BYTES || unsigned(frame[1]) != leavingSlot) return;
                readChannel(frame);
                Destination current = channels.get(leavingSlot);
                if (current == null || !current.label().equals(leaving)
                        || !java.util.Arrays.equals(channelSecrets.get(leavingSlot), leavingSecret)) {
                    // The slot no longer holds the channel the user picked: write nothing.
                    publishDestinations();
                    if (current == null && events != null) events.channelRemoved("channel:" + leavingSlot);
                    endLeave(() -> Text.t("text_join_slot_changed", "The channels on your radio changed. Try again."));
                    return;
                }
                finishCommand();
                runWork();
            }
            case LEAVE_SET -> {
                if (code != OK) return;
                finishCommand();
                runWork();
            }
            case LEAVE_READ -> {
                if (code != CHANNEL_INFO || frame.length < CHANNEL_INFO_BYTES || unsigned(frame[1]) != leavingSlot) return;
                readChannel(frame);
                finishCommand();
                String name = leaving;
                int slot = leavingSlot;
                leaving = null;
                leavingSlot = -1;
                leavingSecret = null;
                publishDestinations();
                boolean removed = !channels.containsKey(slot);
                if (events != null) {
                    if (removed) events.channelRemoved("channel:" + slot);
                    events.notice(() -> removed
                            ? Text.t("text_leave_removed", "Channel %1$s removed from your radio.", name)
                            : Text.t("text_leave_not_removed", "The radio still has the channel %1$s.", name));
                }
                runWork();
            }
            case CONTACT_ADD -> {
                if (code != OK) return;
                finishCommand();
                byte[] added = addingContact;
                addingContact = null;
                if (added != null && readContact(added)) {
                    publishDestinations();
                    Contact contact = contacts.get(hex(added, 1, PUBLIC_KEY_BYTES));
                    if (events != null && contact != null) {
                        events.notice(() -> Text.t("text_contact_added", "Contact %1$s added to your radio.", contact.destination().label()));
                    }
                }
                runWork();
            }
            case SETUP_ADVERT -> {
                if (code != OK) return;
                finishCommand();
                events.notice(() -> Text.t("text_mc_advert_sent", "MeshCore radio sent its advert."));
                runWork();
            }
        }
    }

    private byte[] selfInfo = new byte[0];

    private void readSelfInfo(byte[] frame) {
        selfInfo = frame.clone();
        if (frame.length >= SELF_NAME_OFFSET) {
            int nameLength = nulTerminatedLength(frame, SELF_NAME_OFFSET, ADVERT_NAME_BYTES);
            maxChannelTextBytes = MAX_TEXT_BYTES - nameLength - 2;
        }
        radioSetup = MeshCoreSetup.parseSelfInfo(frame, repeat);
    }

    /** RESP_CODE_CHANNEL_INFO: code, slot, name (32 bytes), secret (16 bytes). */
    private static final int CHANNEL_INFO_BYTES = 2 + ADVERT_NAME_BYTES + ChannelLink.MESHCORE_SECRET_BYTES;

    /** Records one slot from a channel info reply and returns the slot. */
    private int readChannel(byte[] frame) {
        int slot = unsigned(frame[1]);
        String name = readString(frame, 2, ADVERT_NAME_BYTES);
        byte[] secret = java.util.Arrays.copyOfRange(frame, 2 + ADVERT_NAME_BYTES, CHANNEL_INFO_BYTES);
        channels.remove(slot);
        channelSecrets.remove(slot);
        freeSlots.remove(slot);
        if (!name.trim().isEmpty()) {
            channels.put(slot, new Destination("channel:" + slot, name, true));
            channelSecrets.put(slot, secret);
        } else if (ChannelLink.allZero(secret)) {
            freeSlots.add(slot);
        }
        return slot;
    }

    /** Every named channel on the radio as a share link (0.2.5). */
    List<ChannelLink.Share> channelShares() {
        List<ChannelLink.Share> shares = new ArrayList<>();
        if (!ready) return shares;
        channels.forEach((slot, channel) -> {
            byte[] secret = channelSecrets.get(slot);
            if (secret != null && !ChannelLink.allZero(secret)) {
                shares.add(new ChannelLink.Share(channel.label(), ChannelLink.meshCore(channel.label(), secret)));
            }
        });
        return shares;
    }

    /**
     * What joining a link would do, without changing anything: the channel and the first free
     * slot it would take. Throws IllegalArgumentException or IllegalStateException with a message.
     */
    ChannelLink.Plan planJoin(ChannelLink.Offer offer) {
        if (!ready || link == null) throw new IllegalStateException(Text.t("text_mc_connecting", "The MeshCore radio is still connecting."));
        if (offer.network() != ChannelLink.Network.MESHCORE) {
            throw new IllegalArgumentException(Text.t("text_join_wrong_network", "This code is for a %1$s channel. Connect a %1$s radio to join it.", "Meshtastic"));
        }
        ChannelLink.Channel offered = offer.channels().get(0);
        for (Map.Entry<Integer, byte[]> entry : channelSecrets.entrySet()) {
            if (java.util.Arrays.equals(entry.getValue(), offered.key())) {
                throw new IllegalArgumentException(Text.t("text_join_already", "This channel is already on your radio."));
            }
        }
        if (freeSlots.isEmpty()) {
            throw new IllegalArgumentException(Text.t("text_join_no_slot", "Your radio has no free channel slot. Remove a channel in the %1$s app first.", "MeshCore"));
        }
        return new ChannelLink.Plan(List.of(offered), List.of(freeSlots.first()), null);
    }

    /**
     * Writes the channel to the first free slot (CMD_SET_CHANNEL), then reads that slot back. The
     * free slot comes from the channels read earlier, so the slot is read again first and the join
     * stops, with nothing written, if another app has put a channel there since.
     */
    void joinChannels(ChannelLink.Offer offer) {
        ChannelLink.Plan plan = planJoin(offer);
        if (joining != null || leaving != null || addingContact != null || !setupSteps.isEmpty() || isSetup(operation) || queuedSend != null) {
            throw new IllegalStateException(Text.t("text_mc_busy", "MeshCore is still processing a message. Try again shortly."));
        }
        ChannelLink.Channel channel = plan.add().get(0);
        int slot = plan.slots().get(0);
        byte[] set = setChannel(slot, channel.name(), channel.key());
        setupSteps.add(new SetupStep(Operation.JOIN_CHECK, new byte[] { GET_CHANNEL, (byte) slot }));
        setupSteps.add(new SetupStep(Operation.JOIN_SET, set));
        setupSteps.add(new SetupStep(Operation.JOIN_READ, new byte[] { GET_CHANNEL, (byte) slot }));
        joining = channel.name();
        joiningSlot = slot;
        runWork();
    }

    /** The named channels the user may leave (0.2.7): every one except slot 0, the primary (Public). */
    List<ChannelLink.Leavable> leavableChannels() {
        List<ChannelLink.Leavable> leavable = new ArrayList<>();
        if (!ready) return leavable;
        channels.forEach((slot, channel) -> {
            if (slot != 0) leavable.add(new ChannelLink.Leavable(slot, channel.label()));
        });
        return leavable;
    }

    /**
     * Removes one channel (0.2.7): CMD_SET_CHANNEL with an empty name and an all-zero secret, as
     * the MeshCore app does, then reads the slot back. The slot is read first, and the removal
     * stops, with nothing written, unless it still holds the channel the user picked.
     * Slot 0 is never removed. Nothing else changes.
     */
    void leaveChannel(int slot, String name) {
        if (!ready || link == null) throw new IllegalStateException(Text.t("text_mc_connecting", "The MeshCore radio is still connecting."));
        if (slot == 0) throw new IllegalArgumentException(Text.t("text_leave_primary", "The primary channel cannot be removed."));
        Destination channel = channels.get(slot);
        if (channel == null || !channel.label().equals(name)) {
            throw new IllegalArgumentException(Text.t("text_join_slot_changed", "The channels on your radio changed. Try again."));
        }
        if (joining != null || leaving != null || addingContact != null || !setupSteps.isEmpty() || isSetup(operation) || queuedSend != null) {
            throw new IllegalStateException(Text.t("text_mc_busy", "MeshCore is still processing a message. Try again shortly."));
        }
        byte[] clear = clearChannel(slot);
        setupSteps.add(new SetupStep(Operation.LEAVE_CHECK, new byte[] { GET_CHANNEL, (byte) slot }));
        setupSteps.add(new SetupStep(Operation.LEAVE_SET, clear));
        setupSteps.add(new SetupStep(Operation.LEAVE_READ, new byte[] { GET_CHANNEL, (byte) slot }));
        leaving = name;
        leavingSlot = slot;
        leavingSecret = channelSecrets.get(slot);
        runWork();
    }

    /** CMD_SET_CHANNEL with an empty name and an all-zero secret, which frees the slot. Never slot 0. */
    static byte[] clearChannel(int slot) {
        if (slot <= 0 || slot > 255) throw new IllegalArgumentException(Text.t("text_leave_primary", "The primary channel cannot be removed."));
        byte[] frame = new byte[CHANNEL_INFO_BYTES];
        frame[0] = SET_CHANNEL;
        frame[1] = (byte) slot;
        return frame;
    }

    /** CMD_SET_CHANNEL: command, slot, name (32 bytes, zero padded), secret (16 bytes). */
    static byte[] setChannel(int slot, String name, byte[] secret) {
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        if (!ChannelLink.validMeshCoreName(name) || secret.length != ChannelLink.MESHCORE_SECRET_BYTES) {
            throw new IllegalArgumentException(Text.t("text_channel_name_invalid", "The channel name in this code is empty or too long."));
        }
        byte[] frame = new byte[CHANNEL_INFO_BYTES];
        frame[0] = SET_CHANNEL;
        frame[1] = (byte) slot;
        System.arraycopy(nameBytes, 0, frame, 2, nameBytes.length);
        System.arraycopy(secret, 0, frame, 2 + ADVERT_NAME_BYTES, secret.length);
        return frame;
    }

    /** This radio as a contact link (0.2.6): its advert name, public key and advert type; null before it is ready. */
    String contactShare() {
        if (!ready || selfInfo.length < SELF_NAME_OFFSET) return null;
        byte[] publicKey = java.util.Arrays.copyOfRange(selfInfo, 4, 4 + PUBLIC_KEY_BYTES);
        String name = readString(selfInfo, SELF_NAME_OFFSET, ADVERT_NAME_BYTES);
        int type = unsigned(selfInfo[1]);
        if (ChannelLink.allZero(publicKey) || !ContactLink.validMeshCoreName(name)
                || type < ContactLink.MESHCORE_TYPE_MIN || type > ContactLink.MESHCORE_TYPE_MAX) return null;
        return ContactLink.meshCore(name, publicKey, type);
    }

    /**
     * Checks a contact can be added, without changing anything. A contact the radio already has is
     * refused, because an update would reset the route the radio learned for it.
     * Throws IllegalArgumentException or IllegalStateException with a message.
     */
    void checkContact(ContactLink.Contact contact) {
        if (!ready || link == null) throw new IllegalStateException(Text.t("text_mc_connecting", "The MeshCore radio is still connecting."));
        if (contact.network() != ContactLink.Network.MESHCORE) {
            throw new IllegalArgumentException(Text.t("text_contact_wrong_network", "This code is for a %1$s contact. Connect a %1$s radio to add it.", "Meshtastic"));
        }
        if (selfInfo.length >= 4 + PUBLIC_KEY_BYTES
                && java.util.Arrays.equals(java.util.Arrays.copyOfRange(selfInfo, 4, 4 + PUBLIC_KEY_BYTES), contact.publicKey())) {
            throw new IllegalArgumentException(Text.t("text_contact_self", "This code is for your own radio."));
        }
        if (contacts.containsKey(ChannelLink.hex(contact.publicKey()))) {
            throw new IllegalArgumentException(Text.t("text_contact_already", "This contact is already on your radio."));
        }
    }

    /** Adds the contact with CMD_ADD_UPDATE_CONTACT; the radio's OK adds it to the list here too. */
    void addContact(ContactLink.Contact contact) {
        checkContact(contact);
        if (addingContact != null || joining != null || leaving != null || !setupSteps.isEmpty() || isSetup(operation) || queuedSend != null) {
            throw new IllegalStateException(Text.t("text_mc_busy", "MeshCore is still processing a message. Try again shortly."));
        }
        addingContact = addContactFrame(contact.name(), contact.publicKey(), contact.type());
        setupSteps.add(new SetupStep(Operation.CONTACT_ADD, addingContact));
        runWork();
    }

    /**
     * CMD_ADD_UPDATE_CONTACT, laid out like the contact record: command, public key (32), type,
     * flags (0), out path length (-1: no route yet, so the radio floods until it learns one),
     * out path (64, empty), advert name (32, zero padded), last advert time (0: not heard yet).
     */
    static byte[] addContactFrame(String name, byte[] publicKey, int type) {
        if (!ContactLink.validMeshCoreName(name)) throw ContactLink.badName();
        if (publicKey.length != PUBLIC_KEY_BYTES || ChannelLink.allZero(publicKey)) throw ContactLink.badKey();
        if (type < ContactLink.MESHCORE_TYPE_MIN || type > ContactLink.MESHCORE_TYPE_MAX) throw ContactLink.badType();
        byte[] frame = new byte[ADD_CONTACT_BYTES];
        frame[0] = ADD_UPDATE_CONTACT;
        System.arraycopy(publicKey, 0, frame, 1, PUBLIC_KEY_BYTES);
        frame[1 + PUBLIC_KEY_BYTES] = (byte) type;
        frame[1 + PUBLIC_KEY_BYTES + 2] = (byte) -1;
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(nameBytes, 0, frame, CONTACT_NAME_OFFSET, nameBytes.length);
        return frame;
    }

    private void endContactAdd(Supplier<String> reason) {
        setupSteps.removeIf(step -> step.operation() == Operation.CONTACT_ADD);
        addingContact = null;
        finishCommand();
        if (events != null) events.notice(reason);
        runWork();
    }

    private void endLeave(Supplier<String> reason) {
        setupSteps.removeIf(step -> step.operation() == Operation.LEAVE_SET || step.operation() == Operation.LEAVE_READ);
        leaving = null;
        leavingSlot = -1;
        leavingSecret = null;
        finishCommand();
        if (events != null) events.notice(reason);
        runWork();
    }

    private void endJoin(Supplier<String> reason) {
        setupSteps.removeIf(step -> step.operation() == Operation.JOIN_SET || step.operation() == Operation.JOIN_READ);
        joining = null;
        joiningSlot = -1;
        finishCommand();
        if (events != null) events.notice(reason);
        runWork();
    }


    private void queryNextChannel() {
        if (nextChannel < channelCount) {
            command(Operation.CHANNEL, new byte[] { GET_CHANNEL, (byte) nextChannel });
            return;
        }
        ready = true;
        waitingMessages = true;
        batteryDue = true;
        publishDestinations();
        if (events != null) events.ready();
        runWork();
        if (ready) handler.postDelayed(poll, POLL_INTERVAL_MS);
    }

    private void pollMessages() {
        if (!ready) return;
        removeExpiredAcks();
        waitingMessages = true;
        if (++pollsSinceBattery >= BATTERY_EVERY_POLLS) {
            pollsSinceBattery = 0;
            batteryDue = true;
        }
        runWork();
        if (ready) handler.postDelayed(poll, POLL_INTERVAL_MS);
    }

    private void runWork() {
        if (!ready || operation != null) return;
        if (!setupSteps.isEmpty()) {
            SetupStep step = setupSteps.poll();
            command(step.operation(), step.frame());
            return;
        }
        if (queuedSend != null) {
            Outgoing outgoing = queuedSend;
            queuedSend = null;
            if (destinationIsCurrent(outgoing.destination())) {
                sendMessage(outgoing);
                return;
            }
            events.notice(() -> Text.t("text_mc_destination_changed", "MeshCore destination changed before the message could be sent."));
            events.delivery(outgoing.sendId(), FAILED);
        }
        if (batteryDue && !batteryUnsupported && ready && operation == null) {
            batteryDue = false;
            command(Operation.BATTERY, new byte[] { GET_BATTERY_AND_STORAGE });
            return;
        }
        if (waitingMessages && ready && operation == null) {
            waitingMessages = false;
            command(Operation.DRAIN, new byte[] { SYNC_NEXT_MESSAGE });
        }
    }

    private void sendMessage(Outgoing outgoing) {
        sendingId = outgoing.sendId();
        lastSendTimestamp = Math.max(System.currentTimeMillis() / 1_000, lastSendTimestamp + 1);
        Destination destination = outgoing.destination();
        if (destination.channel()) {
            int slot = Integer.parseInt(destination.id().substring("channel:".length()));
            byte[] frame = ByteBuffer.allocate(CHANNEL_TEXT_HEADER + outgoing.text().length).order(ByteOrder.LITTLE_ENDIAN)
                    .put(SEND_CHANNEL).put((byte) 0).put((byte) slot)
                    .putInt((int) lastSendTimestamp).put(outgoing.text()).array();
            command(Operation.SEND_CHANNEL, frame);
        } else {
            Contact contact = contacts.get(destination.id());
            byte[] frame = ByteBuffer.allocate(DIRECT_TEXT_HEADER + outgoing.text().length)
                    .order(ByteOrder.LITTLE_ENDIAN).put(SEND_DIRECT).put((byte) 0).put((byte) 0)
                    .putInt((int) lastSendTimestamp).put(contact.wirePrefix()).put(outgoing.text()).array();
            command(Operation.SEND_DIRECT, frame);
        }
    }

    private void receiveQueuedMessage(int code, byte[] frame) {
        if (code == NO_MORE_MESSAGES) {
            finishCommand();
            runWork();
            return;
        }
        if (code != DIRECT_MESSAGE && code != DIRECT_MESSAGE_V3
                && code != CHANNEL_MESSAGE && code != CHANNEL_MESSAGE_V3 && code != CHANNEL_DATA) return;
        finishCommand();
        waitingMessages = true;
        switch (code) {
            case DIRECT_MESSAGE -> receiveDirect(frame, 1);
            case DIRECT_MESSAGE_V3 -> receiveDirect(frame, 4);
            case CHANNEL_MESSAGE -> receiveChannel(frame, 1);
            case CHANNEL_MESSAGE_V3 -> receiveChannel(frame, 4);
            case CHANNEL_DATA -> { /* Drain binary datagrams without presenting them as text. */ }
        }
        runWork();
    }

    private void receiveDirect(byte[] frame, int offset) {
        int textTypeOffset = offset + KEY_PREFIX_BYTES + 1;
        int timestampOffset = textTypeOffset + 1;
        int textOffset = timestampOffset + 4;
        if (frame.length <= textOffset) return;
        int textType = unsigned(frame[textTypeOffset]);
        if (textType == 2) textOffset += 4; // Signed text has a four-byte prefix.
        else if (textType != 0) return;
        if (frame.length <= textOffset) return;
        String body = readString(frame, textOffset, frame.length - textOffset);
        if (body.isEmpty()) return;
        String prefix = hex(frame, offset, KEY_PREFIX_BYTES);
        Contact contact = uniqueContact(prefix);
        Destination replyTo = contact != null && contact.chat() ? contact.destination() : null;
        String senderId = contact == null ? null : contact.destination().id();
        long time = Integer.toUnsignedLong(readInt(frame, timestampOffset)) * 1_000;
        events.message(replyTo, senderId, replyTo == null ? Text.t("text_mc_contact", "Contact %1$s", prefix) : replyTo.label(), body, time);
    }

    private void receiveChannel(byte[] frame, int offset) {
        int timestampOffset = offset + 3;
        int textOffset = timestampOffset + 4;
        if (frame.length <= textOffset || frame[offset + 2] != 0) return;
        int slot = unsigned(frame[offset]);
        Destination replyTo = channels.get(slot);
        String text = readString(frame, textOffset, frame.length - textOffset);
        if (text.isEmpty()) return;
        // Firmware prepends the sender's advertised name and a colon to channel text.
        // Channel names are display labels, as MeshCore group frames carry no sender key.
        int separator = text.indexOf(": ");
        String senderName = separator > 0 ? text.substring(0, separator) : "";
        String author = senderName.trim().isEmpty() ? UNKNOWN_CHANNEL_SENDER : senderName;
        String body = separator > 0 ? text.substring(separator + 2) : text;
        long time = Integer.toUnsignedLong(readInt(frame, timestampOffset)) * 1_000;
        events.message(replyTo, null, author, body, time);
    }

    private boolean readContact(byte[] frame) {
        if (frame.length < CONTACT_NAME_OFFSET + ADVERT_NAME_BYTES) return false;
        String key = hex(frame, 1, PUBLIC_KEY_BYTES);
        String prefix = hex(frame, 1, KEY_PREFIX_BYTES);
        String label = readString(frame, CONTACT_NAME_OFFSET, ADVERT_NAME_BYTES);
        boolean chat = unsigned(frame[1 + PUBLIC_KEY_BYTES]) == CHAT_CONTACT;
        Destination destination = new Destination(key, label.trim().isEmpty() ? Text.t("text_mc_contact", "Contact %1$s", prefix) : label, false);
        byte[] wirePrefix = new byte[KEY_PREFIX_BYTES];
        System.arraycopy(frame, 1, wirePrefix, 0, KEY_PREFIX_BYTES);
        contacts.put(key, new Contact(destination, prefix, wirePrefix, chat));
        nodes.put(key, contactNode(frame, key, prefix, destination.label()));
        return true;
    }

    /**
     * RESP_CODE_BATT_AND_STORAGE: battery millivolts (uint16), then storage used and total in KB
     * (uint32 each) on firmware that reports them.
     */
    static Health batteryAndStorage(byte[] frame) {
        int millivolts = (frame[1] & 0xff) | (frame[2] & 0xff) << 8;
        Long used = null;
        Long total = null;
        if (frame.length >= 11) {
            used = Integer.toUnsignedLong(readInt(frame, 3));
            total = Integer.toUnsignedLong(readInt(frame, 7));
            if (total == 0) {
                used = null;
                total = null;
            }
        }
        return new Health(null, millivolts > 0 ? millivolts : null, false, null, null, null, used, total);
    }

    /**
     * The contact as a node: its type, the path length the radio keeps for it (0xFF = not known yet,
     * sent by flood; else the hop count in the low 6 bits and the size of each path entry, less one,
     * in the top 2, where 3 is reserved) and when the radio last updated it. MeshCore keeps no signal per contact.
     */
    static Node contactNode(byte[] frame, String key, String prefix, String name) {
        int type = unsigned(frame[1 + PUBLIC_KEY_BYTES]);
        int kind = type >= Node.COMPANION && type <= Node.SENSOR ? type : Node.COMPANION;
        int pathLength = unsigned(frame[1 + PUBLIC_KEY_BYTES + 2]);
        Integer hops = pathLength >> 6 != 3 ? pathLength & 63 : null;
        // Prefer when the radio last updated the contact, then the advert's own time; the radio's
        // clock can be unset, so keep only times that make sense.
        long millis = contactTime(frame, CONTACT_UPDATED_OFFSET);
        if (millis == 0) millis = contactTime(frame, CONTACT_ADVERT_TIME_OFFSET);
        return new Node(key, name, prefix.substring(0, Math.min(8, prefix.length())), kind, millis, null, hops);
    }

    private static long contactTime(byte[] frame, int offset) {
        if (frame.length < offset + 4) return 0;
        long seconds = Integer.toUnsignedLong(readInt(frame, offset));
        long millis = seconds * 1000L;
        return seconds < 1_577_836_800L || millis > System.currentTimeMillis() + 86_400_000L ? 0 : millis;
    }

    private void publishDestinations() {
        List<Destination> items = new ArrayList<>(channels.values());
        for (Contact contact : contacts.values()) {
            if (contact.chat() && uniqueContact(contact.prefix()) == contact) items.add(contact.destination());
        }
        events.destinations(List.copyOf(items));
        events.nodes(List.copyOf(nodes.values()));
    }

    private Contact uniqueContact(String prefix) {
        Contact match = null;
        for (Contact contact : contacts.values()) {
            if (!contact.prefix().equals(prefix)) continue;
            if (match != null) return null;
            match = contact;
        }
        return match;
    }

    private void validateDestination(Destination destination) {
        if (!destinationIsCurrent(destination)) {
            throw new IllegalArgumentException(Text.t("text_mc_choose_channel_contact", "Choose an available MeshCore channel or contact."));
        }
    }

    private boolean destinationIsCurrent(Destination destination) {
        if (destination.channel()) return channels.containsValue(destination);
        Contact contact = contacts.get(destination.id());
        return contact != null && contact.chat() && contact.destination().equals(destination)
                && uniqueContact(contact.prefix()) == contact;
    }

    private void acknowledge(byte[] frame) {
        if (frame.length < 9) return;
        removeExpiredAcks();
        AckWait wait = expectedAcks.remove(readInt(frame, 1));
        if (wait != null) {
            events.notice(() -> Text.t("text_mc_recipient_ack", "The MeshCore recipient acknowledged a direct message."));
            events.delivery(wait.sendId(), DELIVERED);
        }
    }

    private void removeExpiredAcks() {
        long now = SystemClock.elapsedRealtime();
        Iterator<AckWait> expiry = expectedAcks.values().iterator();
        while (expiry.hasNext()) {
            AckWait wait = expiry.next();
            if (wait.expiresAt() < now) {
                expiry.remove();
                // No confirmation within the radio's own estimate: report it so it can be resent.
                if (events != null) events.delivery(wait.sendId(), FAILED);
            }
        }
    }

    private void commandRejected(int error) {
        // The texts are built when shown, after these fields have moved on.
        Operation current = operation;
        boolean repeats = repeat == Boolean.TRUE;
        if (operation == Operation.SETUP_RADIO && error == 6) {
            setupFailed(() -> repeats
                    ? Text.t("text_mc_repeat_refused", "The radio refused these settings. It repeats messages for others, and this frequency is not allowed for repeating. Turn off repeat in the MeshCore app first.")
                    : Text.t("text_mc_radio_refused", "The radio refused these radio settings (error 6)."));
        } else if (isSetup(operation)) {
            setupFailed(() -> Text.t("text_setup_command_refused", "The radio refused the %1$s command (error %2$d).", operationLabel(current), error));
        } else if (operation == Operation.JOIN_CHECK && error == NOT_FOUND) {
            // The radio does not offer this slot (as at connect, where such a slot is not counted
            // as free): write nothing, and let the next try take another slot.
            freeSlots.remove(joiningSlot);
            endJoin(() -> Text.t("text_join_slot_changed", "The channels on your radio changed. Try again."));
        } else if (operation == Operation.JOIN_CHECK || operation == Operation.JOIN_SET || operation == Operation.JOIN_READ) {
            endJoin(() -> Text.t("text_join_refused", "The radio refused the channel (error %1$d).", error));
        } else if ((operation == Operation.LEAVE_CHECK || operation == Operation.LEAVE_READ) && error == NOT_FOUND) {
            // Some firmware answers a cleared slot as not found: the channel is gone. Before the
            // write that means the channels changed; after it, that the removal worked.
            byte[] empty = new byte[CHANNEL_INFO_BYTES];
            empty[0] = (byte) CHANNEL_INFO;
            empty[1] = (byte) leavingSlot;
            acceptResponse(CHANNEL_INFO, empty);
        } else if (operation == Operation.LEAVE_CHECK || operation == Operation.LEAVE_SET || operation == Operation.LEAVE_READ) {
            endLeave(() -> Text.t("text_leave_refused", "The radio refused to remove the channel (error %1$d).", error));
        } else if (operation == Operation.CONTACT_ADD) {
            endContactAdd(() -> error == TABLE_FULL
                    ? Text.t("text_contact_full", "Your radio’s contact list is full. Remove a contact in the %1$s app first.", "MeshCore")
                    : Text.t("text_contact_refused", "The radio refused the contact (error %1$d).", error));
        } else if (operation == Operation.CHANNEL && error == NOT_FOUND) {
            finishCommand();
            nextChannel++;
            queryNextChannel();
        } else if (operation == Operation.BATTERY) {
            // An older radio without this command: stop asking.
            batteryUnsupported = true;
            finishCommand();
            runWork();
        } else if (operation == Operation.SEND_DIRECT || operation == Operation.SEND_CHANNEL) {
            finishCommand();
            events.notice(() -> Text.t("text_mc_message_rejected", "MeshCore radio rejected the message (error %1$d).", error));
            events.delivery(sendingId, FAILED);
            runWork();
        } else {
            fail(() -> Text.t("text_mc_command_rejected", "MeshCore radio rejected the %1$s command (error %2$d).", operationLabel(current), error));
        }
    }

    private void command(Operation next, byte[] frame) {
        operation = next;
        refreshDeadline();
        try {
            link.write(frame);
        } catch (IllegalStateException | IllegalArgumentException exception) {
            fail(() -> Text.t("text_mc_command_not_sent", "Could not send the MeshCore %1$s command.", operationLabel(next)));
        }
    }

    private void refreshDeadline() {
        handler.removeCallbacks(deadline);
        handler.postDelayed(deadline, COMMAND_TIMEOUT_MS);
    }

    private void finishCommand() {
        handler.removeCallbacks(deadline);
        operation = null;
    }

    private void commandTimedOut() {
        Operation current = operation;
        if (isSetup(operation)) {
            setupFailed(() -> Text.t("text_setup_no_answer", "The radio did not answer the %1$s command.", operationLabel(current)));
            return;
        }
        if (operation == Operation.JOIN_CHECK || operation == Operation.JOIN_SET || operation == Operation.JOIN_READ) {
            endJoin(() -> Text.t("text_join_no_answer", "The radio did not answer while adding the channel."));
            return;
        }
        if (operation == Operation.LEAVE_CHECK || operation == Operation.LEAVE_SET || operation == Operation.LEAVE_READ) {
            endLeave(() -> Text.t("text_leave_no_answer", "The radio did not answer while removing the channel."));
            return;
        }
        if (operation == Operation.CONTACT_ADD) {
            endContactAdd(() -> Text.t("text_contact_no_answer", "The radio did not answer while adding the contact."));
            return;
        }
        if (operation == Operation.BATTERY) {
            batteryUnsupported = true;
            finishCommand();
            runWork();
            return;
        }
        if (operation != null) fail(() -> Text.t("text_mc_no_response", "MeshCore radio did not respond to the %1$s command.", operationLabel(current)));
    }

    private static String operationLabel(Operation operation) {
        return switch (operation) {
            case START -> Text.t("text_mc_op_start", "app start");
            case DEVICE, BATTERY -> Text.t("text_mc_op_device", "device information");
            case CONTACTS -> Text.t("text_mc_op_contacts", "contact list");
            case CHANNEL -> Text.t("text_mc_op_channel", "channel lookup");
            case DRAIN -> Text.t("text_mc_op_drain", "message retrieval");
            case SEND_DIRECT, SEND_CHANNEL -> Text.t("text_mc_op_send", "send message");
            case SETUP_RADIO -> Text.t("text_mc_op_radio", "radio settings");
            case SETUP_NAME -> Text.t("text_mc_op_name", "name");
            case SETUP_ADVERT -> Text.t("text_mc_op_advert", "advert");
            case SETUP_READ -> Text.t("text_mc_op_read", "settings read-back");
            case JOIN_CHECK, JOIN_SET, JOIN_READ -> Text.t("text_mc_op_join", "add channel");
            case LEAVE_CHECK, LEAVE_SET, LEAVE_READ -> Text.t("text_mc_op_leave", "remove channel");
            case CONTACT_ADD -> Text.t("text_mc_op_contact", "add contact");
        };
    }

    private void fail(Supplier<String> information) {
        Events listener = events;
        close();
        if (listener != null) listener.failed(information);
    }

    private static int unsigned(byte value) { return Byte.toUnsignedInt(value); }

    private static int readInt(byte[] data, int offset) {
        return ByteBuffer.wrap(data, offset, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }

    private static String readString(byte[] data, int offset, int maximum) {
        return new String(data, offset, nulTerminatedLength(data, offset, maximum), StandardCharsets.UTF_8);
    }

    private static int nulTerminatedLength(byte[] data, int offset, int maximum) {
        int end = Math.min(offset + maximum, data.length);
        int cursor = offset;
        while (cursor < end && data[cursor] != 0) cursor++;
        return cursor - offset;
    }

    private static String hex(byte[] data, int offset, int length) {
        StringBuilder text = new StringBuilder(length * 2);
        for (int i = offset; i < offset + length; i++) {
            int value = unsigned(data[i]);
            text.append(Character.forDigit(value >>> 4, 16));
            text.append(Character.forDigit(value & 0xF, 16));
        }
        return text.toString();
    }
}
