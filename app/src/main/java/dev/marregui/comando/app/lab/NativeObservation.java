package dev.marregui.comando.app.lab;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.frontear.NativeFrontear;
import dev.marregui.comando.frontear.gateway.Gateway;
import dev.marregui.comando.frontear.octopus.LinkState;
import dev.marregui.comando.frontear.watch.ConnectionView;
import dev.marregui.comando.frontear.watch.LinkStep;
import dev.marregui.comando.frontear.watch.LogView;
import dev.marregui.comando.frontear.watch.NodeSnapshot;
import dev.marregui.comando.frontear.watch.Observation;
import dev.marregui.comando.frontear.watch.Published;

final class NativeObservation {

    private NativeObservation() {
    }

    static LabSource.Chunk since(final NativeFrontear node, final long after, final int max, final boolean restarted)
            throws IOException, InterruptedException {
        final JsonNode batch = node.request(Json.object()
                .put("operation", "watch").put("after", after).put("max", max));
        final List<Observation> events = new ArrayList<>();
        for (final JsonNode row : batch.path("events")) {
            final long seq = row.path("seq").asLong();
            final long atMillis = row.path("atMillis").asLong();
            final String kind = row.path("kind").asString();
            if ("PUBLISHED".equals(kind)) {
                final JsonNode correlation = row.path("correlation");
                events.add(new Published(seq, atMillis, row.path("origin").asString(), row.path("topic").asString(),
                        row.path("qos").asInt(), row.path("retain").asBoolean(), row.path("bytes").asInt(),
                        row.path("matches").asInt(), correlation.isNull() ? null : decode(correlation),
                        decode(row.path("payload")), row.path("hops").asInt()));
            } else {
                final String topic = row.path("topic").asString();
                events.add(new LinkStep(seq, atMillis, row.path("link").asString(), LinkStep.Kind.valueOf(kind),
                        row.path("offset").asLong(), topic.isEmpty() ? null : topic, row.path("bytes").asInt(),
                        row.path("detail").asString()));
            }
        }
        return new LabSource.Chunk(List.copyOf(events), batch.path("missed").asLong(), batch.path("last").asLong(),
                restarted);
    }

    static NodeSnapshot snapshot(final NativeFrontear node) throws IOException, InterruptedException {
        final JsonNode record = node.request(Json.object().put("operation", "snapshot"));
        final JsonNode g = record.path("gateway");
        final Gateway.Stats gateway = new Gateway.Stats(g.path("sessions").asInt(), g.path("connections").asInt(),
                g.path("retained").asInt(), g.path("droppedFull").asLong(), g.path("droppedExpired").asLong(),
                g.path("droppedOversize").asLong(), g.path("subscriberFailures").asLong(),
                g.path("retainedBytes").asLong(), g.path("refusedRetained").asLong(), g.path("refusedTopics").asLong(),
                g.path("refusedSubscriptions").asLong(), g.path("largestSessionSubscriptions").asInt(),
                g.path("largestSessionBytes").asLong(), g.path("largestBacklogBytes").asLong(),
                g.path("backlogDisconnects").asLong());
        final List<ConnectionView> clients = new ArrayList<>();
        for (final JsonNode c : record.path("connections")) {
            clients.add(new ConnectionView(c.path("clientId").asString(), c.path("sinceMillis").asLong(),
                    c.path("keepAliveSeconds").asInt(), c.path("inflight").asInt(), c.path("receiveMaximum").asInt()));
        }
        final List<LinkState> links = new ArrayList<>();
        for (final JsonNode l : record.path("links")) {
            links.add(new LinkState(l.path("id").asString(), l.path("connected").asBoolean(), l.path("queued").asLong(),
                    l.path("cursor").asLong(), l.path("tail").asLong(), l.path("sent").asLong(),
                    l.path("dropped").asLong(), l.path("reordered").asLong(), l.path("queuedDeliveries").asInt(),
                    l.path("queueMax").asInt(), l.path("reason").asString(), l.path("refused").asLong(),
                    l.path("coalesced").asLong(), l.path("backlogBytes").asLong(),
                    l.path("maxBacklogBytes").asLong(), l.path("backlogGrowing").asBoolean()));
        }
        final List<LogView> logs = new ArrayList<>();
        for (final JsonNode log : record.path("logs")) {
            logs.add(new LogView(log.path("link").asString(), log.path("cursor").asLong(), log.path("tail").asLong(),
                    log.path("bytes").asLong(), log.path("segments").asInt()));
        }
        return new NodeSnapshot(record.path("node").asString(), record.path("port").asInt(),
                record.path("atMillis").asLong(), gateway, List.copyOf(clients), List.copyOf(links), List.copyOf(logs));
    }

    private static byte[] decode(final JsonNode base64) {
        return Base64.getDecoder().decode(base64.asString());
    }
}
