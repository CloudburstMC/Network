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

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.OptionalLong;

/** An omitted window preserves legacy renewal. Invalid metadata closes admission for this reply. */
sealed interface StartupDiagnosticReply {
    long MAX_LEASE_MILLIS = 300_000;

    enum Status implements StartupDiagnosticReply {
        LEGACY,
        CLOSED
    }

    record Open(long leaseMillis, OptionalLong feedbackAfterMillis) implements StartupDiagnosticReply {}

    /** The extension envelope has already passed ProtocolExtensions.validate. */
    static StartupDiagnosticReply parse(JsonObject response, long candidateRevision) {
        JsonObject extensions = response.getAsJsonObject("extensions");
        if (extensions == null) {
            return Status.LEGACY;
        }
        JsonObject extension = extensions.getAsJsonObject(ProviderClient.CONNECTIVITY_EXTENSION);
        if (extension == null || extension.get("version").getAsInt() != 1) {
            return Status.LEGACY;
        }
        JsonObject data = extension.getAsJsonObject("data");
        if (!data.has("startupDiagnostics")) {
            return Status.LEGACY;
        }
        if (!data.get("startupDiagnostics").isJsonObject()) {
            return Status.CLOSED;
        }

        JsonObject window = data.getAsJsonObject("startupDiagnostics");
        OptionalLong revision = integer(data, "candidateRevision");
        OptionalLong lease = integer(window, "leaseMillis");
        if (revision.isEmpty() || revision.getAsLong() != candidateRevision || lease.isEmpty()) {
            return Status.CLOSED;
        }
        long duration = lease.getAsLong();
        if (duration <= 0 || duration > MAX_LEASE_MILLIS) {
            return Status.CLOSED;
        }
        OptionalLong hint = integer(window, "feedbackAfterMillis");
        if (hint.isPresent() && (hint.getAsLong() <= 0 || hint.getAsLong() >= duration)) {
            hint = OptionalLong.empty();
        }
        return new Open(duration, hint);
    }

    private static OptionalLong integer(JsonObject data, String name) {
        if (!(data.get(name) instanceof JsonPrimitive value) || !value.isNumber()) {
            return OptionalLong.empty();
        }
        try {
            return OptionalLong.of(value.getAsBigDecimal().longValueExact());
        } catch (NumberFormatException | ArithmeticException invalid) {
            return OptionalLong.empty();
        }
    }
}
