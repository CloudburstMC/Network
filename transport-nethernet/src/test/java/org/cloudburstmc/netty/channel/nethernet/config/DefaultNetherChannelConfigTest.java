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

package org.cloudburstmc.netty.channel.nethernet.config;

import io.netty.channel.embedded.EmbeddedChannel;
import org.cloudburstmc.netty.channel.nethernet.NetherNetConstants;
import org.junit.jupiter.api.Test;
import tel.schich.libdatachannel.PeerConnectionConfiguration;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DefaultNetherChannelConfigTest {

    private static PeerConnectionConfiguration configured(PeerConnectionConfiguration value) {
        var config = new DefaultNetherChannelConfig(new EmbeddedChannel());
        if (value != null) {
            config.setOption(NetherChannelOption.NETHER_PEER_CONNECTION_CONFIG, value);
        }
        return config.getOption(NetherChannelOption.NETHER_PEER_CONNECTION_CONFIG);
    }

    @Test
    void sendsBestEffortByDefault() {
        assertEquals(NetherNetConstants.DATA_CHANNEL_DSCP, configured(null).dataChannelDscp());
        assertEquals(NetherNetConstants.DATA_CHANNEL_DSCP,
                configured(PeerConnectionConfiguration.DEFAULT.withMtu(1200)).dataChannelDscp());
    }

    @Test
    void keepsADscpTheConfigurationNames() {
        assertEquals(10, configured(PeerConnectionConfiguration.DEFAULT.withDataChannelDscp(10)).dataChannelDscp());
    }
}
