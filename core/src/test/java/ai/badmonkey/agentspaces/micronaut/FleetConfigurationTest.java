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

import ai.badmonkey.agentspaces.spring.AgentSpacesProperties;
import io.micronaut.context.ApplicationContext;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FleetConfigurationTest {

    /** A port nobody holds: a fixed one collides with whatever else runs on the machine (a portal on 7500). */
    private static int freePort() {
        return ai.badmonkey.agentspaces.test.Ports.free(); // the shared allocator never repeats a port in a run (§10.5)
    }

    @Test
    void bindsTheSpringStarterPropertySetFromTheEnvironment() {
        int port = freePort();
        try (ApplicationContext ctx = ApplicationContext.run(Map.of(
                "agentspaces.bind", "127.0.0.1:" + port,
                "agentspaces.tick-millis", "200",
                "agentspaces.groups[0].name", "it-fleet",
                "agentspaces.groups[0].founding", "it-fleet-v1",
                "agentspaces.groups[0].seeds[0]", "hq.example:7500",
                "agentspaces.groups[0].spaces[0].name", "tasks",
                "agentspaces.groups[0].spaces[1].name", "findings",
                "agentspaces.groups[0].spaces[1].settle-window-millis", "100",
                "agentspaces.security.profile", "dev-local",
                "agentspaces.security.grants.raft-voter[0]", "peer:abc"))) {
            AgentSpacesProperties p = ctx.getBean(AgentSpacesProperties.class);
            assertThat(p.getBind()).isEqualTo("127.0.0.1:" + port);
            assertThat(p.getTickMillis()).isEqualTo(200);
            assertThat(p.getGroups()).hasSize(1);
            AgentSpacesProperties.Group group = p.getGroups().get(0);
            assertThat(group.getName()).isEqualTo("it-fleet");
            assertThat(group.getFounding()).isEqualTo("it-fleet-v1");
            assertThat(group.getSeeds()).containsExactly("hq.example:7500");
            assertThat(group.getSpaces()).extracting(AgentSpacesProperties.SpaceDef::getName)
                    .containsExactly("tasks", "findings");
            assertThat(group.getSpaces().get(1).getSettleWindowMillis()).isEqualTo(100);
            assertThat(group.getSpaces().get(0).getSettleWindowMillis()).isEqualTo(200); // default kept
            assertThat(p.getSecurity().getProfile()).isEqualTo("dev-local");
            assertThat(p.getSecurity().getGrants().getRaftVoter()).containsExactly("peer:abc");
            // Untouched sections keep the POJO defaults.
            assertThat(p.getCardRefreshMillis()).isEqualTo(300_000);
            assertThat(p.getCapabilities().isVote()).isTrue();
        }
    }

    /**
     * srad/agentspaces-event-loop.md EL-E-04, audit I-09: an expert override names a property, a key with dots; both
     * the bracketed form and the dotted form reach the TTL floor as the one flat key, as under Spring. Both orders of
     * one source: with the dotted form first, Micronaut's nested tree drops it when the bracketed form replaces the
     * map, which the binding puts back from the source's own keys (phase-6 gate; {@code Map.of}'s salted order made
     * this pass or fail by run).
     */
    @Test
    void expertOverridesWithDottedKeysBindFromTheEnvironment() {
        for (boolean dottedFirst : new boolean[] {false, true}) {
            Map<String, Object> source = new java.util.LinkedHashMap<>();
            source.put("agentspaces.bind", "127.0.0.1:" + freePort());
            source.put("agentspaces.groups[0].name", "it-fleet");
            source.put("agentspaces.groups[0].founding", "it-fleet-v1");
            source.put("agentspaces.ttl.strict", "true");
            if (dottedFirst) {
                source.put("agentspaces.ttl.expert-overrides.agentspaces.relay.peer-ttl", "lab LAN too");
            }
            source.put("agentspaces.ttl.expert-overrides[agentspaces.relay.path-ttl]", "lab LAN");
            if (!dottedFirst) {
                source.put("agentspaces.ttl.expert-overrides.agentspaces.relay.peer-ttl", "lab LAN too");
            }
            try (ApplicationContext ctx = ApplicationContext.run(source)) {
                AgentSpacesProperties p = ctx.getBean(AgentSpacesProperties.class);
                assertThat(p.getTtl().isStrict()).isTrue();
                assertThat(p.getTtl().getExpertOverrides()).as("dotted form first: %s", dottedFirst)
                        .containsEntry("agentspaces.relay.path-ttl", "lab LAN")
                        .containsEntry("agentspaces.relay.peer-ttl", "lab LAN too")
                        .hasSize(2);
            }
        }
    }

    @Test
    void bindsDurationsInIsoAndSpringShortForms() {
        AgentSpacesProperties p = FleetConfiguration.bind(Map.of(
                "identity", Map.of("agent-certificate-ttl", "PT2H"),
                "transport", Map.of("tls", Map.of("crl-refresh", "90s")),
                "groups", List.of(Map.of("name", "g",
                        "content-key-rotation", Map.of("rotate-every", "1d", "writer-grace", "250ms")))));
        assertThat(p.getIdentity().getAgentCertificateTtl()).isEqualTo(Duration.ofHours(2));
        assertThat(p.getTransport().getTls().getCrlRefresh()).isEqualTo(Duration.ofSeconds(90));
        assertThat(p.getGroups().get(0).getContentKeyRotation().getRotateEvery())
                .isEqualTo(Duration.ofDays(1));
        assertThat(p.getGroups().get(0).getContentKeyRotation().getWriterGrace())
                .isEqualTo(Duration.ofMillis(250));
    }

    @Test
    void rejectsUnknownKeysSoTyposSurfaceAtStartup() {
        assertThatThrownBy(() -> FleetConfiguration.bind(Map.of("tick-milis", "5")))
                .hasMessageContaining("tick-milis");
    }

    @Test
    void theBlocksOtherProjectsBindAreDroppedBeforeTheConversion() {
        // agentspaces-bootstrap, -beacon, and -social bind these themselves (SRAD §6.5);
        // Boot ignores them in the starter, and so must this host's binding.
        AgentSpacesProperties p = FleetConfiguration.bind(Map.of(
                "bind", "127.0.0.1:7500",
                "bootstrap", Map.of("domain", "corp.example", "order", List.of("seeds", "dns-srv")),
                "beacon", Map.of("enabled", "true"),
                "social", Map.of("default-beacon", "x"),
                "groups", List.of(Map.of("name", "g", "founding", "g-v1",
                        "bootstrap", Map.of("dns-srv", "_aspace._tcp.x"),
                        "bootstrap.timeout", "PT2S",          // the flattened form inside a list element
                        "social", Map.of("create", "true")))));
        assertThat(p.getBind()).isEqualTo("127.0.0.1:7500");
        assertThat(p.getGroups()).extracting(AgentSpacesProperties.Group::getName).containsExactly("g");
        assertThat(p.getGroups().get(0).getFounding()).isEqualTo("g-v1");
    }

    /** The deployer hands a package its switches as AGENTSPACES_* variables; Micronaut spells each in every way, and only the one the runtime knows stays. */
    @Test
    void theEnvironmentsSpellingsOfAVariableAreDroppedButTheOneThatBindsStays() {
        Map<String, Object> tree = new java.util.LinkedHashMap<>();
        tree.put("flows", new java.util.LinkedHashMap<>(Map.of("reconcile", "true")));
        tree.put("flows-reconcile", "true");
        tree.put("rules", new java.util.LinkedHashMap<>(Map.of("gate", "true")));
        tree.put("rules-gate", "true");
        tree.put("security", new java.util.LinkedHashMap<>(Map.of("profile", "dev-local")));
        tree.put("security-profile", "dev-local");
        tree.put("tick", new java.util.LinkedHashMap<>(Map.of("millis", "150")));
        tree.put("tick-millis", "150");
        tree.put("bind", "127.0.0.1:7701");
        tree.put("seeds", "127.0.0.1:7700");      // a group's setting the deployer hands over; the yaml reads it as ${AGENTSPACES_SEEDS:}
        tree.put("founding", "fleet-v1");
        Map<String, String> env = Map.of("AGENTSPACES_FLOWS_RECONCILE", "true", "AGENTSPACES_RULES_GATE", "true",
                "AGENTSPACES_SECURITY_PROFILE", "dev-local", "AGENTSPACES_TICK_MILLIS", "150", "AGENTSPACES_BIND", "127.0.0.1:7701",
                "AGENTSPACES_SEEDS", "127.0.0.1:7700", "AGENTSPACES_FOUNDING", "fleet-v1");
        Map<String, Object> cleaned = FleetConfiguration.withoutEnvironmentVariants(tree, env);
        assertThat(cleaned).doesNotContainKeys("flows-reconcile", "rules-gate", "security-profile", "tick", "seeds", "founding")
                .containsKeys("flows", "rules", "security", "tick-millis", "bind");
        AgentSpacesProperties p = FleetConfiguration.bind(cleaned);
        assertThat(p.getFlows().isReconcile()).isTrue();
        assertThat(p.getRules().isGate()).isTrue();
        // srad/springai-callback-updates.md SCU-R-01: the required books bind from a Micronaut tree
        Map<String, Object> rules = new java.util.LinkedHashMap<>(Map.of("gate", "true",
                "require", new java.util.LinkedHashMap<>(Map.of("refunds", List.of("ai.example.Refund", "Payout")))));
        Map<String, Object> withRules = new java.util.LinkedHashMap<>(cleaned);
        withRules.put("rules", rules);
        assertThat(FleetConfiguration.bind(withRules).getRules().getRequire())
                .containsEntry("refunds", List.of("ai.example.Refund", "Payout"));
        assertThat(p.getSecurity().getProfile()).isEqualTo("dev-local");
        assertThat(p.getTickMillis()).isEqualTo(150);
        // a typo the environment did not produce still surfaces
        assertThatThrownBy(() -> FleetConfiguration.bind(FleetConfiguration.withoutEnvironmentVariants(Map.of("tick-milis", "5"), env)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(FleetConfiguration.spellings(new String[]{"a", "b", "c"})).hasSize(4).contains(List.of("a", "b", "c"), List.of("a-b-c"), List.of("a-b", "c"), List.of("a", "b-c"));
    }

    @Test
    void theReplicationBlocksBindAndTheirEnvironmentSpellingsResolveToTheOneKey() {
        // srad/replication-by-entry.md appendix D (RE-L-04): the two strict map-valued blocks bind from YAML,
        // and the spellings Micronaut makes of AGENTSPACES_GOSSIP_AUDIT_BUDGET leave only gossip.audit-budget,
        // so the starter's strict check passes on a deployer's environment.
        AgentSpacesProperties yaml = FleetConfiguration.bind(Map.of(
                "gossip", Map.of("audit", false, "audit-sessions", 2, "audit-budget", 65536, "probe-hash-streams", 16),
                "space", Map.of("horizon", "legacy", "renew-shortening-log", false)));
        yaml.refuseUnknownKeys();
        assertThat(yaml.audit()).isFalse();
        assertThat(yaml.auditSessions()).isEqualTo(2);
        assertThat(yaml.auditBudget()).isEqualTo(65536L);
        assertThat(yaml.probeHashStreams()).isEqualTo(16);
        assertThat(yaml.horizonPerEntry()).isFalse();
        assertThat(yaml.renewShorteningLog()).isFalse();

        Map<String, Object> tree = new java.util.LinkedHashMap<>();
        Map<String, Object> gossip = new java.util.LinkedHashMap<>();
        gossip.put("audit", new java.util.LinkedHashMap<>(Map.of("budget", "65536")));
        gossip.put("audit-budget", "65536");
        tree.put("gossip", gossip);
        tree.put("gossip-audit", new java.util.LinkedHashMap<>(Map.of("budget", "65536")));
        tree.put("gossip-audit-budget", "65536");
        Map<String, Object> space = new java.util.LinkedHashMap<>();
        space.put("renew", new java.util.LinkedHashMap<>(Map.of("shortening-log", "false",
                "shortening", new java.util.LinkedHashMap<>(Map.of("log", "false")))));
        space.put("renew-shortening", new java.util.LinkedHashMap<>(Map.of("log", "false")));
        space.put("renew-shortening-log", "false");
        tree.put("space", space);
        tree.put("space-renew-shortening-log", "false");
        Map<String, Object> cleaned = FleetConfiguration.withoutEnvironmentVariants(tree, Map.of(
                "AGENTSPACES_GOSSIP_AUDIT_BUDGET", "65536", "AGENTSPACES_SPACE_RENEW_SHORTENING_LOG", "false"));
        assertThat(cleaned).containsOnlyKeys("gossip", "space");
        assertThat(new java.util.ArrayList<Object>(((Map<?, ?>) cleaned.get("gossip")).keySet())).containsExactly("audit-budget");
        assertThat(new java.util.ArrayList<Object>(((Map<?, ?>) cleaned.get("space")).keySet()))
                .containsExactly("renew-shortening-log");
        AgentSpacesProperties env = FleetConfiguration.bind(cleaned);
        env.refuseUnknownKeys();
        assertThat(env.auditBudget()).isEqualTo(65536L);
        assertThat(env.renewShorteningLog()).isFalse();
        assertThat(env.audit()).as("audit stays on by default").isTrue();
        assertThat(env.horizonPerEntry()).as("the per-entry horizon stays on by default").isTrue();
    }

    @Test
    void anEmptySubtreeIsTheDefaults() {
        AgentSpacesProperties p = FleetConfiguration.bind(Map.of());
        assertThat(p.getGroups()).isEmpty();
        assertThat(p.getSecurity().getProfile()).isEqualTo("mtls");
    }
}
