package com.limitedunderground.meshinbox;

import static com.limitedunderground.meshinbox.MeshService.Network.MESHCORE;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;

import com.limitedunderground.meshinbox.MeshService.Message;
import com.limitedunderground.meshinbox.RadioProtocol.Destination;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.List;

/** I-356: a MeshCore mute is kept by slot, and must not reach another channel put in that slot. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class ChannelMuteTest {
    private static final String ADDRESS = "01:23:45:67:89:AB";
    private static final String OTHER_RADIO = "01:23:45:67:89:CD";
    private static final Destination HIKE = new Destination("channel:2", "Hike", true);
    private static final Destination CAMP = new Destination("channel:2", "Camp", true);
    private static final Destination PUBLIC = new Destination("channel:0", "Public", true);

    private SharedPreferences settings;

    @Before public void start() {
        settings = RuntimeEnvironment.getApplication().getSharedPreferences("mute-test", Context.MODE_PRIVATE);
        settings.edit().clear().commit();
    }

    private static Message incoming(Destination channel, String address) {
        return new Message(1, MESHCORE, channel, "Kim", "Hi", 1, false, address, null, Message.UNKNOWN);
    }

    @Test public void aMuteHidesOnlyTheChannelThatWasMuted() {
        ChatModeration moderation = new ChatModeration(settings);
        assertTrue(moderation.mute(incoming(HIKE, ADDRESS)));
        assertTrue(moderation.hides(incoming(HIKE, ADDRESS)));
        assertFalse("another channel in the muted slot is shown",
                moderation.hides(incoming(CAMP, ADDRESS)));
    }

    @Test public void aMuteGoesWhenItsSlotNowHoldsAnotherChannel() {
        ChatModeration moderation = new ChatModeration(settings);
        moderation.mute(incoming(HIKE, ADDRESS));
        moderation.mute(incoming(PUBLIC, ADDRESS));
        moderation.mute(incoming(HIKE, OTHER_RADIO));

        assertFalse("the same channels read again keep their mutes",
                moderation.forgetReplacedChannels(MESHCORE, ADDRESS, List.of(PUBLIC, HIKE)));
        assertFalse("an empty slot is left to the join that fills it",
                moderation.forgetReplacedChannels(MESHCORE, ADDRESS, List.of(PUBLIC)));
        assertEquals(3, moderation.mutedChannels().size());

        assertTrue(moderation.forgetReplacedChannels(MESHCORE, ADDRESS, List.of(PUBLIC, CAMP)));
        assertEquals(2, moderation.mutedChannels().size());
        assertTrue("Public stays muted", moderation.hides(incoming(PUBLIC, ADDRESS)));
        assertTrue("the other radio's mute of its own slot 2 stays",
                moderation.hides(incoming(HIKE, OTHER_RADIO)));

        ChatModeration reloaded = new ChatModeration(settings);
        assertEquals("the dropped mute stays dropped after a restart", 2, reloaded.mutedChannels().size());
        assertFalse(reloaded.hides(incoming(HIKE, ADDRESS)));
    }
}
