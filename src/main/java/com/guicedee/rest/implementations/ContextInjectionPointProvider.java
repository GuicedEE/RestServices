// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.implementations;

import com.google.inject.gee.InjectionPointProvider;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.SecurityContext;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Field;

/**
 * Makes a {@code @Context SecurityContext} field an injection point, so that beans the injector creates (for example
 * request scoped CDI beans behind a client proxy) receive it without an {@code @Inject}. The injected value answers
 * for whichever REST request is running when it is used.
 */
public class ContextInjectionPointProvider implements InjectionPointProvider {
    @Override
    public Class<? extends Annotation> injectionPoint(AnnotatedElement member) {
        return member instanceof Field field && field.getType() == SecurityContext.class ? Context.class : null;
    }
}
