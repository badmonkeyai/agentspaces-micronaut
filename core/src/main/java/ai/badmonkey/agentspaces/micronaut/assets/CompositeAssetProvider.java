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

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Every provider of this peer behind one {@link AssetProvider}, so the peer
 * runs one connector runtime on the data space. Two runtimes on one space
 * would race for the same query entry, and the wrong one would answer; here
 * a query goes to the provider that described the asset. Providers may join
 * after start (the service card does, once the server has bound).
 */
public final class CompositeAssetProvider implements AssetProvider, ai.badmonkey.agentspaces.connect.SchemaCards.Source {

    private final List<AssetProvider> providers = new CopyOnWriteArrayList<>();
    private final Map<String, AssetProvider> byAsset = new ConcurrentHashMap<>();

    public void add(AssetProvider provider) {
        providers.add(Objects.requireNonNull(provider, "provider"));
    }

    public List<AssetProvider> providers() {
        return List.copyOf(providers);
    }

    /**
     * The schemas the providers' typed assets conform to (srad/a2ui-remix.md D23, §10.17): each provider's own, for the
     * schema cards {@link AssetConnectors} serves beside this composite.
     */
    @Override
    public List<ai.badmonkey.agentspaces.connect.SchemaCards.Schema> schemas() {
        List<ai.badmonkey.agentspaces.connect.SchemaCards.Schema> out = new ArrayList<>();
        for (AssetProvider provider : providers) {
            out.addAll(ai.badmonkey.agentspaces.connect.SchemaCards.Source.of(provider));
        }
        return out;
    }

    @Override
    public List<AssetCard> describeAssets(GroupId group, PeerId issuer, Instant now) {
        List<AssetCard> cards = new ArrayList<>();
        for (AssetProvider provider : providers) {
            for (AssetCard card : provider.describeAssets(group, issuer, now)) {
                AssetProvider previous = byAsset.put(card.asset(), provider);
                if (previous != null && previous != provider) {
                    throw new IllegalStateException("two providers describe the asset '"
                            + card.asset() + "': " + previous.getClass().getName() + " and "
                            + provider.getClass().getName() + "; give one a different name");
                }
                cards.add(card);
            }
        }
        return cards;
    }

    @Override
    public QueryResult query(String asset, Map<String, String> parameters) {
        AssetProvider provider = byAsset.get(asset);
        if (provider == null) {
            return QueryResult.failed("no provider on this peer describes the asset '" + asset + "'");
        }
        return provider.query(asset, parameters);
    }

    /**
     * Forwards a typed query (SPEC §6.1a) to the provider that described the asset. An asset no
     * provider describes answers {@code null}, so the runtime falls back to {@link #query}, which
     * names the asset in its error.
     */
    @Override
    public ItemsResult queryItems(String asset, Map<String, String> parameters) {
        AssetProvider provider = byAsset.get(asset);
        return provider == null ? null : provider.queryItems(asset, parameters);
    }

    @Override
    public InvokeResult invoke(String asset, String operation, Map<String, String> params,
                               String invocationId) {
        AssetProvider provider = byAsset.get(asset);
        return provider == null ? unknown(asset) : provider.invoke(asset, operation, params, invocationId);
    }

    @Override
    public InvokeResult invoke(String asset, String operation, Map<String, String> params,
                               String invocationId, PeerId requester) {
        AssetProvider provider = byAsset.get(asset);
        return provider == null ? unknown(asset)
                : provider.invoke(asset, operation, params, invocationId, requester);
    }

    /** The form the runtime calls; the signer and its key pass on, so the owner judges per agent. */
    @Override
    public InvokeResult invoke(String asset, String operation, Map<String, String> params,
                               String invocationId, PeerId requester, AgentId signer, byte[] attestingKey) {
        AssetProvider provider = byAsset.get(asset);
        return provider == null ? unknown(asset)
                : provider.invoke(asset, operation, params, invocationId, requester, signer, attestingKey);
    }

    private static InvokeResult unknown(String asset) {
        return InvokeResult.failed("unknown-operation", "provider",
                "no provider on this peer describes the asset '" + asset + "'");
    }
}
