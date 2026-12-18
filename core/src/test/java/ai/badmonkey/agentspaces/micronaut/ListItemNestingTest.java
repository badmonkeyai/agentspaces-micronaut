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
import ai.badmonkey.agentspaces.micronaut.support.Contexts;
import io.micronaut.context.ApplicationContext;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * srad/warrants-parity.md WP-B-01, WP-B-02: Micronaut keeps a list item's nested settings as dotted keys; the binding
 * nests them, so a group's {@code authz} and {@code content-key-rotation} bind as they do on Spring, and the expert
 * overrides, whose keys are property names, are left as they are.
 */
class ListItemNestingTest {

    @Test
    void aGroupsNestedSettingsBindFromTheEnvironment() {
        Map<String, Object> props = new HashMap<>(Contexts.fleet(Contexts.freePort(), 0));
        props.put("agentspaces.groups[0].authz.mode", "legacy");
        props.put("agentspaces.groups[0].authz.default-posture", "closed");
        props.put("agentspaces.groups[0].authz.credential-hints[0]", "hint-a");
        props.put("agentspaces.groups[0].authz.credential-hints[1]", "hint-b");
        props.put("agentspaces.groups[0].content-key", java.util.Base64.getEncoder().encodeToString(
                ai.badmonkey.agentspaces.common.crypto.GroupKey.generate().rawBytes()));
        // writer-grace, not rotate-every: this test binds settings and is not a peer allowed to rotate keys
        props.put("agentspaces.groups[0].content-key-rotation.writer-grace", "PT2H");
        props.put("agentspaces.ttl.expert-overrides[agentspaces.relay.path-ttl]", "PT45S");
        try (ApplicationContext ctx = ApplicationContext.run(props)) {
            AgentSpacesProperties bound = ctx.getBean(AgentSpacesProperties.class);
            AgentSpacesProperties.Group group = bound.getGroups().getFirst();
            assertThat(group.getAuthz().getMode()).isEqualTo("legacy");
            assertThat(group.getAuthz().getDefaultPosture()).isEqualTo("closed");
            assertThat(group.getAuthz().getCredentialHints()).containsExactly("hint-a", "hint-b");
            assertThat(group.getContentKeyRotation().getWriterGrace()).isEqualTo(Duration.ofHours(2));
            assertThat(group.getSpaces()).extracting(AgentSpacesProperties.SpaceDef::getName).contains("tasks", "findings");
        }
    }

    /**
     * A group given as a list of maps, as YAML gives it (found by the model desk's warranted run): Micronaut leaves the
     * placeholders inside the list as written, and the binding resolves them as it does a top-level value.
     */
    @Test
    void placeholdersInsideAListOfGroupsResolve() {
        Map<String, Object> props = new HashMap<>();
        props.put("agentspaces.bind", "127.0.0.1:" + Contexts.freePort());
        props.put("modeldesk.posture", "open");
        props.put("agentspaces.groups", List.of(Map.of(
                "name", "it-fleet",
                "founding", "${modeldesk.founding:micronaut-it-fleet-v1}",
                "founding-document", "${modeldesk.founding-document:}",
                "authz", Map.of("mode", "${modeldesk.authz:legacy}", "delegation-keys", List.of("${modeldesk.posture}")),
                "spaces", List.of(Map.of("name", "tasks")))));
        try (ApplicationContext ctx = ApplicationContext.run(props)) {
            AgentSpacesProperties.Group group = ctx.getBean(AgentSpacesProperties.class).getGroups().getFirst();
            assertThat(group.getFounding()).isEqualTo("micronaut-it-fleet-v1");
            assertThat(group.getFoundingDocument()).as("an empty default is empty").isEmpty();
            assertThat(group.getAuthz().getMode()).isEqualTo("legacy");
            assertThat(group.getAuthz().getDelegationKeys()).containsExactly("open");
        }
    }

    @Test
    void onlyMapsInsideListsAreNested() {
        Map<String, Object> group = new LinkedHashMap<>();
        group.put("name", "g");
        group.put("authz.mode", "warrants");
        group.put("authz.delegation-keys[1]", "k1");
        group.put("authz.delegation-keys[0]", "k0");
        Map<String, Object> overrides = new LinkedHashMap<>(Map.of("agentspaces.relay.path-ttl", "PT45S"));
        Map<String, Object> tree = new LinkedHashMap<>();
        tree.put("groups", List.of(group));
        tree.put("ttl", new LinkedHashMap<>(Map.of("expert-overrides", overrides)));

        Map<String, Object> out = FleetConfiguration.withListItemsNested(tree);
        @SuppressWarnings("unchecked")
        Map<String, Object> g = (Map<String, Object>) ((List<?>) out.get("groups")).getFirst();
        assertThat(g).containsEntry("name", "g").containsKey("authz").doesNotContainKey("authz.mode");
        assertThat(g.get("authz")).isEqualTo(Map.of("mode", "warrants", "delegation-keys", List.of("k0", "k1")));
        assertThat(out.get("ttl")).as("WP-B-02: a key that is a property name stays whole")
                .isEqualTo(Map.of("expert-overrides", Map.of("agentspaces.relay.path-ttl", "PT45S")));
    }
}
