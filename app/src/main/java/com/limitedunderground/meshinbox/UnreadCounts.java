package com.limitedunderground.meshinbox;

import com.limitedunderground.meshinbox.MeshService.Message;
import com.limitedunderground.meshinbox.MeshService.Network;
import com.limitedunderground.meshinbox.RadioProtocol.Destination;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Count arrivals, independently of radio clocks and the 300-message history limit.
 * Keep counts by sender inside a thread so blocking a sender hides just their contribution.
 * The service writes these counters and history in the same preferences edit.
 */
final class UnreadCounts {
    private record Source(Conversation thread, String senderId, String name) {}
    private final Map<Source, Integer> counts = new LinkedHashMap<>();

    void received(Message message) {
        if (message.outgoing()) return;
        String name = message.canBlockSenderName() ? message.author() : null;
        counts.merge(new Source(Conversation.of(message), message.senderId(), name), 1, Integer::sum);
    }

    boolean viewed(String key) {
        return counts.keySet().removeIf(source -> source.thread().key().equals(key));
    }

    record Entry(Conversation thread, int count) {}

    Map<String, Entry> visible(ChatModeration moderation) {
        Map<String, Entry> visible = new LinkedHashMap<>();
        counts.forEach((source, count) -> {
            Conversation thread = source.thread();
            if (moderation.hidesIncoming(thread.network(), source.senderId(), thread.target(),
                    thread.address(), source.name())) return;
            visible.merge(thread.key(), new Entry(thread, count),
                    (a, b) -> new Entry(b.thread(), a.count() + b.count()));
        });
        return visible;
    }

    String write() throws JSONException {
        JSONArray rows = new JSONArray();
        for (Map.Entry<Source, Integer> item : counts.entrySet()) {
            Source source = item.getKey();
            Conversation thread = source.thread();
            JSONObject row = new JSONObject()
                    .put("network", thread.network().name())
                    .put("address", thread.address())
                    .put("sender", source.senderId())
                    .put("name", source.name())
                    .put("count", item.getValue());
            Destination target = thread.target();
            if (target == null) row.put("fallback", thread.fallback());
            else row.put("id", target.id()).put("label", target.label()).put("channel", target.channel());
            rows.put(row);
        }
        return rows.toString();
    }

    static UnreadCounts read(String saved) {
        UnreadCounts unread = new UnreadCounts();
        try {
            JSONArray rows = new JSONArray(saved);
            for (int i = 0; i < rows.length(); i++) {
                try {
                    JSONObject row = rows.getJSONObject(i);
                    int count = row.getInt("count");
                    if (count <= 0) continue;
                    Destination target = row.has("id") ? new Destination(row.getString("id"),
                            row.getString("label"), row.getBoolean("channel")) : null;
                    Conversation thread = new Conversation(Network.valueOf(row.getString("network")),
                            row.optString("address", null), target, target == null ? row.getString("fallback") : null);
                    unread.counts.put(new Source(thread, row.optString("sender", null),
                            row.optString("name", null)), count);
                } catch (JSONException | IllegalArgumentException malformedRow) {
                    // Keep the other conversations.
                }
            }
        } catch (JSONException malformed) {
            // A damaged count must never prevent history from opening.
        }
        return unread;
    }
}
