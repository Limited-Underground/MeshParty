package com.limitedunderground.meshinbox;

import android.content.SharedPreferences;

import com.limitedunderground.meshinbox.MeshService.Message;
import com.limitedunderground.meshinbox.MeshService.Network;
import com.limitedunderground.meshinbox.RadioProtocol.Destination;

import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;

/** A local thread. Only the original radio destination can ever be used for sending. */
record Conversation(Network network, String address, Destination target, String fallback) {
    private static final String FAVOURITES = "favourites";

    static Conversation of(Network network, String address, Destination target) {
        return new Conversation(network, address, target, null);
    }

    static Conversation of(Message message) {
        return new Conversation(message.network(), message.radioAddress(), message.replyTo(),
                message.replyTo() == null ? message.author() : null);
    }

    // The address and protocol IDs have fixed formats. Only the last field can contain user text.
    // Contact names can change. A differently named channel in the same slot is a different thread.
    String key() {
        String prefix = network.name() + "|" + address + "|";
        if (target == null) return prefix + "unknown|" + fallback;
        return target.channel() ? prefix + target.id() + "|" + target.label() : prefix + target.id();
    }

    static Set<String> favourites(SharedPreferences settings) {
        return settings.getStringSet(FAVOURITES, Set.of());
    }

    void setFavourite(SharedPreferences settings, boolean favourite) {
        if (target == null) return;
        Set<String> keys = new HashSet<>(favourites(settings));
        if (favourite) keys.add(key());
        else keys.remove(key());
        settings.edit().putStringSet(FAVOURITES, keys).apply();
    }

    static Comparator<Conversation> favouritesFirst(Set<String> favourites) {
        return Comparator.comparing(item -> !favourites.contains(item.key()));
    }
}
