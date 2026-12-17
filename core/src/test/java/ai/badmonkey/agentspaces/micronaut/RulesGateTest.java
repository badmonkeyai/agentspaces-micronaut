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
import ai.badmonkey.agentspaces.connect.hitl.HitlApprovalVerifier;
import ai.badmonkey.agentspaces.micronaut.support.Contexts;

import io.micronaut.context.ApplicationContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * srad/springai-callback-updates.md SCU-R-01 on Micronaut (found 2026-12-10 building the model desk): with
 * {@code agentspaces.rules.gate=true} a Micronaut fleet runs the rule gate in each group's binder, with the required
 * books and the desk-backed approval verifier; without it, no gate.
 */
class RulesGateTest {

    @Test
    @Timeout(60)
    void theRulesGatePropertyBuildsAGateWithRequiredBooksAndTheVerifier() {
        Map<String, Object> props = new HashMap<>(Contexts.fleet(Contexts.freePort(), 0));
        props.put("agentspaces.rules.gate", "true");
        props.put("agentspaces.rules.require.refunds", "Refund");
        try (ApplicationContext ctx = ApplicationContext.run(props)) {
            RulesGates gates = ctx.getBean(RulesGates.class);
            
            AgentSpaces spaces = ctx.getBean(AgentSpaces.class);
            String group = spaces.groupNames().iterator().next();
            assertThat(spaces.group(group).binder().constraintGate()).isSameAs(gates.gate(group));
            assertThat(gates.gate(group).required()).containsKey("refunds");
            // desks and roles (srad/springai-callback-updates.md §10.16)
            assertThat(gates.gate(group).approvalVerifier()).isInstanceOfSatisfying(
                    ai.badmonkey.agentspaces.constraints.ApprovalVerifier.ByApprover.class, v -> {
                        assertThat(v.desks()).isInstanceOf(HitlApprovalVerifier.class);
                        assertThat(v.roles()).isInstanceOf(ai.badmonkey.agentspaces.connect.hitl.RoleApprovalVerifier.class);
                    });
        }
        try (ApplicationContext ctx = ApplicationContext.run(new HashMap<>(Contexts.fleet(Contexts.freePort(), 0)))) {
            assertThat(ctx.containsBean(RulesGates.class)).isFalse();
        }
    }
}
