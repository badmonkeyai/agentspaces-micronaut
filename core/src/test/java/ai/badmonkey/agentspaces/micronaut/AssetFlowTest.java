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
package ai.badmonkey.agentspaces.micronaut;

import ai.badmonkey.agentspaces.api.ad.AssetCard;
import ai.badmonkey.agentspaces.api.spi.Authorizer;
import ai.badmonkey.agentspaces.connect.DataCard;
import ai.badmonkey.agentspaces.connect.DataQueryClient;
import ai.badmonkey.agentspaces.connect.SchemaCard;
import ai.badmonkey.agentspaces.connect.SchemaCards;
import ai.badmonkey.agentspaces.micronaut.assets.AssetConnectors;
import ai.badmonkey.agentspaces.micronaut.support.Contexts;
import io.micronaut.context.ApplicationContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AssetFlowTest {

    @Test
    @Timeout(120)
    void anAssetProviderBeanIsServedAndQueriedAcrossTheFleet() {
        int seedPort = Contexts.freePort();
        try (ApplicationContext orders = Contexts.run(Contexts.fleet(seedPort, 0), Map.of("test.app", "orders"));
             ApplicationContext analyst = Contexts.run(Contexts.fleet(Contexts.freePort(), seedPort), Map.of())) {
            assertThat(orders.getBean(AssetConnectors.class).runtimes()).containsOnlyKeys("assets-connector");

            FleetContext fleet = analyst.getBean(FleetContext.class);
            assertThat(Contexts.await(Duration.ofSeconds(30), () -> !fleet.group().discovery()
                    .find(AssetCard.class, card -> "orders".equals(card.asset())).isEmpty())).isTrue();
            AssetCard card = fleet.group().discovery().find(AssetCard.class, c -> true).get(0);
            assertThat(card.uri()).isEqualTo("postgres://ops/public.orders");
            assertThat(card.issuer()).isEqualTo(orders.getBean(FleetContext.class).peerId());

            DataQueryClient client = new DataQueryClient(fleet.group().space("data"), "analyst",
                    analyst.getBean(Authorizer.class));
            assertThat(client.fetch("orders", Map.of(), Duration.ofSeconds(30)))
                    .hasValueSatisfying(fetched -> assertThat(fetched.result().rows())
                            .hasSize(2).anySatisfy(row -> assertThat(row).containsEntry("sku", "widget")));
        }
    }

    /** §10.35: the starter's {@code agentspaces.watchdog.connector-hold-limit} reaches the connector Micronaut builds. */
    @Test
    void theConnectorHoldLimitPropertyReachesTheConnector() {
        Map<String, Object> props = Contexts.fleet(Contexts.freePort(), 0);
        props.put("agentspaces.watchdog.connector-hold-limit", "PT5M");
        try (ApplicationContext ctx = Contexts.run(props, Map.of("test.app", "orders"))) {
            assertThat(ctx.getBean(AssetConnectors.class).runtimes().values()).singleElement()
                    .satisfies(r -> assertThat(r.holdLimit()).isEqualTo(Duration.ofMinutes(5)));
        }
    }

    @Test
    void withoutProvidersNothingIsServedAndTheDataSpaceIsNotRequired() {
        Map<String, Object> props = Contexts.fleet(Contexts.freePort(), 0);
        props.remove("agentspaces.groups[0].spaces[2].name");
        props.remove("agentspaces.groups[0].spaces[2].settle-window-millis");
        try (ApplicationContext ctx = Contexts.run(props, Map.of())) {
            assertThat(ctx.getBean(AssetConnectors.class).runtimes()).isEmpty();
        }
    }

    /**
     * srad/a2ui-remix.md D23 (§10.17, owner-approved for the starters): a typed asset's data card names its schema in
     * {@code conformsTo}, and the peer that serves it also publishes the schema card, its issuer in its id, answered by
     * query beside the asset's runtime, so another peer resolves the schema and checks the items with no content swarm.
     */
    @Test
    @Timeout(120)
    void aTypedAssetsSchemaCardIsServedByQueryBesideIt() {
        int seedPort = Contexts.freePort();
        try (ApplicationContext ledger = Contexts.run(Contexts.fleet(seedPort, 0), Map.of("test.app", "typed-ledger"));
             ApplicationContext analyst = Contexts.run(Contexts.fleet(Contexts.freePort(), seedPort), Map.of())) {
            AssetConnectors connectors = ledger.getBean(AssetConnectors.class);
            assertThat(connectors.runtimes()).containsOnlyKeys("assets-connector");
            assertThat(connectors.schemaCards()).isPresent();

            FleetContext fleet = analyst.getBean(FleetContext.class);
            assertThat(Contexts.await(Duration.ofSeconds(30), () -> !fleet.group().discovery()
                    .find(AssetCard.class, c -> "ledger.positions".equals(c.asset())).isEmpty())).isTrue();
            AssetCard card = fleet.group().discovery().find(AssetCard.class, c -> "ledger.positions".equals(c.asset())).get(0);
            DataCard dataCard = DataCard.of(card);
            assertThat(dataCard.typed()).isTrue();
            assertThat(dataCard.conformsTo()).hasSize(1);

            DataQueryClient client = new DataQueryClient(fleet.group().space("data"), "analyst");
            DataQueryClient.Fetched fetched = client.items(card, Map.of(), Duration.ofSeconds(30)).orElseThrow();
            assertThat(fetched.result().typed()).isTrue();
            assertThat(fetched.items()).hasSize(2);

            assertThat(Contexts.await(Duration.ofSeconds(30), () -> !fleet.group().discovery()
                    .find(AssetCard.class, c -> fetched.result().schema().shape().equals(c.shape())).isEmpty()))
                    .as("the schema card the ledger's peer publishes").isTrue();
            SchemaCards schemas = new SchemaCards(fleet.group().discovery(), SchemaCards.Fetcher.none(),
                    SchemaCards.Querier.of(new DataQueryClient(fleet.group().space("data"), "schema-reader"), Duration.ofSeconds(30)));
            SchemaCards.Resolved resolved = schemas.resolve(fetched.result().schema()).orElseThrow();
            assertThat(resolved.card().servedByQuery()).isTrue();
            assertThat(resolved.card().card().id()).endsWith("~" + card.issuer().value());
            assertThat(schemas.check(fetched.result(), dataCard, card.issuer())).as("the items hold against the queried schema").isEmpty();
            assertThat(schemas.rendering(resolved, SchemaCard.MALLI)).hasValueSatisfying(m -> assertThat(m).startsWith("[:map").contains(":lots"));
        }
    }
}
