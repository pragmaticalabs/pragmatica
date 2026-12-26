/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
package org.pragmatica.net.smtp;

import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #4645: closing an SMTP client ends the event loop it owns without a quiet period.
@Timeout(60)
class SmtpClientQuietCloseTest {
    /// Below the 2 s quiet period Netty applies when none is given.
    private static final TimeSpan CLOSE_BOUND = TimeSpan.timeSpan(1500).millis();

    @Test
    void close_ofAClientOwningItsEventLoop_doesNotWaitForAQuietLoop() {
        var client = SmtpClient.smtpClient(SmtpConfig.smtpConfig("127.0.0.1",
                                                                 25,
                                                                 SmtpTlsMode.NONE,
                                                                 SmtpAuth.smtpAuth("u", "p")));
        var began = System.nanoTime();

        client.close()
              .await(TimeSpan.timeSpan(10).seconds())
              .onFailure(cause -> fail("close failed: " + cause.message()));
        assertThat(System.nanoTime() - began).as("close took under 1.5 s").isLessThan(CLOSE_BOUND.nanos());
    }
}
