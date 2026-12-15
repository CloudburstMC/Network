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

package org.cloudburstmc.netty.channel.nethernet.signaling;

/**
 * Handles requests under a path on the signaling server. See
 * {@link NetherNetHTTPServerSignaling.Builder#addRoute}.
 */
@FunctionalInterface
public interface HttpRoute {
    /**
     * Handles one request on the event loop, so must not block. Answer exactly once, from any thread.
     * The body is only readable until this returns, and throwing before answering sends a 500.
     *
     * @param exchange The request, and the way to answer it
     * @throws Exception If the request could not be handled
     */
    void handle(HttpExchange exchange) throws Exception;
}
