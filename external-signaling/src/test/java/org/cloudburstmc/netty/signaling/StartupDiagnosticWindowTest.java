/*
 * Copyright 2026 CloudburstMC
 *
 * CloudburstMC licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */

package org.cloudburstmc.netty.signaling;

import org.junit.jupiter.api.Test;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.jupiter.api.Assertions.*;

class StartupDiagnosticWindowTest {
    @Test
    void registrationRecoveryAndListenerReplacementEachStartFresh() {
        var first = StartupDiagnosticWindow.open(null, 1, "a", 0, 1000);
        first.markFeedbackAttempted();
        long later = MILLISECONDS.toNanos(2000);
        var recovered = StartupDiagnosticWindow.open(first, 2, "a", later, 5000);
        assertEquals(MILLISECONDS.toNanos(7000), recovered.deadlineNanos());
        recovered.scheduleFeedback(later, 1000);
        assertTrue(recovered.feedbackDue(MILLISECONDS.toNanos(3000)));

        var replacement = StartupDiagnosticWindow.open(recovered, 2, "b", later, 10000);
        assertEquals(MILLISECONDS.toNanos(12000), replacement.deadlineNanos());
        assertFalse(replacement.feedbackDue(MILLISECONDS.toNanos(3000)));
    }

    @Test
    void cancellationCannotRearmAttemptedFeedbackOrMoveTheDeadline() {
        var window = StartupDiagnosticWindow.open(null, 1, "a", 0, 30000);
        window.scheduleFeedback(0, 2000);
        long now = MILLISECONDS.toNanos(2000);
        assertTrue(window.feedbackDue(now));
        window.markFeedbackAttempted();
        window.cancelFeedback();
        var resumed = StartupDiagnosticWindow.open(window, 1, "a", now, 60000);
        resumed.scheduleFeedback(now, 1000);
        assertFalse(resumed.feedbackDue(MILLISECONDS.toNanos(4000)));
        assertEquals(MILLISECONDS.toNanos(30000), resumed.deadlineNanos());
    }

    @Test
    void earliestHintWinsAndACloserLeaseCancelsItAtExpiry() {
        var window = StartupDiagnosticWindow.open(null, 1, "a", 0, 10000);
        window.scheduleFeedback(0, 4000);
        window.scheduleFeedback(0, 3000);
        window.scheduleFeedback(0, 5000);
        assertFalse(window.feedbackDue(MILLISECONDS.toNanos(2999)));
        assertTrue(window.feedbackDue(MILLISECONDS.toNanos(3000)));
        window.limitTo(MILLISECONDS.toNanos(3000));
        assertFalse(window.feedbackDue(MILLISECONDS.toNanos(3000)));
    }
}
