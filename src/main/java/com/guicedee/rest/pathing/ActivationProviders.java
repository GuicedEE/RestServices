// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import jakarta.activation.DataSource;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.MessageBodyWriter;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;

/** The {@code jakarta.activation.DataSource} entity providers; loaded only when the activation API is present. */
final class ActivationProviders {
    private ActivationProviders() {}

    static StandardProviders.Standard reader() {
        return new StandardProviders.Standard(new Reader(), DataSource.class, new MediaType[]{MediaType.WILDCARD_TYPE});
    }

    static StandardProviders.Standard writer() {
        return new StandardProviders.Standard(new Writer(), DataSource.class, new MediaType[]{MediaType.WILDCARD_TYPE});
    }

    private static final class Reader implements MessageBodyReader<DataSource> {
        public boolean isReadable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) {
            return type == DataSource.class;
        }

        public DataSource readFrom(Class<DataSource> type, Type generic, Annotation[] annotations, MediaType media,
                                   MultivaluedMap<String, String> headers, InputStream stream) throws IOException {
            byte[] content = stream.readAllBytes();
            String contentType = media == null ? MediaType.APPLICATION_OCTET_STREAM : media.toString();
            return new DataSource() {
                @Override public InputStream getInputStream() { return new ByteArrayInputStream(content); }
                @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
                @Override public String getContentType() { return contentType; }
                @Override public String getName() { return ""; }
            };
        }
    }

    private static final class Writer implements MessageBodyWriter<DataSource> {
        public boolean isWriteable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) {
            return DataSource.class.isAssignableFrom(type);
        }

        public void writeTo(DataSource value, Class<?> type, Type generic, Annotation[] annotations, MediaType media,
                            MultivaluedMap<String, Object> headers, OutputStream stream) throws IOException {
            try (var input = value.getInputStream()) {
                input.transferTo(stream);
            }
        }
    }
}
