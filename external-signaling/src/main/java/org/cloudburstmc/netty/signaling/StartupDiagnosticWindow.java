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

import java.util.concurrent.TimeUnit;

/**
 * One startup per registration generation and listener incarnation. All times are monotonic.
 * The client's control executor owns this state, including while admission is temporarily disabled.
 */
final class StartupDiagnosticWindow {
    private enum Feedback {
        UNSCHEDULED,
        SCHEDULED,
        ATTEMPTED
    }

    private final long generation;
    private final String incarnation;
    private long deadlineNanos;
    private Feedback feedback = Feedback.UNSCHEDULED;
    private long feedbackAtNanos;

    private StartupDiagnosticWindow(long generation, String incarnation, long deadlineNanos) {
        this.generation = generation;
        this.incarnation = incarnation;
        this.deadlineNanos = deadlineNanos;
    }

    static StartupDiagnosticWindow open(
            StartupDiagnosticWindow previous, long generation, String incarnation, long sentNanos, long leaseMillis) {
        long deadline = sentNanos + TimeUnit.MILLISECONDS.toNanos(leaseMillis);
        if (previous == null || previous.generation != generation || !previous.incarnation.equals(incarnation)) {
            return new StartupDiagnosticWindow(generation, incarnation, deadline);
        }
        previous.limitTo(deadline);
        return previous;
    }

    long deadlineNanos() {
        return deadlineNanos;
    }

    void limitTo(long deadline) {
        if (deadline - deadlineNanos < 0) {
            deadlineNanos = deadline;
        }
        if (feedback == Feedback.SCHEDULED && feedbackAtNanos - deadlineNanos >= 0) {
            cancelFeedback();
        }
    }

    void scheduleFeedback(long sentNanos, long afterMillis) {
        long hinted = sentNanos + TimeUnit.MILLISECONDS.toNanos(afterMillis);
        if (feedback == Feedback.ATTEMPTED || hinted - deadlineNanos >= 0) {
            return;
        }
        if (feedback == Feedback.UNSCHEDULED || hinted - feedbackAtNanos < 0) {
            feedbackAtNanos = hinted;
            feedback = Feedback.SCHEDULED;
        }
    }

    void cancelFeedback() {
        if (feedback == Feedback.SCHEDULED) {
            feedback = Feedback.UNSCHEDULED;
        }
    }

    boolean feedbackDue(long now) {
        return feedback == Feedback.SCHEDULED && now - feedbackAtNanos >= 0 && now - deadlineNanos < 0;
    }

    void markFeedbackAttempted() {
        feedback = Feedback.ATTEMPTED;
    }
}
