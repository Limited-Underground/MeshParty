package com.limitedunderground.meshinbox;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.os.Looper;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** MeshCore channel share and join (0.2.5) against simulated Companion Protocol frames. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class MeshCoreChannelJoinTest {
    private static final byte[] PUBLIC = ChannelLink.parseHex("8b3387e9c5cdea6ac9e5edbaa115cd72");
    private static final byte[] OPS = ChannelLink.parseHex("00112233445566778899aabbccddeeff");
    private static final byte[] HIKE = ChannelLink.parseHex("ffeeddccbbaa99887766554433221100");

    private MeshCoreProtocol protocol;
    private Radio radio;

    @Before
    public void connect() {
        protocol = new MeshCoreProtocol();
        radio = new Radio();
        protocol.open(radio, radio);
        expect(1); // APP_START
        byte[] self = new byte[90];
        self[0] = 5;
        System.arraycopy("Me".getBytes(StandardCharsets.UTF_8), 0, self, 58, 2);
        protocol.onBytes(self);
        expect(22); // DEVICE_QUERY
        byte[] device = new byte[82];
        device[0] = 13;
        device[1] = 3;
        device[3] = 4; // four channel slots
        protocol.onBytes(device);
        expect(4); // GET_CONTACTS
        protocol.onBytes(new byte[]{2, 0, 0, 0, 0});
        protocol.onBytes(new byte[]{4, 0, 0, 0, 0});
        expectChannelQuery(0);
        protocol.onBytes(channelInfo(0, "Public", PUBLIC));
        expectChannelQuery(1);
        protocol.onBytes(channelInfo(1, "Ops", OPS));
        expectChannelQuery(2);
        protocol.onBytes(channelInfo(2, "", new byte[16]));
        expectChannelQuery(3);
        protocol.onBytes(new byte[]{1, 2}); // slot 3 not found
        assertTrue(radio.ready);
        expect(20); // battery
        protocol.onBytes(new byte[]{12, 0x10, 0x0e});
        expect(10); // message drain
        protocol.onBytes(new byte[]{10});
        radio.writes.clear();
    }

    @Test
    public void sharesEachNamedChannel() {
        List<ChannelLink.Share> shares = protocol.channelShares();
        assertEquals(2, shares.size());
        assertEquals("meshcore://channel/add?name=Public&secret=8b3387e9c5cdea6ac9e5edbaa115cd72", shares.get(0).link());
        assertEquals("Ops", shares.get(1).label());
    }

    @Test
    public void addsTheChannelToTheFreeSlotAndReadsItBack() {
        assertEquals("This channel is already on your radio.", assertThrows(IllegalArgumentException.class,
                () -> protocol.planJoin(ChannelLink.parse(ChannelLink.meshCore("Renamed", OPS)))).getMessage());
        ChannelLink.Offer hike = ChannelLink.parse(ChannelLink.meshCore("Hike", HIKE));
        assertEquals(List.of(2), protocol.planJoin(hike).slots());

        protocol.joinChannels(hike);
        assertArrayEquals("reads slot 2 again before writing to it", new byte[]{31, 2}, radio.writes.get(0));
        assertEquals("nothing written before the slot is confirmed free", 1, radio.writes.size());
        protocol.onBytes(channelInfo(2, "", new byte[16]));
        assertEquals("a mute left on the empty slot must not reach the new channel", List.of("channel:2"), radio.removed);
        byte[] set = radio.writes.get(1);
        assertEquals(50, set.length);
        assertEquals(32, set[0]);
        assertEquals(2, set[1]);
        assertEquals("Hike", new String(set, 2, 4, StandardCharsets.UTF_8));
        assertEquals("name is zero padded", 0, set[6]);
        byte[] secret = new byte[16];
        System.arraycopy(set, 34, secret, 0, 16);
        assertArrayEquals(HIKE, secret);
        assertThrows("busy while adding", IllegalStateException.class,
                () -> protocol.send(new RadioProtocol.Destination("channel:1", "Ops", true), "Hi"));

        protocol.onBytes(new byte[]{0}); // OK
        assertArrayEquals(new byte[]{31, 2}, radio.writes.get(2));
        protocol.onBytes(channelInfo(2, "Hike", HIKE));
        assertEquals("Channel Hike added to your radio.", radio.notice);
        assertTrue(radio.destinations.stream().anyMatch(d -> d.id().equals("channel:2") && d.label().equals("Hike")));
        assertEquals("Your radio has no free channel slot. Remove a channel in the MeshCore app first.",
                assertThrows(IllegalArgumentException.class,
                        () -> protocol.planJoin(ChannelLink.parse(ChannelLink.meshCore("More", PUBLIC.clone()).replace("8b", "7b")))).getMessage());
    }

    @Test
    public void reportsARefusalAndCarriesOn() {
        protocol.joinChannels(ChannelLink.parse(ChannelLink.meshCore("Hike", HIKE)));
        protocol.onBytes(channelInfo(2, "", new byte[16])); // slot 2 is still free
        protocol.onBytes(new byte[]{1, 6}); // ERR_CODE_ILLEGAL_ARG
        assertEquals("The radio refused the channel (error 6).", radio.notice);
        assertEquals("no read-back after a refusal", 2, radio.writes.size());
        long id = protocol.send(new RadioProtocol.Destination("channel:1", "Ops", true), "Hi");
        assertTrue(id > 0);
        assertEquals(3, radio.writes.get(2)[0]);
    }

    @Test
    public void aSlotFilledSinceTheChannelsWereReadIsNotOverwritten() {
        byte[] other = ChannelLink.parseHex("0f0e0d0c0b0a09080706050403020100");
        ChannelLink.Offer hike = ChannelLink.parse(ChannelLink.meshCore("Hike", HIKE));
        protocol.joinChannels(hike);
        assertArrayEquals(new byte[]{31, 2}, radio.writes.get(0));
        // Another app put a channel in slot 2 since MeshParty read the channels.
        protocol.onBytes(channelInfo(2, "Other", other));
        assertEquals("The channels on your radio changed. Try again.", radio.notice);
        assertEquals("nothing written", 1, radio.writes.size());
        assertTrue("the other app's channel now shows", radio.destinations.stream()
                .anyMatch(d -> d.id().equals("channel:2") && d.label().equals("Other")));
        assertEquals("Your radio has no free channel slot. Remove a channel in the MeshCore app first.",
                assertThrows(IllegalArgumentException.class, () -> protocol.planJoin(hike)).getMessage());
        long id = protocol.send(new RadioProtocol.Destination("channel:1", "Ops", true), "Hi");
        assertTrue("the radio is free for other work again", id > 0);
    }

    @Test
    public void aSlotWithAKeyButNoNameIsNotOverwritten() {
        protocol.joinChannels(ChannelLink.parse(ChannelLink.meshCore("Hike", HIKE)));
        protocol.onBytes(channelInfo(2, "", OPS)); // in use: it has a secret
        assertEquals("The channels on your radio changed. Try again.", radio.notice);
        assertEquals("nothing written", 1, radio.writes.size());
    }

    @Test
    public void aJoinWhoseSlotCheckIsNeverAnsweredEndsWithNothingWritten() {
        protocol.joinChannels(ChannelLink.parse(ChannelLink.meshCore("Hike", HIKE)));
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(9));
        assertEquals("The radio did not answer while adding the channel.", radio.notice);
        assertEquals("only the slot check went out", 1, radio.writes.stream().filter(w -> w[0] == 31 || w[0] == 32).count());
    }

    @Test
    public void aCreatedChannelGoesToTheFirstFreeSlot() {
        ChannelLink.Offer created = ChannelLink.create(ChannelLink.Network.MESHCORE, "Camp", new java.security.SecureRandom());
        assertEquals(List.of(2), protocol.planJoin(created).slots());
        protocol.joinChannels(created);
        protocol.onBytes(channelInfo(2, "", new byte[16])); // slot 2 is still free
        byte[] set = radio.writes.get(1);
        assertEquals(32, set[0]);
        assertEquals(2, set[1]);
        byte[] secret = new byte[16];
        System.arraycopy(set, 34, secret, 0, 16);
        assertArrayEquals("the generated secret is written", created.channels().get(0).key(), secret);
    }

    @Test
    public void listsEveryChannelButThePrimaryToLeave() {
        assertEquals(List.of(new ChannelLink.Leavable(1, "Ops")), protocol.leavableChannels());
        assertEquals("The primary channel cannot be removed.", assertThrows(IllegalArgumentException.class,
                () -> protocol.leaveChannel(0, "Public")).getMessage());
        assertThrows(IllegalArgumentException.class, () -> MeshCoreProtocol.clearChannel(0));
        assertThrows("an empty slot", IllegalArgumentException.class, () -> protocol.leaveChannel(2, ""));
        assertThrows("a different name: the channels changed", IllegalArgumentException.class,
                () -> protocol.leaveChannel(1, "Other"));
        assertTrue("nothing sent", radio.writes.isEmpty());
    }

    @Test
    public void leavesAChannelWithAnEmptyNameAndZeroSecretAndReadsItBack() {
        protocol.leaveChannel(1, "Ops");
        assertArrayEquals("reads slot 1 again before clearing it", new byte[]{31, 1}, radio.writes.get(0));
        assertEquals("nothing written before the slot is confirmed", 1, radio.writes.size());
        protocol.onBytes(channelInfo(1, "Ops", OPS));
        byte[] clear = radio.writes.get(1);
        assertEquals("same size as CMD_SET_CHANNEL for a join", 50, clear.length);
        assertEquals(32, clear[0]);
        assertEquals(1, clear[1]);
        for (int i = 2; i < 50; i++) assertEquals("name and secret all zero", 0, clear[i]);
        assertThrows("busy while removing", IllegalStateException.class,
                () -> protocol.joinChannels(ChannelLink.parse(ChannelLink.meshCore("Hike", HIKE))));

        protocol.onBytes(new byte[]{0}); // OK
        assertArrayEquals(new byte[]{31, 1}, radio.writes.get(2));
        assertTrue("not reported as removed before the read-back", radio.removed.isEmpty());
        protocol.onBytes(channelInfo(1, "", new byte[16]));
        assertEquals("Channel Ops removed from your radio.", radio.notice);
        assertEquals("the removal is reported once the radio confirmed it", List.of("channel:1"), radio.removed);
        assertTrue(radio.destinations.stream().noneMatch(d -> d.id().equals("channel:1")));
        assertTrue(protocol.leavableChannels().isEmpty());
        assertEquals("the freed slot is the first free one again", List.of(1),
                protocol.planJoin(ChannelLink.parse(ChannelLink.meshCore("Hike", HIKE))).slots());
    }

    @Test
    public void reportsARefusedRemoval() {
        protocol.leaveChannel(1, "Ops");
        protocol.onBytes(channelInfo(1, "Ops", OPS)); // slot 1 still holds Ops
        protocol.onBytes(new byte[]{1, 6});
        assertEquals("The radio refused to remove the channel (error 6).", radio.notice);
        assertEquals("no read-back after a refusal", 2, radio.writes.size());
        assertEquals(List.of(new ChannelLink.Leavable(1, "Ops")), protocol.leavableChannels());
        assertTrue("the channel stays, so its mute must stay too", radio.removed.isEmpty());
    }

    @Test
    public void aChannelReplacedSinceItWasPickedIsNotRemoved() {
        protocol.leaveChannel(1, "Ops");
        // Another app put a different channel with the same name in slot 1.
        protocol.onBytes(channelInfo(1, "Ops", HIKE));
        assertEquals("The channels on your radio changed. Try again.", radio.notice);
        assertEquals("nothing written", 1, radio.writes.size());
        assertTrue(radio.removed.isEmpty());

        protocol.leaveChannel(1, "Ops");
        protocol.onBytes(channelInfo(1, "Renamed", HIKE));
        assertEquals("The channels on your radio changed. Try again.", radio.notice);
        assertEquals("nothing written for a renamed channel either", 2, radio.writes.size());
        assertEquals(List.of(new ChannelLink.Leavable(1, "Renamed")), protocol.leavableChannels());
        assertTrue(radio.removed.isEmpty());
    }

    @Test
    public void aChannelAlreadyGoneIsNotWrittenTo() {
        protocol.leaveChannel(1, "Ops");
        protocol.onBytes(new byte[]{1, 2}); // ERR_CODE_NOT_FOUND for the check: the slot is empty now
        assertEquals("The channels on your radio changed. Try again.", radio.notice);
        assertEquals("nothing written", 1, radio.writes.size());
        assertTrue(protocol.leavableChannels().isEmpty());
        assertEquals("the slot is seen empty, so a mute kept for it goes", List.of("channel:1"), radio.removed);
        assertEquals("the same slot answered not found on a join is not written to either",
                List.of(1), protocol.planJoin(ChannelLink.parse(ChannelLink.meshCore("Hike", HIKE))).slots());
        protocol.joinChannels(ChannelLink.parse(ChannelLink.meshCore("Hike", HIKE)));
        protocol.onBytes(new byte[]{1, 2}); // ERR_CODE_NOT_FOUND for the join's slot check
        assertEquals("The channels on your radio changed. Try again.", radio.notice);
        assertEquals("no channel write", 0, radio.writes.stream().filter(w -> w[0] == 32).count());
        assertEquals("the next try takes another slot", List.of(2),
                protocol.planJoin(ChannelLink.parse(ChannelLink.meshCore("Hike", HIKE))).slots());
    }

    @Test
    public void aRemovalTheRadioNeverAnswersKeepsTheChannel() {
        protocol.leaveChannel(1, "Ops");
        protocol.onBytes(channelInfo(1, "Ops", OPS));
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(9));
        assertEquals("The radio did not answer while removing the channel.", radio.notice);
        assertEquals(List.of(new ChannelLink.Leavable(1, "Ops")), protocol.leavableChannels());
        assertTrue("not confirmed, so its mute must stay", radio.removed.isEmpty());
    }

    @Test
    public void aClearedSlotAnsweredAsNotFoundCountsAsRemoved() {
        protocol.leaveChannel(1, "Ops");
        protocol.onBytes(channelInfo(1, "Ops", OPS)); // slot 1 still holds Ops
        protocol.onBytes(new byte[]{0}); // OK
        protocol.onBytes(new byte[]{1, 2}); // ERR_CODE_NOT_FOUND for the read-back
        assertEquals("Channel Ops removed from your radio.", radio.notice);
        assertEquals(List.of("channel:1"), radio.removed);
        assertTrue(protocol.leavableChannels().isEmpty());
        assertTrue(radio.destinations.stream().noneMatch(d -> d.id().equals("channel:1")));
    }

    /** I-451: the text is built when shown, after the command it names has ended. */
    @Test
    public void aRefusedSetupCommandIsStillNamedLaterAndInTheNewLanguage() {
        protocol.applySetup(new MeshCoreSetup.Request(null, "Base", MeshCoreSetup.Advert.NONE));
        protocol.onBytes(new byte[]{1, 6}); // the radio refuses the name
        assertEquals("The radio refused the name command (error 6).", radio.setupFailure.get());
        String english = radio.setupFailure.get();
        try {
            RuntimeEnvironment.setQualifiers("de");
            assertNotEquals(english, radio.setupFailure.get());
        } finally {
            RuntimeEnvironment.setQualifiers("en");
        }
    }

    private void expect(int command) {
        byte[] last = radio.writes.get(radio.writes.size() - 1);
        assertEquals(command, last[0]);
    }

    private void expectChannelQuery(int slot) {
        byte[] last = radio.writes.get(radio.writes.size() - 1);
        assertArrayEquals(new byte[]{31, (byte) slot}, last);
    }

    private static byte[] channelInfo(int slot, String name, byte[] secret) {
        byte[] frame = new byte[50];
        frame[0] = 18;
        frame[1] = (byte) slot;
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(bytes, 0, frame, 2, bytes.length);
        System.arraycopy(secret, 0, frame, 34, 16);
        return frame;
    }

    private static final class Radio implements RadioProtocol.Link, RadioProtocol.Events {
        final List<byte[]> writes = new ArrayList<>();
        final List<String> removed = new ArrayList<>();
        List<RadioProtocol.Destination> destinations = List.of();
        boolean ready;
        String notice;
        java.util.function.Supplier<String> setupFailure;

        @Override public void channelRemoved(String channelId) { removed.add(channelId); }
        @Override public void write(byte[] frame) { writes.add(frame); }
        @Override public void read() { }
        @Override public void ready() { ready = true; }
        @Override public void destinations(List<RadioProtocol.Destination> list) { destinations = list; }
        @Override public void message(RadioProtocol.Destination replyTo, String senderId, String author, String body, long time) { }
        @Override public void notice(java.util.function.Supplier<String> information) { notice = information.get(); }
        @Override public void setupFailed(java.util.function.Supplier<String> information) { setupFailure = information; }
        @Override public void failed(java.util.function.Supplier<String> information) { throw new AssertionError(information.get()); }
    }
}
