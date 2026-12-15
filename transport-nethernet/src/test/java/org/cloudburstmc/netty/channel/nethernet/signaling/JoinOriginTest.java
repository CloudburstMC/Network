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

import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpHeaders;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Where a joining player reached signaling.
 */
class JoinOriginTest {
    private static HttpHeaders headers(String... pairs) {
        HttpHeaders headers = new DefaultHttpHeaders();
        for (int i = 0; i < pairs.length; i += 2) {
            headers.add(pairs[i], pairs[i + 1]);
        }
        return headers;
    }

    @Test
    void readsTheConnectionAndHost() {
        assertEquals("http://example.test:19132", NetherNetHTTPServerSignaling.origin(false, false, headers("Host", "example.test:19132")));
        assertEquals("https://example.test", NetherNetHTTPServerSignaling.origin(true, false, headers("Host", "example.test")));
        assertNull(NetherNetHTTPServerSignaling.origin(false, false, headers()));
    }

    @Test
    void takesATrustedProxysWord() {
        HttpHeaders proxied = headers("Host", "backend:8080", "X-Forwarded-Proto", "HTTPS, http",
                "X-Forwarded-Host", "play.example.test");
        assertEquals("https://play.example.test", NetherNetHTTPServerSignaling.origin(false, true, proxied));
        assertEquals("http://backend:8080", NetherNetHTTPServerSignaling.origin(false, false, proxied));
        assertEquals("http://backend:8080", NetherNetHTTPServerSignaling.origin(false, true,
                headers("Host", "backend:8080", "X-Forwarded-Proto", "gopher")));
    }
}
