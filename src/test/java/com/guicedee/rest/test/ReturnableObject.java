// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

public class ReturnableObject {
    private String name;

    public ReturnableObject() {}

    public String getName() {
        return name;
    }

    public ReturnableObject setName(String name) {
        this.name = name;
        return this;
    }
}
