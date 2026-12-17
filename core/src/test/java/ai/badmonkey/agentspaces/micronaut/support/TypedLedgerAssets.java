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
package ai.badmonkey.agentspaces.micronaut.support;

import ai.badmonkey.agentspaces.connect.AssetProvider;
import ai.badmonkey.agentspaces.connect.ConnectorBinder;
import ai.badmonkey.agentspaces.connect.annotation.AssetQuery;
import ai.badmonkey.agentspaces.connect.annotation.AssetSource;
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;

import java.math.BigDecimal;
import java.util.List;

/** A declared source with a typed asset (SPEC §6.1a, srad/a2ui-remix.md D23), bound as an application AssetProvider bean. */
@Factory
@Requires(property = "test.app", value = "typed-ledger")
public class TypedLedgerAssets {

    /** One open position; its values keep their types for a typed asker. */
    public record Position(String id, BigDecimal amount, int lots) {
    }

    @AssetSource(name = "ledger", description = "The ledger's open positions")
    public static class Ledger {
        @AssetQuery(name = "ledger.positions", description = "Open positions, typed", typed = true, key = "id")
        public List<Position> positions() {
            return List.of(new Position("p-1", new BigDecimal("12.50"), 3), new Position("p-2", new BigDecimal("7.25"), 1));
        }
    }

    @Singleton
    public AssetProvider ledgerPositions() {
        return ConnectorBinder.bind(new Ledger());
    }
}
