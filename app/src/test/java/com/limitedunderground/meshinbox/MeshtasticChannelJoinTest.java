package com.limitedunderground.meshinbox;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.limitedunderground.meshinbox.MeshtasticProtocol.Proto;
import com.limitedunderground.meshinbox.MeshtasticProtocol.ProtoWriter;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** Meshtastic channel share and join (0.2.5) against simulated PhoneAPI frames. */
public class MeshtasticChannelJoinTest {
    private static final long OWN = 17;
    private static final byte[] OPS_KEY = ChannelLink.parseHex("00112233445566778899aabbccddeeff");
    private static final byte[] HIKE_KEY = ChannelLink.parseHex("ffeeddccbbaa99887766554433221100");
    private static final byte[] SESSION = {9, 9, 9, 9, 9, 9, 9, 9};

    private MeshtasticProtocol protocol;
    private Radio radio;

    @Before
    public void connect() throws Exception {
        protocol = new MeshtasticProtocol();
        radio = new Radio();
        protocol.open(radio, radio);
        long nonce = Proto.parse(radio.writes.get(0)).number(3);
        receive(new ProtoWriter().binaryField(3, new ProtoWriter().varintField(1, OWN).bytes()).bytes());
        receive(channelFrame(0, ChannelLinkTest.settings("", new byte[]{1}), 1));
        receive(channelFrame(1, ChannelLinkTest.settings("Ops", OPS_KEY), 2));
        for (int slot = 2; slot < MeshtasticProtocol.MAX_CHANNELS; slot++) receive(channelFrame(slot, null, 0));
        // LoRa: use_preset, LONG_FAST (0), region US (1).
        receive(new ProtoWriter().binaryField(5, new ProtoWriter().binaryField(6, ChannelLinkTest.lora(true, 0, 1)).bytes()).bytes());
        receive(new ProtoWriter().varintField(7, nonce).bytes());
        assertTrue(radio.ready);
        radio.writes.clear();
    }

    @Test
    public void sharesEachNamedChannelAsAnAddLink() {
        List<ChannelLink.Share> shares = protocol.channelShares();
        assertEquals("the unnamed primary is not offered", 1, shares.size());
        assertEquals("Ops", shares.get(0).label());
        assertTrue(shares.get(0).link().startsWith("https://meshtastic.org/e/?add=true#"));
        ChannelLink.Offer offer = ChannelLink.parse(shares.get(0).link());
        assertArrayEquals(OPS_KEY, offer.channels().get(0).key());
        assertNull("no LoRa settings, as in the Meshtastic app's add links", offer.usePreset());
    }

    @Test
    public void aKeylessSecondaryIsSharedWithThePrimaryKey() {
        receive(channelFrame(3, ChannelLinkTest.settings("Nokey", new byte[0]), 2));
        ChannelLink.Share share = protocol.channelShares().stream().filter(s -> s.label().equals("Nokey")).findFirst().orElseThrow();
        assertArrayEquals(new byte[]{1}, ChannelLink.parse(share.link()).channels().get(0).key());
    }

    @Test
    public void plansOnlyWhatIsMissing() {
        IllegalArgumentException already = assertThrows(IllegalArgumentException.class,
                () -> protocol.planJoin(offer(ChannelLinkTest.lora(true, 0, 1), "Ops", OPS_KEY)));
        assertEquals("This channel is already on your radio.", already.getMessage());
        ChannelLink.Plan plan = protocol.planJoin(offer(ChannelLinkTest.lora(true, 0, 1), "Ops", OPS_KEY, "Hike", HIKE_KEY));
        assertEquals(1, plan.add().size());
        assertEquals("Hike", plan.add().get(0).name());
        assertEquals(List.of(2), plan.slots());
        assertNull("same LoRa settings, no warning", plan.warning());
        ChannelLink.Plan other = protocol.planJoin(offer(ChannelLinkTest.lora(true, 6, 3), "Hike", HIKE_KEY));
        assertNotNull(other.warning());
        assertTrue(other.warning(), other.warning().contains("ShortFast") && other.warning().contains("LongFast"));
        assertThrows(IllegalArgumentException.class, () -> protocol.planJoin(offer(null, "", new byte[]{1})));
        assertThrows(IllegalArgumentException.class, () -> protocol.planJoin(
                ChannelLink.parse("meshcore://channel/add?name=Ops&secret=00112233445566778899aabbccddeeff")));
    }

    @Test
    public void addsTheChannelAndReadsItBack() throws Exception {
        // The offered channel shares position (module_settings position_precision 32); the joined one must not.
        byte[] withPosition = new ProtoWriter().raw(ChannelLinkTest.settings("Hike", HIKE_KEY))
                .binaryField(7, new ProtoWriter().varintField(1, 32).bytes()).bytes();
        protocol.joinChannels(MeshtasticProtocol.readChannelSet(new ProtoWriter().binaryField(1, withPosition).bytes()));
        Proto keyRequest = admin(radio.writes.get(0));
        assertEquals("asks for slot 2 to get a session key", 3, keyRequest.number(1));
        assertTrue("wants a response", decoded(radio.writes.get(0)).number(3) == 1);

        // The radio answers with the empty slot and a session key.
        receive(adminReply(radio.writes.get(0), new ProtoWriter()
                .binaryField(2, channel(2, null, 0)).binaryField(101, SESSION).bytes()));
        assertEquals("no begin/commit pair, which would restart the radio", 3, radio.writes.size());
        Proto set = admin(radio.writes.get(1));
        assertArrayEquals("session key carried", SESSION, set.binary(101));
        Proto written = set.message(33);
        assertEquals(2, written.number(1));
        assertEquals("secondary", 2, written.number(3));
        assertArrayEquals("module settings (position) left out", ChannelLinkTest.settings("Hike", HIKE_KEY), written.binary(2));
        assertEquals("reads slot 2 back", 3, admin(radio.writes.get(2)).number(1));

        receive(adminReply(radio.writes.get(2), new ProtoWriter()
                .binaryField(2, channel(2, ChannelLinkTest.settings("Hike", HIKE_KEY), 2)).bytes()));
        assertEquals("Channel Hike added to your radio.", radio.notice);
        assertTrue(radio.destinations.stream().anyMatch(d -> d.label().equals("Hike") && d.id().equals("channel:2")));
        assertThrows(IllegalArgumentException.class,
                () -> protocol.planJoin(offer(ChannelLinkTest.lora(true, 0, 1), "Hike", HIKE_KEY)));
    }

    @Test
    public void reportsARefusal() throws Exception {
        protocol.joinChannels(offer(ChannelLinkTest.lora(true, 0, 1), "Hike", HIKE_KEY));
        long id = packet(radio.writes.get(0)).number(6);
        // Routing error 36: bad session key.
        byte[] routing = new ProtoWriter().varintField(3, 36).bytes();
        byte[] data = new ProtoWriter().varintField(1, 5).binaryField(2, routing).fixed32Field(6, id).bytes();
        receive(new ProtoWriter().binaryField(2, new ProtoWriter().fixed32Field(1, OWN).fixed32Field(2, OWN)
                .binaryField(4, data).bytes()).bytes());
        assertEquals("The radio refused the channel because its session key expired. Try again.", radio.notice);
        // A new attempt may start straight away.
        radio.writes.clear();
        protocol.joinChannels(offer(ChannelLinkTest.lora(true, 0, 1), "Hike", HIKE_KEY));
        assertEquals(1, radio.writes.size());
    }

    @Test
    public void stopsWhenTheSlotIsNoLongerFree() throws Exception {
        protocol.joinChannels(offer(null, "Hike", HIKE_KEY));
        // Another app filled slot 2 since MeshParty connected.
        receive(adminReply(radio.writes.get(0), new ProtoWriter()
                .binaryField(2, channel(2, ChannelLinkTest.settings("Other", OPS_KEY), 2)).bytes()));
        assertEquals("The channels on your radio changed. Try again.", radio.notice);
        assertEquals("nothing written", 1, radio.writes.size());
    }

    @Test
    public void aJoinTheRadioNeverAnswersEnds() {
        protocol.joinChannels(offer(null, "Hike", HIKE_KEY));
        assertThrows(IllegalStateException.class, () -> protocol.joinChannels(offer(null, "Hike", HIKE_KEY)));
        assertTrue(protocol.expireJoin());
        assertEquals("The radio did not answer while adding the channel.", radio.notice);
        protocol.joinChannels(offer(null, "Hike", HIKE_KEY));
    }

    @Test
    public void anUnrelatedAdminErrorDoesNotEndTheJoin() throws Exception {
        protocol.refreshSetup();
        byte[] setupRequest = radio.writes.get(0);
        protocol.joinChannels(offer(null, "Hike", HIKE_KEY));
        long id = packet(setupRequest).number(6);
        byte[] data = new ProtoWriter().varintField(1, 5).binaryField(2, new ProtoWriter().varintField(3, 4).bytes())
                .fixed32Field(6, id).bytes();
        radio.notice = null;
        receive(new ProtoWriter().binaryField(2, new ProtoWriter().fixed32Field(1, OWN).fixed32Field(2, OWN)
                .binaryField(4, data).bytes()).bytes());
        assertNull("the join is not blamed", radio.notice);
        assertThrows("the join is still running", IllegalStateException.class,
                () -> protocol.joinChannels(offer(null, "Hike", HIKE_KEY)));
    }

    @Test
    public void refusesWhenEverySlotIsTaken() throws Exception {
        for (int slot = 2; slot < MeshtasticProtocol.MAX_CHANNELS; slot++) {
            receive(channelFrame(slot, ChannelLinkTest.settings("C" + slot, new byte[]{(byte) slot}), 2));
        }
        IllegalArgumentException full = assertThrows(IllegalArgumentException.class,
                () -> protocol.planJoin(offer(null, "Hike", HIKE_KEY)));
        assertEquals("Your radio has no free channel slot. Remove a channel in the Meshtastic app first.", full.getMessage());
    }

    @Test
    public void aCreatedChannelIsWrittenAsASecondaryInTheFirstFreeSlot() throws Exception {
        receive(channelFrame(2, ChannelLinkTest.settings("Hike", HIKE_KEY), 2));
        ChannelLink.Offer created = ChannelLink.create(ChannelLink.Network.MESHTASTIC, "Camp", new java.security.SecureRandom());
        ChannelLink.Plan plan = protocol.planJoin(created);
        assertEquals("slot 1 and 2 are taken", List.of(3), plan.slots());
        assertNull(plan.warning());
        protocol.joinChannels(created);
        receive(adminReply(radio.writes.get(0), new ProtoWriter()
                .binaryField(2, channel(3, null, 0)).binaryField(101, SESSION).bytes()));
        Proto written = admin(radio.writes.get(1)).message(33);
        assertEquals(3, written.number(1));
        assertEquals("secondary", 2, written.number(3));
        Proto settings = written.message(2);
        assertEquals("Camp", settings.string(3));
        assertArrayEquals(created.channels().get(0).key(), settings.binary(2));
    }

    @Test
    public void listsEverySecondaryButNeverThePrimaryToLeave() throws Exception {
        receive(channelFrame(4, ChannelLinkTest.settings("", new byte[0]), 2));
        assertEquals(List.of(new ChannelLink.Leavable(1, "Ops"), new ChannelLink.Leavable(4, "Channel 4")),
                protocol.leavableChannels());
        assertEquals("The primary channel cannot be removed.", assertThrows(IllegalArgumentException.class,
                () -> protocol.leaveChannel(0, "LongFast")).getMessage());
        assertThrows(IllegalArgumentException.class, () -> MeshtasticProtocol.disableChannel(0));
        assertThrows(IllegalArgumentException.class, () -> MeshtasticProtocol.disableChannel(MeshtasticProtocol.MAX_CHANNELS));
        assertThrows("an empty slot", IllegalArgumentException.class, () -> protocol.leaveChannel(2, "Channel 2"));
        assertTrue("nothing sent", radio.writes.isEmpty());
    }

    @Test
    public void leavesAChannelByDisablingItsSlotOnly() throws Exception {
        protocol.leaveChannel(1, "Ops");
        assertEquals("reads slot 1 first for the session key", 2, admin(radio.writes.get(0)).number(1));
        assertThrows("busy while removing", IllegalStateException.class,
                () -> protocol.joinChannels(offer(null, "Hike", HIKE_KEY)));
        receive(adminReply(radio.writes.get(0), new ProtoWriter()
                .binaryField(2, channel(1, ChannelLinkTest.settings("Ops", OPS_KEY), 2)).binaryField(101, SESSION).bytes()));
        assertEquals("no begin/commit pair, which would restart the radio", 3, radio.writes.size());
        Proto set = admin(radio.writes.get(1));
        assertArrayEquals("session key carried", SESSION, set.binary(101));
        Proto written = set.message(33);
        assertEquals(1, written.number(1));
        assertEquals("disabled", 0, written.number(3));
        assertTrue("no settings", !written.contains(2));
        assertArrayEquals(new ProtoWriter().binaryField(33, new ProtoWriter().varintField(1, 1).varintField(3, 0).bytes()).bytes(),
                MeshtasticProtocol.disableChannel(1));
        assertEquals("reads slot 1 back", 2, admin(radio.writes.get(2)).number(1));

        assertTrue("not reported as removed before the read-back", radio.removed.isEmpty());
        receive(adminReply(radio.writes.get(2), new ProtoWriter().binaryField(2, channel(1, null, 0)).bytes()));
        assertEquals("Channel Ops removed from your radio.", radio.notice);
        assertEquals(List.of("channel:1"), radio.removed);
        assertTrue(radio.destinations.stream().noneMatch(d -> d.id().equals("channel:1")));
        assertTrue(radio.destinations.stream().anyMatch(d -> d.id().equals("channel:0")));
        assertTrue(protocol.leavableChannels().isEmpty());
    }

    @Test
    public void stopsALeaveWhenTheSlotChanged() throws Exception {
        protocol.leaveChannel(1, "Ops");
        // Another app put a different channel in slot 1 since MeshParty connected.
        receive(adminReply(radio.writes.get(0), new ProtoWriter()
                .binaryField(2, channel(1, ChannelLinkTest.settings("Ops", HIKE_KEY), 2)).bytes()));
        assertEquals("The channels on your radio changed. Try again.", radio.notice);
        assertEquals("nothing written", 1, radio.writes.size());
        assertTrue(radio.removed.isEmpty());
    }

    @Test
    public void aLeaveTheRadioNeverAnswersEnds() {
        long first = protocol.leaveChannel(1, "Ops");
        assertTrue(protocol.expireLeave(first));
        assertEquals("The radio did not answer while removing the channel.", radio.notice);
        assertTrue(!protocol.expireLeave(first));
        long second = protocol.leaveChannel(1, "Ops");
        assertTrue("an earlier removal's timer does not end a later one", !protocol.expireLeave(first));
        assertTrue(protocol.expireLeave(second));
    }

    @Test
    public void aLateRoutingErrorAfterALeaveIsIgnored() throws Exception {
        protocol.leaveChannel(1, "Ops");
        receive(adminReply(radio.writes.get(0), new ProtoWriter()
                .binaryField(2, channel(1, ChannelLinkTest.settings("Ops", OPS_KEY), 2)).binaryField(101, SESSION).bytes()));
        receive(adminReply(radio.writes.get(2), new ProtoWriter().binaryField(2, channel(1, null, 0)).bytes()));
        assertEquals("Channel Ops removed from your radio.", radio.notice);
        long setId = packet(radio.writes.get(1)).number(6);
        byte[] data = new ProtoWriter().varintField(1, 5).binaryField(2, new ProtoWriter().varintField(3, 4).bytes())
                .fixed32Field(6, setId).bytes();
        receive(new ProtoWriter().binaryField(2, new ProtoWriter().fixed32Field(1, OWN).fixed32Field(2, OWN)
                .binaryField(4, data).bytes()).bytes());
        assertEquals("not reported as a setup failure", "Channel Ops removed from your radio.", radio.notice);
        assertNull(radio.setupFailure);
    }

    private static ChannelLink.Offer offer(byte[] lora, Object... nameAndKey) {
        ProtoWriter set = new ProtoWriter();
        for (int i = 0; i < nameAndKey.length; i += 2) {
            set.binaryField(1, ChannelLinkTest.settings((String) nameAndKey[i], (byte[]) nameAndKey[i + 1]));
        }
        if (lora != null) set.binaryField(2, lora);
        return MeshtasticProtocol.readChannelSet(set.bytes());
    }

    private static byte[] channel(int index, byte[] settings, int role) {
        ProtoWriter channel = new ProtoWriter().varintField(1, index);
        if (settings != null) channel.binaryField(2, settings);
        return channel.varintField(3, role).bytes();
    }

    private static byte[] channelFrame(int index, byte[] settings, int role) {
        return new ProtoWriter().binaryField(10, channel(index, settings, role)).bytes();
    }

    /** A FromRadio packet from the own node answering the admin request in {@code request}. */
    private static byte[] adminReply(byte[] request, byte[] admin) throws Exception {
        long id = packet(request).number(6);
        byte[] data = new ProtoWriter().varintField(1, 6).binaryField(2, admin).fixed32Field(6, id).bytes();
        return new ProtoWriter().binaryField(2, new ProtoWriter().fixed32Field(1, OWN).fixed32Field(2, OWN)
                .binaryField(4, data).bytes()).bytes();
    }

    private static Proto packet(byte[] toRadio) throws Exception {
        return Proto.parse(toRadio).message(1);
    }

    private static Proto decoded(byte[] toRadio) throws Exception {
        return packet(toRadio).message(4);
    }

    private static Proto admin(byte[] toRadio) throws Exception {
        Proto data = decoded(toRadio);
        assertEquals("admin port", 6, data.number(1));
        return Proto.parse(data.binary(2));
    }

    private void receive(byte[] frame) {
        protocol.onBytes(frame);
    }

    private static final class Radio implements RadioProtocol.Link, RadioProtocol.Events {
        final List<byte[]> writes = new ArrayList<>();
        List<RadioProtocol.Destination> destinations = List.of();
        boolean ready;
        String notice;
        String setupFailure;
        final List<String> removed = new ArrayList<>();

        @Override public void channelRemoved(String channelId) { removed.add(channelId); }
        @Override public void setupFailed(java.util.function.Supplier<String> information) { setupFailure = information.get(); }
        @Override public void write(byte[] frame) { writes.add(frame); }
        @Override public void read() { }
        @Override public void ready() { ready = true; }
        @Override public void destinations(List<RadioProtocol.Destination> list) { destinations = list; }
        @Override public void message(RadioProtocol.Destination replyTo, String senderId, String author, String body, long time) { }
        @Override public void notice(java.util.function.Supplier<String> information) { notice = information.get(); }
        @Override public void failed(java.util.function.Supplier<String> information) { throw new AssertionError(information.get()); }
    }
}
