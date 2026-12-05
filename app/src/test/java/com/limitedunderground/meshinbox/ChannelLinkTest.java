package com.limitedunderground.meshinbox;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** Channel links and QR codes (0.2.5), on the JVM with no radio. */
public class ChannelLinkTest {
    /** MeshCore's public channel secret, from MeshCore docs/qr_codes.md. */
    private static final String PUBLIC_SECRET = "8b3387e9c5cdea6ac9e5edbaa115cd72";
    private static final byte[] KEY16 = ChannelLink.parseHex("00112233445566778899aabbccddeeff");

    /** A Random that hands out the given bytes in turn, to show that an all-zero key is drawn again. */
    private static java.util.Random fixed(byte[]... draws) {
        return new java.util.Random() {
            private int next;
            @Override public void nextBytes(byte[] bytes) {
                byte[] draw = draws[Math.min(next++, draws.length - 1)];
                for (int i = 0; i < bytes.length; i++) bytes[i] = draw[i % draw.length];
            }
        };
    }

    @Test
    public void createsAChannelWithARandomKeyOfTheNetworksSize() {
        java.security.SecureRandom random = new java.security.SecureRandom();
        ChannelLink.Offer meshtastic = ChannelLink.create(ChannelLink.Network.MESHTASTIC, "  Hike  ", random);
        ChannelLink.Channel created = meshtastic.channels().get(0);
        assertEquals("name trimmed", "Hike", created.name());
        assertEquals("AES-256, as the Meshtastic app makes", 32, created.key().length);
        assertNull("no LoRa settings, so no settings warning", meshtastic.usePreset());
        // The settings are a plain ChannelSettings with that key and name, readable as a link.
        ChannelLink.Offer readBack = MeshtasticProtocol.readChannelSet(
                new MeshtasticProtocol.ProtoWriter().binaryField(1, created.settings()).bytes());
        assertTrue(readBack.channels().get(0).same("Hike", created.key()));

        ChannelLink.Offer meshcore = ChannelLink.create(ChannelLink.Network.MESHCORE, "Hike", random);
        assertEquals(16, meshcore.channels().get(0).key().length);
        assertNull(meshcore.channels().get(0).settings());
        assertFalse("a new key each time", java.util.Arrays.equals(meshcore.channels().get(0).key(),
                ChannelLink.create(ChannelLink.Network.MESHCORE, "Hike", random).channels().get(0).key()));
        byte[] drawn = ChannelLink.create(ChannelLink.Network.MESHCORE, "Hike", fixed(new byte[16], new byte[]{5}))
                .channels().get(0).key();
        assertFalse("an all-zero secret marks a free MeshCore slot, so it is drawn again", ChannelLink.allZero(drawn));
    }

    @Test
    public void refusesNamesThatDoNotFit() {
        java.security.SecureRandom random = new java.security.SecureRandom();
        assertEquals("Enter a name for the channel.", assertThrows(IllegalArgumentException.class,
                () -> ChannelLink.create(ChannelLink.Network.MESHCORE, "   ", random)).getMessage());
        assertThrows(IllegalArgumentException.class, () -> ChannelLink.create(ChannelLink.Network.MESHTASTIC, null, random));
        ChannelLink.create(ChannelLink.Network.MESHTASTIC, "12345678901", random);
        assertEquals("The name is too long for Meshtastic. Use a shorter name; some letters and emoji take more room than others.",
                assertThrows(IllegalArgumentException.class,
                        () -> ChannelLink.create(ChannelLink.Network.MESHTASTIC, "123456789012", random)).getMessage());
        assertThrows("ž is two bytes", IllegalArgumentException.class,
                () -> ChannelLink.create(ChannelLink.Network.MESHTASTIC, "žžžžžž", random));
        ChannelLink.create(ChannelLink.Network.MESHCORE, "1234567890123456789012345678901", random);
        assertThrows(IllegalArgumentException.class,
                () -> ChannelLink.create(ChannelLink.Network.MESHCORE, "12345678901234567890123456789012", random));
        assertThrows("MeshCore hashtag channels take their key from the name", IllegalArgumentException.class,
                () -> ChannelLink.create(ChannelLink.Network.MESHCORE, "#hike", random));
        ChannelLink.create(ChannelLink.Network.MESHTASTIC, "#hike", random);
    }

    @Test
    public void readsMeshCoreDocumentationExample() {
        ChannelLink.Offer offer = ChannelLink.parse("meshcore://channel/add?name=Public&secret=" + PUBLIC_SECRET);
        assertEquals(ChannelLink.Network.MESHCORE, offer.network());
        assertEquals(1, offer.channels().size());
        assertEquals("Public", offer.channels().get(0).name());
        assertArrayEquals(ChannelLink.parseHex(PUBLIC_SECRET), offer.channels().get(0).key());
        assertNull(offer.channels().get(0).settings());
    }

    @Test
    public void meshCoreLinkRoundTripsNameWithSpacesAndSymbols() {
        String link = ChannelLink.meshCore("Hike & Bike #1", KEY16);
        assertEquals("meshcore://channel/add?name=Hike%20%26%20Bike%20%231&secret=00112233445566778899aabbccddeeff", link);
        ChannelLink.Channel channel = ChannelLink.parse(link).channels().get(0);
        assertEquals("Hike & Bike #1", channel.name());
        assertArrayEquals(KEY16, channel.key());
    }

    @Test
    public void meshCoreAcceptsUpperCaseHexAndExtraParameters() {
        ChannelLink.Offer offer = ChannelLink.parse("  MeshCore://channel/add?region_scope=eu&name=Ops&secret="
                + PUBLIC_SECRET.toUpperCase() + "  ");
        assertEquals("Ops", offer.channels().get(0).name());
        assertArrayEquals(ChannelLink.parseHex(PUBLIC_SECRET), offer.channels().get(0).key());
    }

    @Test
    public void meshCoreRejectsBadNamesAndKeys() {
        String secret = "&secret=" + PUBLIC_SECRET;
        assertThrows(IllegalArgumentException.class, () -> ChannelLink.parse("meshcore://channel/add?name=Ops"));
        assertThrows(IllegalArgumentException.class, () -> ChannelLink.parse("meshcore://channel/add?secret=" + PUBLIC_SECRET));
        assertThrows(IllegalArgumentException.class, () -> ChannelLink.parse("meshcore://channel/add?name=%20" + secret));
        assertThrows(IllegalArgumentException.class, () -> ChannelLink.parse("meshcore://channel/add?name="
                + "a".repeat(ChannelLink.MESHCORE_NAME_BYTES + 1) + secret));
        assertEquals("a".repeat(31), ChannelLink.parse("meshcore://channel/add?name=" + "a".repeat(31) + secret)
                .channels().get(0).name());
        assertThrows(IllegalArgumentException.class, () -> ChannelLink.parse("meshcore://channel/add?name=Ops&secret=1234"));
        assertThrows(IllegalArgumentException.class, () -> ChannelLink.parse("meshcore://channel/add?name=Ops&secret="
                + "zz" + PUBLIC_SECRET.substring(2)));
        assertThrows(IllegalArgumentException.class, () -> ChannelLink.parse("meshcore://channel/add?name=Ops&secret="
                + "0".repeat(32)));
        assertThrows(IllegalArgumentException.class, () -> ChannelLink.parse("meshcore://contact/add?name=Ops" + secret));
    }

    @Test
    public void rejectsTextThatIsNotAChannelLink() {
        for (String text : new String[]{null, "", "hello", "https://example.com/e/#AAAA", "https://meshtastic.org/e/",
                "https://meshtastic.org/e/#", "https://meshtastic.org/e/#!!!!", "x".repeat(ChannelLink.MAX_LENGTH + 1)}) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> ChannelLink.parse(text));
            assertEquals("This is not a Meshtastic or MeshCore channel code.", error.getMessage());
        }
        assertFalse(ChannelLink.looksLikeChannelLink("https://meshtastic.org/docs"));
        assertTrue(ChannelLink.looksLikeChannelLink("https://meshtastic.org/e/#CgA"));
    }

    @Test
    public void readsMeshtasticChannelSetWithLoRaSettings() {
        byte[] set = channelSet(settings("Hike", KEY16), lora(true, 6, 3));
        String link = ChannelLink.meshtastic(set);
        assertTrue(link, link.startsWith("https://meshtastic.org/e/?add=true#"));
        assertFalse("base64url without padding", link.substring(link.indexOf('#')).contains("="));
        ChannelLink.Offer offer = ChannelLink.parse(link);
        assertEquals(ChannelLink.Network.MESHTASTIC, offer.network());
        assertEquals("Hike", offer.channels().get(0).name());
        assertArrayEquals(KEY16, offer.channels().get(0).key());
        assertArrayEquals(settings("Hike", KEY16), offer.channels().get(0).settings());
        assertEquals(Boolean.TRUE, offer.usePreset());
        assertEquals(Integer.valueOf(6), offer.preset());
        assertEquals(Integer.valueOf(3), offer.region());
    }

    @Test
    public void readsMeshtasticLinkVariants() {
        byte[] set = channelSet(settings("Ops", new byte[]{1}), null);
        String standard = Base64.getEncoder().encodeToString(set);
        ChannelLink.Offer offer = ChannelLink.parse("HTTPS://MESHTASTIC.ORG/E/#" + standard);
        assertEquals("Ops", offer.channels().get(0).name());
        assertNull("no LoRa settings in the link", offer.usePreset());
        String url = Base64.getUrlEncoder().withoutPadding().encodeToString(set);
        assertEquals("Ops", ChannelLink.parse("https://meshtastic.org/e/#" + url).channels().get(0).name());
    }

    @Test
    public void meshtasticRejectsBadKeysNamesAndData() {
        assertThrows(IllegalArgumentException.class, () -> ChannelLink.parse(ChannelLink.meshtastic(
                channelSet(settings("Ops", new byte[5]), null))));
        assertThrows(IllegalArgumentException.class, () -> ChannelLink.parse(ChannelLink.meshtastic(
                channelSet(settings("TwelveBytes!", KEY16), null))));
        assertThrows(IllegalArgumentException.class, () -> ChannelLink.parse(ChannelLink.meshtastic(new byte[]{0x0a, 0x05})));
        assertThrows(IllegalArgumentException.class, () -> ChannelLink.parse(ChannelLink.meshtastic(lora(true, 0, 1))));
    }

    @Test
    public void qrCodesReadBackExactly() throws Exception {
        String[] links = {
                ChannelLink.meshCore("Public", ChannelLink.parseHex(PUBLIC_SECRET)),
                ChannelLink.meshCore("ŠČĆ канал", KEY16),
                ChannelLink.meshtastic(channelSet(settings("Hike", new byte[32]), lora(true, 0, 1)))};
        for (String link : links) assertEquals(link, decode(ChannelQr.matrix(link)));
    }

    private static String decode(BitMatrix matrix) throws Exception {
        int width = matrix.getWidth();
        int scale = 4;
        int[] pixels = new int[width * scale * width * scale];
        for (int y = 0; y < width * scale; y++) {
            for (int x = 0; x < width * scale; x++) {
                pixels[y * width * scale + x] = matrix.get(x / scale, y / scale) ? 0xff000000 : 0xffffffff;
            }
        }
        RGBLuminanceSource source = new RGBLuminanceSource(width * scale, width * scale, pixels);
        return new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(source))).getText();
    }

    static byte[] settings(String name, byte[] psk) {
        return new MeshtasticProtocol.ProtoWriter().binaryField(2, psk)
                .binaryField(3, name.getBytes(StandardCharsets.UTF_8)).fixed32Field(4, 0x1234).bytes();
    }

    static byte[] lora(boolean usePreset, int preset, int region) {
        return new MeshtasticProtocol.ProtoWriter().varintField(1, usePreset ? 1 : 0).varintField(2, preset)
                .varintField(7, region).bytes();
    }

    static byte[] channelSet(byte[] settings, byte[] lora) {
        MeshtasticProtocol.ProtoWriter set = new MeshtasticProtocol.ProtoWriter().binaryField(1, settings);
        if (lora != null) set.binaryField(2, lora);
        return set.bytes();
    }
}
