package com.limitedunderground.meshinbox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.os.Looper;

import com.limitedunderground.meshinbox.MeshtasticProtocol.Proto;
import com.limitedunderground.meshinbox.MeshtasticProtocol.ProtoWriter;
import com.limitedunderground.meshinbox.RadioProtocol.Hop;
import com.limitedunderground.meshinbox.RadioProtocol.RouteCheck;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Meshtastic route check (0.2.10) against simulated PhoneAPI frames. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "en")
public class MeshtasticRouteCheckTest {
    private static final long OWN = 0x0a0b0c0dL;
    private static final long TARGET = 0x11223344L;
    private static final long HILL = 0xf1223355L; // above 0x7fffffff, so the sign must not matter
    private static final long OTHER_CHANNEL = 0x55667788L;
    private static final String TARGET_ID = "node:11223344";

    private MeshtasticProtocol protocol;
    private Radio radio;

    @Before
    public void connect() throws Exception {
        protocol = new MeshtasticProtocol();
        radio = new Radio();
        connect(radio);
        assertTrue(radio.ready);
    }

    private void connect(RadioProtocol.Events events) throws Exception {
        protocol.open(radio, events);
        long nonce = Proto.parse(radio.writes.get(0)).number(3);
        receive(new ProtoWriter().binaryField(3, new ProtoWriter().varintField(1, OWN).bytes()).bytes());
        receive(node(OWN, "Base Camp", 0));
        receive(node(TARGET, "Cabin", 1));
        receive(node(HILL, "Hilltop", 0));
        receive(node(OTHER_CHANNEL, "Elsewhere", 5));
        for (int slot = 0; slot < 2; slot++) {
            receive(new ProtoWriter().binaryField(10, new ProtoWriter().varintField(1, slot)
                    .binaryField(2, ChannelLinkTest.settings("", new byte[]{1})).varintField(3, slot == 0 ? 1 : 2).bytes()).bytes());
        }
        receive(new ProtoWriter().varintField(7, nonce).bytes());
        radio.writes.clear();
    }

    @Test
    public void connectingSendsNoRouteRequest() {
        assertTrue(radio.writes.isEmpty());
        assertNull(radio.route);
    }

    @Test
    public void asksOnceOnTheNodesChannelAndLeavesTheHopLimitToTheRadio() throws Exception {
        protocol.checkRoute(TARGET_ID);
        assertEquals(1, radio.writes.size());
        Proto packet = Proto.parse(radio.writes.get(0)).message(1);
        assertEquals(TARGET, packet.number(2));
        assertEquals("the node's channel", 1, packet.number(3));
        assertFalse("no hop limit of our own", packet.contains(9));
        assertEquals(1, packet.number(10));
        assertEquals("traceroute port", 70, packet.message(4).number(1));
        assertEquals("response wanted", 1, packet.message(4).number(3));
        assertEquals(RouteCheck.WAITING, radio.route.state());
        assertThrows(IllegalStateException.class, () -> protocol.checkRoute(TARGET_ID));
        assertEquals("one at a time", 1, radio.writes.size());
    }

    @Test
    public void showsEachRadioThereAndBack() throws Exception {
        long id = protocol.checkRoute(TARGET_ID);
        receive(acknowledgement(id, 0));
        assertEquals("an acknowledgement is not the answer", RouteCheck.WAITING, radio.route.state());
        receive(answer(TARGET, id, new long[]{HILL, 0xffffffffL}, new long[]{26, -128, -50}, new long[]{HILL}, new long[]{-3, 40}));
        assertEquals(RouteCheck.DONE, radio.route.state());
        assertEquals(TARGET_ID, radio.route.nodeId());
        assertEquals(List.of(new Hop("Hilltop", 6.5f), new Hop(null, null), new Hop("Cabin", -12.5f)), radio.route.there());
        assertEquals(List.of(new Hop("Hilltop", -0.75f), new Hop("Base Camp", 10f)), radio.route.back());
        assertEquals("nothing more is sent", 1, radio.writes.size());
        protocol.checkRoute(TARGET_ID);
    }

    @Test
    public void aDirectRouteAndAnOldNodeWithoutTheWayBack() throws Exception {
        long id = protocol.checkRoute(TARGET_ID);
        receive(answer(TARGET, id, new long[0], new long[]{20}, new long[0], new long[0]));
        assertEquals(List.of(new Hop("Cabin", 5f)), radio.route.there());
        assertTrue(radio.route.back().isEmpty());
    }

    @Test
    public void ignoresAnswersThatAreNotForThisCheck() throws Exception {
        long id = protocol.checkRoute(TARGET_ID);
        receive(answer(TARGET, id + 1, new long[0], new long[]{20}, new long[0], new long[]{20}));
        receive(answer(HILL, id, new long[0], new long[]{20}, new long[0], new long[]{20}));
        assertEquals(RouteCheck.WAITING, radio.route.state());
    }

    @Test
    public void noAnswerThenALateOne() throws Exception {
        long id = protocol.checkRoute(TARGET_ID);
        protocol.expireRoute(id + 1);
        assertEquals("another check's timer", RouteCheck.WAITING, radio.route.state());
        receive(acknowledgement(id, 5)); // MAX_RETRANSMIT
        assertEquals(RouteCheck.NO_ANSWER, radio.route.state());
        receive(answer(TARGET, id, new long[0], new long[]{20}, new long[0], new long[]{20}));
        assertEquals(RouteCheck.DONE, radio.route.state());
        protocol.expireRoute(id);
        assertEquals("the timer leaves a result alone", RouteCheck.DONE, radio.route.state());
    }

    @Test
    public void aRefusalShowsItsCode() throws Exception {
        long id = protocol.checkRoute(TARGET_ID);
        receive(acknowledgement(id, 6));
        assertEquals(RouteCheck.REFUSED, radio.route.state());
        assertEquals(6, radio.route.error());
    }

    @Test
    public void aNodeOnAChannelTheRadioDoesNotHaveIsRefusedBeforeSending() {
        assertThrows(IllegalArgumentException.class, () -> protocol.checkRoute("node:55667788"));
        assertThrows(IllegalArgumentException.class, () -> protocol.checkRoute("node:01020304"));
        assertTrue(radio.writes.isEmpty());
    }

    @Test
    public void aQueueRefusalEndsTheCheck() throws Exception {
        long id = protocol.checkRoute(TARGET_ID);
        receive(queueStatus(id, 0));
        assertEquals("accepted by the radio is not the answer", RouteCheck.WAITING, radio.route.state());
        receive(queueStatus(id, 38));
        assertEquals(RouteCheck.REFUSED, radio.route.state());
        assertEquals(38, radio.route.error());
    }

    @Test
    public void aLateAnswerToAnEarlierCheckDoesNotEndTheNewOne() throws Exception {
        long first = protocol.checkRoute(TARGET_ID);
        protocol.expireRoute(first);
        long second = protocol.checkRoute(TARGET_ID);
        receive(answer(TARGET, first, new long[0], new long[]{20}, new long[0], new long[]{20}));
        protocol.expireRoute(first);
        assertEquals(RouteCheck.WAITING, radio.route.state());
        receive(answer(TARGET, second, new long[0], new long[]{20}, new long[0], new long[]{20}));
        assertEquals(RouteCheck.DONE, radio.route.state());
    }

    @Test
    public void theServiceWaitsLongEnoughEvenWhenBluetoothIsSlow() throws Exception {
        MeshService service = connectedService();
        assertNull(service.checkRoute(TARGET_ID));
        long id = Proto.parse(radio.writes.get(0)).message(1).number(6);
        // The answer after 20 s may belong to a request the radio only got a moment earlier.
        idle(20);
        receive(answer(TARGET, id, new long[0], new long[]{20}, new long[0], new long[]{20}));
        assertEquals(RouteCheck.DONE, service.routeCheck(MeshService.Network.MESHTASTIC).state());
        idle(29);
        assertEquals("Your radio takes one route check every 30 seconds. Try again in 2 s.", service.checkRoute(TARGET_ID));
        assertEquals("nothing sent too early", 1, radio.writes.size());
        idle(2);
        assertNull(service.checkRoute(TARGET_ID));
        assertEquals(2, radio.writes.size());
    }

    @Test
    public void theServiceEndsAnUnansweredCheckAndNeverRepeatsIt() throws Exception {
        MeshService service = connectedService();
        assertNull(service.checkRoute(TARGET_ID));
        idle(59);
        assertEquals(RouteCheck.WAITING, service.routeCheck(MeshService.Network.MESHTASTIC).state());
        idle(2);
        assertEquals(RouteCheck.NO_ANSWER, service.routeCheck(MeshService.Network.MESHTASTIC).state());
        idle(600);
        assertEquals(1, radio.writes.size());
    }

    @Test
    public void disconnectingDropsTheCheck() throws Exception {
        MeshService service = connectedService();
        assertNull(service.checkRoute(TARGET_ID));
        service.disconnect(MeshService.Network.MESHTASTIC);
        assertNull(service.routeCheck(MeshService.Network.MESHTASTIC));
        idle(61);
        assertNull(service.routeCheck(MeshService.Network.MESHTASTIC));
        assertEquals("Meshtastic is not connected.", service.checkRoute(TARGET_ID));
    }

    /** A service whose Meshtastic session holds this simulated radio, without Bluetooth. */
    private MeshService connectedService() throws Exception {
        MeshService service = Robolectric.setupService(MeshService.class);
        Object session = ((Map<?, ?>) field(service, "sessions").get(service)).get(MeshService.Network.MESHTASTIC);
        field(session, "protocol").set(session, protocol);
        field(session, "active").set(session, true);
        Method events = session.getClass().getDeclaredMethod("protocolEvents", long.class);
        events.setAccessible(true);
        connect((RadioProtocol.Events) events.invoke(session, field(session, "generation").get(session)));
        idle(120);
        assertTrue(service.isConnected(MeshService.Network.MESHTASTIC));
        radio.writes.clear();
        return service;
    }

    private static Field field(Object owner, String name) throws Exception {
        Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void idle(int seconds) {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds));
    }

    private static byte[] queueStatus(long request, int result) {
        return new ProtoWriter().binaryField(11, new ProtoWriter().varintField(1, result)
                .varintField(4, request).bytes()).bytes();
    }

    private static byte[] node(long number, String name, int channel) {
        byte[] user = new ProtoWriter().binaryField(2, name.getBytes(StandardCharsets.UTF_8)).bytes();
        return new ProtoWriter().binaryField(4, new ProtoWriter().varintField(1, number).binaryField(2, user)
                .varintField(7, channel).bytes()).bytes();
    }

    private static byte[] answer(long from, long request, long[] there, long[] signals, long[] back, long[] backSignals) {
        byte[] route = new ProtoWriter().binaryField(1, fixed(there)).binaryField(2, varints(signals))
                .binaryField(3, fixed(back)).binaryField(4, varints(backSignals)).bytes();
        return packet(from, 70, route, request);
    }

    private static byte[] acknowledgement(long request, int error) {
        return packet(OWN, 5, new ProtoWriter().varintField(3, error).bytes(), request);
    }

    private static byte[] packet(long from, int port, byte[] payload, long request) {
        byte[] data = new ProtoWriter().varintField(1, port).binaryField(2, payload).fixed32Field(6, request).bytes();
        return new ProtoWriter().binaryField(2, new ProtoWriter().fixed32Field(1, from).fixed32Field(2, OWN)
                .binaryField(4, data).bytes()).bytes();
    }

    /** Packed values without a field tag: written as fields, then stripped of the one-byte tag. */
    private static byte[] fixed(long[] values) {
        ProtoWriter writer = new ProtoWriter();
        for (long value : values) writer.raw(untagged(new ProtoWriter().fixed32Field(1, value).bytes()));
        return writer.bytes();
    }

    private static byte[] varints(long[] values) {
        ProtoWriter writer = new ProtoWriter();
        for (long value : values) writer.raw(untagged(new ProtoWriter().varintField(1, value).bytes()));
        return writer.bytes();
    }

    private static byte[] untagged(byte[] field) {
        return java.util.Arrays.copyOfRange(field, 1, field.length);
    }

    private void receive(byte[] frame) {
        protocol.onBytes(frame);
    }

    private static final class Radio implements RadioProtocol.Link, RadioProtocol.Events {
        final List<byte[]> writes = new ArrayList<>();
        boolean ready;
        RouteCheck route;

        @Override public void write(byte[] frame) { writes.add(frame); }
        @Override public void read() { }
        @Override public void ready() { ready = true; }
        @Override public void destinations(List<RadioProtocol.Destination> list) { }
        @Override public void message(RadioProtocol.Destination replyTo, String senderId, String author, String body, long time) { }
        @Override public void routeCheck(RouteCheck check) { route = check; }
        @Override public void notice(java.util.function.Supplier<String> information) { throw new AssertionError(information.get()); }
        @Override public void failed(java.util.function.Supplier<String> information) { throw new AssertionError(information.get()); }
    }
}
