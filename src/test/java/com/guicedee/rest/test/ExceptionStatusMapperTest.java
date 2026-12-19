// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.guicedee.rest.pathing.ExceptionStatusMapper;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ExceptionStatusMapperTest {
    @Test
    void preservesHttpStatusThroughInvocationAndProviderWrappers() {
        assertEquals(405, ExceptionStatusMapper.getStatusCode(
                new InvocationTargetException(new WebApplicationException(405))));
        assertEquals(400, ExceptionStatusMapper.getStatusCode(new RuntimeException(new BadRequestException())));
        assertEquals(500, ExceptionStatusMapper.getStatusCode(new WebApplicationException(new BadRequestException(), 500)));
        assertEquals(500, ExceptionStatusMapper.getStatusCode(new RuntimeException("Unmapped")));
    }
}
