// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

public class DefaultGreeter implements Greeter {
    public String greet(final String name) {
        return "Hello " + name;
    }
}
