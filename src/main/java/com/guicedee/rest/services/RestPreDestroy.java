// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.services;

import com.guicedee.client.services.lifecycle.IGuicePreDestroy;
import com.guicedee.rest.pathing.EventLoopHandler;
import com.guicedee.rest.pathing.ExceptionStatusMapper;
import com.guicedee.rest.pathing.SecurityHandler;

/**
 * Clears the static state the REST module keeps outside the injector (default authentication, worker
 * executors, registered exception statuses) so a restarted context starts from its own configuration.
 */
public class RestPreDestroy implements IGuicePreDestroy<RestPreDestroy> {
    @Override
    public void onDestroy() {
        SecurityHandler.reset();
        EventLoopHandler.reset();
        ExceptionStatusMapper.reset();
    }

    @Override
    public Integer sortOrder() {
        return Integer.MIN_VALUE + 900;
    }
}
