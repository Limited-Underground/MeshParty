package com.limitedunderground.meshinbox;

import com.limitedunderground.meshinbox.MeshtasticProtocol.MalformedProtobuf;
import com.limitedunderground.meshinbox.MeshtasticProtocol.Proto;
import com.limitedunderground.meshinbox.MeshtasticProtocol.ProtoWriter;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;

/**
 * Contact share links (0.2.6), the text a contact QR code carries.
 * MeshCore: {@code meshcore://contact/add?name=<name>&public_key=<64 hex>&type=<1..4>} (MeshCore docs/qr_codes.md).
 * Meshtastic: {@code https://meshtastic.org/v/#<SharedContact, base64url>} (admin.proto SharedContact:
 * node_num 1, user 2, should_ignore 3, manually_verified 4; Meshtastic-Android MeshtasticUrlConstants).
 */
final class ContactLink {
    static final String MESHCORE_PREFIX = "meshcore://contact/add";
    static final String MESHTASTIC_PREFIX = "https://meshtastic.org/v/";
    private static final String[] MESHTASTIC_PREFIXES = {MESHTASTIC_PREFIX, "http://meshtastic.org/v/",
            "https://www.meshtastic.org/v/"};
    /** Longer than any contact code; anything bigger is not a contact link. */
    static final int MAX_LENGTH = 1024;
    static final int PUBLIC_KEY_BYTES = 32;
    /** MeshCore keeps 32 bytes for an advert name, ending in a zero byte. */
    static final int MESHCORE_NAME_BYTES = 31;
    /** MeshCore advert types: 1 chat, 2 repeater, 3 room server, 4 sensor. */
    static final int MESHCORE_TYPE_MIN = 1;
    static final int MESHCORE_TYPE_MAX = 4;
    /** Meshtastic User names: long_name max_size 40 and short_name max_size 5, each with a zero byte. */
    static final int MESHTASTIC_LONG_NAME_BYTES = 39;
    static final int MESHTASTIC_SHORT_NAME_BYTES = 4;

    enum Network { MESHTASTIC, MESHCORE }

    /**
     * One contact. MeshCore: name, public key and type; nodeNumber is 0 and user is null.
     * Meshtastic: name is the long name, publicKey may be empty (licensed users have none),
     * type is 0, and user is the cleaned User message the radio is sent.
     */
    record Contact(Network network, String name, byte[] publicKey, int type, long nodeNumber, byte[] user) {
        /** The name with the node id for Meshtastic, as people see it in the Meshtastic app. */
        String label() {
            return network == Network.MESHTASTIC ? name + " (" + nodeLabel(nodeNumber) + ")" : name;
        }
    }

    private ContactLink() {}

    /** True for text that looks like a contact link of either network, before any checks. */
    static boolean looksLikeContactLink(String text) {
        if (text == null) return false;
        String lower = text.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith(MESHCORE_PREFIX)) return true;
        for (String prefix : MESHTASTIC_PREFIXES) if (lower.startsWith(prefix)) return true;
        return false;
    }

    /** Reads a scanned or pasted link. Throws IllegalArgumentException with a message for the user. */
    static Contact parse(String text) {
        String link = text == null ? "" : text.trim();
        if (link.isEmpty() || link.length() > MAX_LENGTH) throw notAContact();
        String lower = link.toLowerCase(Locale.ROOT);
        if (lower.startsWith(MESHCORE_PREFIX + "?")) return parseMeshCore(link.substring(MESHCORE_PREFIX.length() + 1));
        for (String prefix : MESHTASTIC_PREFIXES) {
            if (!lower.startsWith(prefix)) continue;
            int hash = link.indexOf('#');
            if (hash < 0 || hash == link.length() - 1) throw notAContact();
            return readSharedContact(decodeBase64(link.substring(hash + 1)));
        }
        throw notAContact();
    }

    /** The link for a MeshCore contact. */
    static String meshCore(String name, byte[] publicKey, int type) {
        String encoded;
        try {
            // The Charset overloads need Android 13; MeshParty supports Android 12.
            encoded = URLEncoder.encode(name, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        }
        return MESHCORE_PREFIX + "?name=" + encoded + "&public_key=" + ChannelLink.hex(publicKey) + "&type=" + type;
    }

    /** The link for a Meshtastic node: its number and its User message, as the Meshtastic app shares it. */
    static String meshtastic(long nodeNumber, byte[] user) {
        byte[] shared = new ProtoWriter().varintField(1, nodeNumber).binaryField(2, user).bytes();
        return MESHTASTIC_PREFIX + "#" + Base64.getUrlEncoder().withoutPadding().encodeToString(shared);
    }

    /**
     * The AdminMessage that adds a contact (add_contact = 66): a SharedContact with the node number
     * and the cleaned User. should_ignore and manually_verified stay false: a code may come from
     * anywhere, so MeshParty does not vouch for the key.
     */
    static byte[] addContactAdmin(Contact contact) {
        if (contact.network() != Network.MESHTASTIC) throw new IllegalArgumentException();
        byte[] shared = new ProtoWriter().varintField(1, contact.nodeNumber()).binaryField(2, contact.user()).bytes();
        return new ProtoWriter().binaryField(66, shared).bytes();
    }

    private static Contact parseMeshCore(String query) {
        String name = null;
        String key = null;
        String type = null;
        int fragment = query.indexOf('#');
        if (fragment >= 0) query = query.substring(0, fragment);
        for (String part : query.split("&")) {
            int equals = part.indexOf('=');
            if (equals <= 0) continue;
            String field = part.substring(0, equals);
            String value;
            try {
                value = URLDecoder.decode(part.substring(equals + 1), "UTF-8");
            } catch (IllegalArgumentException | UnsupportedEncodingException error) {
                throw notAContact();
            }
            if (field.equals("name") && name == null) name = value;
            else if (field.equals("public_key") && key == null) key = value;
            else if (field.equals("type") && type == null) type = value;
        }
        if (name == null || key == null || type == null) throw notAContact();
        if (!validMeshCoreName(name)) throw badName();
        byte[] publicKey;
        try {
            if (key.length() != PUBLIC_KEY_BYTES * 2) throw badKey();
            publicKey = ChannelLink.parseHex(key);
        } catch (IllegalArgumentException error) {
            throw badKey();
        }
        if (ChannelLink.allZero(publicKey)) throw badKey();
        int kind;
        if (!type.matches("[0-9]{1,2}")) throw badType();
        kind = Integer.parseInt(type);
        if (kind < MESHCORE_TYPE_MIN || kind > MESHCORE_TYPE_MAX) throw badType();
        return new Contact(Network.MESHCORE, name, publicKey, kind, 0, null);
    }

    /**
     * Reads a SharedContact. Only the User fields the radio needs are kept (id 1, long_name 2,
     * short_name 3, hw_model 5, is_licensed 6, role 7, public_key 8, is_unmessagable 9), and the
     * id is rewritten from the node number, so a code cannot carry anything else to the radio.
     */
    static Contact readSharedContact(byte[] bytes) {
        try {
            Proto shared = Proto.parse(bytes);
            long number = shared.number(1);
            if (!shared.contains(1) || !isNode(number)) throw badNode();
            if (!shared.contains(2)) throw notAContact();
            Proto user = shared.message(2);
            String id = user.string(1);
            if (!id.isEmpty() && !id.equalsIgnoreCase(nodeLabel(number))) throw badNode();
            String longName = user.string(2);
            String shortName = user.string(3);
            if (longName.trim().isEmpty() || longName.indexOf('\0') >= 0
                    || longName.getBytes(StandardCharsets.UTF_8).length > MESHTASTIC_LONG_NAME_BYTES
                    || shortName.indexOf('\0') >= 0
                    || shortName.getBytes(StandardCharsets.UTF_8).length > MESHTASTIC_SHORT_NAME_BYTES) {
                throw badName();
            }
            byte[] publicKey = user.binary(8);
            if (publicKey.length != 0 && (publicKey.length != PUBLIC_KEY_BYTES || ChannelLink.allZero(publicKey))) {
                throw badKey();
            }
            ProtoWriter clean = new ProtoWriter()
                    .binaryField(1, nodeLabel(number).getBytes(StandardCharsets.UTF_8))
                    .binaryField(2, longName.getBytes(StandardCharsets.UTF_8));
            if (!shortName.isEmpty()) clean.binaryField(3, shortName.getBytes(StandardCharsets.UTF_8));
            if (user.number(5) != 0) clean.varintField(5, user.number(5));
            if (user.number(6) != 0) clean.varintField(6, 1);
            if (user.number(7) != 0) clean.varintField(7, user.number(7));
            if (publicKey.length != 0) clean.binaryField(8, publicKey);
            if (user.number(9) != 0) clean.varintField(9, 1);
            return new Contact(Network.MESHTASTIC, longName, publicKey, 0, number, clean.bytes());
        } catch (MalformedProtobuf error) {
            throw notAContact();
        }
    }

    static boolean validMeshCoreName(String name) {
        return !name.trim().isEmpty() && name.indexOf('\0') < 0
                && name.getBytes(StandardCharsets.UTF_8).length <= MESHCORE_NAME_BYTES;
    }

    /** A real Meshtastic node number: not 0-3 (reserved) and not the broadcast address. */
    static boolean isNode(long number) {
        return number > 3 && number < 0xffffffffL;
    }

    static String nodeLabel(long number) {
        return String.format(Locale.ROOT, "!%08x", number);
    }

    /** Accepts base64url or standard base64, with or without padding. */
    private static byte[] decodeBase64(String text) {
        try {
            return ChannelLink.decodeBase64(text);
        } catch (IllegalArgumentException error) {
            throw notAContact();
        }
    }

    static IllegalArgumentException notAContact() {
        return new IllegalArgumentException(Text.t("text_contact_link_invalid", "This is not a Meshtastic or MeshCore contact code."));
    }

    static IllegalArgumentException badName() {
        return new IllegalArgumentException(Text.t("text_contact_name_invalid", "The name in this contact code is empty or too long."));
    }

    static IllegalArgumentException badKey() {
        return new IllegalArgumentException(Text.t("text_contact_key_invalid", "The public key in this contact code is not valid."));
    }

    static IllegalArgumentException badType() {
        return new IllegalArgumentException(Text.t("text_contact_type_invalid", "The contact type in this code is not valid."));
    }

    static IllegalArgumentException badNode() {
        return new IllegalArgumentException(Text.t("text_contact_node_invalid", "The node number in this contact code is not valid."));
    }
}
