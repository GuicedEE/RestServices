// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.ReaderInterceptorContext;
import jakarta.ws.rs.ext.WriterInterceptor;
import jakarta.ws.rs.ext.WriterInterceptorContext;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;

/** The interceptor chains that wrap reading and writing a request or response entity. */
final class EntityInterceptors {
    private EntityInterceptors() {}

    /** Produces the entity once every interceptor has run. */
    @FunctionalInterface
    interface Reading {
        Object read(Class<?> type, Type generic, Annotation[] annotations, MediaType media,
                    MultivaluedMap<String, String> headers, InputStream stream) throws IOException;
    }

    /** Writes the entity once every interceptor has run. */
    @FunctionalInterface
    interface Writing {
        void write(Object entity, Class<?> type, Type generic, Annotation[] annotations, MediaType media,
                   MultivaluedMap<String, Object> headers, OutputStream stream) throws IOException;
    }

    abstract static class Context {
        final Map<String, Object> properties;

        Context(Map<String, Object> properties) {
            this.properties = properties;
        }

        public Object getProperty(String name) { return properties.get(name); }
        public Collection<String> getPropertyNames() { return RequestProperties.names(properties); }

        public void setProperty(String name, Object value) {
            if (value == null) properties.remove(name);
            else properties.put(name, value);
        }

        public void removeProperty(String name) { properties.remove(name); }
    }

    static final class Reader extends Context implements ReaderInterceptorContext {
        private final ProviderRegistry.Entry[] interceptors;
        private final Reading terminal;
        private final MultivaluedMap<String, String> headers;
        private int index;
        private InputStream stream;
        private Class<?> type;
        private Type generic;
        private Annotation[] annotations;
        private MediaType media;

        Reader(ProviderRegistry.Entry[] interceptors, Map<String, Object> properties, Class<?> type, Type generic,
               Annotation[] annotations, MediaType media, MultivaluedMap<String, String> headers, InputStream stream,
               Reading terminal) {
            super(properties);
            this.interceptors = interceptors;
            this.terminal = terminal;
            this.type = type;
            this.generic = generic;
            this.annotations = annotations;
            this.media = media;
            this.headers = headers;
            this.stream = stream;
        }

        @Override
        public Object proceed() throws IOException {
            if (index < interceptors.length) {
                var next = interceptors[index++];
                try {
                    RestUriInfo.inject(next.get());
                } catch (IllegalAccessException failure) {
                    throw new IllegalStateException(failure);
                }
                return ((ReaderInterceptor) next.get()).aroundReadFrom(this);
            }
            return terminal.read(type, generic, annotations, media, headers, stream);
        }

        @Override public InputStream getInputStream() { return stream; }
        @Override public void setInputStream(InputStream value) { stream = value; }
        @Override public MultivaluedMap<String, String> getHeaders() { return headers; }
        @Override public Annotation[] getAnnotations() { return annotations; }
        @Override public void setAnnotations(Annotation[] value) { annotations = Objects.requireNonNull(value); }
        @Override public Class<?> getType() { return type; }
        @Override public void setType(Class<?> value) { type = value; }
        @Override public Type getGenericType() { return generic; }
        @Override public void setGenericType(Type value) { generic = value; }
        @Override public MediaType getMediaType() { return media; }
        @Override public void setMediaType(MediaType value) { media = value; }
    }

    static final class Writer extends Context implements WriterInterceptorContext {
        private final ProviderRegistry.Entry[] interceptors;
        private final Writing terminal;
        private final MultivaluedMap<String, Object> headers;
        private int index;
        private OutputStream stream;
        private Object entity;
        private Class<?> type;
        private Type generic;
        private Annotation[] annotations;
        private MediaType media;

        Writer(ProviderRegistry.Entry[] interceptors, Map<String, Object> properties, Object entity, Class<?> type,
               Type generic, Annotation[] annotations, MediaType media, MultivaluedMap<String, Object> headers,
               OutputStream stream, Writing terminal) {
            super(properties);
            this.interceptors = interceptors;
            this.terminal = terminal;
            this.entity = entity;
            this.type = type;
            this.generic = generic;
            this.annotations = annotations;
            this.media = media;
            this.headers = headers;
            this.stream = stream;
        }

        @Override
        public void proceed() throws IOException {
            if (index < interceptors.length) {
                var next = interceptors[index++];
                try {
                    RestUriInfo.inject(next.get());
                } catch (IllegalAccessException failure) {
                    throw new IllegalStateException(failure);
                }
                ((WriterInterceptor) next.get()).aroundWriteTo(this);
                return;
            }
            terminal.write(entity, type, generic, annotations, media, headers, stream);
        }

        MediaType mediaType() { return media; }

        @Override public Object getEntity() { return entity; }
        @Override public void setEntity(Object value) { entity = value; }
        @Override public OutputStream getOutputStream() { return stream; }
        @Override public void setOutputStream(OutputStream value) { stream = value; }
        @Override public MultivaluedMap<String, Object> getHeaders() { return headers; }
        @Override public Annotation[] getAnnotations() { return annotations; }
        @Override public void setAnnotations(Annotation[] value) { annotations = Objects.requireNonNull(value); }
        @Override public Class<?> getType() { return type; }
        @Override public void setType(Class<?> value) { type = value; }
        @Override public Type getGenericType() { return generic; }
        @Override public void setGenericType(Type value) { generic = value; }
        @Override public MediaType getMediaType() { return media; }
        @Override public void setMediaType(MediaType value) { media = value; }
    }
}
