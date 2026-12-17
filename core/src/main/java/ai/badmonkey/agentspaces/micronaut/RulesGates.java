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
import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.constraints.ConstraintGate;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.peering.node.PeerNode;
import ai.badmonkey.agentspaces.space.replicated.ReplicatedSpace;
import ai.badmonkey.agentspaces.spring.AgentSpacesProperties;
import ai.badmonkey.agentspaces.spring.Authorizers;

import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The rule gate per group for a Micronaut fleet (ISSUE-Constraints FR-10; srad/springai-callback-updates.md SCU-R-01),
 * as the starter's {@code ConstraintGates} and the LangChain4j runtime's gates do it, without Spring's lifecycle: the
 * group's {@code constraints} space (the configured one, or one opened here), the group's other spaces watched, the gate
 * in the group's binder with its required books and a desk-backed approval verifier, its subscriptions renewed on the
 * group's loop, and the {@code rules.gate=true} hint set. Found 2026-12-10 building the model desk: Micronaut bound
 * {@code agentspaces.rules.*} and built no gate.
 */
public final class RulesGates implements AutoCloseable {

    private final Map<String, ConstraintGate> byGroup = new LinkedHashMap<>();
    private final List<ReplicatedSpace> opened = new ArrayList<>();
    private final List<AutoCloseable> renewals = new ArrayList<>();

    public RulesGates(AgentSpaces spaces, AgentSpacesProperties properties, Authorizers authorizers, PeerNode node,
                      PeerIdentity identity, InstantSource clock) {
        String spaceName = properties.getRules().getSpace();
        for (String groupName : spaces.groupNames()) {
            AgentSpaces.GroupContext group = spaces.group(groupName);
            Space constraints;
            if (group.spaceNames().contains(spaceName)) {
                constraints = group.space(spaceName);
            } else {
                ReplicatedSpace space = ReplicatedSpace.builder(group.runtime(), spaceName, identity, "rules")
                        .settleWindow(Duration.ofMillis(150)).clock(clock).build();
                opened.add(space);
                constraints = space;
            }
            ConstraintGate gate = ConstraintGate.attach(constraints, authorizers == null ? null : authorizers.forGroup(groupName),
                    spaceName, clock, identity.peerId().value(), properties.getRules().getCacheKeys());
            properties.getRules().getRequire().forEach(gate::require);
            // srad/springai-callback-updates.md SCU-R-04 and §10.16: a unit that names a desk is judged by that desk's
            // signed decisions, and a unit that names a role by a role holder's; the group's warrants prove roles
            ai.badmonkey.agentspaces.connect.hitl.RuleApprovers.install(gate,
                    () -> group.discovery().find(ai.badmonkey.agentspaces.api.ad.AssetCard.class, c -> true),
                    () -> group.runtime().advertisement().membershipPolicy(),
                    card -> {
                        String deskSpace = ai.badmonkey.agentspaces.connect.hitl.Hitl.spaceOf(card);
                        return group.spaceNames().contains(deskSpace) ? group.space(deskSpace) : null;
                    },
                    () -> group.warrants().map(ai.badmonkey.agentspaces.space.warrants.GroupWarrants::index),
                    identity.peerId(), clock);
            for (String other : group.spaceNames()) {
                if (!other.equals(spaceName)) {
                    gate.watch(other, group.space(other));
                }
            }
            group.binder().constraintGate(gate);
            renewals.add(group.runtime().onDueWall("constraint-gate", clock, gate::renewDue));
            byGroup.put(groupName, gate);
            node.groupHint(group.runtime().id(), "rules.gate", "true");
        }
    }

    /** The gate of a group. */
    public ConstraintGate gate(String groupName) {
        return byGroup.get(groupName);
    }

    @Override
    public void close() {
        for (AutoCloseable r : renewals) {
            try {
                r.close();
            } catch (Exception ignored) {
                // the group left already
            }
        }
        renewals.clear();
        byGroup.values().forEach(ConstraintGate::close);
        byGroup.clear();
        opened.forEach(ReplicatedSpace::close);
        opened.clear();
    }
}
