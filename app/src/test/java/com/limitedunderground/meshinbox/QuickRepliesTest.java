package com.limitedunderground.meshinbox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.limitedunderground.meshinbox.QuickReplies.Problem;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Quick replies (0.2.8): the saved list, its limits and how a reply goes into the message box. */
public class QuickRepliesTest {
    @Test
    public void nothingSavedMeansTheStarterRepliesApply() {
        assertNull(QuickReplies.read(null));
        assertEquals("a list the user emptied stays empty", List.of(), QuickReplies.read(""));
    }

    @Test
    public void theListIsSavedAndReadBackInOrder() {
        List<String> replies = List.of("On my way", "Stižem", "Уже иду", "All OK here 👍");
        assertEquals(replies, QuickReplies.read(QuickReplies.write(replies)));
        assertEquals("", QuickReplies.write(List.of()));
    }

    @Test
    public void aDamagedSavedListKeepsWhatIsUsable() {
        String tooLong = "x".repeat(QuickReplies.MAX_BYTES + 1);
        assertEquals(List.of("Yes", "No"), QuickReplies.read("Yes\n\n  \nYes\n" + tooLong + "\nNo"));
        List<String> many = new ArrayList<>();
        for (int i = 0; i < QuickReplies.MAX_REPLIES + 5; i++) many.add("Reply " + i);
        assertEquals(QuickReplies.MAX_REPLIES, QuickReplies.read(String.join("\n", many)).size());
    }

    @Test
    public void aReplyIsOneTrimmedLine() {
        assertEquals("On my way", QuickReplies.clean("  On my way \n"));
        assertEquals("line one line two", QuickReplies.clean("line one\nline two"));
        assertEquals("no null byte", "a b", QuickReplies.clean("a\0b"));
        assertEquals("", QuickReplies.clean(null));
        assertEquals("", QuickReplies.clean(" \t\n"));
        assertEquals("a reply of only no-break or wide spaces is empty", "", QuickReplies.clean("\u00a0\u3000"));
    }

    @Test
    public void refusesEmptyRepeatedAndTooLongReplies() {
        List<String> replies = List.of("Yes", "No");
        assertNull(QuickReplies.check(replies, -1, "On my way"));
        assertEquals(Problem.EMPTY, QuickReplies.check(replies, -1, ""));
        assertEquals(Problem.DUPLICATE, QuickReplies.check(replies, -1, "No"));
        assertNull("saving a reply unchanged is not a repeat of itself", QuickReplies.check(replies, 1, "No"));
        assertEquals("changing one reply into another is", Problem.DUPLICATE, QuickReplies.check(replies, 0, "No"));
    }

    @Test
    public void theLengthLimitCountsBytesSoAReplyFitsBothNetworks() {
        String ascii = "a".repeat(QuickReplies.MAX_BYTES);
        assertNull(QuickReplies.check(List.of(), -1, ascii));
        assertEquals(Problem.TOO_LONG, QuickReplies.check(List.of(), -1, ascii + "a"));
        // Cyrillic letters take two bytes each, so half as many fit.
        String cyrillic = "я".repeat(QuickReplies.MAX_BYTES / 2);
        assertEquals(QuickReplies.MAX_BYTES, cyrillic.getBytes(StandardCharsets.UTF_8).length);
        assertNull(QuickReplies.check(List.of(), -1, cyrillic));
        assertEquals(Problem.TOO_LONG, QuickReplies.check(List.of(), -1, cyrillic + "я"));
        // The tightest destination is a MeshCore channel: 160 bytes less a 32-byte name and 2.
        assertTrue(QuickReplies.MAX_BYTES <= 160 - 32 - 2);
    }

    @Test
    public void theListHasARoomLimit() {
        List<String> full = new ArrayList<>();
        for (int i = 0; i < QuickReplies.MAX_REPLIES; i++) full.add("Reply " + i);
        assertEquals(Problem.FULL, QuickReplies.check(full, -1, "One more"));
        assertNull("a full list can still be edited", QuickReplies.check(full, 3, "Changed"));
    }

    @Test
    public void addsChangesAndDeletesWithoutTouchingTheOriginalList() {
        List<String> replies = List.of("Yes", "No");
        assertEquals(List.of("Yes", "No", "Maybe"), QuickReplies.with(replies, -1, "Maybe"));
        assertEquals(List.of("Yes", "Never"), QuickReplies.with(replies, 1, "Never"));
        assertEquals(List.of("No"), QuickReplies.without(replies, 0));
        assertEquals(List.of("Yes", "No"), replies);
    }

    @Test
    public void aPickedReplyFillsTheBoxOrFollowsWhatIsTyped() {
        assertEquals("On my way", QuickReplies.insert("", "On my way"));
        assertEquals("On my way", QuickReplies.insert("   ", "On my way"));
        assertEquals("On my way", QuickReplies.insert(null, "On my way"));
        assertEquals("At the hut. On my way", QuickReplies.insert("At the hut.", "On my way"));
        assertEquals("no double space", "At the hut. On my way", QuickReplies.insert("At the hut. ", "On my way"));
    }
}
