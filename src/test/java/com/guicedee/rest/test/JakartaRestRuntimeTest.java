// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.guicedee.rest.implementations.GuicedRuntimeDelegate;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.Link;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JakartaRestRuntimeTest {
    @Test
    void buildsUrisAndLinksInTheGuicedRuntime() {
        assertInstanceOf(GuicedRuntimeDelegate.class, RuntimeDelegate.getInstance());
        var layer = GuicedRuntimeDelegate.class.getModule().getLayer();
        assertTrue(layer.modules().stream().noneMatch(module -> {
            String name = module.getName();
            return name.startsWith("org.jboss.resteasy") || name.equals("jakarta.cdi")
                    || name.equals("com.guicedee.cdi");
        }));

        for (String module : new String[]{"jakarta.json.bind", "jakarta.json"}) {
            assertTrue(layer.findModule(module).isEmpty(), module);
        }
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("jakarta.json.bind.Jsonb", false, GuicedRuntimeDelegate.class.getClassLoader()));

        URI uri = UriBuilder.fromUri("http://127.0.0.1")
                .port(8080)
                .path("items/{id}")
                .queryParam("sort", "first result")
                .build("a/b");
        assertEquals(URI.create("http://127.0.0.1:8080/items/a%2Fb?sort=first%20result"), uri);
        assertEquals(URI.create("https://localhost/items/42;x=a%2Fb?p=one%2Btwo#fragment"),
                UriBuilder.fromUri("https://localhost/items/{id: [0-9]{2}}")
                        .matrixParam("x", "a/b").queryParam("p", "one+two").fragment("fragment").build(42));
        var link = Link.fromUri(uri).rel("item").title("a \"quoted\" title").build();
        var parsed = Link.valueOf(link.toString());
        assertEquals(uri, parsed.getUri());
        assertEquals("item", parsed.getRel());
        assertEquals(link.getTitle(), parsed.getTitle());
        assertEquals("W/\"abc\"", EntityTag.valueOf("W/\"abc\"").toString());
        var cookie = new NewCookie.Builder("session").value("abc").path("/").secure(true)
                .httpOnly(true).sameSite(NewCookie.SameSite.LAX).build();
        assertEquals(cookie, NewCookie.valueOf(cookie.toString()));
    }
}
