// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import com.guicedee.client.Environment;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.MatrixParam;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.Suspended;
import jakarta.ws.rs.core.Context;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps the raw body of a {@code multipart/form-data} request for the resource methods that read it as their entity.
 *
 * <p>The body handler of the web server parses multipart requests into form attributes and uploads and keeps no
 * body, which leaves an entity parameter, such as a {@code String} or an {@code InputStream}, empty. For a request
 * that selects such a method, the body handler is run ahead of this registration on a request that presents an
 * opaque content type, so that it buffers the body untouched, and the content type is put back before the resource
 * is routed. Methods that declare form parameters keep the parsed form.</p>
 *
 * <p>Such a body is held in memory, where the parsed uploads of the web server go to disk, so these requests are
 * read by a body handler of their own that is limited to {@value #LIMIT_DEFAULT} bytes unless the
 * {@value #LIMIT_PROPERTY} property (or environment variable) names another limit. A larger body is refused with
 * {@code 413}. The web server's own handler then finds the body already read and leaves it alone.</p>
 */
final class MultipartEntity {
    private static final String ORIGINAL = MultipartEntity.class.getName() + ".contentType";
    private static final String MASKED = MultipartEntity.class.getName() + ".masked";
    private static final String MULTIPART = "multipart/form-data";
    /** The largest multipart body, in bytes, held in memory for a method that takes the entity. */
    static final String LIMIT_PROPERTY = "guicedee.rest.multipart.entity.limit";
    static final long LIMIT_DEFAULT = 10L * 1024 * 1024;
    private static final Map<Method, Boolean> READS_ENTITY = new ConcurrentHashMap<>();

    private MultipartEntity() {}

    /** Shields multipart bodies from the body handler, ahead of every route registered so far. */
    static void install(Router router, RouteMatcher matcher) {
        var body = BodyHandler.create(false).setBodyLimit(limit());
        router.route().order(-1).consumes(MULTIPART).handler(context -> mask(context, matcher, body));
    }

    static long limit() {
        var configured = Environment.getSystemPropertyOrEnvironment(LIMIT_PROPERTY, String.valueOf(LIMIT_DEFAULT));
        try {
            long limit = Long.parseLong(configured.trim());
            if (limit > 0) return limit;
        } catch (NumberFormatException ignored) {
            // fall through to the default
        }
        return LIMIT_DEFAULT;
    }

    /** Puts back the content type that was hidden from the body handler. */
    static void restore(RoutingContext context) {
        if (context.get(MASKED) == null) return;
        context.remove(MASKED);
        context.request().headers().set(HttpHeaders.CONTENT_TYPE, (String) context.get(ORIGINAL));
    }

    private static void mask(RoutingContext context, RouteMatcher matcher, BodyHandler body) {
        var request = context.request();
        String contentType = request.getHeader(HttpHeaders.CONTENT_TYPE);
        if (contentType == null || context.get(ORIGINAL) != null || !hasBody(request)
                || !contentType.regionMatches(true, 0, MULTIPART, 0, MULTIPART.length())) {
            context.next();
            return;
        }
        RouteMatcher.Decision decision;
        try {
            decision = matcher.select(context, RouteMatcher.requestPath(context));
        } catch (IllegalArgumentException malformed) {
            context.next();
            return;
        }
        if (decision != null && decision.selection() != null && !decision.selection().match().route().locator()
                && readsEntity(decision.selection().match().route().method())) {
            context.put(ORIGINAL, contentType);
            context.put(MASKED, Boolean.TRUE);
            request.headers().set(HttpHeaders.CONTENT_TYPE, "application/octet-stream");
            body.handle(context); // reads the raw body within the limit, then continues the route chain
            return;
        }
        context.next();
    }

    private static boolean hasBody(HttpServerRequest request) {
        return request.headers().contains(HttpHeaders.TRANSFER_ENCODING)
                || request.headers().contains(HttpHeaders.CONTENT_LENGTH) && !"0".equals(request.getHeader(HttpHeaders.CONTENT_LENGTH));
    }

    /** True when the method takes the request entity and no form parameters. */
    static boolean readsEntity(Method method) {
        return method != null && READS_ENTITY.computeIfAbsent(method, MultipartEntity::scan);
    }

    private static boolean scan(Method method) {
        boolean entity = false;
        for (Parameter parameter : method.getParameters()) {
            if (parameter.isAnnotationPresent(FormParam.class) || parameter.isAnnotationPresent(BeanParam.class)) return false;
            if (parameter.getType() == RoutingContext.class) continue;
            if (!(parameter.isAnnotationPresent(PathParam.class) || parameter.isAnnotationPresent(QueryParam.class)
                    || parameter.isAnnotationPresent(HeaderParam.class) || parameter.isAnnotationPresent(CookieParam.class)
                    || parameter.isAnnotationPresent(MatrixParam.class) || parameter.isAnnotationPresent(Context.class)
                    || parameter.isAnnotationPresent(Suspended.class))) {
                entity = true;
            }
        }
        return entity;
    }
}
