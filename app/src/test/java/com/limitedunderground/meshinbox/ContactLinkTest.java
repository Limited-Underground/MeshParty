package com.limitedunderground.meshinbox;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.limitedunderground.meshinbox.MeshtasticProtocol.Proto;
import com.limitedunderground.meshinbox.MeshtasticProtocol.ProtoWriter;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** Contact links (0.2.6): both formats read and written, and bad codes refused with a message. */
public class ContactLinkTest {
    static final String KEY_HEX = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90";
    static final byte[] KEY = ChannelLink.parseHex(KEY_HEX);

    @Test
    public void readsAMeshCoreContact() {
        ContactLink.Contact contact = ContactLink.parse(
                "meshcore://contact/add?name=Trail%20Hut&public_key=" + KEY_HEX.toUpperCase() + "&type=2");
        assertEquals(ContactLink.Network.MESHCORE, contact.network());
        assertEquals("Trail Hut", contact.name());
        assertArrayEquals(KEY, contact.publicKey());
        assertEquals(2, contact.type());
        assertEquals("Trail Hut", contact.label());
        assertNull(contact.user());
    }

    @Test
    public void writesAMeshCoreContactThatReadsBack() {
        String link = ContactLink.meshCore("Ana & Ivo", KEY, 1);
        assertEquals("meshcore://contact/add?name=Ana%20%26%20Ivo&public_key=" + KEY_HEX + "&type=1", link);
        ContactLink.Contact back = ContactLink.parse(link);
        assertEquals("Ana & Ivo", back.name());
        assertArrayEquals(KEY, back.publicKey());
        assertEquals(1, back.type());
    }

    @Test
    public void refusesBadMeshCoreCodes() {
        String good = "meshcore://contact/add?name=Ana&public_key=" + KEY_HEX + "&type=1";
        assertEquals(good, ContactLink.meshCore("Ana", KEY, 1));
        assertMessage("This is not a Meshtastic or MeshCore contact code.", "meshcore://contact/add?name=Ana&public_key=" + KEY_HEX);
        assertMessage("This is not a Meshtastic or MeshCore contact code.", "meshcore://channel/add?name=Ana&secret=00112233445566778899aabbccddeeff");
        assertMessage("This is not a Meshtastic or MeshCore contact code.", "https://example.com/v/#abc");
        assertMessage("This is not a Meshtastic or MeshCore contact code.", "");
        assertMessage("This is not a Meshtastic or MeshCore contact code.", good + "&pad=" + "x".repeat(ContactLink.MAX_LENGTH));
        assertMessage("The public key in this contact code is not valid.", good.replace(KEY_HEX, KEY_HEX.substring(2)));
        assertMessage("The public key in this contact code is not valid.", good.replace(KEY_HEX, KEY_HEX.substring(2) + "zz"));
        assertMessage("The public key in this contact code is not valid.", good.replace(KEY_HEX, "0".repeat(64)));
        assertMessage("The name in this contact code is empty or too long.", good.replace("name=Ana", "name=%20"));
        assertMessage("The name in this contact code is empty or too long.", good.replace("name=Ana", "name=" + "a".repeat(32)));
        assertMessage("The name in this contact code is empty or too long.", good.replace("name=Ana", "name=A%00na"));
        assertMessage("The contact type in this code is not valid.", good.replace("type=1", "type=0"));
        assertMessage("The contact type in this code is not valid.", good.replace("type=1", "type=5"));
        assertMessage("The contact type in this code is not valid.", good.replace("type=1", "type=-1"));
        assertMessage("The contact type in this code is not valid.", good.replace("type=1", "type=chat"));
        // A 31-byte name is the most MeshCore keeps.
        assertEquals("a".repeat(31), ContactLink.parse(good.replace("name=Ana", "name=" + "a".repeat(31))).name());
    }

    @Test
    public void readsAMeshtasticContactAndKeepsOnlyKnownUserFields() throws Exception {
        byte[] user = new ProtoWriter()
                .binaryField(1, "!a1b2c3d4".getBytes(StandardCharsets.UTF_8))
                .binaryField(2, "Hiker One".getBytes(StandardCharsets.UTF_8))
                .binaryField(3, "HK1".getBytes(StandardCharsets.UTF_8))
                .binaryField(4, new byte[]{1, 2, 3, 4, 5, 6}) // deprecated macaddr: dropped
                .varintField(5, 43)
                .varintField(7, 1)
                .binaryField(8, KEY)
                .binaryField(50, new byte[]{9}) // unknown: dropped
                .bytes();
        byte[] shared = new ProtoWriter().varintField(1, 0xa1b2c3d4L).binaryField(2, user).varintField(3, 1).bytes();
        String link = "https://meshtastic.org/v/#" + Base64.getUrlEncoder().withoutPadding().encodeToString(shared);
        ContactLink.Contact contact = ContactLink.parse(link);
        assertEquals(ContactLink.Network.MESHTASTIC, contact.network());
        assertEquals(0xa1b2c3d4L, contact.nodeNumber());
        assertEquals("Hiker One", contact.name());
        assertEquals("Hiker One (!a1b2c3d4)", contact.label());
        assertArrayEquals(KEY, contact.publicKey());
        Proto clean = Proto.parse(contact.user());
        assertEquals("!a1b2c3d4", clean.string(1));
        assertEquals("HK1", clean.string(3));
        assertEquals(43, clean.number(5));
        assertEquals(1, clean.number(7));
        assertArrayEquals(KEY, clean.binary(8));
        assertFalse(clean.contains(4));
        assertFalse(clean.contains(50));
        // Standard base64 with padding and the www host are accepted too.
        assertEquals(0xa1b2c3d4L, ContactLink.parse("https://www.meshtastic.org/v/#"
                + Base64.getEncoder().encodeToString(shared)).nodeNumber());
    }

    @Test
    public void writesTheMeshtasticFormatAndTheAddContactMessage() throws Exception {
        byte[] user = user("Base Camp", "BC", KEY);
        String link = ContactLink.meshtastic(0x1234abcdL, user);
        assertTrue(link.startsWith("https://meshtastic.org/v/#"));
        assertFalse("base64url without padding", link.contains("=") || link.contains("+") || link.contains("/v/#/"));
        ContactLink.Contact contact = ContactLink.parse(link);
        assertEquals(0x1234abcdL, contact.nodeNumber());
        assertEquals("!1234abcd", Proto.parse(contact.user()).string(1));

        Proto admin = Proto.parse(ContactLink.addContactAdmin(contact));
        Proto shared = admin.message(66);
        assertEquals("node_num", 0x1234abcdL, shared.number(1));
        assertArrayEquals("user", contact.user(), shared.binary(2));
        assertFalse("should_ignore stays false", shared.contains(3));
        assertFalse("a scanned key is not marked verified", shared.contains(4));
    }

    @Test
    public void refusesBadMeshtasticCodes() {
        assertMeshtastic("The node number in this contact code is not valid.", 0, user("A", "A", KEY));
        assertMeshtastic("The node number in this contact code is not valid.", 3, user("A", "A", KEY));
        assertMeshtastic("The node number in this contact code is not valid.", 0xffffffffL, user("A", "A", KEY));
        byte[] wrongId = new ProtoWriter().binaryField(1, "!00000099".getBytes(StandardCharsets.UTF_8))
                .binaryField(2, "A".getBytes(StandardCharsets.UTF_8)).bytes();
        assertMeshtastic("The node number in this contact code is not valid.", 0x1234, wrongId);
        assertMeshtastic("The name in this contact code is empty or too long.", 0x1234, user(" ", "A", KEY));
        assertMeshtastic("The name in this contact code is empty or too long.", 0x1234, user("x".repeat(40), "A", KEY));
        assertMeshtastic("The name in this contact code is empty or too long.", 0x1234, user("A", "ABCDE", KEY));
        assertMeshtastic("The public key in this contact code is not valid.", 0x1234, user("A", "A", new byte[31]));
        assertMeshtastic("The public key in this contact code is not valid.", 0x1234, user("A", "A", new byte[32]));
        // No user, or not a protobuf at all.
        assertMessage("This is not a Meshtastic or MeshCore contact code.", "https://meshtastic.org/v/#"
                + Base64.getUrlEncoder().withoutPadding().encodeToString(new ProtoWriter().varintField(1, 0x1234).bytes()));
        assertMessage("This is not a Meshtastic or MeshCore contact code.", "https://meshtastic.org/v/#____");
        assertMessage("This is not a Meshtastic or MeshCore contact code.", "https://meshtastic.org/v/");
        assertMessage("This is not a Meshtastic or MeshCore contact code.", "https://meshtastic.org/e/#CgcSAQEaAkhp");
        // A licensed user has no key; that is allowed.
        ContactLink.Contact licensed = ContactLink.parse(ContactLink.meshtastic(0x1234, user("Ham", "H", new byte[0])));
        assertEquals(0, licensed.publicKey().length);
    }

    @Test
    public void recognisesContactLinksApartFromChannelLinks() {
        assertTrue(ContactLink.looksLikeContactLink("meshcore://contact/add?name=A"));
        assertTrue(ContactLink.looksLikeContactLink(" HTTPS://MESHTASTIC.ORG/v/#x"));
        assertFalse(ContactLink.looksLikeContactLink("https://meshtastic.org/e/#x"));
        assertFalse(ContactLink.looksLikeContactLink("meshcore://channel/add?name=A"));
        assertFalse(ChannelLink.looksLikeChannelLink("meshcore://contact/add?name=A"));
        assertFalse(ChannelLink.looksLikeChannelLink("https://meshtastic.org/v/#x"));
    }

    static byte[] user(String longName, String shortName, byte[] key) {
        ProtoWriter user = new ProtoWriter().binaryField(2, longName.getBytes(StandardCharsets.UTF_8))
                .binaryField(3, shortName.getBytes(StandardCharsets.UTF_8));
        if (key.length > 0) user.binaryField(8, key);
        return user.bytes();
    }

    private static void assertMeshtastic(String message, long node, byte[] user) {
        byte[] shared = new ProtoWriter().varintField(1, node).binaryField(2, user).bytes();
        assertMessage(message, "https://meshtastic.org/v/#" + Base64.getUrlEncoder().withoutPadding().encodeToString(shared));
    }

    private static void assertMessage(String message, String link) {
        assertEquals(link, message, assertThrows(IllegalArgumentException.class, () -> ContactLink.parse(link)).getMessage());
    }
}
