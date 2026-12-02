/*
 *  Copyright (c) 2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 */

package org.pragmatica.cloud.hetzner;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.cloud.hetzner.api.Firewall;
import org.pragmatica.cloud.hetzner.api.FloatingIp;
import org.pragmatica.cloud.hetzner.api.LoadBalancer;
import org.pragmatica.cloud.hetzner.api.Network;
import org.pragmatica.cloud.hetzner.api.Server;
import org.pragmatica.cloud.hetzner.api.Server.CreateServerRequest;
import org.pragmatica.cloud.hetzner.api.SshKey;
import org.pragmatica.lang.Cause;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Promise;

import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandler;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.cloud.hetzner.HetznerConfig.hetznerConfig;

class HetznerClientTest {

    private static final String BASE_URL = "https://test.api.hetzner.cloud/v1";
    private static final HetznerConfig CONFIG = hetznerConfig("test-token", BASE_URL);
    private final AtomicReference<HttpRequest> capturedRequest = new AtomicReference<>();

    private HetznerClient client;
    private TestHttpOperations testHttp;

    @BeforeEach
    void setUp() {
        testHttp = new TestHttpOperations(capturedRequest);
        client = HetznerClient.hetznerClient(CONFIG, testHttp);
    }

    @Nested
    class ServerOperations {

        @Test
        void createServer_success_parsesResponse() {
            testHttp.respondWith(201, CREATE_SERVER_RESPONSE);

            client.createServer(CreateServerRequest.createServerRequest(
                    "my-server", "cx11", "ubuntu-22.04",
                    List.of(1L), List.of(10L), List.of(5L), "fsn1", "", true, Map.of()))
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(HetznerClientTest::assertCreatedServer);

            assertThat(capturedRequest.get().method()).isEqualTo("POST");
            assertThat(capturedRequest.get().uri().toString()).isEqualTo(BASE_URL + "/servers");
            assertAuthorizationHeader();
        }

        @Test
        void deleteServer_success_returnsUnit() {
            testHttp.respondWith(200, DELETE_ACTION_RESPONSE);

            client.deleteServer(42)
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(unit -> assertThat(unit).isNotNull());

            assertThat(capturedRequest.get().method()).isEqualTo("DELETE");
            assertThat(capturedRequest.get().uri().toString()).isEqualTo(BASE_URL + "/servers/42");
        }

        @Test
        void getServer_success_parsesResponse() {
            testHttp.respondWith(200, GET_SERVER_RESPONSE);

            client.getServer(42)
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(HetznerClientTest::assertServerBasicFields);

            assertThat(capturedRequest.get().method()).isEqualTo("GET");
        }

        @Test
        void listServers_success_parsesList() {
            testHttp.respondWith(200, LIST_SERVERS_RESPONSE);

            client.listServers()
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(HetznerClientTest::assertSingleServerList);

            assertThat(capturedRequest.get().method()).isEqualTo("GET");
            assertThat(capturedRequest.get().uri().toString()).isEqualTo(BASE_URL + "/servers");
        }
    }

    @Nested
    class ErrorHandling {

        @Test
        void apiError_mapsToHetznerError() {
            testHttp.respondWith(404, ERROR_NOT_FOUND_RESPONSE);

            client.getServer(999)
                  .await()
                  .onSuccess(server -> assertThat(server).isNull())
                  .onFailure(HetznerClientTest::assertNotFoundError);
        }

        @Test
        void rateLimited_mapsToRateLimitedError() {
            testHttp.respondWith(429, RATE_LIMITED_RESPONSE);

            client.listServers()
                  .await()
                  .onSuccess(servers -> assertThat(servers).isNull())
                  .onFailure(HetznerClientTest::assertRateLimitedError);
        }

        @Test
        void serverError_mapsToApiError() {
            testHttp.respondWith(500, ERROR_SERVER_RESPONSE);

            client.listServers()
                  .await()
                  .onSuccess(servers -> assertThat(servers).isNull())
                  .onFailure(HetznerClientTest::assertServerErrorResponse);
        }
    }

    /// Hetzner returns list endpoints one page at a time (25 by default) and says so in `meta.pagination`.
    /// A client that reads one page sees the first 25 of anything larger; the destroy sweep, the CTM
    /// inventory and genesis discovery all sit on these calls, and the sweep is the net for what the
    /// ledger missed, which is exactly when the counts are largest.
    @Nested
    class PaginatedLists {

        @Test
        void listServers_twoPages_returnsBothPagesInOrder() {
            testHttp.respondByUri(Map.of(BASE_URL + "/servers", page("servers", List.of(1, 2), 2),
                                         BASE_URL + "/servers?page=2", page("servers", List.of(3), null)));

            client.listServers()
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(servers -> assertThat(ids(servers, Server::id)).containsExactly(1L, 2L, 3L));

            assertThat(testHttp.requestedUris()).containsExactly(BASE_URL + "/servers", BASE_URL + "/servers?page=2");
        }

        @Test
        void listServers_threePages_followsNextPageUntilItIsNull() {
            testHttp.respondByUri(Map.of(BASE_URL + "/servers", page("servers", List.of(1), 2),
                                         BASE_URL + "/servers?page=2", page("servers", List.of(2), 3),
                                         BASE_URL + "/servers?page=3", page("servers", List.of(3), null)));

            client.listServers()
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(servers -> assertThat(ids(servers, Server::id)).containsExactly(1L, 2L, 3L));

            assertThat(testHttp.requestedUris()).hasSize(3);
        }

        @Test
        void listServers_byLabelSelector_keepsTheSelectorOnEveryPage() {
            var first = BASE_URL + "/servers?label_selector=aether-cluster%3Dc1";

            testHttp.respondByUri(Map.of(first, page("servers", List.of(1), 2),
                                         first + "&page=2", page("servers", List.of(2), null)));

            client.listServers("aether-cluster=c1")
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(servers -> assertThat(ids(servers, Server::id)).containsExactly(1L, 2L));

            assertThat(testHttp.requestedUris()).containsExactly(first, first + "&page=2");
        }

        /// #2499: the client itself refuses an empty, blank or empty-clause selector, typed and BEFORE any request.
        @Test
        void listServers_emptySelector_refusedWithoutRequest() {
            client.listServers("")
                  .await()
                  .onSuccess(servers -> assertThat(servers).isNull())
                  .onFailure(cause -> assertThat(cause.message()).startsWith("Refusing Hetzner label selector"));

            assertThat(testHttp.requestedUris()).as("#2499: no request for an empty selector").isEmpty();
        }

        @Test
        void listServers_emptyClauseSelector_refusedWithoutRequest() {
            client.listServers("aether-cluster=c1,")
                  .await()
                  .onSuccess(servers -> assertThat(servers).isNull())
                  .onFailure(cause -> assertThat(cause.message()).startsWith("Refusing Hetzner label selector"));

            assertThat(testHttp.requestedUris()).isEmpty();
        }

        /// #2499: a null selector is refused (typed, no request), never read as "no selector, match all".
        @Test
        void listServers_nullSelector_refusedWithoutRequest() {
            client.listServers(null)
                  .await()
                  .onSuccess(servers -> assertThat(servers).isNull())
                  .onFailure(cause -> assertThat(cause.message()).startsWith("Refusing Hetzner label selector"));

            assertThat(testHttp.requestedUris()).as("#2499: no request for a null selector").isEmpty();
        }

        @Test
        void listFirewalls_blankSelector_refusedWithoutRequest() {
            client.listFirewalls("  ")
                  .await()
                  .onSuccess(firewalls -> assertThat(firewalls).isNull())
                  .onFailure(cause -> assertThat(cause.message()).startsWith("Refusing Hetzner label selector"));

            assertThat(testHttp.requestedUris()).isEmpty();
        }

        @Test
        void listServers_singlePageWithoutNextPage_issuesOneRequest() {
            testHttp.respondByUri(Map.of(BASE_URL + "/servers", page("servers", List.of(1, 2), null)));

            client.listServers()
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(servers -> assertThat(servers).hasSize(2));

            assertThat(testHttp.requestedUris()).containsExactly(BASE_URL + "/servers");
        }

        @Test
        void listServers_responseWithoutMeta_issuesOneRequest() {
            testHttp.respondByUri(Map.of(BASE_URL + "/servers", "{\"servers\": [{\"id\": 1}]}"));

            client.listServers()
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(servers -> assertThat(servers).hasSize(1));

            assertThat(testHttp.requestedUris()).hasSize(1);
        }

        /// A `next_page` that repeats or goes backwards is a server that will never reach the end. Returning
        /// what was read so far would hand the caller a prefix that looks like the whole inventory, so the
        /// call fails and names the endpoint and the page it stopped on.
        @Test
        void listServers_repeatedNextPage_failsNamingTheEndpoint() {
            testHttp.respondByUri(Map.of(BASE_URL + "/servers", page("servers", List.of(1), 2),
                                         BASE_URL + "/servers?page=2", page("servers", List.of(2), 2)));

            client.listServers()
                  .await()
                  .onSuccess(servers -> assertThat(servers).as("a truncated list must never be returned as success").isNull())
                  .onFailure(HetznerClientTest::assertPaginationFailureNamesEndpoint);

            assertThat(testHttp.requestedUris()).hasSize(2);
        }

        @Test
        void listServers_backwardsNextPage_failsNamingTheEndpoint() {
            testHttp.respondByUri(Map.of(BASE_URL + "/servers", page("servers", List.of(1), 2),
                                         BASE_URL + "/servers?page=2", page("servers", List.of(2), 3),
                                         BASE_URL + "/servers?page=3", page("servers", List.of(3), 2)));

            client.listServers()
                  .await()
                  .onSuccess(servers -> assertThat(servers).isNull())
                  .onFailure(HetznerClientTest::assertPaginationFailureNamesEndpoint);
        }

        /// An endpoint whose `next_page` always advances never ends either. Exceeding the page cap fails
        /// the call, naming the endpoint and the number of pages read.
        @Test
        void listServers_endlessPages_failsAtThePageCap_naming_endpointAndPageCount() {
            testHttp.respondByFunction(uri -> page("servers", List.of(pageNumberOf(uri)), pageNumberOf(uri) + 1));

            client.listServers()
                  .await()
                  .onSuccess(servers -> assertThat(servers).as("a capped list must never be returned as success").isNull())
                  .onFailure(cause -> assertThat(cause.message()).contains("/servers")
                                                                 .contains("stopped after " + HetznerClientRecord.MAX_PAGES + " page(s)")
                                                                 .doesNotContain("?"));

            assertThat(testHttp.requestedUris()).hasSize(HetznerClientRecord.MAX_PAGES);
        }

        @Test
        void listServers_labelSelectorEndpointAtTheCap_namesThePathWithoutTheSelector() {
            testHttp.respondByFunction(uri -> page("servers", List.of(pageNumberOf(uri)), pageNumberOf(uri) + 1));

            client.listServers("aether-cluster=secret-name")
                  .await()
                  .onFailure(cause -> assertThat(cause.message()).contains("/servers").doesNotContain("secret-name"));
        }

        @Test
        void listServers_exactlyTheCapWithAnEndingLastPage_succeeds() {
            testHttp.respondByFunction(uri -> page("servers",
                                                   List.of(pageNumberOf(uri)),
                                                   pageNumberOf(uri) == HetznerClientRecord.MAX_PAGES ? null : pageNumberOf(uri) + 1));

            client.listServers()
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(servers -> assertThat(servers).hasSize(HetznerClientRecord.MAX_PAGES));
        }

        @Test
        void listServers_secondPageFails_failsRatherThanReturningTheFirstPageAlone() {
            testHttp.respondByUri(Map.of(BASE_URL + "/servers", page("servers", List.of(1), 2)));

            client.listServers()
                  .await()
                  .onSuccess(servers -> assertThat(servers).as("a partial inventory must not look complete").isNull())
                  .onFailure(HetznerClientTest::assertServerErrorResponse);
        }

        @Test
        void listSshKeys_twoPages_returnsBoth() {
            testHttp.respondByUri(Map.of(BASE_URL + "/ssh_keys", page("ssh_keys", List.of(1), 2),
                                         BASE_URL + "/ssh_keys?page=2", page("ssh_keys", List.of(2), null)));

            client.listSshKeys()
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(keys -> assertThat(ids(keys, SshKey::id)).containsExactly(1L, 2L));
        }

        @Test
        void listNetworks_twoPages_returnsBoth() {
            testHttp.respondByUri(Map.of(BASE_URL + "/networks", page("networks", List.of(1), 2),
                                         BASE_URL + "/networks?page=2", page("networks", List.of(2), null)));

            client.listNetworks()
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(networks -> assertThat(ids(networks, Network::id)).containsExactly(1L, 2L));
        }

        @Test
        void listFirewalls_twoPages_returnsBoth() {
            testHttp.respondByUri(Map.of(BASE_URL + "/firewalls", page("firewalls", List.of(1), 2),
                                         BASE_URL + "/firewalls?page=2", page("firewalls", List.of(2), null)));

            client.listFirewalls()
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(firewalls -> assertThat(ids(firewalls, Firewall::id)).containsExactly(1L, 2L));
        }

        @Test
        void listFirewalls_byLabelSelector_keepsTheSelectorOnEveryPage() {
            var first = BASE_URL + "/firewalls?label_selector=aether-cluster%3Dc1";

            testHttp.respondByUri(Map.of(first, page("firewalls", List.of(1), 2),
                                         first + "&page=2", page("firewalls", List.of(2), null)));

            client.listFirewalls("aether-cluster=c1")
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(firewalls -> assertThat(ids(firewalls, Firewall::id)).containsExactly(1L, 2L));
        }

        @Test
        void listLoadBalancers_twoPages_returnsBoth() {
            testHttp.respondByUri(Map.of(BASE_URL + "/load_balancers", page("load_balancers", List.of(1), 2),
                                         BASE_URL + "/load_balancers?page=2", page("load_balancers", List.of(2), null)));

            client.listLoadBalancers()
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(balancers -> assertThat(ids(balancers, LoadBalancer::id)).containsExactly(1L, 2L));
        }

        @Test
        void listFloatingIps_twoPages_returnsBoth() {
            testHttp.respondByUri(Map.of(BASE_URL + "/floating_ips", page("floating_ips", List.of(1), 2),
                                         BASE_URL + "/floating_ips?page=2", page("floating_ips", List.of(2), null)));

            client.listFloatingIps()
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(ips -> assertThat(ids(ips, FloatingIp::id)).containsExactly(1L, 2L));
        }

        private static int pageNumberOf(String uri) {
            var marker = "page=";
            var at = uri.indexOf(marker);

            return at < 0 ? 1 : Integer.parseInt(uri.substring(at + marker.length()));
        }

        private static String page(String listKey, List<Integer> itemIds, Integer nextPage) {
            var items = itemIds.stream().map(id -> "{\"id\": " + id + "}").collect(Collectors.joining(", "));
            var next = nextPage == null ? "null" : nextPage.toString();

            return "{\"" + listKey + "\": [" + items + "], \"meta\": {\"pagination\": {\"page\": 1, \"per_page\": 25, "
                   + "\"previous_page\": null, \"next_page\": " + next + ", \"last_page\": 3, \"total_entries\": 60}}}";
        }

        private static <T> List<Long> ids(List<T> items, ToLongFunction<T> id) {
            return items.stream().map(id::applyAsLong).toList();
        }
    }

    @Nested
    class LoadBalancerOperations {

        @Test
        void listLoadBalancers_success_parsesList() {
            testHttp.respondWith(200, LIST_LOAD_BALANCERS_RESPONSE);

            client.listLoadBalancers()
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(HetznerClientTest::assertSingleLoadBalancerList);
        }

        @Test
        void addTarget_success_returnsUnit() {
            testHttp.respondWith(201, ADD_TARGET_RESPONSE);

            client.addTarget(100, 42)
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(unit -> assertThat(unit).isNotNull());

            assertThat(capturedRequest.get().method()).isEqualTo("POST");
            assertThat(capturedRequest.get().uri().toString())
                .isEqualTo(BASE_URL + "/load_balancers/100/actions/add_target");
        }

        @Test
        void addIpTarget_success_returnsUnit() {
            testHttp.respondWith(201, ADD_TARGET_RESPONSE);

            client.addIpTarget(100, "10.0.0.1")
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(unit -> assertThat(unit).isNotNull());

            assertThat(capturedRequest.get().method()).isEqualTo("POST");
            assertThat(capturedRequest.get().uri().toString())
                .isEqualTo(BASE_URL + "/load_balancers/100/actions/add_target");
        }

        @Test
        void removeIpTarget_success_returnsUnit() {
            testHttp.respondWith(201, ADD_TARGET_RESPONSE);

            client.removeIpTarget(100, "10.0.0.1")
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(unit -> assertThat(unit).isNotNull());

            assertThat(capturedRequest.get().method()).isEqualTo("POST");
            assertThat(capturedRequest.get().uri().toString())
                .isEqualTo(BASE_URL + "/load_balancers/100/actions/remove_target");
        }

        @Test
        void getLoadBalancer_success_parsesResponse() {
            testHttp.respondWith(200, GET_LOAD_BALANCER_RESPONSE);

            client.getLoadBalancer(100)
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(HetznerClientTest::assertLoadBalancerWithIpTarget);

            assertThat(capturedRequest.get().method()).isEqualTo("GET");
            assertThat(capturedRequest.get().uri().toString())
                .isEqualTo(BASE_URL + "/load_balancers/100");
        }
    }

    @Nested
    class LabelAndRebootOperations {

        @Test
        void listServers_withLabelSelector_encodesSelector() {
            testHttp.respondWith(200, LIST_SERVERS_WITH_LABELS_RESPONSE);

            client.listServers("aether-cluster=my-cluster")
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(HetznerClientTest::assertLabeledServerList);

            assertThat(capturedRequest.get().method()).isEqualTo("GET");
            assertThat(capturedRequest.get().uri().toString())
                .isEqualTo(BASE_URL + "/servers?label_selector=aether-cluster%3Dmy-cluster");
        }

        @Test
        void updateServerLabels_sendsCorrectBody() {
            testHttp.respondWith(200, UPDATE_SERVER_LABELS_RESPONSE);

            client.updateServerLabels(42, Map.of("env", "prod", "role", "worker"))
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(unit -> assertThat(unit).isNotNull());

            assertThat(capturedRequest.get().method()).isEqualTo("PUT");
            assertThat(capturedRequest.get().uri().toString()).isEqualTo(BASE_URL + "/servers/42");
        }

        @Test
        void rebootServer_callsCorrectEndpoint() {
            testHttp.respondWith(200, REBOOT_ACTION_RESPONSE);

            client.rebootServer(42)
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(unit -> assertThat(unit).isNotNull());

            assertThat(capturedRequest.get().method()).isEqualTo("POST");
            assertThat(capturedRequest.get().uri().toString())
                .isEqualTo(BASE_URL + "/servers/42/actions/reboot");
        }
    }

    @Nested
    class SshKeyOperations {

        @Test
        void createSshKey_success_parsesResponse() {
            testHttp.respondWith(201, CREATE_SSH_KEY_RESPONSE);

            client.createSshKey(SshKey.CreateSshKeyRequest.createSshKeyRequest("my-key", "ssh-ed25519 AAAA..."))
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(HetznerClientTest::assertCreatedSshKey);

            assertThat(capturedRequest.get().method()).isEqualTo("POST");
            assertThat(capturedRequest.get().uri().toString()).isEqualTo(BASE_URL + "/ssh_keys");
            assertAuthorizationHeader();
        }

        @Test
        void deleteSshKey_success_returnsUnit() {
            testHttp.respondWith(200, DELETE_ACTION_RESPONSE);

            client.deleteSshKey(99)
                  .await()
                  .onFailure(cause -> assertThat(cause).isNull())
                  .onSuccess(unit -> assertThat(unit).isNotNull());

            assertThat(capturedRequest.get().method()).isEqualTo("DELETE");
            assertThat(capturedRequest.get().uri().toString()).isEqualTo(BASE_URL + "/ssh_keys/99");
        }
    }

    // --- Assertion helpers ---

    private static void assertCreatedServer(Server server) {
        assertThat(server.id()).isEqualTo(42);
        assertThat(server.name()).isEqualTo("my-server");
        assertThat(server.status()).isEqualTo("initializing");
    }

    private static void assertServerBasicFields(Server server) {
        assertThat(server.id()).isEqualTo(42);
        assertThat(server.name()).isEqualTo("my-server");
    }

    private static void assertSingleServerList(List<Server> servers) {
        assertThat(servers).hasSize(1);
        assertThat(servers.getFirst().id()).isEqualTo(42);
    }

    private static void assertLabeledServerList(List<Server> servers) {
        assertThat(servers).hasSize(1);
        assertThat(servers.getFirst().id()).isEqualTo(42);
        assertThat(servers.getFirst().labels()).containsEntry("aether-cluster", "my-cluster");
    }

    private static void assertNotFoundError(Cause cause) {
        assertThat(cause).isInstanceOf(HetznerError.ApiError.class);
        var apiError = (HetznerError.ApiError) cause;
        assertThat(apiError.statusCode()).isEqualTo(404);
        assertThat(apiError.code()).isEqualTo("not_found");
    }

    private static void assertRateLimitedError(Cause cause) {
        assertThat(cause).isInstanceOf(HetznerError.RateLimited.class);
        var rateLimited = (HetznerError.RateLimited) cause;
        assertThat(rateLimited.retryAfterSeconds()).isEqualTo(30);
    }

    private static void assertServerErrorResponse(Cause cause) {
        assertThat(cause).isInstanceOf(HetznerError.ApiError.class);
        var apiError = (HetznerError.ApiError) cause;
        assertThat(apiError.statusCode()).isEqualTo(500);
    }

    private static void assertCreatedSshKey(SshKey key) {
        assertThat(key.id()).isEqualTo(2323);
        assertThat(key.name()).isEqualTo("my-key");
        assertThat(key.fingerprint()).isEqualTo("b7:2f:30:a0:2f:6c:58:6c:21:04:58:61:ba:06:3b:2f");
    }

    private static void assertSingleLoadBalancerList(List<LoadBalancer> lbs) {
        assertThat(lbs).hasSize(1);
        assertThat(lbs.getFirst().id()).isEqualTo(100);
        assertThat(lbs.getFirst().name()).isEqualTo("my-lb");
    }

    private static void assertLoadBalancerWithIpTarget(LoadBalancer lb) {
        assertThat(lb.id()).isEqualTo(100);
        assertThat(lb.name()).isEqualTo("my-lb");
        assertThat(lb.targets()).hasSize(1);
        assertThat(lb.targets().getFirst().type()).isEqualTo("ip");
        assertThat(lb.targets().getFirst().ip().ip()).isEqualTo("10.0.0.1");
    }

    private void assertAuthorizationHeader() {
        var authHeader = capturedRequest.get().headers().firstValue("Authorization");
        assertThat(authHeader).isPresent().hasValue("Bearer test-token");
    }

    /// Test HTTP operations that captures requests and returns canned responses.
    static final class TestHttpOperations implements HttpOperations {
        private final AtomicReference<HttpRequest> capturedRequest;
        private int responseStatus;
        private String responseBody;
        private Map<String, String> bodiesByUri = Map.of();
        private Function<String, String> bodyFunction;
        private final List<String> requestedUris = new ArrayList<>();

        TestHttpOperations(AtomicReference<HttpRequest> capturedRequest) {
            this.capturedRequest = capturedRequest;
        }

        void respondWith(int status, String body) {
            this.responseStatus = status;
            this.responseBody = body;
        }

        /// Answers each request from the body registered for its full URI (200), or 500 for a URI no one
        /// registered, so a request to an unexpected page fails loudly instead of replaying a canned body.
        void respondByUri(Map<String, String> bodies) {
            this.bodiesByUri = bodies;
        }

        /// Answers every request (200) from a function of its full URI, for endpoints that never end.
        void respondByFunction(Function<String, String> bodyForUri) {
            this.bodyFunction = bodyForUri;
        }

        List<String> requestedUris() {
            return List.copyOf(requestedUris);
        }

        @Override
        public <T> Promise<HttpResult<T>> send(HttpRequest request, BodyHandler<T> handler) {
            capturedRequest.set(request);
            requestedUris.add(request.uri().toString());
            return Promise.success(resultFor(request));
        }

        @SuppressWarnings("unchecked")
        private <T> HttpResult<T> resultFor(HttpRequest request) {
            if (bodyFunction != null) {
                return new HttpResult<>(200, HttpHeaders.of(Map.of(), (a, b) -> true), (T) bodyFunction.apply(request.uri().toString()));
            }

            var byUri = bodiesByUri.get(request.uri().toString());
            var status = bodiesByUri.isEmpty() ? responseStatus : byUri == null ? 500 : 200;
            var body = bodiesByUri.isEmpty() ? responseBody : byUri == null ? ERROR_SERVER_RESPONSE : byUri;

            return new HttpResult<>(status, HttpHeaders.of(Map.of(), (a, b) -> true), (T) body);
        }
    }

    private static void assertPaginationFailureNamesEndpoint(Cause cause) {
        assertThat(cause).isInstanceOf(HetznerError.PaginationFailed.class);
        assertThat(cause.message()).contains("/servers").contains("page");
    }

    // --- JSON fixtures ---

    private static final String CREATE_SERVER_RESPONSE = """
        {
          "server": {
            "id": 42,
            "name": "my-server",
            "status": "initializing",
            "server_type": {"id": 1, "name": "cx11", "description": "CX11", "cores": 1, "memory": 2.0, "disk": 20},
            "image": {"id": 1, "name": "ubuntu-22.04", "description": "Ubuntu 22.04", "os_flavor": "ubuntu"},
            "public_net": {"ipv4": {"ip": "1.2.3.4"}, "ipv6": {"ip": "2001:db8::1"}},
            "private_net": []
          },
          "action": {"id": 1, "command": "create_server", "status": "running", "progress": 0}
        }
        """;

    private static final String GET_SERVER_RESPONSE = """
        {
          "server": {
            "id": 42,
            "name": "my-server",
            "status": "running",
            "server_type": {"id": 1, "name": "cx11", "description": "CX11", "cores": 1, "memory": 2.0, "disk": 20},
            "image": {"id": 1, "name": "ubuntu-22.04", "description": "Ubuntu 22.04", "os_flavor": "ubuntu"},
            "public_net": {"ipv4": {"ip": "1.2.3.4"}, "ipv6": {"ip": "2001:db8::1"}},
            "private_net": []
          }
        }
        """;

    private static final String LIST_SERVERS_RESPONSE = """
        {
          "servers": [
            {
              "id": 42,
              "name": "my-server",
              "status": "running",
              "server_type": {"id": 1, "name": "cx11", "description": "CX11", "cores": 1, "memory": 2.0, "disk": 20},
              "image": {"id": 1, "name": "ubuntu-22.04", "description": "Ubuntu 22.04", "os_flavor": "ubuntu"},
              "public_net": {"ipv4": {"ip": "1.2.3.4"}, "ipv6": {"ip": "2001:db8::1"}},
              "private_net": []
            }
          ]
        }
        """;

    private static final String DELETE_ACTION_RESPONSE = """
        {
          "action": {"id": 1, "command": "delete_server", "status": "running", "progress": 0}
        }
        """;

    /// #3413 P8b hop 2: the status Hetzner documents for a missing server is HTTP 404, with an `error` object
    /// whose `code` is `not_found`; the compute provider maps the STATUS to `InstanceNotFound`, so the claim
    /// this body carries is "the client keeps 404 in `ApiError`" (HetznerError.fromResponse).
    /// [unverified: Hetzner Cloud API documentation text (docs.hetzner.cloud, "Errors"); body and message recalled, hold stays (G18)]
    private static final String ERROR_NOT_FOUND_RESPONSE = """
        {
          "error": {"code": "not_found", "message": "server not found", "details": {}}
        }
        """;

    private static final String RATE_LIMITED_RESPONSE = """
        {
          "error": {"code": "rate_limit_exceeded", "message": "Rate limit exceeded"},
          "retry_after": 30
        }
        """;

    private static final String ERROR_SERVER_RESPONSE = """
        {
          "error": {"code": "server_error", "message": "Internal server error"}
        }
        """;

    private static final String LIST_LOAD_BALANCERS_RESPONSE = """
        {
          "load_balancers": [
            {
              "id": 100,
              "name": "my-lb",
              "load_balancer_type": {"id": 1, "name": "lb11", "description": "LB11"},
              "algorithm": {"type": "round_robin"},
              "targets": []
            }
          ]
        }
        """;

    private static final String CREATE_SSH_KEY_RESPONSE = """
        {
          "ssh_key": {
            "id": 2323,
            "name": "my-key",
            "fingerprint": "b7:2f:30:a0:2f:6c:58:6c:21:04:58:61:ba:06:3b:2f",
            "public_key": "ssh-ed25519 AAAA..."
          }
        }
        """;

    private static final String GET_LOAD_BALANCER_RESPONSE = """
        {
          "load_balancer": {
            "id": 100,
            "name": "my-lb",
            "load_balancer_type": {"id": 1, "name": "lb11", "description": "LB11"},
            "algorithm": {"type": "round_robin"},
            "targets": [
              {
                "type": "ip",
                "ip": {"ip": "10.0.0.1"}
              }
            ]
          }
        }
        """;

    private static final String ADD_TARGET_RESPONSE = """
        {
          "action": {"id": 2, "command": "add_target", "status": "running", "progress": 0}
        }
        """;

    private static final String LIST_SERVERS_WITH_LABELS_RESPONSE = """
        {
          "servers": [
            {
              "id": 42,
              "name": "aether-node-1",
              "status": "running",
              "server_type": {"id": 1, "name": "cx11", "description": "CX11", "cores": 1, "memory": 2.0, "disk": 20},
              "image": {"id": 1, "name": "ubuntu-22.04", "description": "Ubuntu 22.04", "os_flavor": "ubuntu"},
              "public_net": {"ipv4": {"ip": "1.2.3.4"}, "ipv6": {"ip": "2001:db8::1"}},
              "private_net": [],
              "labels": {"aether-cluster": "my-cluster", "role": "worker"}
            }
          ]
        }
        """;

    private static final String UPDATE_SERVER_LABELS_RESPONSE = """
        {
          "server": {
            "id": 42,
            "name": "my-server",
            "status": "running",
            "server_type": {"id": 1, "name": "cx11", "description": "CX11", "cores": 1, "memory": 2.0, "disk": 20},
            "image": {"id": 1, "name": "ubuntu-22.04", "description": "Ubuntu 22.04", "os_flavor": "ubuntu"},
            "public_net": {"ipv4": {"ip": "1.2.3.4"}, "ipv6": {"ip": "2001:db8::1"}},
            "private_net": [],
            "labels": {"env": "prod", "role": "worker"}
          }
        }
        """;

    private static final String REBOOT_ACTION_RESPONSE = """
        {
          "action": {"id": 3, "command": "reboot_server", "status": "running", "progress": 0}
        }
        """;
}
