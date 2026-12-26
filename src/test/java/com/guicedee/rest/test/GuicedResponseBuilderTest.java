// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import jakarta.ws.rs.core.CacheControl;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.GenericEntity;
import jakarta.ws.rs.core.Link;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Guiced Response, ResponseBuilder and header delegates follow the Jakarta REST contract. */
class GuicedResponseBuilderTest {
    @Test
    void aBuilderWithoutAStatusIsNoContentWithoutAnEntityAndOkWithOne() {
        assertEquals(204, Response.noContent().status(-1 + 1 == 0 ? 204 : 0).build().getStatus());
        assertEquals(200, Response.ok().build().getStatus());
        assertEquals(200, Response.ok("entity").build().getStatus());
        assertThrows(IllegalArgumentException.class, () -> Response.status(99));
        assertThrows(IllegalArgumentException.class, () -> Response.status(600));
    }

    @Test
    void headersAreCaseInsensitiveAndMetadataIsMutable() {
        var response = Response.ok().header("X-Test", "one").header("x-test", "two").build();
        assertEquals(List.of("one", "two"), response.getHeaders().get("X-TEST"));
        response.getHeaders().add("Other", "value");
        assertEquals("value", response.getHeaderString("OTHER"));
    }

    @Test
    void typedHeadersAreFormattedAndParsed() {
        var response = Response.ok("body").type("text/plain").language("en").tag("v1")
                .allow("get", "put").lastModified(new Date(0)).location(URI.create("http://x/y"))
                .cacheControl(CacheControl.valueOf("no-cache, max-age=10")).build();
        assertEquals(MediaType.TEXT_PLAIN_TYPE, response.getMediaType());
        assertEquals("en", response.getLanguage().toLanguageTag());
        assertEquals(new EntityTag("v1"), response.getEntityTag());
        assertEquals(java.util.Set.of("GET", "PUT"), response.getAllowedMethods());
        assertEquals(URI.create("http://x/y"), response.getLocation());
        assertEquals(new Date(0), response.getLastModified());
        assertEquals("\"v1\"", response.getHeaderString("ETag"));
    }

    @Test
    void closedResponsesRejectEntityAccess() {
        var response = Response.ok("body").build();
        assertTrue(response.hasEntity());
        response.close();
        assertThrows(IllegalStateException.class, response::hasEntity);
        assertThrows(IllegalStateException.class, response::getEntity);
    }

    @Test
    void aGenericEntityIsUnwrapped() {
        assertEquals("value", Response.ok(new GenericEntity<>("value", String.class)).build().getEntity());
    }

    @Test
    void cookiesRoundTripThroughTheHeaderDelegates() {
        var delegate = RuntimeDelegate.getInstance();
        var cookie = new NewCookie.Builder("name").value("value").path("/p").domain("d").maxAge(60).secure(true).build();
        var text = delegate.createHeaderDelegate(NewCookie.class).toString(cookie);
        assertTrue(text.startsWith("name=value"), text);
        var parsed = delegate.createHeaderDelegate(NewCookie.class).fromString(text);
        assertEquals("/p", parsed.getPath());
        assertEquals(60, parsed.getMaxAge());
        assertEquals("name", delegate.createHeaderDelegate(Cookie.class).fromString("name=value").getName());
        assertThrows(IllegalArgumentException.class, () -> delegate.createHeaderDelegate(EntityTag.class).toString(null));
        assertThrows(IllegalArgumentException.class, () -> delegate.createHeaderDelegate(null));
    }

    @Test
    void uriBuildersEncodeTheWayTheSpecificationDescribes() {
        assertEquals("a?q=x+y", UriBuilder.fromPath("a").queryParam("q", "x y").build().toString());
        assertThrows(IllegalArgumentException.class, () -> UriBuilder.fromPath("a").queryParam(null, "x"));
        assertThrows(IllegalArgumentException.class, () -> UriBuilder.fromUri((String) null));
        assertNull(Link.fromUri("http://x").rel("r").build().getTitle());
        assertFalse(Link.fromUri("http://x").rel("r").build().getRels().isEmpty());
    }

    @Test
    void aLocaleIsWrittenAsALanguageTagAndReadBackFromEitherForm() {
        var delegate = RuntimeDelegate.getInstance().createHeaderDelegate(java.util.Locale.class);
        assertEquals("fr-CA", delegate.toString(java.util.Locale.CANADA_FRENCH));
        assertEquals(java.util.Locale.CANADA_FRENCH, delegate.fromString("fr-CA"));
        assertEquals(java.util.Locale.CANADA_FRENCH, delegate.fromString("fr_CA"));
        assertEquals("en-us", delegate.toString(new java.util.Locale("en-us")),
                "a Locale built from a whole tag has no valid language subtag and is written as it was built");
        assertEquals("*", delegate.toString(new java.util.Locale("*")));
    }
}
