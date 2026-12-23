package com.limitedunderground.meshinbox;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.limitedunderground.meshinbox.MeshtasticProtocol.Proto;
import com.limitedunderground.meshinbox.MeshtasticProtocol.ProtoWriter;

import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Meshtastic contact share and add (0.2.6) against simulated PhoneAPI frames. */
public class MeshtasticContactAddTest {
    private static final long OWN = 0x0a0b0c0dL;
    private static final long KNOWN = 0x11223344L;
    private static final long NEW = 0x55667788L;
    private static final byte[] OWN_KEY = ChannelLink.parseHex("0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20");
    private static final byte[] KNOWN_KEY = ChannelLink.parseHex("f0e0d0c0b0a090807060504030201000f0e0d0c0b0a090807060504030201000");
    private static final byte[] SESSION = {7, 7, 7, 7, 7, 7, 7, 7};

    private MeshtasticProtocol protocol;
    private Radio radio;

    @Before
    public void connect() throws Exception {
        protocol = new MeshtasticProtocol();
        radio = new Radio();
        protocol.open(radio, radio);
        long nonce = Proto.parse(radio.writes.get(0)).number(3);
        receive(new ProtoWriter().binaryField(3, new ProtoWriter().varintField(1, OWN).bytes()).bytes());
        byte[] ownUser = new ProtoWriter().binaryField(1, "!0a0b0c0d".getBytes(StandardCharsets.UTF_8))
                .binaryField(2, "Base Camp".getBytes(StandardCharsets.UTF_8))
                .binaryField(3, "BC".getBytes(StandardCharsets.UTF_8))
                .binaryField(4, new byte[]{1, 2, 3, 4, 5, 6})
                .varintField(5, 43).binaryField(8, OWN_KEY).bytes();
        receive(nodeInfo(OWN, ownUser));
        receive(nodeInfo(KNOWN, ContactLinkTest.user("Known", "KN", KNOWN_KEY)));
        receive(new ProtoWriter().binaryField(10, new ProtoWriter().varintField(1, 0)
                .binaryField(2, ChannelLinkTest.settings("", new byte[]{1})).varintField(3, 1).bytes()).bytes());
        receive(new ProtoWriter().varintField(7, nonce).bytes());
        assertTrue(radio.ready);
        radio.writes.clear();
    }

    @Test
    public void sharesItsOwnContactWithoutTheOldMacAddress() throws Exception {
        String link = protocol.contactShare();
        assertTrue(link.startsWith("https://meshtastic.org/v/#"));
        ContactLink.Contact own = ContactLink.parse(link);
        assertEquals(OWN, own.nodeNumber());
        assertEquals("Base Camp", own.name());
        assertArrayEquals(OWN_KEY, own.publicKey());
        assertFalse(Proto.parse(own.user()).contains(4));
    }

    @Test
    public void addsAContactAfterGettingTheSessionKey() throws Exception {
        ContactLink.Contact contact = contact(NEW, "Hiker", ContactLinkTest.KEY);
        protocol.addContact(contact);
        assertEquals(1, radio.writes.size());
        Proto ownerRequest = admin(radio.writes.get(0));
        assertEquals("asks for the owner, which brings the session key", 1, ownerRequest.number(3));
        assertThrows("one change at a time", IllegalStateException.class, () -> protocol.addContact(contact));
        assertThrows(IllegalStateException.class,
                () -> protocol.joinChannels(MeshtasticProtocol.readChannelSet(ChannelLinkTest.channelSet(
                        ChannelLinkTest.settings("Hike", new byte[16]), null))));

        receive(adminReply(radio.writes.get(0), new ProtoWriter()
                .binaryField(4, ContactLinkTest.user("Base Camp", "BC", OWN_KEY)).binaryField(101, SESSION).bytes()));
        assertEquals(2, radio.writes.size());
        Proto add = admin(radio.writes.get(1));
        assertArrayEquals("session key carried", SESSION, add.binary(101));
        Proto shared = add.message(66);
        assertEquals(NEW, shared.number(1));
        assertArrayEquals(contact.user(), shared.binary(2));
        assertTrue("acknowledgement wanted", packet(radio.writes.get(1)).number(10) == 1);
        assertFalse("no begin/commit edit, which would restart the radio",
                admin(radio.writes.get(1)).contains(64) || admin(radio.writes.get(1)).contains(65));

        receive(routing(radio.writes.get(1), 0));
        assertEquals("Contact Hiker (!55667788) added to your radio.", radio.notice);
        assertTrue(radio.nodes.stream().anyMatch(n -> n.name().equals("Hiker") && n.shortId().equals("!55667788")));
        assertTrue("a direct message destination", radio.destinations.stream().anyMatch(d -> d.label().equals("Hiker (!55667788)")));
        // Done: another change may start.
        protocol.addContact(contact(0x99887766L, "Other", ContactLinkTest.KEY.clone()));
    }

    @Test
    public void theOwnerRequestsAcknowledgementIsNotTheResult() throws Exception {
        protocol.addContact(contact(NEW, "Hiker", ContactLinkTest.KEY));
        radio.notice = null;
        receive(routing(radio.writes.get(0), 0));
        assertNull(radio.notice);
        assertEquals("still waiting for the owner reply", 1, radio.writes.size());
    }

    @Test
    public void reportsARefusal() throws Exception {
        protocol.addContact(contact(NEW, "Hiker", ContactLinkTest.KEY));
        receive(adminReply(radio.writes.get(0), new ProtoWriter().binaryField(101, SESSION).bytes()));
        receive(routing(radio.writes.get(1), 36));
        assertEquals("The radio refused the contact because its session key expired. Try again.", radio.notice);
        assertTrue(radio.nodes.stream().noneMatch(n -> n.name().equals("Hiker")));
        radio.writes.clear();
        protocol.addContact(contact(NEW, "Hiker", ContactLinkTest.KEY));
        receive(adminReply(radio.writes.get(0), new ProtoWriter().binaryField(101, SESSION).bytes()));
        receive(routing(radio.writes.get(1), 4));
        assertEquals("The radio refused the contact (routing code 4).", radio.notice);
    }

    @Test
    public void anAddTheRadioNeverAnswersEnds() {
        ContactLink.Contact contact = contact(NEW, "Hiker", ContactLinkTest.KEY);
        protocol.addContact(contact);
        assertFalse("another add's timer does not end this one",
                protocol.expireContact(contact(NEW, "Hiker", ContactLinkTest.KEY)));
        assertTrue(protocol.expireContact(contact));
        assertEquals("The radio did not answer while adding the contact.", radio.notice);
        protocol.addContact(contact);
    }

    @Test
    public void neverReplacesAKnownKeyOrAddsItself() {
        assertEquals("Your radio already knows this node with a different key. MeshParty does not replace it.",
                assertThrows(IllegalArgumentException.class,
                        () -> protocol.checkContact(contact(KNOWN, "Known", ContactLinkTest.KEY))).getMessage());
        protocol.checkContact(contact(KNOWN, "Known", KNOWN_KEY)); // same key: kept as a contact
        assertEquals("This code is for your own radio.", assertThrows(IllegalArgumentException.class,
                () -> protocol.checkContact(contact(OWN, "Me", OWN_KEY))).getMessage());
        assertEquals("This code is for your own radio.", assertThrows(IllegalArgumentException.class,
                () -> protocol.checkContact(contact(NEW, "Copy", OWN_KEY))).getMessage());
        assertEquals("This code is for a MeshCore contact. Connect a MeshCore radio to add it.",
                assertThrows(IllegalArgumentException.class, () -> protocol.checkContact(
                        ContactLink.parse(ContactLink.meshCore("A", ContactLinkTest.KEY, 1)))).getMessage());
        assertTrue("nothing sent", radio.writes.isEmpty());
    }

    private static ContactLink.Contact contact(long node, String name, byte[] key) {
        return ContactLink.parse(ContactLink.meshtastic(node, ContactLinkTest.user(name, name.substring(0, 2), key)));
    }

    private static byte[] nodeInfo(long number, byte[] user) {
        return new ProtoWriter().binaryField(4, new ProtoWriter().varintField(1, number).binaryField(2, user).bytes()).bytes();
    }

    /** A FromRadio packet from the own node answering the admin request in {@code request}. */
    private static byte[] adminReply(byte[] request, byte[] admin) throws Exception {
        long id = packet(request).number(6);
        byte[] data = new ProtoWriter().varintField(1, 6).binaryField(2, admin).fixed32Field(6, id).bytes();
        return new ProtoWriter().binaryField(2, new ProtoWriter().fixed32Field(1, OWN).fixed32Field(2, OWN)
                .binaryField(4, data).bytes()).bytes();
    }

    /** A routing acknowledgement (error 0) or refusal for the request in {@code request}. */
    private static byte[] routing(byte[] request, int error) throws Exception {
        long id = packet(request).number(6);
        byte[] data = new ProtoWriter().varintField(1, 5).binaryField(2, new ProtoWriter().varintField(3, error).bytes())
                .fixed32Field(6, id).bytes();
        return new ProtoWriter().binaryField(2, new ProtoWriter().fixed32Field(1, OWN).fixed32Field(2, OWN)
                .binaryField(4, data).bytes()).bytes();
    }

    private static Proto packet(byte[] toRadio) throws Exception {
        return Proto.parse(toRadio).message(1);
    }

    private static Proto admin(byte[] toRadio) throws Exception {
        Proto data = packet(toRadio).message(4);
        assertEquals("admin port", 6, data.number(1));
        return Proto.parse(data.binary(2));
    }

    private void receive(byte[] frame) {
        protocol.onBytes(frame);
    }

    private static final class Radio implements RadioProtocol.Link, RadioProtocol.Events {
        final List<byte[]> writes = new ArrayList<>();
        List<RadioProtocol.Destination> destinations = List.of();
        List<RadioProtocol.Node> nodes = List.of();
        boolean ready;
        String notice;

        @Override public void write(byte[] frame) { writes.add(frame); }
        @Override public void read() { }
        @Override public void ready() { ready = true; }
        @Override public void destinations(List<RadioProtocol.Destination> list) { destinations = list; }
        @Override public void nodes(List<RadioProtocol.Node> list) { nodes = list; }
        @Override public void message(RadioProtocol.Destination replyTo, String senderId, String author, String body, long time) { }
        @Override public void notice(java.util.function.Supplier<String> information) { notice = information.get(); }
        @Override public void failed(java.util.function.Supplier<String> information) { throw new AssertionError(information.get()); }
    }
}
