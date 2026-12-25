// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Counters for the work the request path caches. Each counter grows when a cache entry or plan is built, never when
 * one is reused, so a value that stays flat while requests are served shows the work is not repeated per request.
 */
public final class RestDiagnostics {
    static final AtomicLong CANDIDATE_LISTS = new AtomicLong();
    static final AtomicLong CONVERSION_PLANS = new AtomicLong();
    static final AtomicLong BEAN_PLANS = new AtomicLong();
    static final AtomicLong LOCATED_MATCHERS = new AtomicLong();

    private RestDiagnostics() {}

    /** Entity reader and writer candidate lists built. */
    public static long candidateLists() {
        return CANDIDATE_LISTS.get();
    }

    /** String conversion plans built, one per target type. */
    public static long conversionPlans() {
        return CONVERSION_PLANS.get();
    }

    /** Bean parameter plans built, one per bean class. */
    public static long beanPlans() {
        return BEAN_PLANS.get();
    }

    /** Sub-resource matchers built, one per returned class. */
    public static long locatedMatchers() {
        return LOCATED_MATCHERS.get();
    }

    /** Resource class scans performed. */
    public static long resourceScans() {
        return JakartaWsScanner.scansPerformed();
    }
}
