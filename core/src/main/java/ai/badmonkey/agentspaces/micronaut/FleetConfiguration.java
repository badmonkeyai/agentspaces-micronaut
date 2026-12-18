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
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Requires;
import ai.badmonkey.agentspaces.runtime.PropertiesLoader;
import io.micronaut.context.env.Environment;
import jakarta.inject.Singleton;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Binds the {@code agentspaces.*} subtree of the Micronaut environment into
 * the Spring starter's {@link AgentSpacesProperties}, so one YAML fragment
 * configures a peer under either framework. Micronaut can only bind
 * configuration into classes it compiled, and the POJO lives in the published
 * autoconfigure jar, so the binding is a Jackson conversion of the nested map
 * the environment already holds: kebab-case keys to the POJO's camel-case
 * setters, lists of maps to the nested group and space definitions, and
 * durations in either ISO-8601 ({@code PT5M}) or Spring's short form
 * ({@code 5m}, {@code 250ms}, {@code 2h}, {@code 1d}).
 */
@Factory
@Requires(property = "agentspaces.enabled", notEquals = "false")
public class FleetConfiguration {

    /**
     * The bound properties, as the Spring starter would see them.
     *
     * @param environment the Micronaut environment
     * @return the properties
     */
    @Singleton
    @Requires(missingBeans = AgentSpacesProperties.class)
    public AgentSpacesProperties agentSpacesProperties(Environment environment) {
        @SuppressWarnings("unchecked")
        Map<String, Object> tree = environment.getProperty("agentspaces", Map.class)
                .map(m -> (Map<String, Object>) m).orElse(Map.of());
        tree = withExpertOverridesFrom(tree, environment.getPropertySources());
        tree = withPlaceholdersResolved(tree, environment.getPlaceholderResolver());
        return bind(withoutEnvironmentVariants(tree, System.getenv()));
    }

    private static final String OVERRIDES = "agentspaces.ttl.expert-overrides";

    /**
     * Puts back the expert overrides (srad/agentspaces-event-loop.md EL-E-04) that Micronaut's nested tree lost. A key
     * of {@code ttl.expert-overrides} is itself a property name, written bracketed ({@code [agentspaces.relay.path-ttl]})
     * or dotted. When one property source holds both forms and the dotted one comes first, the environment replaces
     * the whole {@code expert-overrides} map with the bracketed one, and the dotted override is gone (phase-6 gate,
     * 2026-11-23). Each source's own keys still name it, so every override a source holds and the tree lacks is added
     * as the one flat key Spring would bind, the source of highest precedence first. An override the tree holds is
     * never changed.
     *
     * @param tree    the {@code agentspaces} subtree as the environment nested it
     * @param sources the environment's property sources
     * @return the tree, with every override any source names
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> withExpertOverridesFrom(Map<String, Object> tree,
            java.util.Collection<io.micronaut.context.env.PropertySource> sources) {
        Map<String, Object> named = new LinkedHashMap<>();
        List<io.micronaut.context.env.PropertySource> byPrecedence = new ArrayList<>(sources);
        byPrecedence.sort(java.util.Comparator.comparingInt(io.micronaut.context.env.PropertySource::getOrder)
                .reversed());
        for (io.micronaut.context.env.PropertySource source : byPrecedence) {
            for (String key : source) {
                if (!key.startsWith(OVERRIDES)) {
                    continue;
                }
                String rest = key.substring(OVERRIDES.length());
                if (rest.startsWith("[") && rest.endsWith("]")) {
                    rest = rest.substring(1, rest.length() - 1);
                } else if (rest.startsWith(".") && rest.length() > 1) {
                    rest = rest.substring(1);
                } else {
                    continue;
                }
                Object value = source.get(key);
                if (value != null && !(value instanceof Map)) {
                    named.putIfAbsent(rest, value);
                }
            }
        }
        if (named.isEmpty()) {
            return tree;
        }
        Map<String, Object> copy = deepCopy(tree);
        Map<String, Object> ttl = (Map<String, Object>) copy.computeIfAbsent("ttl", k -> new LinkedHashMap<>());
        Object held = ttl.get("expert-overrides");
        Map<String, Object> overrides = held instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
        ttl.put("expert-overrides", overrides);
        Set<String> present = new java.util.HashSet<>();
        flatKeys("", overrides, present);
        named.forEach((key, value) -> {
            if (!present.contains(key)) {
                overrides.put(key, value);
            }
        });
        return copy;
    }

    @SuppressWarnings("unchecked")
    private static void flatKeys(String prefix, Map<String, Object> map, Set<String> into) {
        map.forEach((k, v) -> {
            String key = String.valueOf(k);
            if (key.startsWith("[") && key.endsWith("]")) {
                key = key.substring(1, key.length() - 1);
            }
            String full = prefix.isEmpty() ? key : prefix + "." + key;
            if (v instanceof Map<?, ?> nested) {
                flatKeys(full, (Map<String, Object>) nested, into);
            } else {
                into.add(full);
            }
        });
    }

    /**
     * Micronaut expands an environment variable such as {@code AGENTSPACES_FLOWS_RECONCILE} into every
     * dotted-and-hyphenated spelling ({@code flows.reconcile}, {@code flows-reconcile}), and only one of them is
     * a property the runtime knows; the others would be refused as unknown keys. For each {@code AGENTSPACES_*}
     * variable this tries each spelling the tree carries on its own and drops the ones the binding refuses, so a
     * deployer that hands a package its join and its switches as environment (the Bad Monkey console does) starts
     * the peer. A key the environment did not produce is never dropped, so a typo in a file still surfaces.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> withoutEnvironmentVariants(Map<String, Object> tree, Map<String, String> env) {
        Map<String, Object> copy = deepCopy(tree);
        for (String name : env.keySet()) {
            if (!name.startsWith("AGENTSPACES_") || name.length() <= "AGENTSPACES_".length()) {
                continue;
            }
            // one segment too: AGENTSPACES_SEEDS lands as a top-level `seeds` the runtime binds under a group, never here
            String[] segments = name.substring("AGENTSPACES_".length()).toLowerCase(java.util.Locale.ROOT).split("_");
            for (List<String> path : spellings(segments)) {
                Object value = valueAt(copy, path);
                if (value == null) {
                    continue;
                }
                try {
                    PropertiesLoader.map(withoutForeignBlocks(treeOf(path, value)));
                } catch (RuntimeException refused) {
                    remove(copy, path);
                }
            }
        }
        return copy;
    }

    /** Every way to spell the segments as a path: each gap joins with a hyphen (one key) or a dot (a nested key). */
    static List<List<String>> spellings(String[] segments) {
        List<List<String>> out = new ArrayList<>();
        int gaps = segments.length - 1;
        for (int mask = 0; mask < (1 << gaps); mask++) {
            List<String> path = new ArrayList<>();
            StringBuilder current = new StringBuilder(segments[0]);
            for (int i = 0; i < gaps; i++) {
                if ((mask & (1 << i)) != 0) {
                    current.append('-').append(segments[i + 1]);
                } else {
                    path.add(current.toString());
                    current = new StringBuilder(segments[i + 1]);
                }
            }
            path.add(current.toString());
            out.add(path);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Object valueAt(Map<String, Object> tree, List<String> path) {
        Object node = tree;
        for (String key : path) {
            if (!(node instanceof Map<?, ?> map) || !map.containsKey(key)) {
                return null;
            }
            node = ((Map<String, Object>) map).get(key);
        }
        return node;
    }

    private static Map<String, Object> treeOf(List<String> path, Object value) {
        Map<String, Object> root = new LinkedHashMap<>();
        Map<String, Object> current = root;
        for (int i = 0; i < path.size() - 1; i++) {
            Map<String, Object> next = new LinkedHashMap<>();
            current.put(path.get(i), next);
            current = next;
        }
        current.put(path.get(path.size() - 1), value);
        return root;
    }

    @SuppressWarnings("unchecked")
    private static void remove(Map<String, Object> tree, List<String> path) {
        Map<String, Object> current = tree;
        for (int i = 0; i < path.size() - 1; i++) {
            Object next = current.get(path.get(i));
            if (!(next instanceof Map<?, ?>)) {
                return;
            }
            current = (Map<String, Object>) next;
        }
        current.remove(path.get(path.size() - 1));
        // an emptied nested block goes too, so a block the environment alone created leaves no trace
        if (path.size() > 1 && current.isEmpty()) {
            remove(tree, path.subList(0, path.size() - 1));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopy(Map<String, Object> tree) {
        Map<String, Object> copy = new LinkedHashMap<>();
        tree.forEach((k, v) -> copy.put(k, v instanceof Map<?, ?> m ? deepCopy((Map<String, Object>) m) : v));
        return copy;
    }

    /**
     * Binds a nested map (kebab-case keys, lists for repeated sections) into
     * the properties POJO. Indexed keys ({@code groups[0]}) that Micronaut
     * keeps beside the list form are dropped, since the list carries them.
     *
     * @param tree the {@code agentspaces} subtree
     * @return the bound properties
     */
    public static AgentSpacesProperties bind(Map<String, Object> tree) {
        // The runtime's binding: the same conversion, in the artifact every host shares.
        return PropertiesLoader.map(withoutForeignBlocks(withListItemsNested(tree)));
    }

    /**
     * Resolves the placeholders left in the tree (srad/warrants-parity.md WP-B-01, found by the model desk's warranted
     * run). Micronaut resolves {@code ${...}} in a value it reads by its own key, but the subtree read as one map keeps
     * the values inside list items as written, so {@code groups[0].founding: ${modeldesk.founding:model-desk-v1}} reached
     * the binder literally. Each string with a placeholder is resolved as Micronaut resolves a single property; one it
     * cannot resolve is left as it is, so the binder's own error still names it.
     *
     * @param tree     the {@code agentspaces} subtree
     * @param resolver the environment's placeholder resolver
     * @return the tree with every resolvable placeholder resolved
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> withPlaceholdersResolved(Map<String, Object> tree,
            io.micronaut.context.env.PropertyPlaceholderResolver resolver) {
        return (Map<String, Object>) resolved(tree, resolver);
    }

    private static Object resolved(Object value, io.micronaut.context.env.PropertyPlaceholderResolver resolver) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            map.forEach((k, v) -> out.put(String.valueOf(k), resolved(v, resolver)));
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(resolved(item, resolver));
            }
            return out;
        }
        if (value instanceof String text && text.contains("${")) {
            try {
                return resolver.resolveRequiredPlaceholders(text);
            } catch (RuntimeException unresolvable) {
                return text;
            }
        }
        return value;
    }

    /**
     * Nests the dotted keys of every map inside a list (srad/warrants-parity.md WP-B-01). Micronaut's environment nests
     * a property tree only down to list items, so a group under {@code groups[0]} keeps its nested settings as dotted
     * keys ({@code authz.mode}, {@code authz.credential-hints[0]}, {@code content-key-rotation.rotate-every}), which the
     * strict binder refuses: a warranted group could not be configured. An indexed segment becomes a list. Maps outside
     * lists stay as the environment nested them, so the expert overrides, whose keys are property names, are untouched
     * (WP-B-02).
     *
     * @param tree the {@code agentspaces} subtree as the environment nested it
     * @return the tree with every list item fully nested
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> withListItemsNested(Map<String, Object> tree) {
        return (Map<String, Object>) nested(tree, false);
    }

    @SuppressWarnings("unchecked")
    private static Object nested(Object value, boolean listItem) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = String.valueOf(e.getKey());
                Object v = nested(e.getValue(), false);
                if (listItem && key.contains(".") && !key.startsWith("[")) {
                    putPath(out, key.split("\\."), 0, v);
                } else {
                    merge(out, key, v);
                }
            }
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(nested(item, true));
            }
            return out;
        }
        return value;
    }

    private static final java.util.regex.Pattern INDEXED = java.util.regex.Pattern.compile("(.+)\\[(\\d+)]");

    /** Puts {@code value} at {@code segments[at..]} under {@code into}; {@code name[i]} is element i of list {@code name}. */
    @SuppressWarnings("unchecked")
    private static void putPath(Map<String, Object> into, String[] segments, int at, Object value) {
        String segment = segments[at];
        boolean last = at == segments.length - 1;
        java.util.regex.Matcher m = INDEXED.matcher(segment);
        if (m.matches()) {
            List<Object> list = into.get(m.group(1)) instanceof List<?> l ? (List<Object>) l : new ArrayList<>();
            into.put(m.group(1), list);
            int index = Integer.parseInt(m.group(2));
            while (list.size() <= index) {
                list.add(last ? null : new LinkedHashMap<String, Object>());
            }
            if (last) {
                list.set(index, value);
            } else {
                Map<String, Object> child = list.get(index) instanceof Map<?, ?> c ? (Map<String, Object>) c : new LinkedHashMap<>();
                list.set(index, child);
                putPath(child, segments, at + 1, value);
            }
            return;
        }
        if (last) {
            merge(into, segment, value);
            return;
        }
        Map<String, Object> child = into.get(segment) instanceof Map<?, ?> c ? (Map<String, Object>) c : new LinkedHashMap<>();
        into.put(segment, child);
        putPath(child, segments, at + 1, value);
    }

    /** Merges a value into a map: maps key by key, lists element by element, anything else replaced. */
    @SuppressWarnings("unchecked")
    private static void merge(Map<String, Object> into, String key, Object value) {
        Object held = into.get(key);
        if (held instanceof Map<?, ?> a && value instanceof Map<?, ?> b) {
            Map<String, Object> target = (Map<String, Object>) a;
            ((Map<String, Object>) b).forEach((k, v) -> merge(target, k, v));
        } else if (held instanceof List<?> a && value instanceof List<?> b) {
            List<Object> target = (List<Object>) a;
            for (int i = 0; i < b.size(); i++) {
                Object v = b.get(i);
                if (i < target.size() && target.get(i) instanceof Map<?, ?> t && v instanceof Map<?, ?> w) {
                    ((Map<String, Object>) w).forEach((k, x) -> merge((Map<String, Object>) t, k, x));
                } else if (i < target.size()) {
                    target.set(i, v);
                } else {
                    target.add(v);
                }
            }
        } else {
            into.put(key, value);
        }
    }

    /**
     * The blocks of the {@code agentspaces} tree that other root projects bind
     * (SRAD discovery-bootstrap-customization §6.5): {@code bootstrap},
     * {@code beacon}, and {@code social} fleet-wide, {@code bootstrap} and
     * {@code social} per group, and {@code pdt}, which this project binds
     * itself in {@link ai.badmonkey.agentspaces.micronaut.pdt.PdtSettings}
     * (srad/agentspaces-pdt.md PD-C-03). The Spring starter ignores them because
     * Boot ignores unknown keys; the runtime's binding rejects unknown keys, so
     * they are dropped here before the conversion.
     */
    static final Set<String> FOREIGN_BLOCKS = Set.of("bootstrap", "beacon", "social", "pdt");

    static final Set<String> FOREIGN_GROUP_BLOCKS = Set.of("bootstrap", "social");

    @SuppressWarnings("unchecked")
    static Map<String, Object> withoutForeignBlocks(Map<String, Object> tree) {
        Map<String, Object> copy = withoutBlocks(tree, FOREIGN_BLOCKS);
        if (copy.get("groups") instanceof List<?> groups) {
            List<Object> cleaned = new ArrayList<>(groups.size());
            for (Object group : groups) {
                cleaned.add(group instanceof Map<?, ?> map
                        ? withoutBlocks((Map<String, Object>) map, FOREIGN_GROUP_BLOCKS) : group);
            }
            copy.put("groups", cleaned);
        }
        return copy;
    }

    /**
     * Drops the named blocks, whether nested ({@code bootstrap: {...}}) or
     * flattened as dotted keys ({@code bootstrap.dns-srv}), which is how the
     * environment presents a block inside a list element.
     */
    private static Map<String, Object> withoutBlocks(Map<String, Object> map, Set<String> blocks) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            String key = entry.getKey();
            int dot = key.indexOf('.');
            String head = dot < 0 ? key : key.substring(0, dot);
            if (!blocks.contains(head)) {
                copy.put(key, entry.getValue());
            }
        }
        return copy;
    }
}
