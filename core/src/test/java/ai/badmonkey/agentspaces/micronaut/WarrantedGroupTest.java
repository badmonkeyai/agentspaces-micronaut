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

import ai.badmonkey.agentspaces.agent.AgentSpaces;
import ai.badmonkey.agentspaces.api.ad.GroupAdvertisement;
import ai.badmonkey.agentspaces.api.space.ConflictStrategyType;
import ai.badmonkey.agentspaces.api.warrants.Permission;
import ai.badmonkey.agentspaces.api.warrants.RoleBook;
import ai.badmonkey.agentspaces.api.warrants.WarrantRules;
import ai.badmonkey.agentspaces.common.codec.CborCodec;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.micronaut.support.Contexts;
import ai.badmonkey.agentspaces.peering.node.GroupFounding;
import ai.badmonkey.agentspaces.peering.node.SignedGroupAdvertisement;
import ai.badmonkey.agentspaces.space.warrants.GroupWarrants;
import io.micronaut.context.ApplicationContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Warranted groups on Micronaut (srad/warrants-parity.md): the factory builds its groups with the starter's own wiring
 * from the same bound properties, so {@code founding-document} and {@code authz.mode: warrants} give the same warrants
 * as on Spring. The founder writes the first book; a member joins and holds the custom role the founder grants it.
 */
class WarrantedGroupTest {

    private static String document(PeerIdentity founder) {
        SignedGroupAdvertisement founding = GroupFounding.found(founder, "it-fleet", GroupAdvertisement.MembershipPolicy.OPEN,
                ConflictStrategyType.LEASE_RACE, GroupAdvertisement.GossipParameters.defaults(), Instant.now(),
                Duration.ofDays(1));
        return Base64.getEncoder().encodeToString(CborCodec.defaultCodec().toBytes(founding));
    }

    private static Map<String, Object> warranted(int port, int seed, String document) {
        Map<String, Object> props = new HashMap<>(Contexts.fleet(port, seed));
        props.remove("agentspaces.groups[0].founding");
        props.put("agentspaces.groups[0].founding-document", document);
        props.put("agentspaces.groups[0].authz.mode", "warrants");
        return props;
    }

    /** The same founding, but not warranted: a peer the founder must refuse. */
    private static Map<String, Object> legacy(int port, int seed, String document) {
        Map<String, Object> props = warranted(port, seed, document);
        props.remove("agentspaces.groups[0].authz.mode");
        return props;
    }

    private static boolean await(Duration within, BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + within.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                return false;
            }
            Thread.sleep(20);
        }
        return true;
    }

    @Test
    @Timeout(90)
    void aWarrantedGroupOnMicronautGivesTheFoundersBookAndGrantsToItsMembers() throws Exception {
        PeerIdentity founder = PeerIdentity.generate();
        PeerIdentity member = PeerIdentity.generate();
        String document = document(founder);
        int founderPort = Contexts.freePort();
        try (ApplicationContext f = ApplicationContext.builder().properties(warranted(founderPort, 0, document))
                .singletons(founder).start();
             ApplicationContext m = ApplicationContext.builder().properties(warranted(Contexts.freePort(), founderPort, document))
                     .singletons(member).start();
             ApplicationContext l = ApplicationContext.builder().properties(legacy(Contexts.freePort(), founderPort, document))
                     .start()) {
            AgentSpaces.GroupContext group = f.getBean(AgentSpaces.class).group("it-fleet");
            GroupWarrants warrants = group.warrants().orElseThrow(() -> new AssertionError("Micronaut made no warrants"));
            assertThat(group.space(WarrantRules.SPACE)).as("the warrants space").isNotNull();
            assertThat(warrants.book()).as("the founder wrote the first book").isPresent();
            assertThat(warrants.officers()).containsExactly(WarrantRules.peerSubject(founder.peerId()));

            warrants.writeBook("guarded", List.of(), Map.of("refund-lead", new RoleBook.CustomRole("approves refunds",
                    List.of(Permission.parse("write tasks own")))), Map.of());
            warrants.grant(WarrantRules.peerSubject(member.peerId()), List.of("refund-lead"), Duration.ofDays(1));

            GroupWarrants mine = m.getBean(AgentSpaces.class).group("it-fleet").warrants().orElseThrow();
            assertThat(await(Duration.ofSeconds(30), () -> mine.roles(member.agent("app")).contains("refund-lead")))
                    .as("the member holds the role on its own replica").isTrue();
            // a peer that joined with the same founding but without authz.mode: warrants, started with the member, is
            // refused (AZ-J-08): the member was admitted and holds its role, and the legacy peer is still not a member
            assertThat(group.runtime().membership().member(m.getBean(PeerIdentity.class).peerId())).isPresent();
            assertThat(group.runtime().membership().member(l.getBean(PeerIdentity.class).peerId()))
                    .as("no wire.authz=1, no admission").isEmpty();
        }
    }

    private static ai.badmonkey.agentspaces.api.warrants.RoleGrant signed(PeerIdentity signer,
            ai.badmonkey.agentspaces.common.id.GroupId group, PeerIdentity to, List<String> roles) {
        Instant now = Instant.now();
        ai.badmonkey.agentspaces.api.warrants.RoleGrant unsigned = new ai.badmonkey.agentspaces.api.warrants.RoleGrant(1, group,
                WarrantRules.peerSubject(to.peerId()), roles, 1, 1,
                new ai.badmonkey.agentspaces.common.hlc.HlcTimestamp(now.toEpochMilli(), 0, signer.peerId().value()), now,
                now.plus(WarrantRules.DEFAULT_GRANT_LIFETIME), signer.peerId(), signer.rawPublicKey(), null);
        return unsigned.withSig(signer.sign(unsigned.signingBytes()));
    }

    /** srad/warrants-parity.md WP-G-01, WP-T-02: a GrantSource bean carries the peer's grants into the group. */
    @Test
    @Timeout(90)
    void aGrantSourceBeanCarriesThePeersGrantsIntoTheGroup() throws Exception {
        PeerIdentity founder = PeerIdentity.generate();
        PeerIdentity member = PeerIdentity.generate();
        String document = document(founder);
        int founderPort = Contexts.freePort();
        try (ApplicationContext f = ApplicationContext.builder().properties(warranted(founderPort, 0, document))
                .singletons(founder).start()) {
            AgentSpaces.GroupContext group = f.getBean(AgentSpaces.class).group("it-fleet");
            var grant = signed(founder, group.runtime().id(), member, List.of("observer"));
            ai.badmonkey.agentspaces.peering.warrants.GrantSource source = groupId -> List.of(grant);
            try (ApplicationContext m = ApplicationContext.builder().properties(warranted(Contexts.freePort(), founderPort, document))
                    .singletons(member, source).start()) {
                assertThat(await(Duration.ofSeconds(30), () -> group.warrants().orElseThrow().roles(member.agent("app"))
                        .contains("observer"))).as("the founder counts the grant the bean carried in the hint").isTrue();
            }
        }
    }
}
