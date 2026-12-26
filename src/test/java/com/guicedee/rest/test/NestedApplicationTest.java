// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.guicedee.rest.pathing.JakartaWsScanner;
import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Application;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Only top-level classes are discovered as resources, but a public static member class that is an annotated
 * Application is a deployable application too. The positive case is covered by the Jakarta REST TCK deployments
 * that declare their application next to the test; it cannot be annotated here without every other test in this
 * module discovering it.
 */
public class NestedApplicationTest {
    @Test
    void aTopLevelClassIsAlwaysDiscoverable() {
        assertTrue(JakartaWsScanner.isDiscoverable(NestedApplicationTest.class));
    }

    @Test
    void aNestedResourceOrAnUnannotatedNestedApplicationIsNotDiscovered() {
        assertFalse(JakartaWsScanner.isDiscoverable(NestedResource.class));
        assertFalse(JakartaWsScanner.isDiscoverable(PlainApplication.class));
        assertFalse(JakartaWsScanner.isDiscoverable(InnerApplication.class));
        assertFalse(JakartaWsScanner.isDiscoverable(HiddenApplication.class));
    }

    @Path("nested")
    public static class NestedResource {
        @GET
        public String get() {
            return "";
        }
    }

    public static class PlainApplication extends Application {}

    @ApplicationPath("/inner")
    public class InnerApplication extends Application {}

    @ApplicationPath("/hidden")
    static class HiddenApplication extends Application {}
}
