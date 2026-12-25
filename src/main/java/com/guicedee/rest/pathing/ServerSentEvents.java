// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import io.vertx.core.buffer.Buffer;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.core.GenericType;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.sse.OutboundSseEvent;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseBroadcaster;
import jakarta.ws.rs.sse.SseEventSink;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Server-sent events for a resource method that takes a {@code SseEventSink}. */
final class ServerSentEvents {
    /** Routing context key of the sink a request opened. */
    static final String SINK = ServerSentEvents.class.getName() + ".sink";

    /** The {@code Sse} factory; it holds no request state. */
    static final Sse FACTORY = new Factory();

    private ServerSentEvents() {}

    /** The sink of the request, created on first use. */
    static SseEventSink sink(RoutingContext context) {
        SseEventSink sink = context.get(SINK);
        if (sink == null) {
            sink = new Sink(context);
            context.put(SINK, sink);
        }
        return sink;
    }

    /** True when the resource method owns the response through an event sink. */
    static boolean owns(RoutingContext context) {
        return context.get(SINK) != null;
    }

    private static final class Factory implements Sse {
        @Override public OutboundSseEvent.Builder newEventBuilder() { return new Builder(); }
        @Override public SseBroadcaster newBroadcaster() { return new Broadcaster(); }
    }

    private static final class Builder implements OutboundSseEvent.Builder {
        private String id;
        private String name;
        private String comment;
        private long reconnect = Event.RECONNECT_NOT_SET;
        private MediaType media = MediaType.TEXT_PLAIN_TYPE;
        private Class<?> type;
        private Type generic;
        private Object data;

        @Override public OutboundSseEvent.Builder id(String value) { id = value; return this; }
        @Override public OutboundSseEvent.Builder name(String value) { name = value; return this; }
        @Override public OutboundSseEvent.Builder reconnectDelay(long value) { reconnect = value < 0 ? Event.RECONNECT_NOT_SET : value; return this; }
        @Override public OutboundSseEvent.Builder mediaType(MediaType value) { media = value; return this; }
        @Override public OutboundSseEvent.Builder comment(String value) { comment = value; return this; }

        @Override
        public OutboundSseEvent.Builder data(Class type, Object data) {
            this.type = type;
            this.generic = type;
            this.data = data;
            return this;
        }

        @Override
        public OutboundSseEvent.Builder data(GenericType type, Object data) {
            this.type = type.getRawType();
            this.generic = type.getType();
            this.data = data;
            return this;
        }

        @Override
        public OutboundSseEvent.Builder data(Object data) {
            this.type = data == null ? null : data.getClass();
            this.generic = this.type;
            this.data = data;
            return this;
        }

        @Override
        public OutboundSseEvent build() {
            return new Event(id, name, comment, reconnect, media, type, generic, data);
        }
    }

    private record Event(String id, String name, String comment, long reconnect, MediaType media, Class<?> type,
                         Type generic, Object data) implements OutboundSseEvent {
        @Override public String getId() { return id; }
        @Override public String getName() { return name; }
        @Override public String getComment() { return comment; }
        @Override public long getReconnectDelay() { return reconnect; }
        @Override public boolean isReconnectDelaySet() { return reconnect != RECONNECT_NOT_SET; }
        @Override public Class<?> getType() { return type; }
        @Override public Type getGenericType() { return generic; }
        @Override public MediaType getMediaType() { return media; }
        @Override public Object getData() { return data; }
    }

    /** Writes events to a chunked {@code text/event-stream} response. */
    private static final class Sink implements SseEventSink {
        private final RoutingContext context;
        private final ProviderRegistry registry;
        private final RestProviders providers;
        private boolean started;
        private volatile boolean closed;

        Sink(RoutingContext context) {
            this.context = context;
            this.providers = OperationRegistry.selectedProviders(context);
            this.registry = providers.registry();
            context.response().closeHandler(ignored -> closed = true);
        }

        @Override public boolean isClosed() { return closed || context.response().closed() || context.response().ended(); }

        @Override
        public CompletionStage<?> send(OutboundSseEvent event) {
            if (isClosed()) throw new IllegalStateException("The event sink is closed");
            var done = new CompletableFuture<Object>();
            try {
                byte[] payload = format(event);
                synchronized (this) {
                    var response = context.response();
                    if (!started) {
                        started = true;
                        if (!response.headWritten()) {
                            response.setStatusCode(200).setChunked(true)
                                    .putHeader("Content-Type", MediaType.SERVER_SENT_EVENTS)
                                    .putHeader("Cache-Control", "no-cache");
                        }
                    }
                    response.write(Buffer.buffer(payload)).onComplete(outcome -> {
                        if (outcome.succeeded()) done.complete(event);
                        else done.completeExceptionally(outcome.cause());
                    });
                }
            } catch (Exception failure) {
                done.completeExceptionally(failure);
            }
            return done;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            synchronized (this) {
                var response = context.response();
                if (response.ended() || response.closed()) return;
                if (!started) {
                    started = true;
                    response.setStatusCode(200).setChunked(true).putHeader("Content-Type", MediaType.SERVER_SENT_EVENTS);
                }
                response.end();
            }
        }

        private byte[] format(OutboundSseEvent event) throws IOException {
            var text = new StringBuilder();
            if (event.getComment() != null) {
                for (String line : event.getComment().split("\\R", -1)) text.append(": ").append(line).append('\n');
            }
            if (event.getName() != null) text.append("event: ").append(event.getName()).append('\n');
            if (event.getId() != null) text.append("id: ").append(event.getId()).append('\n');
            if (event.isReconnectDelaySet()) text.append("retry: ").append(event.getReconnectDelay()).append('\n');
            var out = new ByteArrayOutputStream();
            out.write(text.toString().getBytes(StandardCharsets.UTF_8));
            if (event.getData() != null) {
                byte[] data = data(event);
                String body = new String(data, StandardCharsets.UTF_8);
                var lines = new StringBuilder();
                for (String line : body.split("\\R", -1)) lines.append("data: ").append(line).append('\n');
                out.write(lines.toString().getBytes(StandardCharsets.UTF_8));
            }
            out.write('\n');
            return out.toByteArray();
        }

        @SuppressWarnings("unchecked")
        private byte[] data(OutboundSseEvent event) throws IOException {
            Class<?> type = event.getType() == null ? event.getData().getClass() : event.getType();
            Type generic = event.getGenericType() == null ? type : event.getGenericType();
            var media = event.getMediaType() == null ? MediaType.TEXT_PLAIN_TYPE : event.getMediaType();
            var writer = registry.writer(type, generic, new Annotation[0], media);
            if (writer != null) {
                var out = new ByteArrayOutputStream();
                writer.writeTo(event.getData(), type, generic, new Annotation[0], media, new FilterHeaders<>(), out);
                return out.toByteArray();
            }
            String contentType = media.isWildcardType() || media.isWildcardSubtype()
                    ? ResponseHandler.defaultContentType(event.getData()) : media.toString();
            return ResponseHandler.convertToResponseBody(event.getData(), contentType, providers.jsonb());
        }
    }

    /** Sends each event to every registered sink; a sink that fails or closes is dropped. */
    private static final class Broadcaster implements SseBroadcaster {
        private final List<SseEventSink> sinks = new CopyOnWriteArrayList<>();
        private final List<BiConsumer<SseEventSink, Throwable>> errors = new CopyOnWriteArrayList<>();
        private final List<Consumer<SseEventSink>> closes = new CopyOnWriteArrayList<>();
        private volatile boolean closed;

        @Override public void onError(BiConsumer<SseEventSink, Throwable> handler) { errors.add(java.util.Objects.requireNonNull(handler)); }
        @Override public void onClose(Consumer<SseEventSink> handler) { closes.add(java.util.Objects.requireNonNull(handler)); }

        @Override
        public void register(SseEventSink sink) {
            if (closed) throw new IllegalStateException("The broadcaster is closed");
            sinks.add(java.util.Objects.requireNonNull(sink));
        }

        @Override
        public CompletionStage<?> broadcast(OutboundSseEvent event) {
            if (closed) throw new IllegalStateException("The broadcaster is closed");
            var all = new java.util.ArrayList<CompletableFuture<?>>();
            for (var sink : sinks) {
                if (sink.isClosed()) {
                    drop(sink);
                    continue;
                }
                try {
                    all.add(sink.send(event).toCompletableFuture().whenComplete((ignored, failure) -> {
                        if (failure != null) {
                            errors.forEach(handler -> handler.accept(sink, failure));
                            drop(sink);
                        }
                    }));
                } catch (RuntimeException failure) {
                    errors.forEach(handler -> handler.accept(sink, failure));
                    drop(sink);
                }
            }
            return CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).handle((ignored, failure) -> null);
        }

        private void drop(SseEventSink sink) {
            if (sinks.remove(sink)) closes.forEach(handler -> handler.accept(sink));
        }

        @Override public void close() { close(true); }

        @Override
        public void close(boolean cascading) {
            if (closed) return;
            closed = true;
            for (var sink : sinks) {
                if (cascading) {
                    try {
                        sink.close();
                    } catch (Exception ignored) {
                        // closing a failed sink is best effort
                    }
                }
                closes.forEach(handler -> handler.accept(sink));
            }
            sinks.clear();
        }
    }
}
