package com.limitedunderground.meshinbox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

/** The three-minute limit on a sent message's delivery result (0.2.3). */
public class DeliveryTimerTest {
    @Test
    public void anOldTimerLeavesALaterMessageWithTheSameSendIdAlone() {
        Map<Long, Long> deliveries = new HashMap<>();
        deliveries.put(1L, 10L); // message 10 went out as the radio's send 1
        deliveries.clear();      // the link dropped: message 10 is settled and the list emptied
        deliveries.put(1L, 11L); // after the reconnect MeshCore counts from 1 again: message 11

        assertFalse("the timer started for message 10 runs out", MeshService.expireDelivery(deliveries, 1, 10));
        assertEquals("message 11 is still waiting for its own result", Long.valueOf(11), deliveries.get(1L));

        assertTrue("message 11's own timer ends its wait", MeshService.expireDelivery(deliveries, 1, 11));
        assertTrue(deliveries.isEmpty());
        assertFalse("a result already recorded is not settled twice", MeshService.expireDelivery(deliveries, 1, 11));
    }
}
