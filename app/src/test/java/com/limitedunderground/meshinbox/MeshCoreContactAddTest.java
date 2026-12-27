package com.limitedunderground.meshinbox;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** MeshCore contact share and add (0.2.6) against simulated Companion Protocol frames. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class MeshCoreContactAddTest {
    private static final byte[] OWN_KEY = ChannelLink.parseHex("0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20");
    private static final byte[] FRIEND_KEY = ChannelLink.parseHex("f0e0d0c0b0a090807060504030201000f0e0d0c0b0a090807060504030201000");

    private MeshCoreProtocol protocol;
    private Radio radio;

    @Before
    public void connect() {
        protocol = new MeshCoreProtocol();
        radio = new Radio();
        protocol.open(radio, radio);
        byte[] self = new byte[90];
        self[0] = 5;
        self[1] = 1; // ADV_TYPE_CHAT
        System.arraycopy(OWN_KEY, 0, self, 4, 32);
        System.arraycopy("Base Camp".getBytes(StandardCharsets.UTF_8), 0, self, 58, 9);
        protocol.onBytes(self);
        byte[] device = new byte[82];
        device[0] = 13;
        device[1] = 3;
        device[3] = 0; // no channel slots, to keep the handshake short
        protocol.onBytes(device);
        protocol.onBytes(new byte[]{2, 0, 0, 0, 0});
        protocol.onBytes(contactRecord(FRIEND_KEY, 1, "Friend"));
        protocol.onBytes(new byte[]{4, 0, 0, 0, 0});
        assertTrue(radio.ready);
        protocol.onBytes(new byte[]{12, 0x10, 0x0e}); // battery
        protocol.onBytes(new byte[]{10}); // no more messages
        radio.writes.clear();
    }

    @Test
    public void aMessageTooLongForTheLinkIsRefusedBeforeAnythingIsWritten() {
        var friend = radio.destinations.get(0);
        radio.largestFrame = 7 + 6 + 20;
        protocol.checkSend(friend, "x".repeat(20));
        assertTrue("checking sends nothing", radio.writes.isEmpty());
        assertThrows(IllegalArgumentException.class, () -> protocol.checkSend(friend, "x".repeat(21)));
        assertThrows(IllegalArgumentException.class, () -> protocol.send(friend, "x".repeat(21)));
        assertTrue(radio.writes.isEmpty());
        // The connection is still there, and the longest text that fits is exactly the largest frame.
        protocol.send(friend, "x".repeat(20));
        assertEquals(1, radio.writes.size());
        assertEquals(radio.largestFrame, radio.writes.get(0).length);
    }

    @Test
    public void sharesItsOwnContact() {
        String link = protocol.contactShare();
        assertEquals("meshcore://contact/add?name=Base%20Camp&public_key="
                + "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20&type=1", link);
        ContactLink.Contact back = ContactLink.parse(link);
        assertArrayEquals(OWN_KEY, back.publicKey());
    }

    @Test
    public void theAddFrameHasTheContactRecordLayout() {
        byte[] key = ContactLinkTest.KEY;
        byte[] frame = MeshCoreProtocol.addContactFrame("Hut", key, 3);
        assertEquals("command, key, type, flags, path length, path, name, advert time", 1 + 32 + 3 + 64 + 32 + 4, frame.length);
        assertEquals(MeshCoreProtocol.ADD_CONTACT_BYTES, frame.length);
        assertEquals(9, frame[0]);
        byte[] written = new byte[32];
        System.arraycopy(frame, 1, written, 0, 32);
        assertArrayEquals(key, written);
        assertEquals(3, frame[33]);
        assertEquals("no flags", 0, frame[34]);
        assertEquals("no route yet: flood", -1, frame[35]);
        for (int i = 36; i < 100; i++) assertEquals("empty path", 0, frame[i]);
        assertEquals("Hut", new String(frame, 100, 3, StandardCharsets.UTF_8));
        assertEquals("name is zero padded", 0, frame[103]);
        for (int i = 132; i < 136; i++) assertEquals("not heard yet", 0, frame[i]);
        assertThrows(IllegalArgumentException.class, () -> MeshCoreProtocol.addContactFrame("Hut", new byte[32], 1));
        assertThrows(IllegalArgumentException.class, () -> MeshCoreProtocol.addContactFrame("Hut", key, 5));
        assertThrows(IllegalArgumentException.class, () -> MeshCoreProtocol.addContactFrame("x".repeat(32), key, 1));
    }

    @Test
    public void addsAContactAndListsIt() {
        ContactLink.Contact hiker = ContactLink.parse(ContactLink.meshCore("Hiker", ContactLinkTest.KEY, 1));
        protocol.addContact(hiker);
        assertEquals(1, radio.writes.size());
        assertArrayEquals(MeshCoreProtocol.addContactFrame("Hiker", ContactLinkTest.KEY, 1), radio.writes.get(0));
        assertThrows("busy while adding", IllegalStateException.class,
                () -> protocol.send(new RadioProtocol.Destination(ChannelLink.hex(FRIEND_KEY), "Friend", false), "Hi"));

        protocol.onBytes(new byte[]{0}); // OK
        assertEquals("Contact Hiker added to your radio.", radio.notice);
        assertTrue(radio.destinations.stream().anyMatch(d -> d.label().equals("Hiker") && d.id().equals(ContactLinkTest.KEY_HEX)));
        assertTrue(radio.nodes.stream().anyMatch(n -> n.name().equals("Hiker")));
        assertEquals("This contact is already on your radio.",
                assertThrows(IllegalArgumentException.class, () -> protocol.checkContact(hiker)).getMessage());
    }

    @Test
    public void refusesWhatItShouldNotAdd() {
        assertEquals("This contact is already on your radio.", assertThrows(IllegalArgumentException.class,
                () -> protocol.checkContact(ContactLink.parse(ContactLink.meshCore("Renamed", FRIEND_KEY, 1)))).getMessage());
        assertEquals("This code is for your own radio.", assertThrows(IllegalArgumentException.class,
                () -> protocol.checkContact(ContactLink.parse(ContactLink.meshCore("Me", OWN_KEY, 1)))).getMessage());
        assertEquals("This code is for a Meshtastic contact. Connect a Meshtastic radio to add it.",
                assertThrows(IllegalArgumentException.class, () -> protocol.checkContact(ContactLink.parse(
                        ContactLink.meshtastic(0x1234, ContactLinkTest.user("A", "A", ContactLinkTest.KEY))))).getMessage());
        assertTrue("nothing sent", radio.writes.isEmpty());
    }

    @Test
    public void aFullContactListIsExplainedAndTheRadioCarriesOn() {
        protocol.addContact(ContactLink.parse(ContactLink.meshCore("Hiker", ContactLinkTest.KEY, 1)));
        protocol.onBytes(new byte[]{1, 3}); // ERR_CODE_TABLE_FULL
        assertEquals("Your radio’s contact list is full. Remove a contact in the MeshCore app first.", radio.notice);
        assertTrue(radio.destinations.stream().noneMatch(d -> d.label().equals("Hiker")));
        long id = protocol.send(new RadioProtocol.Destination(ChannelLink.hex(FRIEND_KEY), "Friend", false), "Hi");
        assertTrue(id > 0);
        assertEquals(2, radio.writes.get(1)[0]);
    }

    @Test
    public void anotherRefusalShowsItsCode() {
        protocol.addContact(ContactLink.parse(ContactLink.meshCore("Hiker", ContactLinkTest.KEY, 2)));
        protocol.onBytes(new byte[]{1, 6});
        assertEquals("The radio refused the contact (error 6).", radio.notice);
    }

    /** RESP_CODE_CONTACT: code, key, type, flags, path length, path (64), name (32), advert time, ... */
    private static byte[] contactRecord(byte[] key, int type, String name) {
        byte[] frame = new byte[148];
        frame[0] = 3;
        System.arraycopy(key, 0, frame, 1, 32);
        frame[33] = (byte) type;
        frame[35] = (byte) -1;
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(bytes, 0, frame, 100, bytes.length);
        return frame;
    }

    private static final class Radio implements RadioProtocol.Link, RadioProtocol.Events {
        final List<byte[]> writes = new ArrayList<>();
        List<RadioProtocol.Destination> destinations = List.of();
        List<RadioProtocol.Node> nodes = List.of();
        boolean ready;
        String notice;

        int largestFrame = 512;

        @Override public void write(byte[] frame) { writes.add(frame); }
        @Override public void checkWrite(int bytes) {
            if (bytes > largestFrame) throw new IllegalArgumentException("Too long for this link");
        }
        @Override public void read() { }
        @Override public void ready() { ready = true; }
        @Override public void destinations(List<RadioProtocol.Destination> list) { destinations = list; }
        @Override public void nodes(List<RadioProtocol.Node> list) { nodes = list; }
        @Override public void message(RadioProtocol.Destination replyTo, String senderId, String author, String body, long time) { }
        @Override public void notice(java.util.function.Supplier<String> information) { notice = information.get(); }
        @Override public void failed(java.util.function.Supplier<String> information) { throw new AssertionError(information.get()); }
    }
}
