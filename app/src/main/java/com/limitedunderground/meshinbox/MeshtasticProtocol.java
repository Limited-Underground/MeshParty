package com.limitedunderground.meshinbox;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

/** The messaging and first-time setup subset of Meshtastic's BLE PhoneAPI (ToRadio and FromRadio). */
final class MeshtasticProtocol implements RadioProtocol {
    private static final UUID SERVICE = UUID.fromString("6ba1b218-15a8-461f-9fa8-5dcae273eafd");
    private static final UUID TO_RADIO = UUID.fromString("f75c76d2-129e-4dad-a1dd-7866124401e7");
    private static final UUID FROM_RADIO = UUID.fromString("2c55e69e-4993-11ed-b878-0242ac120002");
    private static final UUID FROM_NUM = UUID.fromString("ed9da18c-a800-4f66-a670-aa7547e34453");

    private static final long BROADCAST = 0xffffffffL;
    private static final int TEXT_MESSAGE = 1;
    private static final int NODE_INFO = 4;
    private static final int ROUTING = 5;
    private static final int ADMIN = 6;
    private static final int TELEMETRY = 67;
    private static final int TRACEROUTE = 70;
    private static final int POWERED = 101;
    private static final int LORA_CONFIG_TYPE = 5;
    private static final int ADMIN_BAD_SESSION_KEY = 36;
    /** Channel slots on a Meshtastic radio; slot 0 is the primary channel. */
    static final int MAX_CHANNELS = 8;
    private static final int ROLE_SECONDARY = 2;
    private static final int ROLE_DISABLED = 0;
    private static final int MAX_RETRANSMIT = 5;
    private static final int NO_RESPONSE = 8;
    /** What a radio writes in a route for a signal it does not know. */
    private static final int UNKNOWN_SNR = -128;
    // Leave space for protobuf and public-key encryption overhead on the air.
    private static final int TEXT_LIMIT = 200;
    private static final byte[] EMPTY_PUBLIC_KEY = new byte[32];
    private static final String[] PRESET_NAMES = {"LongFast", "LongSlow", "VeryLongSlow", "MediumSlow",
            "MediumFast", "ShortSlow", "ShortFast", "LongModerate", "ShortTurbo", "LongTurbo",
            "LiteFast", "LiteSlow", "NarrowFast", "NarrowSlow", "TinyFast", "TinySlow", "MediumTurbo"};

    private final SecureRandom random = new SecureRandom();
    private final Map<Integer, Channel> channels = new TreeMap<>();
    private final Map<Long, Peer> peers = new LinkedHashMap<>();
    private final Map<Long, Heard> heard = new LinkedHashMap<>();
    private List<Node> advertisedNodes = List.of();
    private Health health;
    private final Map<String, Route> routes = new LinkedHashMap<>();
    private final Map<Long, Route> pending = new LinkedHashMap<>();
    private List<Destination> advertised = List.of();
    private final Set<Long> adminRequests = new HashSet<>();
    private final Map<Integer, MeshtasticSetup.RegionRule> regionRules = new HashMap<>();

    private enum SetupStep { IDLE, AWAITING_KEY, SENT }
    private enum JoinStep { IDLE, AWAITING_KEY, READBACK }
    private enum ContactStep { IDLE, AWAITING_KEY, SENT }

    private Link link;
    private Events events;
    private long configurationNonce;
    private long ownNode;
    private boolean ready;
    private boolean reading;
    private boolean readAgain;
    private String presetName;
    private byte[] loraConfig;
    private byte[] ownUser = new byte[0];
    private byte[] sessionKey = new byte[0];
    private SetupStep setupStep = SetupStep.IDLE;
    private MeshtasticSetup.Request setupRequest;
    private JoinStep joinStep = JoinStep.IDLE;
    /** Admin requests sent for the current join; only their errors end it. */
    private final Set<Long> joinRequests = new HashSet<>();
    /** Target slots still to be confirmed free just before writing. */
    private final Set<Integer> joinChecks = new HashSet<>();
    /** Channels to write once the radio has sent a session key, by slot. */
    private final Map<Integer, ChannelLink.Channel> joinWrites = new TreeMap<>();
    /** The channel being removed (0.2.7): its slot, name and key as the user picked it, and the admin requests sent for it. */
    private JoinStep leaveStep = JoinStep.IDLE;
    private int leaveSlot = -1;
    private String leaveName;
    private byte[] leaveKey;
    private final Set<Long> leaveRequests = new HashSet<>();
    /** Counts removals, so a timer from an earlier one cannot end a later one. */
    private long leaveGeneration;
    /** The contact being added (0.2.6) and the admin requests sent for it. */
    private ContactStep contactStep = ContactStep.IDLE;
    private ContactLink.Contact addingContact;
    private final Set<Long> contactRequests = new HashSet<>();
    private long contactAddRequest;
    /** The last route check (0.2.10) and its request; a late answer still counts until the next check. */
    private RouteCheck routeCheck;
    private long routeRequest;
    private long routeTarget;

    @Override public UUID serviceId() { return SERVICE; }
    @Override public UUID writeId() { return TO_RADIO; }
    @Override public UUID readId() { return FROM_RADIO; }
    @Override public UUID notifyId() { return FROM_NUM; }
    @Override public boolean framesInNotifications() { return false; }

    @Override
    public void open(Link link, Events events) {
        close();
        this.link = link;
        this.events = events;
        // A nonce outside the two reserved staged-handshake values requests the
        // full configuration and node database in a single pass.
        do {
            configurationNonce = Integer.toUnsignedLong(random.nextInt());
        } while (configurationNonce == 0 || configurationNonce == 69420 || configurationNonce == 69421);
        link.write(new ProtoWriter().varintField(3, configurationNonce).bytes());
        onAvailable();
    }

    @Override
    public void close() {
        link = null;
        events = null;
        configurationNonce = 0;
        ownNode = 0;
        ready = false;
        reading = false;
        readAgain = false;
        presetName = null;
        loraConfig = null;
        ownUser = new byte[0];
        sessionKey = new byte[0];
        setupStep = SetupStep.IDLE;
        setupRequest = null;
        joinStep = JoinStep.IDLE;
        joinWrites.clear();
        joinRequests.clear();
        joinChecks.clear();
        clearLeave();
        contactStep = ContactStep.IDLE;
        addingContact = null;
        contactRequests.clear();
        contactAddRequest = 0;
        routeCheck = null;
        routeRequest = 0;
        routeTarget = 0;
        adminRequests.clear();
        regionRules.clear();
        channels.clear();
        peers.clear();
        heard.clear();
        advertisedNodes = List.of();
        health = null;
        routes.clear();
        pending.clear();
        advertised = List.of();
    }

    @Override
    public void onAvailable() {
        if (link == null) return;
        if (reading) {
            // A wake may race an in-flight empty read. Recheck once after it.
            readAgain = true;
            return;
        }
        reading = true;
        link.read();
    }

    @Override
    public void onBytes(byte[] frame) {
        if (link == null || !reading) return;
        if (frame.length == 0) {
            reading = false;
            if (readAgain) {
                readAgain = false;
                onAvailable();
            }
            return;
        }
        try {
            receive(Proto.parse(frame));
        } catch (MalformedProtobuf ignored) {
            events.notice(() -> Text.t("text_mt_unreadable", "Meshtastic returned an unreadable packet."));
        }
        if (link != null) link.read();
    }

    private void receive(Proto frame) throws MalformedProtobuf {
        if (frame.number(8) != 0) {
            fail(() -> Text.t("text_mt_restarted", "The Meshtastic radio restarted."));
            return;
        }
        if (frame.contains(18)) {
            long lockdown = frame.message(18).number(1);
            if (lockdown != 3 && lockdown != 5) {
                fail(() -> Text.t("text_mt_lockdown", "This Meshtastic radio requires a compatible authenticated client."));
            }
            return;
        }
        if (!ready && frame.contains(3)) {
            ownNode = frame.message(3).number(1);
        } else if (frame.contains(19)) {
            readRegionRules(frame.binary(19));
        } else if (frame.contains(4)) {
            Proto node = frame.message(4);
            long number = node.number(1);
            if (node.contains(2)) {
                if (number == ownNode) ownUser = node.binary(2);
                updatePeer(number, node.message(2), (int) node.number(7), node.number(11) != 0);
            }
            readNodeInfo(number, node);
            if (number == ownNode && node.contains(6)) readDeviceMetrics(node.message(6));
        } else if (frame.contains(5)) {
            Proto configuration = frame.message(5);
            if (configuration.contains(6)) updateLora(configuration.binary(6));
        } else if (frame.contains(10)) {
            updateChannel(frame.message(10));
        } else if (!ready && frame.number(7) == configurationNonce) {
            if (!isNode(ownNode)) {
                fail(() -> Text.t("text_mt_no_node", "The Meshtastic radio did not report a usable local node."));
                return;
            }
            ready = true;
            publishDestinations();
            publishNodes();
            if (health != null) events.health(health);
            if (link != null) events.ready();
        } else if (ready && frame.contains(2)) {
            receivePacket(frame.message(2));
        } else if (ready && frame.contains(11)) {
            Proto queue = frame.message(11);
            long packetId = queue.number(4);
            if (queue.number(1) != 0 && pending.remove(packetId) != null) {
                events.notice(() -> Text.t("text_mt_queue_rejected", "The Meshtastic radio rejected a queued message."));
                events.delivery(packetId, FAILED);
            } else if (queue.number(1) == 0 && pending.containsKey(packetId)) {
                events.delivery(packetId, SENT);
            } else if (queue.number(1) != 0 && isWaitingRoute(packetId)) {
                endRoute(RouteCheck.REFUSED, queue.number(1));
            }
        }
    }

    private void fail(Supplier<String> message) {
        Events callback = events;
        close();
        callback.failed(message);
    }

    private void updateChannel(Proto channel) throws MalformedProtobuf {
        long index = channel.number(1);
        long role = channel.number(3);
        if (index < 0 || index > 255) return;

        if ((role == 1 || role == 2) && channel.contains(2)) {
            byte[] settings = channel.binary(2);
            Proto parsed = Proto.parse(settings);
            channels.put((int) index, new Channel(parsed.string(3), role == 1, parsed.binary(2), settings));
        } else {
            channels.remove((int) index);
        }
        if (ready) publishDestinations();
    }

    private void updatePeer(long number, Proto user, int channel, boolean ignored) {
        if (!isNode(number)) return;
        String label = user.string(2);
        if (label.trim().isEmpty()) label = user.string(3);
        if (label.trim().isEmpty()) label = nodeLabel(number);
        byte[] publicKey = user.binary(8);
        if (publicKey.length != EMPTY_PUBLIC_KEY.length || Arrays.equals(publicKey, EMPTY_PUBLIC_KEY)) {
            publicKey = null;
        }
        peers.put(number, new Peer(label, channel, ignored || user.number(9) != 0,
                user.number(6) != 0, publicKey));
        if (ready) {
            publishDestinations();
            publishNodes();
        }
    }

    /** DeviceMetrics: battery_level 1 (101 = external power), voltage 2, channel_utilization 3,
     *  air_util_tx 4, uptime_seconds 5. */
    private void readDeviceMetrics(Proto metrics) {
        Integer battery = null;
        boolean powered = false;
        if (metrics.contains(1)) {
            long level = metrics.number(1);
            if (level > 100) powered = level == POWERED;
            else battery = (int) level;
        }
        Integer millivolts = metrics.contains(2)
                ? Math.round(Float.intBitsToFloat((int) metrics.number(2)) * 1000f) : null;
        if (millivolts != null && millivolts <= 0) millivolts = null;
        Float channel = metrics.contains(3) ? Float.intBitsToFloat((int) metrics.number(3)) : null;
        Float air = metrics.contains(4) ? Float.intBitsToFloat((int) metrics.number(4)) : null;
        Long uptime = metrics.contains(5) ? metrics.number(5) : null;
        Health next = new Health(battery, millivolts, powered, channel, air, uptime, null, null);
        if (next.equals(health)) return;
        health = next;
        if (ready) events.health(health);
    }

    /** Last heard, signal and hops from the radio's node database (NodeInfo fields 4, 5 and 9). */
    private void readNodeInfo(long number, Proto node) {
        if (!isNode(number) || number == ownNode) return;
        long seconds = node.number(5);
        long now = System.currentTimeMillis();
        long lastHeard = seconds * 1000L;
        // The radio's clock can be unset; keep only times that make sense.
        if (seconds < 1_577_836_800L || lastHeard > now + 86_400_000L) lastHeard = 0;
        Float snr = node.contains(4) ? Float.intBitsToFloat((int) node.number(4)) : null;
        Integer hops = node.contains(9) ? (int) Math.min(node.number(9), 255) : null;
        heard.put(number, new Heard(lastHeard, snr, hops));
        if (ready) publishNodes();
    }

    /** Any packet from another node refreshes when it was heard, its signal and its hop count. */
    private void noteHeard(Proto packet) {
        long from = packet.number(1);
        if (!isNode(from) || from == ownNode || ownNode == 0) return;
        Heard previous = heard.get(from);
        Float snr = packet.contains(8) ? Float.valueOf(Float.intBitsToFloat((int) packet.number(8)))
                : previous == null ? null : previous.snr();
        long start = packet.number(15);
        long limit = packet.number(9);
        Integer hops = start > 0 && start >= limit ? Integer.valueOf((int) (start - limit))
                : previous == null ? null : previous.hops();
        heard.put(from, new Heard(System.currentTimeMillis(), snr, hops));
        if (ready) publishNodes();
    }

    private void publishNodes() {
        Set<Long> numbers = new java.util.LinkedHashSet<>(peers.keySet());
        numbers.addAll(heard.keySet());
        List<Node> nodes = new ArrayList<>(numbers.size());
        for (long number : numbers) {
            if (number == ownNode || !isNode(number)) continue;
            Peer peer = peers.get(number);
            Heard seen = heard.get(number);
            nodes.add(new Node(nodeId(number), peer == null ? nodeLabel(number) : peer.name(), nodeLabel(number),
                    Node.MESHTASTIC, seen == null ? 0 : seen.lastHeardMillis(),
                    seen == null ? null : seen.snr(), seen == null ? null : seen.hops()));
        }
        if (!advertisedNodes.equals(nodes)) {
            advertisedNodes = List.copyOf(nodes);
            events.nodes(advertisedNodes);
        }
    }

    private void publishDestinations() {
        routes.clear();
        channels.forEach((index, channel) -> {
            String name = channel.name();
            if (name.trim().isEmpty()) {
                name = channel.primary() && presetName != null ? presetName : Text.t("text_channel_number", "Channel %1$d", index);
            }
            String id = channelId(index);
            Destination destination = new Destination(id, name, true);
            routes.put(id, new Route(destination, BROADCAST, index, null));
        });
        Peer ownPeer = peers.get(ownNode);
        boolean hasPki = ownPeer != null && ownPeer.publicKey() != null && !ownPeer.licensed();
        peers.forEach((number, peer) -> {
            if (number == ownNode || peer.blocked()) return;
            byte[] publicKey = hasPki ? peer.publicKey() : null;
            if (hasPki && publicKey == null) return;
            if (publicKey == null && !channels.containsKey(peer.channel())) return;

            String id = peerId(number, peer);
            String label = peer.name().equals(nodeLabel(number)) ? peer.name()
                    : peer.name() + " (" + nodeLabel(number) + ")";
            Destination destination = new Destination(id, label, false);
            routes.put(id, new Route(destination, number, peer.channel(), publicKey));
        });
        List<Destination> destinations = new ArrayList<>(routes.size());
        routes.forEach((id, route) -> destinations.add(route.destination()));
        if (!advertised.equals(destinations)) {
            advertised = List.copyOf(destinations);
            events.destinations(advertised);
        }
    }

    private void receivePacket(Proto packet) throws MalformedProtobuf {
        noteHeard(packet);
        if (!packet.contains(4)) return;
        Proto data = packet.message(4);
        long port = data.number(1);
        long from = packet.number(1);
        long to = packet.number(2);
        int channel = (int) packet.number(3);
        if (port == ROUTING && (to == ownNode || to == 0)) {
            receiveRouting(data, from, packet.number(23));
            return;
        }
        if (port == ADMIN) {
            if (from == ownNode || from == 0) receiveAdmin(data);
            return;
        }
        if (port == TELEMETRY) {
            // The radio's own device telemetry; other nodes' telemetry is not shown yet.
            if (from == ownNode) {
                Proto telemetry = Proto.parse(data.binary(2));
                if (telemetry.contains(2)) readDeviceMetrics(telemetry.message(2));
            }
            return;
        }
        if (port == TRACEROUTE) {
            if (to == ownNode && from == routeTarget && routeRequest != 0 && data.number(6) == routeRequest) {
                receiveRoute(data.binary(2));
            }
            return;
        }
        if (!isNode(from) || from == ownNode || (to != BROADCAST && to != ownNode)) return;

        if (port == NODE_INFO) {
            receivePeerAdvertisement(from, channel, Proto.parse(data.binary(2)));
            return;
        }
        // Emoji reactions are marked separately despite sharing the text port.
        if (port != TEXT_MESSAGE || data.number(8) != 0) return;

        String message = data.string(2);
        if (message.trim().isEmpty()) return;
        Peer peer = peers.get(from);
        String author = peer == null ? nodeLabel(from) : peer.name();
        Route reply = routes.get(to == BROADCAST ? channelId(channel) : peerId(from, peer));
        long seconds = packet.number(7);
        long receivedAt = seconds == 0 ? System.currentTimeMillis() : seconds * 1000L;
        events.message(reply == null ? null : reply.destination(), nodeId(from), author, message, receivedAt);
    }

    private void receivePeerAdvertisement(long number, int channel, Proto user) {
        Peer ownPeer = peers.get(ownNode);
        Peer existing = peers.get(number);
        byte[] advertisedKey = user.binary(8);
        // Match the radio's identity checks before using a mesh advertisement
        // to refresh a route. In particular, do not replace a known peer key.
        if (ownPeer != null && (ownPeer.licensed() != (user.number(6) != 0)
                || Arrays.equals(ownPeer.publicKey(), advertisedKey))) return;
        if (existing != null && existing.publicKey() != null
                && !Arrays.equals(existing.publicKey(), advertisedKey)) return;
        updatePeer(number, user, channel, existing != null && existing.blocked());
    }

    private void receiveRouting(Proto data, long from, long proof) throws MalformedProtobuf {
        long requestId = data.number(6);
        if (adminRequests.contains(requestId)) {
            Proto routing = Proto.parse(data.binary(2));
            if (!routing.contains(3)) return;
            long error = routing.number(3);
            if (contactRequests.contains(requestId)) {
                contactRouting(requestId, error);
                return;
            }
            // A successful acknowledgement keeps the id: the reply to a request may follow it.
            if (error == 0) return;
            adminRequests.remove(requestId);
            if (leaveRequests.remove(requestId)) {
                failLeave(() -> error == ADMIN_BAD_SESSION_KEY
                        ? Text.t("text_leave_key_expired", "The radio refused to remove the channel because its session key expired. Try again.")
                        : Text.t("text_leave_refused_code", "The radio refused to remove the channel (routing code %1$d).", error));
                return;
            }
            if (joinRequests.remove(requestId)) {
                failJoin(() -> error == ADMIN_BAD_SESSION_KEY
                        ? Text.t("text_join_key_expired", "The radio refused the channel because its session key expired. Try again.")
                        : Text.t("text_join_refused_code", "The radio refused the channel (routing code %1$d).", error));
                return;
            }
            if (error == ADMIN_BAD_SESSION_KEY) {
                failSetup(() -> Text.t("text_setup_key_expired", "The radio refused the settings because its session key expired. Try again."));
            } else {
                failSetup(() -> Text.t("text_setup_refused_code", "The radio refused the settings (routing code %1$d).", error));
            }
            return;
        }
        if (isWaitingRoute(requestId)) {
            Proto routing = Proto.parse(data.binary(2));
            long error = routing.number(3);
            // An acknowledgement without an error only means the request is on its way.
            if (error == MAX_RETRANSMIT || error == NO_RESPONSE) endRoute(RouteCheck.NO_ANSWER, 0);
            else if (error != 0) endRoute(RouteCheck.REFUSED, error);
            return;
        }
        Route route = pending.get(requestId);
        if (route == null) return;
        Proto routing = Proto.parse(data.binary(2));
        if (!routing.contains(3)) return;
        long error = routing.number(3);
        if (error == 0 && route.number() != BROADCAST && from != route.number()) {
            // An implicit acknowledgement: a neighbour relayed the direct message. Keep waiting
            // for the recipient's own acknowledgement.
            events.delivery(requestId, SENT);
            return;
        }
        pending.remove(requestId);
        if (error == MAX_RETRANSMIT && route.number() == BROADCAST) {
            // The channel message went out, but no relay was heard. That is not a failure.
            events.delivery(requestId, SENT);
        } else if (error != 0) {
            events.notice(() -> Text.t("text_mt_send_failed", "Meshtastic reported a send failure (routing code %1$d).", error));
            events.delivery(requestId, FAILED);
        } else if (route.number() == BROADCAST) {
            events.notice(() -> Text.t("text_mt_relay_ack", "Meshtastic reported a channel relay acknowledgement."));
            events.delivery(requestId, SENT);
        } else if (proof == 1) {
            events.notice(() -> Text.t("text_mt_verified_ack", "Meshtastic verified the recipient's acknowledgement."));
            events.delivery(requestId, DELIVERED);
        } else {
            events.notice(() -> Text.t("text_mt_ack", "Meshtastic reported an acknowledgement."));
            events.delivery(requestId, DELIVERED);
        }
    }

    /** The radio's current setup values, or null before the handshake has delivered them. */
    MeshtasticSetup.Current setupState() {
        if (!ready || loraConfig == null) return null;
        try {
            Proto lora = Proto.parse(loraConfig);
            Proto user = Proto.parse(ownUser);
            return new MeshtasticSetup.Current((int) lora.number(7), lora.number(1) != 0, (int) lora.number(2),
                    user.string(2), user.string(3), lora.number(9) != 0, Map.copyOf(regionRules));
        } catch (MalformedProtobuf error) {
            return null;
        }
    }

    /**
     * Starts writing region, preset and names. The radio is asked for its LoRa settings first,
     * so the change is built on its latest values and carries the session key it returns.
     */
    void applySetup(MeshtasticSetup.Request request) {
        if (!ready || link == null) throw new IllegalStateException(Text.t("text_mt_not_connected", "Meshtastic is not connected."));
        MeshtasticSetup.Current current = setupState();
        if (current == null) throw new IllegalStateException(Text.t("text_setup_not_reported", "The radio has not reported its settings yet."));
        String problem = MeshtasticSetup.validate(request, current.regionRules());
        if (problem != null) throw new IllegalArgumentException(problem);
        if (busy()) {
            throw new IllegalStateException(Text.t("text_setup_running", "Radio setup is already running."));
        }
        setupRequest = request;
        setupStep = SetupStep.AWAITING_KEY;
        sendAdmin(new ProtoWriter().varintField(5, LORA_CONFIG_TYPE).bytes(), true);
    }

    /** Asks the radio for its LoRa settings and owner again, to confirm a change. */
    void refreshSetup() {
        if (!ready || link == null) return;
        sendAdmin(new ProtoWriter().varintField(5, LORA_CONFIG_TYPE).bytes(), true);
        sendAdmin(new ProtoWriter().varintField(3, 1).bytes(), true);
    }

    private void receiveAdmin(Proto data) throws MalformedProtobuf {
        long requestId = data.number(6);
        if (!adminRequests.remove(requestId)) return;
        joinRequests.remove(requestId);
        leaveRequests.remove(requestId);
        boolean forContact = contactRequests.remove(requestId);
        Proto admin = Proto.parse(data.binary(2));
        if (admin.contains(101)) sessionKey = admin.binary(101);
        boolean loraReply = false;
        if (admin.contains(6)) {
            Proto configuration = admin.message(6);
            if (configuration.contains(6)) {
                updateLora(configuration.binary(6));
                loraReply = true;
            }
        }
        if (admin.contains(4)) {
            ownUser = admin.binary(4);
            if (events != null) events.setupChanged();
        }
        if (loraReply && setupStep == SetupStep.AWAITING_KEY) sendSetupChanges();
        if (admin.contains(2)) {
            Proto channel = admin.message(2);
            updateChannel(channel);
            int index = (int) channel.number(1);
            if (joinStep == JoinStep.AWAITING_KEY) checkJoinSlot(index);
            else if (joinStep == JoinStep.READBACK) confirmJoin(index);
            if (index == leaveSlot && leaveStep == JoinStep.AWAITING_KEY) sendLeave();
            else if (index == leaveSlot && leaveStep == JoinStep.READBACK) confirmLeave();
        }
        if (forContact && contactStep == ContactStep.AWAITING_KEY) sendContactAdd();
    }

    /** This radio as a contact link (0.2.6): its node number and owner, as the Meshtastic app shares them; null before it is ready. */
    String contactShare() {
        if (!ready || ownUser.length == 0) return null;
        try {
            byte[] shared = new ProtoWriter().varintField(1, ownNode).binaryField(2, ownUser).bytes();
            ContactLink.Contact own = ContactLink.readSharedContact(shared);
            return ContactLink.meshtastic(ownNode, own.user());
        } catch (IllegalArgumentException unusable) {
            return null;
        }
    }

    /**
     * Checks a contact can be added, without changing anything. A node the radio already knows
     * with a different public key is refused: MeshParty never replaces a key.
     * Throws IllegalArgumentException or IllegalStateException with a message.
     */
    void checkContact(ContactLink.Contact contact) {
        if (!ready || link == null) throw new IllegalStateException(Text.t("text_mt_not_connected", "Meshtastic is not connected."));
        if (contact.network() != ContactLink.Network.MESHTASTIC) {
            throw new IllegalArgumentException(Text.t("text_contact_wrong_network", "This code is for a %1$s contact. Connect a %1$s radio to add it.", "MeshCore"));
        }
        Peer own = peers.get(ownNode);
        if (contact.nodeNumber() == ownNode || (own != null && own.publicKey() != null
                && Arrays.equals(own.publicKey(), contact.publicKey()))) {
            throw new IllegalArgumentException(Text.t("text_contact_self", "This code is for your own radio."));
        }
        Peer known = peers.get(contact.nodeNumber());
        if (known != null && known.publicKey() != null && !Arrays.equals(known.publicKey(), contact.publicKey())) {
            throw new IllegalArgumentException(Text.t("text_contact_key_differs", "Your radio already knows this node with a different key. MeshParty does not replace it."));
        }
    }

    /**
     * Adds the contact with AdminMessage add_contact. The radio is asked for its owner first, which
     * brings the session key. The radio's acknowledgement adds the node here too; MeshService
     * calls expireContact() if the radio stops answering.
     */
    void addContact(ContactLink.Contact contact) {
        checkContact(contact);
        if (busy()) {
            throw new IllegalStateException(Text.t("text_setup_running", "Radio setup is already running."));
        }
        contactRequests.clear();
        addingContact = contact;
        contactStep = ContactStep.AWAITING_KEY;
        contactRequests.add(sendAdmin(new ProtoWriter().varintField(3, 1).bytes(), true));
    }

    /** Ends this contact's add if the radio stopped answering. Returns true if it was still running. */
    boolean expireContact(ContactLink.Contact contact) {
        if (contactStep == ContactStep.IDLE || addingContact != contact) return false;
        failContact(() -> Text.t("text_contact_no_answer", "The radio did not answer while adding the contact."));
        return true;
    }

    private void sendContactAdd() {
        try {
            contactAddRequest = sendAdmin(ContactLink.addContactAdmin(addingContact), false);
            contactRequests.add(contactAddRequest);
            contactStep = ContactStep.SENT;
        } catch (IllegalArgumentException | IllegalStateException error) {
            failContact(() -> Text.t("text_contact_send_failed", "The contact could not be sent to the radio."));
        }
    }

    private void contactRouting(long requestId, long error) throws MalformedProtobuf {
        if (error != 0) {
            adminRequests.remove(requestId);
            failContact(() -> error == ADMIN_BAD_SESSION_KEY
                    ? Text.t("text_contact_key_expired", "The radio refused the contact because its session key expired. Try again.")
                    : Text.t("text_contact_refused_code", "The radio refused the contact (routing code %1$d).", error));
            return;
        }
        // The owner request's acknowledgement: its reply follows.
        if (requestId != contactAddRequest || contactStep != ContactStep.SENT) return;
        adminRequests.remove(requestId);
        ContactLink.Contact added = addingContact;
        endContact();
        Peer known = peers.get(added.nodeNumber());
        updatePeer(added.nodeNumber(), Proto.parse(added.user()), known == null ? 0 : known.channel(), false);
        if (events != null) events.notice(() -> Text.t("text_contact_added", "Contact %1$s added to your radio.", added.label()));
    }

    private void failContact(Supplier<String> reason) {
        endContact();
        if (events != null) events.notice(reason);
    }

    private void endContact() {
        contactStep = ContactStep.IDLE;
        addingContact = null;
        contactRequests.clear();
        contactAddRequest = 0;
    }

    /** True while a setup change, channel join, channel removal or contact add waits for the radio. */
    private boolean busy() {
        return setupStep == SetupStep.AWAITING_KEY || joinStep != JoinStep.IDLE
                || leaveStep != JoinStep.IDLE || contactStep != ContactStep.IDLE;
    }

    private void sendSetupChanges() {
        MeshtasticSetup.Request request = setupRequest;
        MeshtasticSetup.Current current = setupState();
        if (request == null || current == null) {
            failSetup(() -> Text.t("text_setup_no_settings", "The radio did not report its settings."));
            return;
        }
        byte[] lora = MeshtasticSetup.withoutFields(loraConfig,
                request.preset() == null ? Set.of(7) : Set.of(1, 2, 7));
        byte[] user = MeshtasticSetup.withoutFields(ownUser, Set.of(2, 3));
        if (lora == null || user == null) {
            failSetup(() -> Text.t("text_setup_cannot_edit", "The radio reported settings MeshParty cannot edit safely."));
            return;
        }
        ProtoWriter newLora = new ProtoWriter().raw(lora).varintField(7, request.region());
        if (request.preset() != null) newLora.varintField(1, 1).varintField(2, request.preset());
        String longName = request.longName().trim();
        String shortName = request.shortName().trim();
        boolean namesChanged = !current.longName().equals(longName) || !current.shortName().equals(shortName);
        boolean loraChanged = current.region() != request.region() || (request.preset() != null
                && (!current.usePreset() || current.preset() != request.preset()));
        try {
            sendAdmin(new ProtoWriter().varintField(64, 1).bytes(), false);
            if (namesChanged) {
                byte[] owner = new ProtoWriter().raw(user)
                        .binaryField(2, longName.getBytes(StandardCharsets.UTF_8))
                        .binaryField(3, shortName.getBytes(StandardCharsets.UTF_8)).bytes();
                sendAdmin(new ProtoWriter().binaryField(32, owner).bytes(), false);
            }
            if (loraChanged) {
                byte[] config = new ProtoWriter().binaryField(6, newLora.bytes()).bytes();
                sendAdmin(new ProtoWriter().binaryField(34, config).bytes(), false);
            }
            sendAdmin(new ProtoWriter().varintField(65, 1).bytes(), false);
        } catch (IllegalArgumentException | IllegalStateException error) {
            String detail = error.getMessage();
            failSetup(() -> detail == null ? Text.t("text_setup_send_failed", "The settings could not be sent.") : detail);
            return;
        }
        setupStep = SetupStep.SENT;
        setupRequest = null;
        if (events != null) events.setupApplied();
    }

    /**
     * Every named channel on the radio as an "add" share link (0.2.5). Like the Meshtastic app's
     * add links, it carries no LoRa settings, so scanning it never retunes a radio. A secondary
     * channel without its own key uses the primary channel's key (firmware Channels::getKey),
     * so the link carries that key.
     */
    List<ChannelLink.Share> channelShares() {
        List<ChannelLink.Share> shares = new ArrayList<>();
        if (!ready) return shares;
        Channel primary = channels.values().stream().filter(Channel::primary).findFirst().orElse(null);
        channels.forEach((index, channel) -> {
            if (channel.name().trim().isEmpty()) return;
            byte[] settings = channel.settings();
            if (!channel.primary() && channel.psk().length == 0 && primary != null) {
                byte[] rest = MeshtasticSetup.withoutFields(settings, Set.of(2));
                if (rest != null) settings = new ProtoWriter().raw(rest).binaryField(2, primary.psk()).bytes();
            }
            byte[] set = new ProtoWriter().binaryField(1, settings).bytes();
            shares.add(new ChannelLink.Share(channel.name(), ChannelLink.meshtastic(set)));
        });
        return shares;
    }

    /**
     * What joining a link would do, without changing anything: the named channels not already on
     * the radio, the free secondary slots they would take, and a warning when the sender's LoRa
     * settings differ. Throws IllegalArgumentException or IllegalStateException with a message.
     */
    ChannelLink.Plan planJoin(ChannelLink.Offer offer) {
        if (!ready || link == null) throw new IllegalStateException(Text.t("text_mt_not_connected", "Meshtastic is not connected."));
        if (offer.network() != ChannelLink.Network.MESHTASTIC) {
            throw new IllegalArgumentException(Text.t("text_join_wrong_network", "This code is for a %1$s channel. Connect a %1$s radio to join it.", "MeshCore"));
        }
        List<ChannelLink.Channel> named = ChannelLink.named(offer.channels());
        if (named.isEmpty()) {
            throw new IllegalArgumentException(Text.t("text_join_default_only", "This code has only a channel without a name. MeshParty can add only named channels, so there is nothing to add."));
        }
        List<ChannelLink.Channel> add = new ArrayList<>();
        for (ChannelLink.Channel offered : named) {
            boolean present = channels.values().stream().anyMatch(channel -> offered.same(channel.name(), channel.psk()));
            boolean twice = add.stream().anyMatch(other -> offered.same(other.name(), other.key()));
            if (!present && !twice) add.add(offered);
        }
        if (add.isEmpty()) throw new IllegalArgumentException(Text.t("text_join_already", "This channel is already on your radio."));
        List<Integer> slots = new ArrayList<>();
        for (int slot = 1; slot < MAX_CHANNELS && slots.size() < add.size(); slot++) {
            if (!channels.containsKey(slot)) slots.add(slot);
        }
        if (slots.size() < add.size()) {
            throw new IllegalArgumentException(Text.t("text_join_no_slot", "Your radio has no free channel slot. Remove a channel in the %1$s app first.", "Meshtastic"));
        }
        return new ChannelLink.Plan(List.copyOf(add), List.copyOf(slots), settingsWarning(offer));
    }

    /**
     * Adds the link's channels as secondary channels in free slots. Nothing else on the radio
     * changes: the primary channel and LoRa settings stay as they are. Each target slot is read
     * first, which also brings the session key, and the join stops if one is no longer free. Each
     * new slot is read back. MeshService calls expireJoin() if the radio stops answering.
     */
    void joinChannels(ChannelLink.Offer offer) {
        ChannelLink.Plan plan = planJoin(offer);
        if (busy()) {
            throw new IllegalStateException(Text.t("text_setup_running", "Radio setup is already running."));
        }
        joinWrites.clear();
        joinRequests.clear();
        joinChecks.clear();
        for (int i = 0; i < plan.add().size(); i++) joinWrites.put(plan.slots().get(i), plan.add().get(i));
        joinChecks.addAll(joinWrites.keySet());
        joinStep = JoinStep.AWAITING_KEY;
        for (int slot : joinWrites.keySet()) {
            joinRequests.add(sendAdmin(new ProtoWriter().varintField(1, slot + 1L).bytes(), true));
        }
    }

    /** Ends a join the radio stopped answering. Returns true if one was running. */
    boolean expireJoin() {
        if (joinStep == JoinStep.IDLE) return false;
        failJoin(() -> Text.t("text_join_no_answer", "The radio did not answer while adding the channel."));
        return true;
    }

    private void checkJoinSlot(int slot) {
        if (!joinChecks.remove(slot)) return;
        if (channels.containsKey(slot)) {
            failJoin(() -> Text.t("text_join_slot_changed", "The channels on your radio changed. Try again."));
            return;
        }
        if (joinChecks.isEmpty()) sendJoinWrites();
    }

    private String settingsWarning(ChannelLink.Offer offer) {
        if (offer.usePreset() == null || loraConfig == null) return null;
        try {
            Proto lora = Proto.parse(loraConfig);
            boolean usePreset = lora.number(1) != 0;
            int preset = (int) lora.number(2);
            int region = (int) lora.number(7);
            boolean same = offer.usePreset() == usePreset && offer.region() == region
                    && (!usePreset || offer.preset() == preset);
            if (same) return null;
            return Text.t("text_join_settings_differ", "The radio that made this code uses %1$s; yours uses %2$s. You may not hear this channel until both radios use the same settings. MeshParty adds the channel and changes nothing else.",
                    settingsLabel(offer.usePreset(), offer.preset(), offer.region()), settingsLabel(usePreset, preset, region));
        } catch (MalformedProtobuf error) {
            return null;
        }
    }

    private static String settingsLabel(boolean usePreset, int preset, int region) {
        String modem = usePreset ? MeshtasticSetup.presetLabel(preset) : Text.t("text_mt_custom", "Custom");
        return modem + ", " + MeshtasticSetup.regionLabel(region);
    }

    private void sendJoinWrites() {
        try {
            // No begin/commit edit pair: firmware commit turns Bluetooth off and restarts the radio.
            // set_channel on its own saves at once without a restart (AdminModule handleSetChannel).
            joinWrites.forEach((slot, channel) -> {
                byte[] entry = new ProtoWriter().varintField(1, slot).binaryField(2, withoutPosition(channel.settings()))
                        .varintField(3, ROLE_SECONDARY).bytes();
                joinRequests.add(sendAdmin(new ProtoWriter().binaryField(33, entry).bytes(), false));
            });
            joinStep = JoinStep.READBACK;
            for (int slot : joinWrites.keySet()) {
                joinRequests.add(sendAdmin(new ProtoWriter().varintField(1, slot + 1L).bytes(), true));
            }
        } catch (IllegalArgumentException | IllegalStateException error) {
            failJoin(() -> Text.t("text_join_send_failed", "The channel could not be sent to the radio."));
        }
    }

    /**
     * The offered settings without module_settings (field 7), so position_precision is 0 and the
     * radio shares no position on a channel it joined from a code, as the Meshtastic app does.
     */
    static byte[] withoutPosition(byte[] settings) {
        byte[] stripped = MeshtasticSetup.withoutFields(settings, Set.of(7));
        return stripped == null ? settings : stripped;
    }

    private void confirmJoin(int slot) {
        ChannelLink.Channel expected = joinWrites.remove(slot);
        if (expected == null) return;
        String name = expected.name(); // The notices keep the name, not the key.
        Channel stored = channels.get(slot);
        if (stored == null || !expected.same(stored.name(), stored.psk())) {
            failJoin(() -> Text.t("text_join_not_kept", "The radio did not keep the channel %1$s.", name));
            return;
        }
        if (events != null) events.notice(() -> Text.t("text_join_added", "Channel %1$s added to your radio.", name));
        if (joinWrites.isEmpty()) {
            joinStep = JoinStep.IDLE;
            joinRequests.clear();
        }
    }

    private void failJoin(Supplier<String> reason) {
        joinStep = JoinStep.IDLE;
        joinWrites.clear();
        joinRequests.clear();
        joinChecks.clear();
        if (events != null) events.notice(reason);
    }

    /** The channels the user may leave (0.2.7): every secondary channel; never the primary. */
    List<ChannelLink.Leavable> leavableChannels() {
        List<ChannelLink.Leavable> leavable = new ArrayList<>();
        if (!ready) return leavable;
        channels.forEach((index, channel) -> {
            if (channel.primary() || index == 0) return;
            leavable.add(new ChannelLink.Leavable(index, leavableName(index, channel)));
        });
        return leavable;
    }

    /**
     * Removes one secondary channel (0.2.7). The slot is read first, which brings the session key
     * and confirms it still holds the channel the user picked; then set_channel writes the slot
     * as disabled and the slot is read back. The primary channel is never removed, and the other
     * channels keep their slots. MeshService calls expireLeave() if the radio stops answering.
     */
    long leaveChannel(int slot, String name) {
        if (!ready || link == null) throw new IllegalStateException(Text.t("text_mt_not_connected", "Meshtastic is not connected."));
        Channel channel = channels.get(slot);
        if (slot <= 0 || (channel != null && channel.primary())) {
            throw new IllegalArgumentException(Text.t("text_leave_primary", "The primary channel cannot be removed."));
        }
        ChannelLink.Leavable picked = leavableChannels().stream().filter(item -> item.slot() == slot).findFirst().orElse(null);
        if (channel == null || picked == null || !picked.name().equals(name)) {
            throw new IllegalArgumentException(Text.t("text_join_slot_changed", "The channels on your radio changed. Try again."));
        }
        if (busy()) throw new IllegalStateException(Text.t("text_setup_running", "Radio setup is already running."));
        leaveSlot = slot;
        leaveName = name;
        leaveKey = channel.psk();
        leaveStep = JoinStep.AWAITING_KEY;
        leaveRequests.add(sendAdmin(new ProtoWriter().varintField(1, slot + 1L).bytes(), true));
        return ++leaveGeneration;
    }

    /** Ends the removal started as {@code generation} if the radio stopped answering. Returns true if it was still running. */
    boolean expireLeave(long generation) {
        if (leaveStep == JoinStep.IDLE || generation != leaveGeneration) return false;
        failLeave(() -> Text.t("text_leave_no_answer", "The radio did not answer while removing the channel."));
        return true;
    }

    /** set_channel for one secondary slot with role DISABLED and no settings: the firmware clears that slot only. */
    static byte[] disableChannel(int slot) {
        if (slot <= 0 || slot >= MAX_CHANNELS) {
            throw new IllegalArgumentException(Text.t("text_leave_primary", "The primary channel cannot be removed."));
        }
        byte[] entry = new ProtoWriter().varintField(1, slot).varintField(3, ROLE_DISABLED).bytes();
        return new ProtoWriter().binaryField(33, entry).bytes();
    }

    private void sendLeave() {
        Channel current = channels.get(leaveSlot);
        if (current == null || current.primary() || !Arrays.equals(current.psk(), leaveKey)
                || !leavableName(leaveSlot, current).equals(leaveName)) {
            failLeave(() -> Text.t("text_join_slot_changed", "The channels on your radio changed. Try again."));
            return;
        }
        try {
            // No begin/commit edit pair, as for a join: commit would restart the radio.
            leaveRequests.add(sendAdmin(disableChannel(leaveSlot), false));
            leaveStep = JoinStep.READBACK;
            leaveRequests.add(sendAdmin(new ProtoWriter().varintField(1, leaveSlot + 1L).bytes(), true));
        } catch (IllegalArgumentException | IllegalStateException error) {
            failLeave(() -> Text.t("text_leave_send_failed", "The change could not be sent to the radio."));
        }
    }

    private static String leavableName(int index, Channel channel) {
        return channel.name().trim().isEmpty() ? Text.t("text_channel_number", "Channel %1$d", index) : channel.name();
    }

    private void confirmLeave() {
        String name = leaveName;
        int slot = leaveSlot;
        boolean removed = !channels.containsKey(slot);
        clearLeave();
        if (events != null) {
            if (removed) events.channelRemoved(channelId(slot));
            events.notice(() -> removed ? Text.t("text_leave_removed", "Channel %1$s removed from your radio.", name)
                    : Text.t("text_leave_not_removed", "The radio still has the channel %1$s.", name));
        }
    }

    private void failLeave(Supplier<String> reason) {
        clearLeave();
        if (events != null) events.notice(reason);
    }

    private void clearLeave() {
        // Late answers to a finished removal are ignored, not taken for a setup failure.
        adminRequests.removeAll(leaveRequests);
        leaveStep = JoinStep.IDLE;
        leaveSlot = -1;
        leaveName = null;
        leaveKey = null;
        leaveRequests.clear();
    }

    /**
     * Reads a ChannelSet from a Meshtastic channel link (apponly.proto: repeated ChannelSettings
     * settings = 1, LoRaConfig lora_config = 2). Throws IllegalArgumentException with a message.
     */
    static ChannelLink.Offer readChannelSet(byte[] bytes) {
        try {
            List<ChannelLink.Channel> offered = new ArrayList<>();
            for (byte[] settings : Proto.repeatedBinary(bytes, 1)) {
                Proto parsed = Proto.parse(settings);
                byte[] psk = parsed.binary(2);
                String name = parsed.string(3);
                if (!ChannelLink.validMeshtasticKey(psk)) throw ChannelLink.badKey();
                if (!ChannelLink.validMeshtasticName(name)) throw ChannelLink.badName();
                offered.add(new ChannelLink.Channel(name, psk, settings));
            }
            if (offered.isEmpty() || offered.size() > MAX_CHANNELS) throw ChannelLink.notAChannel();
            Proto set = Proto.parse(bytes);
            Boolean usePreset = null;
            Integer preset = null;
            Integer region = null;
            if (set.contains(2)) {
                Proto lora = set.message(2);
                usePreset = lora.number(1) != 0;
                preset = (int) lora.number(2);
                region = (int) lora.number(7);
            }
            return new ChannelLink.Offer(ChannelLink.Network.MESHTASTIC, List.copyOf(offered), usePreset, preset, region);
        } catch (MalformedProtobuf error) {
            throw ChannelLink.notAChannel();
        }
    }


    private long sendAdmin(byte[] admin, boolean wantResponse) {
        ProtoWriter message = new ProtoWriter().raw(admin);
        if (sessionKey.length > 0) message.binaryField(101, sessionKey);
        ProtoWriter data = new ProtoWriter().varintField(1, ADMIN).binaryField(2, message.bytes());
        if (wantResponse) data.varintField(3, 1);
        long id;
        do {
            id = Integer.toUnsignedLong(random.nextInt());
        } while (id == 0 || pending.containsKey(id) || adminRequests.contains(id));
        ProtoWriter packet = new ProtoWriter().fixed32Field(2, ownNode).binaryField(4, data.bytes())
                .fixed32Field(6, id).varintField(10, 1);
        link.write(new ProtoWriter().binaryField(1, packet.bytes()).bytes());
        if (adminRequests.size() >= 32) adminRequests.remove(adminRequests.iterator().next());
        adminRequests.add(id);
        return id;
    }

    private void failSetup(Supplier<String> reason) {
        setupStep = SetupStep.IDLE;
        setupRequest = null;
        if (events != null) events.setupFailed(reason);
    }

    private void updateLora(byte[] lora) throws MalformedProtobuf {
        Proto parsed = Proto.parse(lora);
        loraConfig = lora;
        presetName = parsed.number(1) == 0 ? Text.t("text_mt_custom", "Custom") : presetLabel(parsed.number(2));
        if (ready) {
            publishDestinations();
            if (events != null) events.setupChanged();
        }
    }

    private void readRegionRules(byte[] map) throws MalformedProtobuf {
        List<MeshtasticSetup.RegionRule> groups = new ArrayList<>();
        for (byte[] group : Proto.repeatedBinary(map, 1)) {
            Proto parsed = Proto.parse(group);
            List<Integer> presets = new ArrayList<>();
            for (long preset : Proto.repeatedNumbers(group, 1)) presets.add((int) preset);
            groups.add(new MeshtasticSetup.RegionRule(List.copyOf(presets), (int) parsed.number(2),
                    parsed.number(3) != 0));
        }
        regionRules.clear();
        for (byte[] entry : Proto.repeatedBinary(map, 2)) {
            Proto parsed = Proto.parse(entry);
            long index = parsed.number(2);
            if (index >= 0 && index < groups.size()) regionRules.put((int) parsed.number(1), groups.get((int) index));
        }
    }

    @Override
    public void checkSend(Destination destination, String text) {
        if (!ready || link == null) throw new IllegalStateException(Text.t("text_mt_not_connected", "Meshtastic is not connected."));
        Route route = destination == null ? null : routes.get(destination.id());
        if (route == null || !route.destination().equals(destination)) {
            throw new IllegalArgumentException(Text.t("text_mt_choose_destination", "Choose an available Meshtastic destination."));
        }
        byte[] content = text.getBytes(StandardCharsets.UTF_8);
        if (text.trim().isEmpty() || content.length > TEXT_LIMIT) {
            throw new IllegalArgumentException(Text.t("text_message_limit", "Enter a message of up to %1$d UTF-8 bytes.", TEXT_LIMIT));
        }
    }

    @Override
    public long send(Destination destination, String text) {
        checkSend(destination, text);
        Route route = routes.get(destination.id());
        byte[] content = text.getBytes(StandardCharsets.UTF_8);
        long id;
        do {
            id = Integer.toUnsignedLong(random.nextInt());
        } while (id == 0 || pending.containsKey(id));
        byte[] data = new ProtoWriter().varintField(1, TEXT_MESSAGE).binaryField(2, content).bytes();
        ProtoWriter packet = new ProtoWriter().fixed32Field(2, route.number())
                .varintField(3, route.channel()).binaryField(4, data)
                .fixed32Field(6, id).varintField(10, 1);
        if (route.publicKey() != null) {
            packet.binaryField(16, route.publicKey()).varintField(17, 1);
        }
        link.write(new ProtoWriter().binaryField(1, packet.bytes()).bytes());
        if (pending.size() >= 64) pending.remove(pending.keySet().iterator().next());
        pending.put(id, route);
        return id;
    }

    /**
     * Asks the mesh for the route to a node (Meshtastic traceroute): one small request, only when
     * the user asks. The radio fills in its own hop limit. It takes one such request in 30 seconds
     * and stable firmware drops more without an error; MeshService keeps to that. Returns the request's ID.
     */
    long checkRoute(String nodeId) {
        if (!ready || link == null) throw new IllegalStateException(Text.t("text_mt_not_connected", "Meshtastic is not connected."));
        if (routeCheck != null && routeCheck.state() == RouteCheck.WAITING) {
            throw new IllegalStateException(Text.t("text_route_running", "A route check is already running."));
        }
        long target = 0;
        for (Node node : advertisedNodes) {
            if (node.id().equals(nodeId)) target = Long.parseLong(node.shortId().substring(1), 16);
        }
        Peer peer = peers.get(target);
        int channel = peer == null ? 0 : peer.channel();
        if (target == 0 || !channels.containsKey(channel)) {
            throw new IllegalArgumentException(Text.t("text_route_unavailable", "Your radio cannot check the route to this node."));
        }
        long id;
        do {
            id = Integer.toUnsignedLong(random.nextInt());
        } while (id == 0 || pending.containsKey(id) || adminRequests.contains(id) || id == routeRequest);
        byte[] data = new ProtoWriter().varintField(1, TRACEROUTE).binaryField(2, new byte[0]).varintField(3, 1).bytes();
        ProtoWriter packet = new ProtoWriter().fixed32Field(2, target).varintField(3, channel)
                .binaryField(4, data).fixed32Field(6, id).varintField(10, 1);
        link.write(new ProtoWriter().binaryField(1, packet.bytes()).bytes());
        routeRequest = id;
        routeTarget = target;
        publishRoute(new RouteCheck(nodeId, RouteCheck.WAITING, List.of(), List.of(), 0));
        return id;
    }

    /** Ends this route check if no answer came. */
    void expireRoute(long request) {
        if (isWaitingRoute(request)) endRoute(RouteCheck.NO_ANSWER, 0);
    }

    private boolean isWaitingRoute(long request) {
        return routeRequest != 0 && request == routeRequest && routeCheck.state() == RouteCheck.WAITING;
    }

    private void endRoute(int state, long error) {
        publishRoute(new RouteCheck(routeCheck.nodeId(), state, List.of(), List.of(), error));
    }

    private void publishRoute(RouteCheck next) {
        routeCheck = next;
        if (events != null) events.routeCheck(next);
    }

    /** RouteDiscovery: route 1, snr_towards 2, route_back 3, snr_back 4 (signals are dB times 4). */
    private void receiveRoute(byte[] route) throws MalformedProtobuf {
        List<Hop> there = hops(Proto.repeatedFixed32(route, 1), Proto.repeatedNumbers(route, 2), routeTarget);
        List<Long> back = Proto.repeatedFixed32(route, 3);
        List<Long> backSignals = Proto.repeatedNumbers(route, 4);
        // Older firmware does not record the way back.
        List<Hop> returned = back.isEmpty() && backSignals.isEmpty() ? List.of() : hops(back, backSignals, ownNode);
        publishRoute(new RouteCheck(routeCheck.nodeId(), RouteCheck.DONE, there, returned, 0));
        routeRequest = 0;
    }

    private List<Hop> hops(List<Long> relays, List<Long> signals, long end) {
        List<Long> numbers = new ArrayList<>(relays);
        numbers.add(end);
        List<Hop> hops = new ArrayList<>(numbers.size());
        for (int i = 0; i < numbers.size(); i++) {
            long number = numbers.get(i);
            Peer peer = peers.get(number);
            String name = peer != null ? peer.name() : isNode(number) ? nodeLabel(number) : null;
            Long signal = i < signals.size() ? signals.get(i) : null;
            hops.add(new Hop(name, signal == null || signal == UNKNOWN_SNR ? null : signal / 4f));
        }
        return List.copyOf(hops);
    }

    private static boolean isNode(long number) {
        return number > 3 && number < BROADCAST;
    }

    private static String nodeLabel(long number) {
        return String.format(Locale.ROOT, "!%08x", number);
    }

    private static String channelId(int channel) { return "channel:" + channel; }

    private static String nodeId(long node) { return "node:" + nodeLabel(node).substring(1); }

    private static String peerId(long node, Peer peer) {
        String id = nodeId(node);
        if (peer == null || peer.publicKey() == null) return id;
        return id + ":" + Base64.getUrlEncoder().withoutPadding().encodeToString(peer.publicKey());
    }

    private static String presetLabel(long preset) {
        return preset >= 0 && preset < PRESET_NAMES.length ? PRESET_NAMES[(int) preset] : null;
    }

    private record Channel(String name, boolean primary, byte[] psk, byte[] settings) {}
    private record Heard(long lastHeardMillis, Float snr, Integer hops) {}
    private record Peer(String name, int channel, boolean blocked, boolean licensed, byte[] publicKey) {}
    private record Route(Destination destination, long number, int channel, byte[] publicKey) {}

    // Standard protobuf wire types used by mesh.proto. Unknown fields can be
    // skipped and no upstream generated code is needed for the messaging subset.
    static final class Proto {
        private static final byte[] EMPTY = new byte[0];
        private final Map<Integer, Object> fields = new HashMap<>();

        static Proto parse(byte[] bytes) throws MalformedProtobuf {
            Cursor input = new Cursor(bytes);
            Proto proto = new Proto();
            while (input.position < bytes.length) {
                long tag = input.varint();
                long fieldNumber = tag >>> 3;
                if (fieldNumber == 0 || fieldNumber > 0x1fffffff) throw new MalformedProtobuf();
                int field = (int) fieldNumber;
                switch ((int) (tag & 7)) {
                    case 0 -> proto.fields.put(field, input.varint());
                    case 1 -> input.advance(8);
                    case 2 -> {
                        long size = input.varint();
                        if (size < 0 || size > bytes.length - input.position) throw new MalformedProtobuf();
                        int start = input.position;
                        input.advance((int) size);
                        proto.fields.put(field, Arrays.copyOfRange(bytes, start, input.position));
                    }
                    case 5 -> {
                        int start = input.position;
                        input.advance(4);
                        long value = 0;
                        for (int i = 0; i < 4; i++) value |= (bytes[start + i] & 0xffL) << (i * 8);
                        proto.fields.put(field, value);
                    }
                    default -> throw new MalformedProtobuf();
                }
            }
            return proto;
        }

        boolean contains(int field) { return fields.containsKey(field); }
        long number(int field) { return fields.get(field) instanceof Long value ? value : 0; }
        byte[] binary(int field) { return fields.get(field) instanceof byte[] bytes ? bytes : EMPTY; }
        String string(int field) { return new String(binary(field), StandardCharsets.UTF_8); }
        Proto message(int field) throws MalformedProtobuf { return parse(binary(field)); }

        /** Every length-delimited value of a repeated field, in order. */
        static List<byte[]> repeatedBinary(byte[] bytes, int wanted) throws MalformedProtobuf {
            List<byte[]> values = new ArrayList<>();
            scan(bytes, wanted, values, null);
            return values;
        }

        /** Every value of a repeated varint field, packed or not. */
        static List<Long> repeatedNumbers(byte[] bytes, int wanted) throws MalformedProtobuf {
            List<byte[]> packed = new ArrayList<>();
            List<Long> values = new ArrayList<>();
            scan(bytes, wanted, packed, values);
            for (byte[] run : packed) {
                Cursor cursor = new Cursor(run);
                while (cursor.position < run.length) values.add(cursor.varint());
            }
            return values;
        }

        /** Every value of a repeated fixed32 field, packed as proto3 writes it. */
        static List<Long> repeatedFixed32(byte[] bytes, int wanted) throws MalformedProtobuf {
            List<Long> values = new ArrayList<>();
            for (byte[] run : repeatedBinary(bytes, wanted)) {
                if (run.length % 4 != 0) throw new MalformedProtobuf();
                for (int i = 0; i < run.length; i += 4) {
                    values.add((run[i] & 0xffL) | (run[i + 1] & 0xffL) << 8 | (run[i + 2] & 0xffL) << 16 | (run[i + 3] & 0xffL) << 24);
                }
            }
            return values;
        }

        private static void scan(byte[] bytes, int wanted, List<byte[]> binary, List<Long> numbers)
                throws MalformedProtobuf {
            Cursor input = new Cursor(bytes);
            while (input.position < bytes.length) {
                long tag = input.varint();
                int field = (int) (tag >>> 3);
                switch ((int) (tag & 7)) {
                    case 0 -> {
                        long value = input.varint();
                        if (field == wanted && numbers != null) numbers.add(value);
                    }
                    case 1 -> input.advance(8);
                    case 2 -> {
                        long size = input.varint();
                        if (size < 0 || size > bytes.length - input.position) throw new MalformedProtobuf();
                        int start = input.position;
                        input.advance((int) size);
                        if (field == wanted) binary.add(Arrays.copyOfRange(bytes, start, input.position));
                    }
                    case 5 -> input.advance(4);
                    default -> throw new MalformedProtobuf();
                }
            }
        }
    }


    private static final class Cursor {
        private final byte[] bytes;
        private int position;

        Cursor(byte[] bytes) { this.bytes = bytes; }

        void advance(int count) throws MalformedProtobuf {
            if (count > bytes.length - position) throw new MalformedProtobuf();
            position += count;
        }

        long varint() throws MalformedProtobuf {
            long value = 0;
            for (int shift = 0; shift < 64 && position < bytes.length; shift += 7) {
                int next = bytes[position++] & 0xff;
                if (shift == 63 && next > 1) throw new MalformedProtobuf();
                value |= (long) (next & 0x7f) << shift;
                if ((next & 0x80) == 0) return value;
            }
            throw new MalformedProtobuf();
        }
    }

    static final class ProtoWriter {
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();

        ProtoWriter varintField(int field, long value) {
            writeVarint(field << 3);
            writeVarint(value);
            return this;
        }

        ProtoWriter binaryField(int field, byte[] value) {
            writeVarint((field << 3) | 2);
            writeVarint(value.length);
            output.write(value, 0, value.length);
            return this;
        }

        ProtoWriter fixed32Field(int field, long value) {
            writeVarint((field << 3) | 5);
            for (int i = 0; i < 4; i++) output.write((int) (value >>> (i * 8)) & 0xff);
            return this;
        }

        ProtoWriter raw(byte[] value) {
            output.write(value, 0, value.length);
            return this;
        }

        byte[] bytes() { return output.toByteArray(); }

        private void writeVarint(long value) {
            while ((value & ~0x7fL) != 0) {
                output.write((int) (value & 0x7f) | 0x80);
                value >>>= 7;
            }
            output.write((int) value);
        }
    }

    static final class MalformedProtobuf extends Exception {
        private static final long serialVersionUID = 1L;
    }
}
