package com.limitedunderground.meshinbox;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * Channel share links (0.2.5), the text a channel QR code carries.
 * Meshtastic: {@code https://meshtastic.org/e/#<ChannelSet, base64url>} (apponly.proto ChannelSet).
 * MeshCore: {@code meshcore://channel/add?name=<name>&secret=<32 hex>} (MeshCore docs/qr_codes.md).
 */
final class ChannelLink {
    static final String MESHTASTIC_PREFIX = "https://meshtastic.org/e/";
    static final String MESHCORE_PREFIX = "meshcore://channel/add";
    /** Longer than any channel code; anything bigger is not a channel link. */
    static final int MAX_LENGTH = 4096;
    /** MeshCore keeps 32 bytes for the name, ending in a zero byte. */
    static final int MESHCORE_NAME_BYTES = 31;
    static final int MESHCORE_SECRET_BYTES = 16;
    /** Meshtastic channel names are "less than 12 bytes" (channel.proto). */
    static final int MESHTASTIC_NAME_BYTES = 11;

    enum Network { MESHTASTIC, MESHCORE }

    /** One channel. settings is the Meshtastic ChannelSettings message as sent, or null for MeshCore. */
    record Channel(String name, byte[] key, byte[] settings) {
        boolean same(String otherName, byte[] otherKey) {
            return name.equals(otherName) && Arrays.equals(key, otherKey);
        }
    }

    /**
     * What a link offers. For Meshtastic links that carry LoRa settings, usePreset, preset and
     * region are the sender's radio settings; otherwise they are null.
     */
    record Offer(Network network, List<Channel> channels, Boolean usePreset, Integer preset, Integer region) {}

    /** A channel the radio can share: its name and link. */
    record Share(String label, String link) {}

    /** What joining would do: the channels to add, the free slots they go to, and an optional warning. */
    record Plan(List<Channel> add, List<Integer> slots, String warning) {}

    private ChannelLink() {}

    /** Reads a scanned or pasted link. Throws IllegalArgumentException with a message for the user. */
    static Offer parse(String text) {
        String link = text == null ? "" : text.trim();
        if (link.isEmpty() || link.length() > MAX_LENGTH) throw notAChannel();
        String lower = link.toLowerCase(Locale.ROOT);
        if (lower.startsWith(MESHCORE_PREFIX + "?")) return parseMeshCore(link.substring(MESHCORE_PREFIX.length() + 1));
        if (lower.startsWith(MESHTASTIC_PREFIX) || lower.startsWith("http://meshtastic.org/e/")
                || lower.startsWith("https://www.meshtastic.org/e/")) {
            int hash = link.indexOf('#');
            if (hash < 0 || hash == link.length() - 1) throw notAChannel();
            return MeshtasticProtocol.readChannelSet(decodeBase64(link.substring(hash + 1)));
        }
        throw notAChannel();
    }

    /** The link for one MeshCore channel. */
    static String meshCore(String name, byte[] secret) {
        String encoded;
        try {
            // The Charset overloads need Android 13; MeshParty supports Android 12.
            encoded = URLEncoder.encode(name, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        }
        return MESHCORE_PREFIX + "?name=" + encoded + "&secret=" + hex(secret);
    }

    /**
     * The link for a Meshtastic ChannelSet. "add=true" asks Meshtastic apps to add the channel
     * rather than replace the scanner's channels.
     */
    static String meshtastic(byte[] channelSet) {
        return MESHTASTIC_PREFIX + "?add=true#" + Base64.getUrlEncoder().withoutPadding().encodeToString(channelSet);
    }

    /** True for text that looks like a channel link of either network, before any checks. */
    static boolean looksLikeChannelLink(String text) {
        if (text == null) return false;
        String lower = text.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith(MESHCORE_PREFIX) || lower.startsWith(MESHTASTIC_PREFIX)
                || lower.startsWith("http://meshtastic.org/e/") || lower.startsWith("https://www.meshtastic.org/e/");
    }

    private static Offer parseMeshCore(String query) {
        String name = null;
        String secret = null;
        int fragment = query.indexOf('#');
        if (fragment >= 0) query = query.substring(0, fragment);
        for (String part : query.split("&")) {
            int equals = part.indexOf('=');
            if (equals <= 0) continue;
            String key = part.substring(0, equals);
            String value;
            try {
                value = URLDecoder.decode(part.substring(equals + 1), "UTF-8");
            } catch (IllegalArgumentException | UnsupportedEncodingException error) {
                throw notAChannel();
            }
            if (key.equals("name") && name == null) name = value;
            else if (key.equals("secret") && secret == null) secret = value;
        }
        if (name == null || secret == null) throw notAChannel();
        if (!validMeshCoreName(name)) throw badName();
        byte[] key;
        try {
            if (secret.length() != MESHCORE_SECRET_BYTES * 2) throw badKey();
            key = parseHex(secret);
        } catch (IllegalArgumentException error) {
            throw badKey();
        }
        if (allZero(key)) throw badKey();
        return new Offer(Network.MESHCORE, List.of(new Channel(name, key, null)), null, null, null);
    }

    static boolean validMeshCoreName(String name) {
        return !name.trim().isEmpty() && name.indexOf('\0') < 0
                && name.getBytes(StandardCharsets.UTF_8).length <= MESHCORE_NAME_BYTES;
    }

    static boolean validMeshtasticName(String name) {
        return name.indexOf('\0') < 0 && name.getBytes(StandardCharsets.UTF_8).length <= MESHTASTIC_NAME_BYTES;
    }

    /** Meshtastic keys are 0 bytes (none), 1 byte (a well-known default key), 16 or 32 bytes. */
    static boolean validMeshtasticKey(byte[] psk) {
        return psk.length == 0 || psk.length == 1 || psk.length == 16 || psk.length == 32;
    }

    /** Accepts base64url or standard base64, with or without padding. */
    static byte[] decodeBase64(String text) {
        String clean = text.replaceAll("\\s", "").replace('-', '+').replace('_', '/');
        int end = clean.length();
        while (end > 0 && clean.charAt(end - 1) == '=') end--;
        clean = clean.substring(0, end);
        if (clean.isEmpty() || clean.length() % 4 == 1) throw notAChannel();
        StringBuilder padded = new StringBuilder(clean);
        while (padded.length() % 4 != 0) padded.append('=');
        try {
            return Base64.getDecoder().decode(padded.toString());
        } catch (IllegalArgumentException error) {
            throw notAChannel();
        }
    }

    static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            text.append(Character.forDigit((value >> 4) & 0xf, 16)).append(Character.forDigit(value & 0xf, 16));
        }
        return text.toString();
    }

    /** Even-length hex in either case; throws IllegalArgumentException otherwise. */
    static byte[] parseHex(String text) {
        if (text.length() % 2 != 0) throw new IllegalArgumentException();
        byte[] bytes = new byte[text.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            int high = Character.digit(text.charAt(2 * i), 16);
            int low = Character.digit(text.charAt(2 * i + 1), 16);
            if (high < 0 || low < 0) throw new IllegalArgumentException();
            bytes[i] = (byte) ((high << 4) | low);
        }
        return bytes;
    }

    static boolean allZero(byte[] bytes) {
        for (byte value : bytes) if (value != 0) return false;
        return true;
    }

    static List<Channel> named(List<Channel> channels) {
        List<Channel> named = new ArrayList<>();
        for (Channel channel : channels) if (!channel.name().trim().isEmpty()) named.add(channel);
        return named;
    }

    static IllegalArgumentException notAChannel() {
        return new IllegalArgumentException(Text.t("text_channel_link_invalid", "This is not a Meshtastic or MeshCore channel code."));
    }

    static IllegalArgumentException badName() {
        return new IllegalArgumentException(Text.t("text_channel_name_invalid", "The channel name in this code is empty or too long."));
    }

    static IllegalArgumentException badKey() {
        return new IllegalArgumentException(Text.t("text_channel_key_invalid", "The channel key in this code is not valid."));
    }
}
