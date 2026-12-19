// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.google.inject.AbstractModule;
import com.guicedee.client.services.lifecycle.IGuiceModule;

public class RestTestBinding extends AbstractModule implements IGuiceModule<RestTestBinding> {

    @Override
    protected void configure() {
        bind(Greeter.class).to(DefaultGreeter.class);
    }
}
