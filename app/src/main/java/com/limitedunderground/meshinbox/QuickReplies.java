package com.limitedunderground.meshinbox;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Quick replies (0.2.8): short messages the user saves and puts into the message box with a tap.
 * They are kept in the app's settings on the phone. Nothing here talks to a radio: a reply is
 * sent like any typed message, by the Send button of the network the user picks.
 */
final class QuickReplies {
    /** The settings key. It is absent until the user changes the list, so the starter replies follow the app language. */
    static final String KEY = "quick_replies";
    /** Enough to choose from in one short list. */
    static final int MAX_REPLIES = 12;
    /**
     * A saved reply fits any destination on both networks by itself. A MeshCore channel message
     * has the least room: 160 bytes less the sender's name (up to 32) and a two-byte separator.
     */
    static final int MAX_BYTES = 120;

    enum Problem { EMPTY, TOO_LONG, DUPLICATE, FULL }

    private QuickReplies() {}

    /** The saved list, one reply per line; null when nothing was ever saved (the starter replies apply). */
    static List<String> read(String stored) {
        if (stored == null) return null;
        return valid(List.of(stored.split("\n")));
    }

    /** The replies that can be offered: cleaned, none empty, too long or repeated, at most MAX_REPLIES. */
    static List<String> valid(List<String> replies) {
        List<String> kept = new ArrayList<>();
        for (String reply : replies) {
            String text = clean(reply);
            if (kept.size() < MAX_REPLIES && check(kept, -1, text) == null) kept.add(text);
        }
        return List.copyOf(kept);
    }

    static String write(List<String> replies) {
        return String.join("\n", replies);
    }

    /** One line of text: line breaks, tabs, other control characters and every kind of space become plain spaces, and the ends are trimmed. */
    static String clean(String text) {
        if (text == null) return "";
        StringBuilder line = new StringBuilder(text.length());
        text.codePoints().forEach(point -> line.appendCodePoint(Character.isISOControl(point)
                || Character.isWhitespace(point) || Character.isSpaceChar(point) ? ' ' : point));
        return line.toString().trim();
    }

    /**
     * Why the cleaned text cannot be saved, or null when it can. {@code editing} is the position
     * of the reply being changed, or -1 for a new one.
     */
    static Problem check(List<String> replies, int editing, String text) {
        if (text.isEmpty()) return Problem.EMPTY;
        if (text.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) return Problem.TOO_LONG;
        for (int index = 0; index < replies.size(); index++) {
            if (index != editing && replies.get(index).equals(text)) return Problem.DUPLICATE;
        }
        if (editing < 0 && replies.size() >= MAX_REPLIES) return Problem.FULL;
        return null;
    }

    /** The list with the text added at the end (editing -1) or in place of the reply at {@code editing}. */
    static List<String> with(List<String> replies, int editing, String text) {
        List<String> changed = new ArrayList<>(replies);
        if (editing < 0) changed.add(text);
        else changed.set(editing, text);
        return List.copyOf(changed);
    }

    static List<String> without(List<String> replies, int index) {
        List<String> changed = new ArrayList<>(replies);
        changed.remove(index);
        return List.copyOf(changed);
    }

    /** The message box after a reply is picked: the reply alone, or added after what is already typed. */
    static String insert(String draft, String reply) {
        if (draft == null || draft.trim().isEmpty()) return reply;
        return Character.isWhitespace(draft.charAt(draft.length() - 1)) ? draft + reply : draft + " " + reply;
    }
}
