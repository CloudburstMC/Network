package org.cloudburstmc.netty.signaling;

import com.google.gson.*;
import io.netty.handler.ssl.util.SelfSignedCertificate;
import org.cloudburstmc.netty.signaling.admission.AdmissionKey;
import org.cloudburstmc.netty.signaling.diagnostic.DiagnosticHostPolicy;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.*;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyStore;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;
import static org.junit.jupiter.api.Assertions.*;

/** Real ordinary HTTPS heartbeat; the transport seam only observes local policy application. */
class ProviderDiagnosticsTest {
    @TempDir Path directory;
    static final String NAMESPACE = "dev.opencollab.nxs.connectivity";

    static final class Transport extends ProviderClientTest.FakeTransport {
        final List<DiagnosticHostPolicy> policies = new CopyOnWriteArrayList<>();
        volatile long revision = 1, publicationVersion = 1, deadline, expiry;
        volatile int port = 19133;
        volatile boolean empty;
        volatile boolean withdrawn;
        Set<Integer> assistedFamilies = Set.of();
        volatile List<ProviderTransport.StunServer> stunServers = List.of();

        public CompletionStage<Void> configureStunServers(
                List<ProviderTransport.StunServer> servers) {
            stunServers = List.copyOf(servers);
            return CompletableFuture.completedFuture(null);
        }

        final List<List<ProviderTransport.ConnectivityCheck>> feedback =
                new CopyOnWriteArrayList<>();
        volatile int disabled;
        volatile boolean srflx;
        volatile boolean refuseDiagnostics;
        List<AdmissionKey> keys;

        public boolean supportsDiagnosticAdmission() {
            return true;
        }

        @Override
        public CompletionStage<JsonObject> hostProfile() {
            return super.hostProfile()
                    .thenApply(
                            profile -> {
                                var candidate =
                                        profile.getAsJsonArray("candidates")
                                                .get(0)
                                                .getAsJsonObject();
                                candidate.addProperty("port", port);
                                if (srflx) {
                                    candidate.addProperty("type", "srflx");
                                    if (expiry > 0) {
                                        candidate.addProperty("expiresAt", expiry);
                                    }
                                }
                                if (empty) {
                                    profile.add("candidates", new JsonArray());
                                }
                                return profile;
                            });
        }

        @Override
        public CompletionStage<HostProfileSnapshot> captureHostProfile() {
            long captured = revision, originalExpiry = expiry, version = publicationVersion;
            return hostProfile()
                    .thenApply(
                            profile -> {
                                var probes = profile.getAsJsonArray("candidates").deepCopy();
                                if (withdrawn) {
                                    profile.add("candidates", new JsonArray());
                                }
                                return new HostProfileSnapshot(
                                        profile,
                                        captured,
                                        version,
                                        probes,
                                        assistedFamilies,
                                        () -> {
                                            if (revision != captured
                                                    || closed.isDone()
                                                    || originalExpiry > 0
                                                            && System.currentTimeMillis()
                                                                    >= originalExpiry) {
                                                throw new IllegalStateException("stale snapshot");
                                            }
                                        });
                            });
        }

        public long candidatePublicationVersion() {
            return publicationVersion;
        }

        public CompletionStage<Void> reportConnectivityChecks(
                long revision, List<ConnectivityCheck> checks) {
            assertEquals(this.revision, revision);
            feedback.add(List.copyOf(checks));
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<Void> installAdmissionKeys(List<AdmissionKey> keys) {
            this.keys = List.copyOf(keys);
            return super.installAdmissionKeys(keys);
        }

        public CompletionStage<Void> configureDiagnostics(
                DiagnosticHostPolicy policy, long deadlineNanos) {
            if (refuseDiagnostics) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("fixture diagnostic installation unavailable"));
            }
            if (policy.endpoints().stream()
                    .anyMatch(endpoint -> endpoint.candidateRevision() != revision)) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("stale installation"));
            }
            assertTrue(deadlineNanos - System.nanoTime() > 0);
            assertTrue(deadlineNanos - System.nanoTime() <= TimeUnit.MINUTES.toNanos(5));
            deadline = deadlineNanos;
            policies.add(policy);
            return CompletableFuture.completedFuture(null);
        }

        public CompletionStage<Void> disableDiagnostics() {
            disabled++;
            return CompletableFuture.completedFuture(null);
        }
    }

    static final class Fixture implements AutoCloseable {
        final SelfSignedCertificate certificate = new SelfSignedCertificate("localhost");
        final SSLContext previous = SSLContext.getDefault();
        final IndependentProviderStub provider;

        Fixture() throws Exception {
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            store.setKeyEntry(
                    "server",
                    certificate.key(),
                    "test".toCharArray(),
                    new java.security.cert.Certificate[] {certificate.cert()});
            var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(store, "test".toCharArray());
            var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
            SSLContext.setDefault(tls);
            provider = new IndependentProviderStub(tls);
        }

        ProviderClient client(Path directory, Transport transport, boolean enabled, String method)
                throws Exception {
            return client(directory, transport, enabled, method, () -> 0);
        }

        ProviderClient client(Path directory, Transport transport, boolean enabled, String method,
                IntSupplier players) throws Exception {
            var config =
                    ProviderClient.Configuration.builder(URI.create(provider.origin))
                            .label("Diagnostics")
                            .authorizationToken("independent-provider-token")
                            .diagnosticAdmission(enabled)
                            .connectivityMethod(method)
                            .build();
            return new ProviderClient(
                    config,
                    new ProviderStateStore(directory),
                    transport,
                    () -> null,
                    () -> new ProviderClient.Health(true, 10, ProviderClientTest.SOFTWARE,
                            ProviderClientTest.connected(players.getAsInt())),
                    ignored -> {});
        }

        public void close() {
            provider.close();
            SSLContext.setDefault(previous);
            certificate.delete();
        }
    }

    @Test
    @Timeout(30)
    void successfulHeartbeatUsesExistingKeysAndProfileWithoutInstallationProtocol()
            throws Exception {
        try (var f = new Fixture()) {
            var transport = new Transport();
            var client = f.client(directory, transport, true, "defined");
            try {
                var observed = new CopyOnWriteArrayList<Boolean>();
                f.provider.heartbeatResponseHook =
                        () -> {
                            boolean advertised =
                                    f.provider.lastHeartbeat.has("extensions")
                                            && f.provider
                                                    .lastHeartbeat
                                                    .getAsJsonObject("extensions")
                                                    .getAsJsonObject(NAMESPACE)
                                                    .getAsJsonObject("data")
                                                    .get("diagnostics")
                                                    .getAsBoolean();
                            if (advertised) {
                                assertFalse(
                                        transport.policies.isEmpty(),
                                        "Opt-in preceded actual local installation");
                            }
                            observed.add(advertised);
                        };
                long before = System.currentTimeMillis();
                var registration = client.start().get(20, TimeUnit.SECONDS);
                assertFalse(observed.get(0));
                assertTrue(observed.contains(true));
                var policy = transport.policies.get(transport.policies.size() - 1);
                assertEquals(
                        registration.instanceId(), policy.context().hostId());
                assertEquals(
                        registration.leaseGeneration(),
                        policy.context().generation());
                assertEquals(f.provider.origin, policy.context().providerOrigin());
                assertTrue(
                        policy.expiresAt() >= before
                                && policy.expiresAt() <= System.currentTimeMillis() + 300000);
                assertEquals(transport.keys.get(0).secret(), policy.keys().get(0).secret());
                assertEquals(9007199254740991L, policy.keys().get(0).retireAfter());
                var extension =
                        f.provider
                                .lastHeartbeat
                                .getAsJsonObject("extensions")
                                .getAsJsonObject(NAMESPACE);
                assertEquals(Set.of("version", "critical", "data"), extension.keySet());
                var data = extension.getAsJsonObject("data");
                assertEquals(
                        Set.of("diagnostics", "candidateRevision", "method", "startupDiagnostics"),
                        data.keySet());
                assertTrue(data.get("startupDiagnostics").getAsBoolean());
                assertEquals("defined", data.get("method").getAsString());
                assertEquals(1, data.get("candidateRevision").getAsLong());
                int applications = transport.policies.size();
                client.readiness().get(10, TimeUnit.SECONDS);
                assertTrue(transport.policies.size() > applications);
                assertEquals(
                        policy.keys(),
                        transport.policies.get(transport.policies.size() - 1).keys());
                int disables = transport.disabled;
                client.drain().get(10, TimeUnit.SECONDS);
                assertTrue(transport.disabled > disables);
                assertFalse(f.provider.lastHeartbeat.has("extensions"));
                assertFalse(f.provider.lastHeartbeat.get("acceptingPlayers").getAsBoolean());
            } finally {
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @Timeout(30)
    void discoveryConfiguresStunAndPublishesTheMappingWithoutDuplicateProbeTargets()
            throws Exception {
        try (var f = new Fixture()) {
            f.provider.extensionMetadata =
                    JsonParser.parseString(
                                    "{\"dev.opencollab.nxs.connectivity\":{\"version\":1,\"critical\":false,\"data\":{\"stunServers\":[{\"host\":\"stun.example\",\"port\":3478}]}}}")
                            .getAsJsonObject();
            var transport = new Transport();
            transport.srflx = true;
            transport.expiry = System.currentTimeMillis() + 180000;
            var client = f.client(directory, transport, true, "discovered");
            try {
                client.start().get(20, TimeUnit.SECONDS);
                assertEquals(
                        List.of(new ProviderTransport.StunServer("stun.example", 3478)),
                        transport.stunServers);
                assertEquals(
                        1,
                        transport
                                .captureHostProfile()
                                .toCompletableFuture()
                                .get()
                                .profile()
                                .getAsJsonArray("candidates")
                                .size());
                var data =
                        f.provider
                                .lastHeartbeat
                                .getAsJsonObject("extensions")
                                .getAsJsonObject(NAMESPACE)
                                .getAsJsonObject("data");
                assertTrue(data.get("diagnostics").getAsBoolean());
                assertFalse(data.has("probeCandidates"));
                assertFalse(data.has("assistedFamilies"));
                assertEquals(
                        Set.of(transport.expiry),
                        new HashSet<>(
                                transport
                                        .policies
                                        .get(transport.policies.size() - 1)
                                        .endpointExpiries()
                                        .values()));
            } finally {
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @Timeout(30)
    void withdrawnCandidatesRemainPublishedForRecoveryAndDisappearAfterRestoration()
            throws Exception {
        try (var f = new Fixture()) {
            var transport = new Transport();
            var client = f.client(directory, transport, true, "discovered");
            try {
                client.start().get(20, TimeUnit.SECONDS);
                transport.withdrawn = true;
                transport.publicationVersion++;
                client.readiness().get(10, TimeUnit.SECONDS);
                var data =
                        f.provider
                                .lastHeartbeat
                                .getAsJsonObject("extensions")
                                .getAsJsonObject(NAMESPACE)
                                .getAsJsonObject("data");
                assertEquals(1, data.getAsJsonArray("probeCandidates").size());
                assertEquals(
                        1,
                        transport.policies.get(transport.policies.size() - 1).endpoints().size());
                transport.withdrawn = false;
                transport.publicationVersion++;
                client.readiness().get(10, TimeUnit.SECONDS);
                data =
                        f.provider
                                .lastHeartbeat
                                .getAsJsonObject("extensions")
                                .getAsJsonObject(NAMESPACE)
                                .getAsJsonObject("data");
                assertFalse(
                        data.has("probeCandidates"),
                        "Matching lists need no duplicate publication");
            } finally {
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @Timeout(30)
    void failedHeartbeatDoesNotRenewPolicyAndNamespaceCannotBeForged() throws Exception {
        try (var f = new Fixture()) {
            var transport = new Transport();
            var client = f.client(directory, transport, true, "discovered");
            try {
                client.start().get(20, TimeUnit.SECONDS);
                int installed = transport.policies.size();
                long deadline = transport.deadline;
                f.provider.failHeartbeats = 100;
                assertThrows(
                        ExecutionException.class,
                        () -> client.readiness().get(10, TimeUnit.SECONDS));
                assertEquals(installed, transport.policies.size());
                assertEquals(deadline, transport.deadline);
                var forged =
                        JsonParser.parseString(
                                        "{\"dev.opencollab.nxs.connectivity\":{\"version\":1,\"critical\":false,\"data\":{}}}")
                                .getAsJsonObject();
                assertThrows(
                        IllegalArgumentException.class,
                        () -> client.updateHeartbeatExtensions(forged));
            } finally {
                f.provider.failHeartbeats = 0;
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @Timeout(30)
    void candidateReplacementDuringHeartbeatCannotInstallOldPolicy() throws Exception {
        try (var f = new Fixture()) {
            var transport = new Transport();
            var client = f.client(directory, transport, true, "defined");
            f.provider.heartbeatResponseHook = () -> transport.revision++;
            try {
                assertThrows(
                        ExecutionException.class, () -> client.start().get(20, TimeUnit.SECONDS));
                assertTrue(transport.policies.isEmpty());
                assertTrue(transport.disabled > 0);
            } finally {
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @Timeout(30)
    void diagnosticOptInSupportsExistingV1ReflexiveCandidateShape() throws Exception {
        for (boolean enabled : List.of(false, true)) {
            try (var f = new Fixture()) {
                var transport = new Transport();
                transport.srflx = enabled;
                var client =
                        f.client(
                                directory.resolve(Boolean.toString(enabled)),
                                transport,
                                enabled,
                                "discovered");
                try {
                    client.start().get(20, TimeUnit.SECONDS);
                    assertEquals(!enabled, transport.policies.isEmpty());
                    assertEquals(
                            enabled,
                            f.provider
                                    .lastHeartbeat
                                    .getAsJsonObject("extensions")
                                    .getAsJsonObject(NAMESPACE)
                                    .getAsJsonObject("data")
                                    .get("diagnostics")
                                    .getAsBoolean());
                } finally {
                    client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
                }
            }
        }
    }

    @Test
    @Timeout(30)
    void disabledAssistanceCannotAdvertiseAnAssistedOnlyDiagnosticPolicy() throws Exception {
        try (var f = new Fixture()) {
            var transport = new Transport();
            transport.empty = true;
            transport.assistedFamilies = Set.of(4);
            var client = f.client(directory, transport, true, "discovered");
            try {
                client.start().get(20, TimeUnit.SECONDS);
                assertTrue(transport.policies.isEmpty());
                var data =
                        f.provider
                                .lastHeartbeat
                                .getAsJsonObject("extensions")
                                .getAsJsonObject(NAMESPACE)
                                .getAsJsonObject("data");
                assertFalse(data.get("diagnostics").getAsBoolean());
                assertFalse(data.has("assistedFamilies"));
            } finally {
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @Timeout(30)
    void maintainedExpiryAndMethodUseTheOriginalNativeObservation() throws Exception {
        try (var f = new Fixture()) {
            var transport = new Transport();
            transport.srflx = true;
            long original = System.currentTimeMillis() + 180000;
            transport.expiry = original;
            var client = f.client(directory, transport, true, "discovered");
            try {
                client.start().get(20, TimeUnit.SECONDS);
                var data =
                        f.provider
                                .lastHeartbeat
                                .getAsJsonObject("extensions")
                                .getAsJsonObject(NAMESPACE)
                                .getAsJsonObject("data");
                assertEquals("warm_stun", data.get("method").getAsString());
                client.readiness().get(10, TimeUnit.SECONDS);
                for (var policy : transport.policies) {
                    assertEquals(
                            Set.of(original), new HashSet<>(policy.endpointExpiries().values()));
                    assertTrue(policy.expiresAt() >= original);
                }
            } finally {
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @Timeout(30)
    void materialReplacementAndWithdrawalWakeLongHeartbeatWithoutDiagnostics() throws Exception {
        try (var f = new Fixture()) {
            f.provider.checkInMillis = 120000;
            var transport = new Transport();
            var client = f.client(directory, transport, false, "discovered");
            try {
                client.start().get(20, TimeUnit.SECONDS);
                int before = f.provider.heartbeats;
                transport.port = 19200;
                transport.revision++;
                transport.publicationVersion++;
                await(() -> f.provider.heartbeats > before);
                assertEquals(
                        19200,
                        f.provider
                                .lastHeartbeat
                                .getAsJsonObject("hostProfile")
                                .getAsJsonArray("candidates")
                                .get(0)
                                .getAsJsonObject()
                                .get("port")
                                .getAsInt());
                // Let the client finish that exchange before the next replacement races its reply
                client.readiness().get(10, TimeUnit.SECONDS);
                int replaced = f.provider.heartbeats;
                transport.empty = true;
                transport.revision++;
                transport.publicationVersion++;
                await(() -> f.provider.heartbeats > replaced);
                assertTrue(
                        f.provider
                                .lastHeartbeat
                                .getAsJsonObject("hostProfile")
                                .getAsJsonArray("candidates")
                                .isEmpty());
                assertTrue(f.provider.lastHeartbeat.get("acceptingPlayers").getAsBoolean());
                assertEquals(0, transport.drains);
            } finally {
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @Timeout(30)
    void freshnessOnlyChangesAreCoalescedButRetainTheirNewOriginalExpiry() throws Exception {
        try (var f = new Fixture()) {
            f.provider.checkInMillis = 120000;
            var transport = new Transport();
            transport.srflx = true;
            transport.expiry = System.currentTimeMillis() + 180000;
            var client = f.client(directory, transport, false, "discovered");
            try {
                client.start().get(20, TimeUnit.SECONDS);
                int before = f.provider.heartbeats;
                transport.expiry += 10000;
                transport.publicationVersion++;
                Thread.sleep(2200);
                assertEquals(
                        before,
                        f.provider.heartbeats,
                        "A fresh same-mapping observation must not send every timer tick");
                client.readiness().get(10, TimeUnit.SECONDS);
                assertEquals(
                        transport.expiry,
                        f.provider
                                .lastHeartbeat
                                .getAsJsonObject("hostProfile")
                                .getAsJsonArray("candidates")
                                .get(0)
                                .getAsJsonObject()
                                .get("expiresAt")
                                .getAsLong());
            } finally {
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @Timeout(30)
    void feedbackKeepsOriginalTimesAndIgnoresExpiredFutureAndWrongRevisionChecks()
            throws Exception {
        try (var f = new Fixture()) {
            var transport = new Transport();
            var client = f.client(directory, transport, false, "discovered");
            try {
                client.start().get(20, TimeUnit.SECONDS);
                long now = System.currentTimeMillis();
                var data = new JsonObject();
                data.addProperty("method", "discovered");
                data.addProperty("candidateRevision", 1);
                var checks = new JsonArray();
                for (long checked : List.of(now - 1000, now - 300000, now + 10000)) {
                    var check = new JsonObject();
                    check.addProperty("region", "fixture");
                    check.addProperty("family", 4);
                    check.addProperty("method", "warm_stun");
                    check.add(
                            "target",
                            JsonParser.parseString("{\"address\":\"8.8.8.8\",\"port\":19133}"));
                    check.addProperty("outcome", "not-established");
                    check.addProperty("checkedAt", checked);
                    check.addProperty("expiresAt", checked + 60000);
                    checks.add(check);
                }
                data.add("checks", checks);
                var extension = new JsonObject();
                extension.addProperty("version", 1);
                extension.addProperty("critical", false);
                extension.add("data", data);
                f.provider.extensionMetadata = new JsonObject();
                f.provider.extensionMetadata.add(NAMESPACE, extension);
                client.readiness().get(10, TimeUnit.SECONDS);
                assertEquals(
                        List.of(
                                new ProviderTransport.ConnectivityCheck(
                                        "fixture",
                                        4,
                                        "warm_stun",
                                        new java.net.InetSocketAddress("8.8.8.8", 19133),
                                        ProviderTransport.ConnectivityOutcome.NOT_ESTABLISHED,
                                        now - 1000,
                                        now + 59000)),
                        transport.feedback.get(0));
                var stages = new JsonArray();
                for (int i = 0; i < 18; i++) {
                    var check = checks.get(0).deepCopy().getAsJsonObject();
                    check.addProperty(
                            "method", List.of("discovered", "warm_stun", "per_join").get(i % 3));
                    check.addProperty("outcome", i % 2 == 0 ? "unavailable" : "unknown");
                    stages.add(check);
                }
                data.add("checks", stages);
                client.readiness().get(10, TimeUnit.SECONDS);
                assertEquals(18, transport.feedback.get(1).size());
                assertEquals(
                        ProviderTransport.ConnectivityOutcome.UNAVAILABLE,
                        transport.feedback.get(1).get(0).outcome());
                assertEquals("per_join", transport.feedback.get(1).get(2).method());
                data.addProperty("candidateRevision", 2);
                client.readiness().get(10, TimeUnit.SECONDS);
                assertEquals(2, transport.feedback.size());
            } finally {
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @Timeout(30)
    void aRetryCannotSendAProfileWhoseNativeMappingChanged() throws Exception {
        try (var f = new Fixture()) {
            var transport = new Transport();
            var client = f.client(directory, transport, false, "discovered");
            try {
                client.start().get(20, TimeUnit.SECONDS);
                var attempts = new java.util.concurrent.atomic.AtomicInteger();
                f.provider.failHeartbeats = 1;
                f.provider.heartbeatAttemptHook =
                        () -> {
                            attempts.incrementAndGet();
                            transport.port++;
                            transport.revision++;
                            transport.publicationVersion++;
                        };
                assertThrows(
                        ExecutionException.class,
                        () -> client.readiness().get(10, TimeUnit.SECONDS));
                assertEquals(1, attempts.get(), "No second send may reuse the retired capture");
                f.provider.heartbeatAttemptHook = () -> {};
                client.readiness().get(10, TimeUnit.SECONDS);
                assertEquals(
                        transport.port,
                        f.provider
                                .lastHeartbeat
                                .getAsJsonObject("hostProfile")
                                .getAsJsonArray("candidates")
                                .get(0)
                                .getAsJsonObject()
                                .get("port")
                                .getAsInt());
            } finally {
                f.provider.heartbeatAttemptHook = () -> {};
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void startupDiagnosticWindowFixtures() throws Exception {
        try (var reader = new InputStreamReader(
                Objects.requireNonNull(getClass().getResourceAsStream(
                        "/nxs/startup-diagnostic-window.fixtures.json")),
                StandardCharsets.UTF_8)) {
            JsonObject fixture = JsonParser.parseReader(reader).getAsJsonObject();
            long candidateRevision = fixture.get("candidateRevision").getAsLong();
            JsonObject request = fixture.getAsJsonObject("request");
            assertTrue(request.getAsJsonObject("data").get("startupDiagnostics").getAsBoolean());
            for (JsonElement item : fixture.getAsJsonArray("replies")) {
                JsonObject reply = item.getAsJsonObject();
                JsonObject extension = new JsonObject();
                extension.add("version", request.get("version"));
                extension.add("critical", request.get("critical"));
                extension.add("data", reply.get("data"));
                JsonObject response = new JsonObject();
                JsonObject extensions = new JsonObject();
                extensions.add(NAMESPACE, extension);
                response.add("extensions", extensions);
                ProtocolExtensions.validate(response);
                JsonElement expected = reply.get("expectedLeaseMillis");
                var parsed = StartupDiagnosticReply.parse(response, candidateRevision);
                String name = reply.get("name").getAsString();
                if (expected.isJsonNull()) {
                    assertEquals(StartupDiagnosticReply.Status.LEGACY, parsed, name);
                } else if (expected.getAsLong() == 0) {
                    assertEquals(StartupDiagnosticReply.Status.CLOSED, parsed, name);
                } else {
                    JsonElement hint = reply.get("expectedFeedbackAfterMillis");
                    OptionalLong feedback = hint == null ? OptionalLong.empty() : OptionalLong.of(hint.getAsLong());
                    assertEquals(new StartupDiagnosticReply.Open(expected.getAsLong(), feedback), parsed, name);
                }
            }
        }
    }

    @Test
    @Timeout(30)
    void negotiatedWindowExpiresLocallyAndRepeatedRepliesCannotExtendIt() throws Exception {
        try (var f = new Fixture()) {
            f.provider.checkInMillis = 120000;
            f.provider.extensionMetadata = startupDiagnosticResponse(4500);
            var transport = new Transport();
            var players = new AtomicInteger();
            var client = f.client(directory, transport, true, "defined", players::get);
            try {
                client.start().get(20, TimeUnit.SECONDS);
                long initialDeadline = transport.deadline;
                assertTrue(initialDeadline - System.nanoTime() > 0);
                var startupBodies = f.provider.heartbeatBodies.stream()
                        .map(JsonParser::parseString)
                        .map(JsonElement::getAsJsonObject)
                        .filter(body -> body.has("extensions"))
                        .map(ProviderDiagnosticsTest::connectivityData)
                        .toList();
                assertEquals(2, startupBodies.size());
                assertTrue(startupBodies.get(0).get("startupDiagnostics").getAsBoolean());
                assertFalse(startupBodies.get(0).get("diagnostics").getAsBoolean());
                assertTrue(startupBodies.get(1).get("diagnostics").getAsBoolean());
                f.provider.extensionMetadata = startupDiagnosticResponse(240000);
                client.readiness().get(10, TimeUnit.SECONDS);
                assertTrue(transport.deadline - initialDeadline <= 0);
                int accepted = f.provider.heartbeats;
                int disabled = transport.disabled;
                await(() -> transport.disabled > disabled);
                assertEquals(accepted, f.provider.heartbeats,
                        "Local diagnostic expiry must not send a heartbeat");
                players.set(1);
                await(() -> f.provider.heartbeats > accepted);
                assertFalse(connectivityData(f.provider.lastHeartbeat).get("diagnostics").getAsBoolean());
                assertEquals(1, f.provider.lastHeartbeat.getAsJsonObject("connectedPlayers").get("count").getAsInt());
                assertEquals(accepted + 1, f.provider.heartbeats,
                        "An expired window cannot reopen through another positive reply");
            } finally {
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @Timeout(30)
    void closedWindowLeavesLivenessInForceAndAnOmittedWindowRestoresLegacyBehavior()
            throws Exception {
        try (var f = new Fixture()) {
            f.provider.checkInMillis = 120000;
            f.provider.extensionMetadata = startupDiagnosticResponse(0);
            var transport = new Transport();
            var client = f.client(directory, transport, true, "defined");
            try {
                client.start().get(20, TimeUnit.SECONDS);
                assertTrue(transport.policies.isEmpty());
                assertFalse(connectivityData(f.provider.lastHeartbeat).get("diagnostics").getAsBoolean());
                JsonObject report = client.readiness().get(10, TimeUnit.SECONDS);
                assertTrue(report.getAsJsonObject("readiness").get("routable").getAsBoolean());
                assertEquals(120000, report.getAsJsonObject("checkIn").get("afterMillis").getAsLong());
                f.provider.extensionMetadata = null;
                int before = f.provider.heartbeats;
                client.readiness().get(10, TimeUnit.SECONDS);
                assertEquals(before + 2, f.provider.heartbeats);
                assertTrue(connectivityData(f.provider.lastHeartbeat).get("diagnostics").getAsBoolean());
            } finally {
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @Timeout(30)
    void negotiatedDiagnosticInstallationFailureKeepsAcceptedLiveness() throws Exception {
        try (var f = new Fixture()) {
            f.provider.checkInMillis = 120000;
            f.provider.extensionMetadata = startupDiagnosticResponse(60000);
            var transport = new Transport();
            transport.refuseDiagnostics = true;
            var client = f.client(directory, transport, true, "defined");
            try {
                client.start().get(20, TimeUnit.SECONDS);
                int before = f.provider.heartbeats;
                JsonObject reply = client.readiness().get(10, TimeUnit.SECONDS);
                assertTrue(reply.getAsJsonObject("readiness").get("routable").getAsBoolean());
                assertEquals(120000, reply.getAsJsonObject("checkIn").get("afterMillis").getAsLong());
                assertEquals(before + 1, f.provider.heartbeats);
                assertFalse(connectivityData(f.provider.lastHeartbeat).get("diagnostics").getAsBoolean());
                assertTrue(transport.policies.isEmpty());
            } finally {
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @Timeout(30)
    void scheduledStartupFeedbackSendsOneFollowUpUntilTheWindowExpires() throws Exception {
        try (var f = new Fixture()) {
            f.provider.checkInMillis = 120000;
            f.provider.extensionMetadata = startupDiagnosticResponse(7500, 2500L);
            var transport = new Transport();
            var client = f.client(directory, transport, true, "defined");
            try {
                client.start().get(20, TimeUnit.SECONDS);
                int accepted = f.provider.heartbeats;
                f.provider.extensionMetadata = startupDiagnosticResponse(7500, 1200L);
                await(() -> f.provider.heartbeats > accepted);
                assertEquals(accepted + 1, f.provider.heartbeats);
                assertTrue(connectivityData(f.provider.lastHeartbeat).get("diagnostics").getAsBoolean());
                int disabled = transport.disabled;
                await(() -> transport.disabled > disabled);
                assertEquals(accepted + 1, f.provider.heartbeats,
                        "Repeated feedback hints must not re-arm a completed exchange");
            } finally {
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @Timeout(30)
    void failedFeedbackDoesNotBackOffAFirstPlayerHeartbeat() throws Exception {
        try (var f = new Fixture()) {
            f.provider.checkInMillis = 120000;
            f.provider.extensionMetadata = startupDiagnosticResponse(10000, 2500L);
            var transport = new Transport();
            var players = new AtomicInteger();
            var client = f.client(directory, transport, true, "defined", players::get);
            try {
                client.start().get(20, TimeUnit.SECONDS);
                int accepted = f.provider.heartbeats;
                var refusal = new IndependentProviderStub.Refusal(
                        503, "{\"code\":\"fixture_feedback_refused\"}", null);
                f.provider.heartbeatRefusal = refusal;
                await(() -> refusal.answered.get() == 1);
                assertEquals(accepted, f.provider.heartbeats);
                f.provider.heartbeatRefusal = null;
                players.set(1);
                await(() -> f.provider.heartbeats > accepted);
                assertEquals(accepted + 1, f.provider.heartbeats);
                assertEquals(1, f.provider.lastHeartbeat.getAsJsonObject("connectedPlayers").get("count").getAsInt());
            } finally {
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @Timeout(35)
    void failedProfileRepublishAfterFeedbackRetriesBeforeTheNextIdleCheckIn() throws Exception {
        try (var f = new Fixture()) {
            f.provider.checkInMillis = 120000;
            f.provider.extensionMetadata = startupDiagnosticResponse(30000, 1800L);
            var transport = new Transport();
            var client = f.client(directory, transport, true, "defined");
            try {
                client.start().get(10, TimeUnit.SECONDS);
                int initialRevision = f.provider.profileRevision;
                f.provider.forgetProfile = true;
                var republished = new CompletableFuture<Void>();
                f.provider.heartbeatResponseHook = () -> {
                    if (f.provider.lastHeartbeat.has("hostProfile")) {
                        republished.complete(null);
                    } else {
                        // Exhaust the three attempts to restore the missing profile.
                        f.provider.failHeartbeats = 3;
                    }
                };
                republished.get(22, TimeUnit.SECONDS);
                assertEquals(initialRevision + 1, f.provider.profileRevision);
            } finally {
                f.provider.heartbeatResponseHook = () -> {};
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    @Timeout(30)
    void malformedWindowRevokesAdmissionWithoutExtendingTheOriginalDeadline() throws Exception {
        try (var f = new Fixture()) {
            f.provider.checkInMillis = 120000;
            f.provider.extensionMetadata = startupDiagnosticResponse(30000);
            var transport = new Transport();
            var client = f.client(directory, transport, true, "defined");
            try {
                client.start().get(10, TimeUnit.SECONDS);
                long deadline = transport.deadline;
                int disabled = transport.disabled;
                f.provider.extensionMetadata = startupDiagnosticResponse(-1);
                client.readiness().get(10, TimeUnit.SECONDS);
                assertTrue(transport.disabled > disabled);
                f.provider.extensionMetadata = startupDiagnosticResponse(90000);
                client.readiness().get(10, TimeUnit.SECONDS);
                assertTrue(transport.deadline - deadline <= 0);
            } finally {
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    private static JsonObject startupDiagnosticResponse(long leaseMillis) {
        return startupDiagnosticResponse(leaseMillis, null);
    }

    private static JsonObject startupDiagnosticResponse(long leaseMillis, Long feedbackAfterMillis) {
        JsonObject window = new JsonObject();
        window.addProperty("leaseMillis", leaseMillis);
        if (feedbackAfterMillis != null) {
            window.addProperty("feedbackAfterMillis", feedbackAfterMillis);
        }
        JsonObject data = new JsonObject();
        data.addProperty("candidateRevision", 1);
        data.add("startupDiagnostics", window);
        JsonObject extension = new JsonObject();
        extension.addProperty("version", 1);
        extension.addProperty("critical", false);
        extension.add("data", data);
        JsonObject extensions = new JsonObject();
        extensions.add(NAMESPACE, extension);
        return extensions;
    }

    private static JsonObject connectivityData(JsonObject heartbeat) {
        return heartbeat.getAsJsonObject("extensions").getAsJsonObject(NAMESPACE).getAsJsonObject("data");
    }

    @Test
    @Timeout(30)
    void shortDiagnosticLeaseDoesNotTurnTheTimerIntoAHeartbeatLoop() throws Exception {
        try (var f = new Fixture()) {
            f.provider.checkInMillis =
                    10000; // The fixture's lease is only 40s, less than a fixed 60s renewal lead.
            var transport = new Transport();
            var client = f.client(directory, transport, true, "defined");
            try {
                client.start().get(20, TimeUnit.SECONDS);
                int before = f.provider.heartbeats;
                Thread.sleep(2200);
                assertEquals(before, f.provider.heartbeats);
            } finally {
                client.stop().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    private static void await(java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean(), "Expected automatic candidate publication");
    }
}
