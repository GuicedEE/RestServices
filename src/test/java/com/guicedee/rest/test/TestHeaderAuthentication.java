// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.guicedee.vertx.web.spi.VertxRouterConfigurator;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.User;
import io.vertx.ext.auth.authorization.RoleBasedAuthorization;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.handler.SimpleAuthenticationHandler;

/**
 * Authenticates a request that carries an {@code X-Test-User} header, and gives that user the roles listed in
 * {@code X-Test-Roles}. Requests without the header are untouched, so other tests are not affected.
 */
public class TestHeaderAuthentication implements VertxRouterConfigurator<TestHeaderAuthentication> {
    @Override
    public Router builder(Router router) {
        var authentication = SimpleAuthenticationHandler.create().authenticate(context -> {
            var roles = new JsonArray();
            var header = context.request().getHeader("X-Test-Roles");
            if (header != null && !header.isBlank()) for (String role : header.split(",")) roles.add(role.strip());
            var user = User.create(new JsonObject().put("sub", context.request().getHeader("X-Test-User"))
                    .put("groups", roles));
            roles.forEach(role -> user.authorizations().put("test", RoleBasedAuthorization.create(String.valueOf(role))));
            return Future.succeededFuture(user);
        });
        router.route().order(-100).handler(context -> {
            if (context.request().getHeader("X-Test-User") == null) context.next();
            else authentication.handle(context);
        });
        return router;
    }

    @Override
    public Integer sortOrder() {
        return 40;
    }
}
