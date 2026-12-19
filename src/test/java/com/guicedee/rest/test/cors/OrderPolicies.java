// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test.cors;

import com.guicedee.rest.services.Cors;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;

public class OrderPolicies {
    @GET
    @Path("summary")
    @Cors(allowedOrigins = "https://reports.example", allowedMethods = "GET")
    public String summary() {
        return "12 orders";
    }

    @GET
    @Path("internal")
    @Cors(enabled = false)
    public String internal() {
        return "internal";
    }

    @Cors(allowedOrigins = "https://class.example")
    public static class Custom extends OrderPolicies {}
}
