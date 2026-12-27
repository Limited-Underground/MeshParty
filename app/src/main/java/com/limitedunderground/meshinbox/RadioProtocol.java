package com.limitedunderground.meshinbox;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/** Commands and events for one companion-radio connection, all on the main thread. */
public interface RadioProtocol {
    UUID serviceId();
    UUID writeId();
    UUID readId();
    UUID notifyId();
    boolean framesInNotifications();
    void open(Link link, Events events);
    void onBytes(byte[] bytes);
    void onAvailable();
    void close();
    /** Throws when this message cannot go to the radio now, also when it does not fit the link. Sends nothing (0.3.0). */
    void checkSend(Destination destination, String text);
    /** Queues a text message and returns an ID that later delivery() events refer to. */
    long send(Destination destination, String text);

    /** Delivery of a sent message, from first to final (0.2.3). */
    int SENDING = 0;
    /** The radio took the message; for a channel this is final (or a relay was heard). */
    int SENT = 1;
    /** The recipient confirmed a direct message. */
    int DELIVERED = 2;
    /** The radio refused it or no confirmation came. */
    int FAILED = 3;

    record Destination(String id, String label, boolean channel) {}

    /**
     * A node the radio has heard or keeps as a contact. lastHeardMillis is 0 when unknown;
     * snr and hops are null when the radio does not report them (hops 0 means direct).
     */
    /**
     * The connected radio's own health (0.2.4). Any value the radio does not report is null.
     * powered means it runs on external power (Meshtastic reports no battery percent then).
     */
    record Health(Integer batteryPercent, Integer millivolts, boolean powered, Float channelUtilization,
                  Float airUtilTx, Long uptimeSeconds, Long storageUsedKb, Long storageTotalKb) {}

    record Node(String id, String name, String shortId, int kind, long lastHeardMillis, Float snr, Integer hops) {
        public static final int MESHTASTIC = 0;
        public static final int COMPANION = 1;
        public static final int REPEATER = 2;
        public static final int ROOM = 3;
        public static final int SENSOR = 4;
    }

    /** One radio on a checked route: its name (null when it did not say) and how strongly it heard the one before. */
    record Hop(String name, Float snr) {}

    /**
     * A route check to one node (0.2.10). there ends with that node, back ends with this radio;
     * both are empty until DONE, and back stays empty when the node did not report the way back.
     * error is the radio's code when REFUSED.
     */
    record RouteCheck(String nodeId, int state, List<Hop> there, List<Hop> back, long error) {
        static final int WAITING = 0;
        static final int DONE = 1;
        static final int NO_ANSWER = 2;
        static final int REFUSED = 3;
    }

    interface Link {
        void write(byte[] frame);
        /** Throws when a frame of this size cannot be written now. */
        default void checkWrite(int bytes) {}
        void read();
    }

    interface Events {
        void ready();
        void destinations(List<Destination> destinations);
        /**
         * The reply target is null when the conversation has no usable address.
         * The sender ID is null when the radio cannot supply a stable identifier.
         */
        void message(Destination replyTo, String senderId, String author, String body,
                     long timestampMillis);
        /** Supplies the text each time it is shown, so it follows the app language (I-451). */
        void notice(Supplier<String> information);
        void failed(Supplier<String> information);
        /** A sent message moved on: SENT, DELIVERED or FAILED. */
        default void delivery(long sendId, int state) {}
        /** The radio reported its battery, power, airtime, uptime or storage. */
        default void health(Health health) {}
        /** A read from the radio shows the slot with this destination ID holds no channel: one was removed, or a new one is about to go there. */
        default void channelRemoved(String channelId) {}
        /** The nodes this radio knows about, replacing the previous list. */
        default void nodes(List<Node> nodes) {}
        /** The route check moved on. */
        default void routeCheck(RouteCheck check) {}
        /** The radio reported new setup values (region, preset or names). */
        default void setupChanged() {}
        /** All setup changes were handed to the radio; it may now restart. */
        default void setupApplied() {}
        /** The radio refused or could not take the setup changes. */
        default void setupFailed(Supplier<String> information) {}
    }
}
