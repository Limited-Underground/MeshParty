package com.limitedunderground.meshinbox;

import static com.limitedunderground.meshinbox.MeshService.Network.MESHCORE;
import static com.limitedunderground.meshinbox.MeshService.Network.MESHTASTIC;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;

import com.limitedunderground.meshinbox.MeshService.Message;
import com.limitedunderground.meshinbox.MeshService.Network;
import com.limitedunderground.meshinbox.RadioProtocol.Destination;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class ConversationTest {
    private static final String ADDRESS = "01:23:45:67:89:AB";
    private static final String SECOND = "01:23:45:67:89:CD";
    private static final Destination CHANNEL = new Destination("channel:1", "Friends | 友", true);
    private static final Destination DM = new Destination("a".repeat(64), "Jo", false);
    private static final Destination NODE = new Destination("node:aabbccdd", "Jo", false);
    private SharedPreferences settings;
    private MeshService service;

    @Before public void start() {
        settings = preferences("settings");
        service = Robolectric.setupService(MeshService.class);
    }

    private SharedPreferences preferences(String name) {
        return RuntimeEnvironment.getApplication().getSharedPreferences(name, Context.MODE_PRIVATE);
    }

    private void restart() {
        service.onDestroy();
        service = Robolectric.setupService(MeshService.class);
    }

    @Test public void favouritesPersistForBothNetworksAndSortStably() {
        Conversation a = Conversation.of(MESHTASTIC, ADDRESS, NODE);
        Conversation b = Conversation.of(MESHCORE, ADDRESS, DM);
        Conversation c = Conversation.of(MESHTASTIC, ADDRESS, CHANNEL);
        Conversation d = Conversation.of(MESHCORE, ADDRESS, CHANNEL);
        a.setFavourite(settings, true);
        d.setFavourite(settings, true);
        restart();
        Set<String> saved = Conversation.favourites(preferences("settings"));
        assertEquals(Set.of(a.key(), d.key()), saved);
        List<Conversation> choices = new ArrayList<>(List.of(c, d, a, b));
        choices.sort(Conversation.favouritesFirst(saved));
        assertEquals(List.of(d, a, c, b), choices);
        d.setFavourite(settings, false);
        b.setFavourite(settings, true);
        c.setFavourite(settings, true);
        assertEquals(Set.of(a.key(), b.key(), c.key()), Conversation.favourites(settings));
        assertTrue("the previously returned set was not mutated", saved.contains(d.key()));
        assertEquals(a.key(), Conversation.of(MESHTASTIC, ADDRESS, new Destination(NODE.id(), "Renamed", false)).key());
        assertFalse(saved.contains(Conversation.of(MESHCORE, SECOND, CHANNEL).key()));
        assertFalse(saved.contains(Conversation.of(MESHCORE, ADDRESS, new Destination("channel:1", "Other", true)).key()));
    }

    private Message receive(Network network, Destination target, String address) {
        return service.appendMessage(network, target, target != null && !target.channel() ? target.id() : null,
                "Jo", "Hello", 100, false, address, Message.UNKNOWN);
    }

    private int count(Message message) {
        UnreadCounts.Entry entry = service.unreadCounts().get(Conversation.of(message).key());
        return entry == null ? 0 : entry.count();
    }

    @Test public void countArrivalsOnceAndClearOnlyTheViewedThreadAcrossRestarts() {
        Message a = receive(MESHTASTIC, CHANNEL, ADDRESS);
        Message b = receive(MESHCORE, CHANNEL, ADDRESS);
        Message c = receive(MESHCORE, CHANNEL, SECOND);
        Message d = receive(MESHCORE, DM, ADDRESS);
        Message e = receive(MESHTASTIC, NODE, ADDRESS);
        receive(MESHTASTIC, CHANNEL, ADDRESS);
        service.appendMessage(MESHTASTIC, CHANNEL, null, "You", "Sent", 500, true, ADDRESS, RadioProtocol.SENT);
        restart();
        assertEquals(7, service.messages().size());
        assertEquals(2, count(a));
        assertEquals(5, service.unreadCounts().size());
        service.viewed(Conversation.of(a).key());
        service.viewed(Conversation.of(a).key());
        restart();
        assertEquals(0, count(a));
        for (Message other : List.of(b, c, d, e)) assertEquals(1, count(other));
        receive(MESHTASTIC, CHANNEL, ADDRESS);
        assertEquals("an old timestamp is still a new arrival", 1, count(a));
        assertEquals(8, service.messages().size());
    }

    @Test public void mutingAndBlockingUseTheSameRulesAsTheInbox() {
        Message a = receive(MESHCORE, CHANNEL, ADDRESS);
        Message b = receive(MESHCORE, DM, ADDRESS);
        Message c = service.appendMessage(MESHCORE, CHANNEL, null, "Kim", "Hi", 99, false, ADDRESS, Message.UNKNOWN);
        assertEquals(2, count(a));
        assertTrue(service.blockSenderName(a));
        assertEquals(1, count(c));
        assertTrue(service.muteChannel(c));
        assertNull(receive(MESHCORE, CHANNEL, ADDRESS));
        restart();
        assertEquals(0, count(a));
        assertEquals(1, count(b));
        service.unmuteChannel(service.mutedChannels().get(0));
        assertEquals(1, count(c));
        assertTrue(service.blockSender(b));
        assertEquals(0, count(b));
        assertNull(receive(MESHCORE, DM, ADDRESS));
    }

    @Test public void olderHistoryStartsReadAndUnaddressableMessagesCanBeRead() {
        Message old = receive(MESHTASTIC, CHANNEL, ADDRESS);
        preferences("messages").edit().remove("unread").apply();
        restart();
        assertEquals(1, service.messages().size());
        assertEquals(0, count(old));
        Message unknown = receive(MESHCORE, null, ADDRESS);
        restart();
        assertEquals(1, count(unknown));
        Conversation.of(unknown).setFavourite(settings, true);
        assertTrue(Conversation.favourites(settings).isEmpty());
        service.viewed(Conversation.of(unknown).key());
        assertEquals(0, count(unknown));
    }

    @Test public void countsOutliveTheHistoryLimitAndIgnoreBrokenRows() throws Exception {
        UnreadCounts unread = new UnreadCounts();
        Message first = receive(MESHCORE, DM, ADDRESS);
        for (int i = 0; i < 350; i++) unread.received(first);
        String saved = unread.write();
        assertFalse(saved.contains(first.body()));
        UnreadCounts restored = UnreadCounts.read("[{}," + saved.substring(1));
        ChatModeration moderation = new ChatModeration(settings);
        assertEquals(350, restored.visible(moderation).get(Conversation.of(first).key()).count());
        assertTrue(UnreadCounts.read("broken").visible(moderation).isEmpty());
    }
}
