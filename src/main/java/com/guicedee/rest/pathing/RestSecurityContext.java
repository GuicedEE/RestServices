// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import io.vertx.ext.auth.User;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.SecurityContext;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Supplies the {@link SecurityContext} of the REST invocation currently running on this thread, both as a
 * {@code @Context SecurityContext} resource method parameter and as a {@code @Context SecurityContext} resource field.
 * <p>
 * The principal is the {@link Principal} an authentication route stored on the routing context under the key
 * {@code java.security.Principal}, which is how a MicroProfile JWT filter publishes its {@code JsonWebToken}. When none
 * was stored, the principal is derived from the authenticated Vert.x user. Roles are verified against the user's
 * authorizations and role claims, the same way the {@code RolesAllowed} checks do.
 */
public final class RestSecurityContext {
    /** Routing context key an authentication route stores the request principal under. */
    static final String PRINCIPAL_KEY = Principal.class.getName();

    private static final SecurityContext PROXY = (SecurityContext) Proxy.newProxyInstance(
            SecurityContext.class.getClassLoader(), new Class<?>[]{SecurityContext.class},
            (proxy, method, arguments) -> {
                if (method.getDeclaringClass() == Object.class) {
                    return switch (method.getName()) {
                        case "equals" -> proxy == arguments[0];
                        case "hashCode" -> System.identityHashCode(proxy);
                        default -> "Current REST request SecurityContext";
                    };
                }
                var context = RestUriInfo.currentContext();
                if (context == null) {
                    throw new IllegalStateException("No active REST request for @Context SecurityContext");
                }
                try {
                    return method.invoke(forRequest(context), arguments);
                } catch (InvocationTargetException failure) {
                    throw failure.getCause();
                }
            });

    private static final ClassValue<List<Field>> FIELDS = new ClassValue<>() {
        @Override
        protected List<Field> computeValue(Class<?> type) {
            var fields = new ArrayList<Field>();
            for (Class<?> owner = type; owner != null; owner = owner.getSuperclass()) {
                for (var field : owner.getDeclaredFields()) {
                    int modifiers = field.getModifiers();
                    if (field.getType() != SecurityContext.class || !field.isAnnotationPresent(Context.class)
                            || Modifier.isStatic(modifiers) || Modifier.isFinal(modifiers)) continue;
                    if (!field.trySetAccessible()) {
                        throw new IllegalStateException("Open " + owner.getPackageName()
                                + " to com.guicedee.rest to inject @Context SecurityContext into " + field);
                    }
                    fields.add(field);
                }
            }
            return List.copyOf(fields);
        }
    };

    private RestSecurityContext() {}

    /** The {@link SecurityContext} that answers for whichever REST request is running on the calling thread. */
    public static SecurityContext proxy() {
        return PROXY;
    }

    static void inject(Object instance) throws IllegalAccessException {
        if (instance == null) return;
        var fields = FIELDS.get(instance.getClass());
        if (fields.isEmpty()) return;
        synchronized (instance) {
            for (var field : fields) {
                if (field.get(instance) != PROXY) field.set(instance, PROXY);
            }
        }
    }

    static SecurityContext forRequest(RoutingContext context) {
        var replaced = ResponseFilterRequest.replacedSecurity(context);
        return replaced != null ? replaced : new RequestSecurity(context);
    }

    private record RequestSecurity(RoutingContext context) implements SecurityContext {
        @Override
        public Principal getUserPrincipal() {
            if (context.get(PRINCIPAL_KEY) instanceof Principal principal) return principal;
            User user = context.user();
            if (user == null || user.principal() == null) return null;
            String name = user.principal().getString("sub", user.principal().getString("username"));
            return name == null ? null : () -> name;
        }

        @Override
        public boolean isUserInRole(String role) {
            return role != null && SecurityHandler.hasAnyRole(context.user(), Set.of(role));
        }

        @Override
        public boolean isSecure() {
            return context.request().isSSL();
        }

        @Override
        public String getAuthenticationScheme() {
            return context.get(PRINCIPAL_KEY) != null ? "MP-JWT" : null;
        }
    }
}
