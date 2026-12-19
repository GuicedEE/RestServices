// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import io.vertx.core.http.HttpMethod;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;

/**
 * Maps Jakarta REST HTTP method annotations to Vert.x {@link HttpMethod} values.
 *
 * <p>Used by the router registration to determine the appropriate Vert.x route
 * based on method annotations like {@link jakarta.ws.rs.GET} and {@link jakarta.ws.rs.POST}.</p>
 */
public class HttpMethodHandler {
    /**
     * Resolves a Vert.x HTTP method for the given Java method.
     *
     * @param method The method to inspect
     * @return The corresponding Vert.x HTTP method, or {@code null} if none found
     */
    public static HttpMethod getHttpMethod(Method method) {
        for (Annotation annotation : method.getAnnotations()) {
            var verb = annotation.annotationType().getAnnotation(jakarta.ws.rs.HttpMethod.class);
            if (verb != null) return HttpMethod.valueOf(verb.value());
        }
        return null;
    }

    /**
     * Checks whether a method declares a supported HTTP method annotation.
     *
     * @param method The method to inspect
     * @return {@code true} if a supported HTTP annotation is present
     */
    public static boolean hasHttpMethodAnnotation(Method method) {
        return getHttpMethod(method) != null;
    }
}
