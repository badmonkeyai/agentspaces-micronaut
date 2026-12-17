/*
 * Copyright 2026 Bad Monkey, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.badmonkey.agentspaces.micronaut.assets;

import ai.badmonkey.agentspaces.api.ad.AssetCard;
import ai.badmonkey.agentspaces.common.id.AgentId;
import ai.badmonkey.agentspaces.common.id.GroupId;
import ai.badmonkey.agentspaces.common.id.PeerId;
import ai.badmonkey.agentspaces.connect.AssetProvider;
import ai.badmonkey.agentspaces.connect.DataQueryEntries.Item;
import ai.badmonkey.agentspaces.connect.DataQueryEntries.SchemaRef;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The composite forwards every provider call to the member that described the asset: the text
 * query, the typed query (SPEC §6.1a) and the invocation, in each of its forms (review drift D1).
 */
class CompositeAssetProviderTest {

    private static final GroupId GROUP = GroupId.of("composite-test");
    private static final PeerId ISSUER = PeerId.of("peer-composite");
    private static final SchemaRef SCHEMA = new SchemaRef("https://example.org/claim", "1", "sha256:00");

    @Test
    void aTypedQueryReachesTheMemberThatDescribedTheAsset() {
        Member claims = new Member("claims");
        Member other = new Member("other");
        CompositeAssetProvider composite = new CompositeAssetProvider();
        composite.add(other);
        composite.add(claims);
        composite.describeAssets(GROUP, ISSUER, Instant.now());

        AssetProvider.ItemsResult answer = composite.queryItems("claims", Map.of("region", "north"));

        assertThat(answer).isNotNull();
        assertThat(answer.schema()).isEqualTo(SCHEMA);
        assertThat(answer.items()).extracting(Item::key).containsExactly("claims-1");
        assertThat(claims.calls).containsExactly("queryItems claims {region=north}");
        assertThat(other.calls).isEmpty();
    }

    @Test
    void aTypedQueryForAnAssetNoMemberDescribesAnswersWithTextRows() {
        CompositeAssetProvider composite = new CompositeAssetProvider();
        composite.add(new Member("claims"));
        composite.describeAssets(GROUP, ISSUER, Instant.now());

        assertThat(composite.queryItems("unknown", Map.of())).isNull();
        assertThat(composite.query("unknown", Map.of()).error()).contains("unknown");
    }

    @Test
    void everyInvocationFormReachesTheMemberThatDescribedTheAsset() {
        Member claims = new Member("claims");
        Member other = new Member("other");
        CompositeAssetProvider composite = new CompositeAssetProvider();
        composite.add(other);
        composite.add(claims);
        composite.describeAssets(GROUP, ISSUER, Instant.now());
        PeerId requester = PeerId.of("peer-asker");
        AgentId signer = new AgentId(requester, "asker");

        AssetProvider.InvokeResult four = composite.invoke("claims", "approve", Map.of("key", "1"), "inv-4");
        AssetProvider.InvokeResult five = composite.invoke("claims", "approve", Map.of("key", "2"), "inv-5",
                requester);
        AssetProvider.InvokeResult seven = composite.invoke("claims", "approve", Map.of("key", "3"), "inv-7",
                requester, signer, new byte[] {1});

        assertThat(four.ok()).isTrue();
        assertThat(five.ok()).isTrue();
        assertThat(seven.ok()).isTrue();
        assertThat(seven.item().key()).isEqualTo("3");
        assertThat(claims.calls).containsExactly(
                "invoke claims approve inv-4",
                "invoke claims approve inv-5 by peer-asker",
                "invoke claims approve inv-7 by peer-asker as asker");
        assertThat(other.calls).isEmpty();
    }

    @Test
    void anInvocationForAnAssetNoMemberDescribesIsRefused() {
        CompositeAssetProvider composite = new CompositeAssetProvider();
        composite.add(new Member("claims"));
        composite.describeAssets(GROUP, ISSUER, Instant.now());

        AssetProvider.InvokeResult result = composite.invoke("unknown", "approve", Map.of(), "inv-1",
                PeerId.of("peer-asker"), new AgentId(PeerId.of("peer-asker"), "asker"), null);

        assertThat(result.ok()).isFalse();
        assertThat(result.error()).isEqualTo("unknown-operation");
        assertThat(result.result().get("detail")).contains("unknown");
    }

    /** One member provider that records the calls it receives. */
    private static final class Member implements AssetProvider {

        private final String asset;
        private final List<String> calls = new ArrayList<>();

        Member(String asset) {
            this.asset = asset;
        }

        @Override
        public List<AssetCard> describeAssets(GroupId group, PeerId issuer, Instant now) {
            return List.of(new AssetCard("card-" + asset, issuer, group, now, Duration.ofMinutes(1), asset,
                    "test://" + asset, asset, "table:" + asset, "PT1M", Map.of(), Map.of("mode", "read-only")));
        }

        @Override
        public QueryResult query(String name, Map<String, String> parameters) {
            calls.add("query " + name + " " + parameters);
            return QueryResult.of(List.of(Map.of("key", name + "-1")));
        }

        @Override
        public ItemsResult queryItems(String name, Map<String, String> parameters) {
            calls.add("queryItems " + name + " " + parameters);
            return ItemsResult.of(SCHEMA, List.of(Item.of(name + "-1", Map.of("amount", 12))), null, null);
        }

        @Override
        public InvokeResult invoke(String name, String operation, Map<String, String> params,
                                   String invocationId) {
            calls.add("invoke " + name + " " + operation + " " + invocationId);
            return InvokeResult.of(params);
        }

        @Override
        public InvokeResult invoke(String name, String operation, Map<String, String> params,
                                   String invocationId, PeerId requester) {
            calls.add("invoke " + name + " " + operation + " " + invocationId + " by " + requester);
            return InvokeResult.of(params);
        }

        @Override
        public InvokeResult invoke(String name, String operation, Map<String, String> params,
                                   String invocationId, PeerId requester, AgentId signer, byte[] attestingKey) {
            calls.add("invoke " + name + " " + operation + " " + invocationId + " by " + requester
                    + " as " + signer.localName());
            return InvokeResult.written(params, SCHEMA, Item.of(params.get("key"), Map.of("status", "approved")));
        }
    }
}
