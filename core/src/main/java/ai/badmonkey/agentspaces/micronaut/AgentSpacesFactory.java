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

import ai.badmonkey.agentspaces.agent.AgentIdentityFactory;
import ai.badmonkey.agentspaces.agent.AgentSpaces;
import ai.badmonkey.agentspaces.api.spi.Authorizer;
import ai.badmonkey.agentspaces.api.spi.BeaconLocator;
import ai.badmonkey.agentspaces.api.spi.Embedder;
import ai.badmonkey.agentspaces.api.spi.SchemaRegistry;
import ai.badmonkey.agentspaces.api.spi.Transport;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.micronaut.pdt.PdtStores;
import ai.badmonkey.agentspaces.peering.node.PeerNode;
import ai.badmonkey.agentspaces.runtime.FleetScheduler;
import ai.badmonkey.agentspaces.spring.AgentSpacesAutoConfiguration;
import ai.badmonkey.agentspaces.spring.AgentSpacesProperties;
import ai.badmonkey.agentspaces.spring.Authorizers;
import ai.badmonkey.agentspaces.spring.BootstrapChainFactory;
import ai.badmonkey.agentspaces.spring.DirectiveGates;
import ai.badmonkey.agentspaces.spring.PeerNodeConfigurer;
import ai.badmonkey.agentspaces.spring.PeerNodeCustomizer;
import io.micronaut.context.annotation.Bean;
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Nullable;
import io.micronaut.scheduling.TaskExecutors;
import jakarta.inject.Named;
import jakarta.inject.Singleton;

import java.time.InstantSource;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;

/**
 * The fabric as Micronaut beans. Every bean is built by the Spring starter's
 * own build methods on {@link AgentSpacesAutoConfiguration}, which carry no
 * Spring type in their signatures and run with no Spring on the classpath
 * (the Spring annotations on that class are unresolvable here, and the JVM
 * ignores them). That keeps the transport, TLS, group, space, key-ring, and
 * capability wiring in one place for both frameworks. Each bean yields to an
 * application-supplied one of the same type.
 */
@Factory
@Requires(property = "agentspaces.enabled", notEquals = "false")
public class AgentSpacesFactory {

    private final AgentSpacesAutoConfiguration wiring = new AgentSpacesAutoConfiguration();

    /**
     * The fabric's one time source (srad/agentspaces-event-loop.md EL-C-06), shared by the node and the facade; an
     * application {@link InstantSource} bean replaces it, and only a time source among those reaches the node.
     *
     * @return the time source
     */
    @Singleton
    @Requires(missingBeans = InstantSource.class)
    public ai.badmonkey.agentspaces.common.time.TimeSource agentSpacesClock() {
        return wiring.agentSpacesClock();
    }

    @Singleton
    @Requires(missingBeans = PeerIdentity.class)
    public PeerIdentity agentSpacesIdentity(AgentSpacesProperties properties) {
        return wiring.agentSpacesIdentity(properties);
    }

    /**
     * The node, with the application's seams applied (SRAD DB-C-04, DB-C-05,
     * DB-C-09): every {@link Transport} bean registered by its scheme (the
     * default TCP and TLS transports only where no bean claims the scheme),
     * every {@link PeerNodeCustomizer} applied to the builder before
     * {@code build()}, every {@link PeerNodeConfigurer} after the transports
     * are listening and before any group is joined. Micronaut injects the
     * beans of each type in {@code @Order} order, or an empty list.
     *
     * @param properties   the properties
     * @param identity     the peer identity
     * @param transports   the application's transports
     * @param customizers  the builder hooks
     * @param configurers  the node hooks
     * @param clock        the context's clock: a time source is the node's too (EL-C-06)
     * @return the node
     */
    @Singleton
    @Requires(missingBeans = PeerNode.class)
    public PeerNode agentSpacesNode(AgentSpacesProperties properties, PeerIdentity identity,
                                    List<Transport> transports,
                                    List<PeerNodeCustomizer> customizers,
                                    List<PeerNodeConfigurer> configurers,
                                    InstantSource clock) {
        return wiring.buildNode(properties, identity, transports, customizers, configurers, null, clock);
    }

    @Singleton
    @Requires(missingBeans = Authorizers.class)
    public Authorizers agentSpacesAuthorizers(AgentSpacesProperties properties,
                                              PeerIdentity identity, InstantSource clock) {
        return wiring.agentSpacesAuthorizers(properties, identity, clock);
    }

    @Singleton
    @Requires(missingBeans = Embedder.class)
    public Embedder agentSpacesEmbedder() {
        return wiring.agentSpacesEmbedder();
    }

    @Singleton
    @Requires(missingBeans = AgentIdentityFactory.class)
    public AgentIdentityFactory agentSpacesAgentIdentities(AgentSpacesProperties properties,
                                                           PeerIdentity identity,
                                                           InstantSource clock) {
        return wiring.agentSpacesAgentIdentities(properties, identity, clock);
    }

    /**
     * The shared wiring's holder of the persistent-tree facades (srad/agentspaces-pdt.md PD-C-03; PDT 2 phase 7,
     * P2-X-04): with {@code agentspaces.pdt.enabled=true} the {@link PdtStores} bean is its host, so the wiring builds
     * every group's content swarm over that group's node store, sealed for {@code sealed-nodes}, and the spaces under
     * {@code agentspaces.pdt.spaces} over the holder's deferred seam; the factory's {@code Pdts} adopts each facade
     * into it, which also serves {@code @PdtRef} sites.
     *
     * @param pdtStores the PDT stores, present when the trees are on
     * @return the holder
     */
    @Singleton
    @Requires(missingBeans = ai.badmonkey.agentspaces.spring.Pdts.class)
    public ai.badmonkey.agentspaces.spring.Pdts agentSpacesPdtHolder(@Nullable PdtStores pdtStores) {
        return pdtStores == null
                ? new ai.badmonkey.agentspaces.spring.Pdts()
                : new ai.badmonkey.agentspaces.spring.Pdts(pdtStores, List.of());
    }

    @Singleton
    @Requires(missingBeans = AgentSpaces.class)
    public AgentSpaces agentSpaces(AgentSpacesProperties properties, PeerNode node,
                                   PeerIdentity identity, Authorizers authorizers,
                                   Embedder embedder, InstantSource clock,
                                   AgentIdentityFactory identities,
                                   @Nullable SchemaRegistry schemas,
                                   List<BeaconLocator> locators,
                                   @Nullable BootstrapChainFactory chains,
                                   ai.badmonkey.agentspaces.spring.Pdts pdts,
                                   List<ai.badmonkey.agentspaces.peering.warrants.GrantSource> grantSources) {
        // Issue #16: a SchemaRegistry singleton names the spaces the wiring builds
        // and every card the binder publishes, so an application may name its
        // entry types by an ontology namespace; absent, the default rule.
        // SRAD DB-C-01, DB-C-02, DB-C-09: every BeaconLocator bean (in @Order
        // order) joins the group's chain when it applies to the group; a
        // BootstrapChainFactory bean composes the chain, else the default.
        // srad/agentspaces-pdt.md PD-C-03: with agentspaces.pdt.enabled=true the holder's
        // host is the PdtStores bean, so the shared wiring builds every group's content
        // swarm with a tree store over that group's node store; the Micronaut Pdts
        // attaches its facade to that swarm afterwards and adopts it into the holder.
        // srad/warrants-parity.md WP-G-01: every GrantSource bean (in @Order order) supplies this peer's own role grants
        // for a warranted group before it joins, after the configured authz.grant, as on Spring (AZ-J-02)
        wiring.grantSources(grantSources);
        return wiring.agentSpacesWithRegistry(properties, node, identity, authorizers, embedder,
                clock, identities, schemas, locators,
                chains == null ? BootstrapChainFactory.defaults() : chains, pdts);
    }

    @Singleton
    @Requires(missingBeans = Authorizer.class)
    public Authorizer agentSpacesAuthorizer(Authorizers authorizers, AgentSpaces spaces) {
        return wiring.agentSpacesAuthorizer(authorizers, spaces);
    }

    @Singleton
    @Requires(missingBeans = DirectiveGates.class)
    public DirectiveGates agentSpacesDirectiveGates(Authorizers authorizers, AgentSpaces spaces) {
        return wiring.agentSpacesDirectiveGates(authorizers, spaces);
    }

    /**
     * The rule gate per group when {@code agentspaces.rules.gate=true} (ISSUE-Constraints FR-10;
     * srad/springai-callback-updates.md SCU-R-01): eager, closed with the context. Found 2026-12-10 building the model
     * desk: Micronaut bound {@code agentspaces.rules.*} and built no gate.
     */
    @io.micronaut.context.annotation.Context
    @Bean(preDestroy = "close")
    @Requires(property = "agentspaces.rules.gate", value = "true")
    @Requires(missingBeans = RulesGates.class)
    public RulesGates agentSpacesRulesGates(AgentSpacesProperties properties, AgentSpaces spaces, Authorizers authorizers,
                                            PeerNode node, PeerIdentity identity, InstantSource clock) {
        return new RulesGates(spaces, properties, authorizers, node, identity, clock);
    }

    /** Says so when rule books are required with no gate to require them (review finding 12). */
    @io.micronaut.context.annotation.Context
    @Requires(property = "agentspaces.rules.gate", notEquals = "true")
    public RequiredBooksCheck agentSpacesRequiredBooksCheck(AgentSpacesProperties properties) {
        return new RequiredBooksCheck(properties.getRules().getRequire().keySet());
    }

    /** Logs, once at startup, that required rule books have no gate to require them. */
    public static final class RequiredBooksCheck {
        RequiredBooksCheck(java.util.Set<String> books) {
            if (!books.isEmpty()) {
                System.getLogger(AgentSpacesFactory.class.getName()).log(System.Logger.Level.WARNING,
                        "agentspaces.rules.require names " + books + " but agentspaces.rules.gate is not true: no gate"
                                + " runs, so nothing is required; set agentspaces.rules.gate=true");
            }
        }
    }

    @Singleton
    @Bean
    @Requires(missingBeans = FleetContext.class)
    public FleetContext fleetContext(AgentSpacesProperties properties, MicronautFleetSettings settings,
                                     AgentSpaces spaces, PeerIdentity identity,
                                     Authorizers authorizers) {
        String group = settings.getGroup().isBlank()
                ? firstGroup(properties) : settings.getGroup().trim();
        return new FleetContext(spaces, group, identity, authorizers.forGroup(group));
    }

    /**
     * The scheduler the runtime's participants (the tool catalogue, the model
     * server, the usage publisher) run on: Micronaut's scheduled executor.
     */
    @Singleton
    @Bean(preDestroy = "close")
    @Requires(missingBeans = FleetScheduler.class)
    public FleetScheduler fleetScheduler(@Named(TaskExecutors.SCHEDULED) ExecutorService scheduled, PeerNode node) {
        // §10.35, I-06: the participants' periodic work runs as one-shots on the node's time source
        return (scheduled instanceof ScheduledExecutorService executor
                ? FleetScheduler.over(executor) : FleetScheduler.virtual("agentspaces-micronaut-")).withTime(node.time());
    }

    static String firstGroup(AgentSpacesProperties properties) {
        if (properties.getGroups().isEmpty()) {
            throw new IllegalStateException("agentspaces.groups is empty: configure at least one"
                    + " group (name, founding or join, spaces)");
        }
        return properties.getGroups().get(0).getName();
    }
}
