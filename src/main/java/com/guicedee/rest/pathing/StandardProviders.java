// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.StreamingOutput;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.MessageBodyWriter;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * The entity providers every Jakarta REST runtime supplies. They are plain, stateless singletons that are consulted
 * only after the application providers, so an application provider of the same type always wins.
 */
final class StandardProviders {
    private static final MediaType WILDCARD = MediaType.WILDCARD_TYPE;
    private static final MediaType TEXT = new MediaType("text", "plain");
    private static final MediaType FORM = MediaType.APPLICATION_FORM_URLENCODED_TYPE;

    /** A built-in provider together with the types and media types it serves. */
    record Standard(Object provider, Class<?> handled, MediaType[] media) {}

    static final List<Standard> READERS = readers();
    static final List<Standard> WRITERS = writers();

    private static List<Standard> readers() {
        var all = new ArrayList<Standard>(List.of(
            new Standard(new BytesReader(), byte[].class, new MediaType[]{WILDCARD}),
            new Standard(new StringReader(), String.class, new MediaType[]{WILDCARD}),
            new Standard(new StreamReader(), InputStream.class, new MediaType[]{WILDCARD}),
            new Standard(new CharacterStreamReader(), Reader.class, new MediaType[]{WILDCARD}),
            new Standard(new FileReader(), File.class, new MediaType[]{WILDCARD}),
            new Standard(new FormReader(), MultivaluedMap.class, new MediaType[]{FORM}),
            new Standard(new PrimitiveReader(), Object.class, new MediaType[]{TEXT}),
            new Standard(new SourceReader(), javax.xml.transform.Source.class, new MediaType[]{WILDCARD})));
        if (activation()) all.add(ActivationProviders.reader());
        return List.copyOf(all);
    }

    private static List<Standard> writers() {
        var all = new ArrayList<Standard>(List.of(
            new Standard(new BytesWriter(), byte[].class, new MediaType[]{WILDCARD}),
            new Standard(new StringWriter(), String.class, new MediaType[]{WILDCARD}),
            new Standard(new StreamWriter(), InputStream.class, new MediaType[]{WILDCARD}),
            new Standard(new CharacterStreamWriter(), Reader.class, new MediaType[]{WILDCARD}),
            new Standard(new FileWriter(), File.class, new MediaType[]{WILDCARD}),
            new Standard(new StreamingWriter(), StreamingOutput.class, new MediaType[]{WILDCARD}),
            new Standard(new FormWriter(), MultivaluedMap.class, new MediaType[]{FORM}),
            new Standard(new PrimitiveWriter(), Object.class, new MediaType[]{TEXT}),
            new Standard(new SourceWriter(), javax.xml.transform.Source.class, new MediaType[]{WILDCARD})));
        if (activation()) all.add(ActivationProviders.writer());
        return List.copyOf(all);
    }

    private static boolean activation() {
        try {
            var api = Class.forName("jakarta.activation.DataSource", false, StandardProviders.class.getClassLoader());
            return StandardProviders.class.getModule().canRead(api.getModule());
        } catch (ClassNotFoundException | LinkageError absent) {
            return false;
        }
    }

    private StandardProviders() {}

    static Charset charset(MediaType media) {
        String name = media == null ? null : media.getParameters().get("charset");
        if (name == null) return StandardCharsets.UTF_8;
        try {
            return Charset.forName(name);
        } catch (RuntimeException unsupported) {
            return StandardCharsets.UTF_8;
        }
    }

    private static boolean isPrimitiveText(Class<?> type) {
        return type == Boolean.class || type == boolean.class || type == Character.class || type == char.class
                || Number.class.isAssignableFrom(type) || (type.isPrimitive() && type != void.class);
    }

    static boolean textual(MediaType media) {
        return media == null || media.isWildcardType() || media.isWildcardSubtype()
                || media.getType().equalsIgnoreCase("text");
    }

    // Readers

    static final class BytesReader implements MessageBodyReader<byte[]> {
        public boolean isReadable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) { return type == byte[].class; }
        public byte[] readFrom(Class<byte[]> type, Type generic, Annotation[] annotations, MediaType media,
                               MultivaluedMap<String, String> headers, InputStream stream) throws IOException {
            return stream.readAllBytes();
        }
    }

    static final class StringReader implements MessageBodyReader<String> {
        public boolean isReadable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) { return type == String.class; }
        public String readFrom(Class<String> type, Type generic, Annotation[] annotations, MediaType media,
                               MultivaluedMap<String, String> headers, InputStream stream) throws IOException {
            return new String(stream.readAllBytes(), charset(media));
        }
    }

    static final class StreamReader implements MessageBodyReader<InputStream> {
        public boolean isReadable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) { return type == InputStream.class; }
        public InputStream readFrom(Class<InputStream> type, Type generic, Annotation[] annotations, MediaType media,
                                    MultivaluedMap<String, String> headers, InputStream stream) {
            return stream;
        }
    }

    static final class CharacterStreamReader implements MessageBodyReader<Reader> {
        public boolean isReadable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) { return type == Reader.class; }
        public Reader readFrom(Class<Reader> type, Type generic, Annotation[] annotations, MediaType media,
                               MultivaluedMap<String, String> headers, InputStream stream) {
            return new InputStreamReader(stream, charset(media));
        }
    }

    static final class FileReader implements MessageBodyReader<File> {
        public boolean isReadable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) { return type == File.class; }
        public File readFrom(Class<File> type, Type generic, Annotation[] annotations, MediaType media,
                             MultivaluedMap<String, String> headers, InputStream stream) throws IOException {
            File file = File.createTempFile("guiced-rest-", ".entity");
            file.deleteOnExit();
            Files.copy(stream, file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return file;
        }
    }

    static final class FormReader implements MessageBodyReader<MultivaluedMap<String, String>> {
        public boolean isReadable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) {
            return type == MultivaluedMap.class && (generic == type || generic instanceof java.lang.reflect.ParameterizedType parameterized
                    && parameterized.getActualTypeArguments()[0] == String.class
                    && parameterized.getActualTypeArguments()[1] == String.class);
        }
        public MultivaluedMap<String, String> readFrom(Class<MultivaluedMap<String, String>> type, Type generic,
                                                       Annotation[] annotations, MediaType media,
                                                       MultivaluedMap<String, String> headers, InputStream stream) throws IOException {
            var form = new MultivaluedHashMap<String, String>();
            Charset charset = charset(media);
            String body = new String(stream.readAllBytes(), charset);
            for (String pair : body.split("&")) {
                if (pair.isEmpty()) continue;
                int split = pair.indexOf('=');
                String name = URLDecoder.decode(split < 0 ? pair : pair.substring(0, split), charset);
                form.add(name, split < 0 ? "" : URLDecoder.decode(pair.substring(split + 1), charset));
            }
            return form;
        }
    }

    static final class PrimitiveReader implements MessageBodyReader<Object> {
        public boolean isReadable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) {
            return isPrimitiveText(type);
        }
        public Object readFrom(Class<Object> rawType, Type generic, Annotation[] annotations, MediaType media,
                               MultivaluedMap<String, String> headers, InputStream stream) throws IOException {
            Class<?> type = rawType;
            String text = new String(stream.readAllBytes(), charset(media));
            if (type == Character.class || type == char.class) {
                if (text.length() != 1) throw new jakarta.ws.rs.BadRequestException("A character entity needs one character");
                return text.charAt(0);
            }
            try {
                return ParameterExtractor.convertParameter(text, type);
            } catch (RuntimeException invalid) {
                throw new jakarta.ws.rs.BadRequestException(invalid);
            }
        }
    }

    // Writers

    static final class BytesWriter implements MessageBodyWriter<byte[]> {
        public boolean isWriteable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) { return type == byte[].class; }
        public void writeTo(byte[] value, Class<?> type, Type generic, Annotation[] annotations, MediaType media,
                            MultivaluedMap<String, Object> headers, OutputStream stream) throws IOException {
            stream.write(value);
        }
    }

    static final class StringWriter implements MessageBodyWriter<String> {
        public boolean isWriteable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) { return type == String.class; }
        public void writeTo(String value, Class<?> type, Type generic, Annotation[] annotations, MediaType media,
                            MultivaluedMap<String, Object> headers, OutputStream stream) throws IOException {
            stream.write(value.getBytes(charset(media)));
        }
    }

    static final class StreamWriter implements MessageBodyWriter<InputStream> {
        public boolean isWriteable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) { return InputStream.class.isAssignableFrom(type); }
        public void writeTo(InputStream value, Class<?> type, Type generic, Annotation[] annotations, MediaType media,
                            MultivaluedMap<String, Object> headers, OutputStream stream) throws IOException {
            try (value) {
                value.transferTo(stream);
            }
        }
    }

    static final class CharacterStreamWriter implements MessageBodyWriter<Reader> {
        public boolean isWriteable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) { return Reader.class.isAssignableFrom(type); }
        public void writeTo(Reader value, Class<?> type, Type generic, Annotation[] annotations, MediaType media,
                            MultivaluedMap<String, Object> headers, OutputStream stream) throws IOException {
            try (value) {
                var writer = new java.io.OutputStreamWriter(stream, charset(media));
                value.transferTo(writer);
                writer.flush();
            }
        }
    }

    static final class FileWriter implements MessageBodyWriter<File> {
        public boolean isWriteable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) { return File.class.isAssignableFrom(type); }
        public void writeTo(File value, Class<?> type, Type generic, Annotation[] annotations, MediaType media,
                            MultivaluedMap<String, Object> headers, OutputStream stream) throws IOException {
            Files.copy(value.toPath(), stream);
        }
    }

    static final class StreamingWriter implements MessageBodyWriter<StreamingOutput> {
        public boolean isWriteable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) { return StreamingOutput.class.isAssignableFrom(type); }
        public void writeTo(StreamingOutput value, Class<?> type, Type generic, Annotation[] annotations, MediaType media,
                            MultivaluedMap<String, Object> headers, OutputStream stream) throws IOException {
            value.write(stream);
        }
    }

    static final class FormWriter implements MessageBodyWriter<MultivaluedMap<String, String>> {
        public boolean isWriteable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) {
            return MultivaluedMap.class.isAssignableFrom(type);
        }
        public void writeTo(MultivaluedMap<String, String> value, Class<?> type, Type generic, Annotation[] annotations,
                            MediaType media, MultivaluedMap<String, Object> headers, OutputStream stream) throws IOException {
            Charset charset = charset(media);
            var pairs = new ArrayList<String>();
            value.forEach((name, values) -> {
                for (String item : values) {
                    pairs.add(URLEncoder.encode(name, charset) + "=" + (item == null ? "" : URLEncoder.encode(item, charset)));
                }
            });
            stream.write(String.join("&", pairs).getBytes(charset));
        }
    }

    static final class PrimitiveWriter implements MessageBodyWriter<Object> {
        public boolean isWriteable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) { return isPrimitiveText(type); }
        public void writeTo(Object value, Class<?> type, Type generic, Annotation[] annotations, MediaType media,
                            MultivaluedMap<String, Object> headers, OutputStream stream) throws IOException {
            stream.write(String.valueOf(value).getBytes(charset(media)));
        }
    }

    static final class SourceReader implements MessageBodyReader<javax.xml.transform.Source> {
        public boolean isReadable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) {
            return type == javax.xml.transform.Source.class || type == javax.xml.transform.stream.StreamSource.class
                    || type == javax.xml.transform.dom.DOMSource.class || type == javax.xml.transform.sax.SAXSource.class;
        }
        public javax.xml.transform.Source readFrom(Class<javax.xml.transform.Source> rawType, Type generic,
                                                   Annotation[] annotations, MediaType media,
                                                   MultivaluedMap<String, String> headers, InputStream stream) throws IOException {
            Class<?> type = rawType;
            if (type == javax.xml.transform.dom.DOMSource.class) {
                try {
                    var factory = javax.xml.parsers.DocumentBuilderFactory.newInstance();
                    factory.setNamespaceAware(true);
                    factory.setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true);
                    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                    return new javax.xml.transform.dom.DOMSource(factory.newDocumentBuilder().parse(stream));
                } catch (javax.xml.parsers.ParserConfigurationException | org.xml.sax.SAXException failure) {
                    throw new jakarta.ws.rs.BadRequestException(failure);
                }
            }
            if (type == javax.xml.transform.sax.SAXSource.class) {
                return new javax.xml.transform.sax.SAXSource(new org.xml.sax.InputSource(stream));
            }
            return new javax.xml.transform.stream.StreamSource(stream);
        }
    }

    static final class SourceWriter implements MessageBodyWriter<javax.xml.transform.Source> {
        public boolean isWriteable(Class<?> type, Type generic, Annotation[] annotations, MediaType media) {
            return javax.xml.transform.Source.class.isAssignableFrom(type);
        }
        public void writeTo(javax.xml.transform.Source value, Class<?> type, Type generic, Annotation[] annotations,
                            MediaType media, MultivaluedMap<String, Object> headers, OutputStream stream) throws IOException {
            try {
                var factory = javax.xml.transform.TransformerFactory.newInstance();
                factory.setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true);
                factory.newTransformer().transform(value, new javax.xml.transform.stream.StreamResult(stream));
            } catch (javax.xml.transform.TransformerException failure) {
                throw new IOException(failure);
            }
        }
    }

    /** Reads the bytes a stream still holds. */
    static InputStream bytes(byte[] body) {
        return new ByteArrayInputStream(body);
    }
}
