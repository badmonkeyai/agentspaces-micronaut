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
package ai.badmonkey.agentspaces.micronaut.langchain4j;

import ai.badmonkey.agentspaces.langchain4j.model.FleetChatModel;
import ai.badmonkey.agentspaces.langchain4j.model.FleetStreamingChatModel;
import ai.badmonkey.agentspaces.langchain4j.model.ModelServer;
import ai.badmonkey.agentspaces.micronaut.langchain4j.support.Contexts;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.data.message.UserMessage;
import ai.badmonkey.agentspaces.api.ad.ModelCard;
import ai.badmonkey.agentspaces.discovery.ModelCardPublisher;
import ai.badmonkey.agentspaces.micronaut.FleetContext;
import io.micronaut.context.ApplicationContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

class ModelServiceFlowTest {

    private static Map<String, Object> withModelSpace(Map<String, Object> props) {
        Map<String, Object> all = new HashMap<>(props);
        all.put("agentspaces.groups[0].spaces[3].name", "model-requests");
        all.put("agentspaces.groups[0].spaces[3].settle-window-millis", "100");
        return all;
    }

    @Test
    @Timeout(180)
    void aKeylessPeerCallsAndStreamsThroughAServerPeer() throws Exception {
        int seedPort = Contexts.freePort();
        try (ApplicationContext server = Contexts.run(withModelSpace(Contexts.fleet(seedPort, 0)), Map.of(
                     "test.app", "server",
                     "agentspaces.micronaut.langchain4j.model-server.enabled", "true"));
             ApplicationContext client = Contexts.run(withModelSpace(Contexts.fleet(Contexts.freePort(), seedPort)), Map.of(
                     "agentspaces.micronaut.langchain4j.model-client.enabled", "true",
                     "agentspaces.micronaut.langchain4j.model-client.model", "scripted"))) {
            assertThat(server.getBean(ModelServer.class).isRunning()).isTrue();
            // The keyless peer's only ChatModel is the fleet.
            ChatModel model = client.getBean(ChatModel.class);
            assertThat(model).isInstanceOf(FleetChatModel.class);
            assertThat(client.getBean(StreamingChatModel.class)).isInstanceOf(FleetStreamingChatModel.class);

            ChatResponse response = model.chat(ChatRequest.builder().messages(UserMessage.from("hello")).build());
            assertThat(response.aiMessage().text()).isEqualTo("served by the fleet");
            assertThat(response.tokenUsage().totalTokenCount()).isEqualTo(15);
            assertThat(response.modelName()).isEqualTo("scripted");
            assertThat(server.getBean(ModelServer.class).served()).isEqualTo(1);

            List<String> partials = new CopyOnWriteArrayList<>();
            CompletableFuture<ChatResponse> complete = new CompletableFuture<>();
            client.getBean(StreamingChatModel.class).chat(
                    ChatRequest.builder().messages(UserMessage.from("stream it")).build(),
                    new StreamingChatResponseHandler() {
                        @Override
                        public void onPartialResponse(String partialResponse) {
                            partials.add(partialResponse);
                        }

                        @Override
                        public void onCompleteResponse(ChatResponse completeResponse) {
                            complete.complete(completeResponse);
                        }

                        @Override
                        public void onError(Throwable error) {
                            complete.completeExceptionally(error);
                        }
                    });
            ChatResponse streamed = complete.get(60, TimeUnit.SECONDS);
            assertThat(String.join("", partials)).isEqualTo("served by the fleet");
            assertThat(partials.size()).isGreaterThan(1);
            assertThat(streamed.aiMessage().text()).isEqualTo("served by the fleet");
            assertThat(streamed.tokenUsage().totalTokenCount()).isEqualTo(15);
        }
    }

    /**
     * W2 through Micronaut's wiring (spring-ai-2.md §10.4): an earlier answer's thinking and signature reach the
     * server peer's model in the history, and the new answer's come back to the caller.
     */
    @Test
    @Timeout(180)
    void thinkingAndItsSignatureCrossTheModelService() throws Exception {
        String signature = ai.badmonkey.agentspaces.langchain4j.model.WireMapping.PAYLOAD_PREFIX + "anthropic.signature";
        int seedPort = Contexts.freePort();
        try (ApplicationContext server = Contexts.run(withModelSpace(Contexts.fleet(seedPort, 0)), Map.of(
                     "test.app", "thinker",
                     "agentspaces.micronaut.langchain4j.model-server.enabled", "true"));
             ApplicationContext client = Contexts.run(withModelSpace(Contexts.fleet(Contexts.freePort(), seedPort)), Map.of(
                     "agentspaces.micronaut.langchain4j.model-client.enabled", "true",
                     "agentspaces.micronaut.langchain4j.model-client.model", "scripted"))) {
            dev.langchain4j.data.message.AiMessage earlier = dev.langchain4j.data.message.AiMessage.builder()
                    .text("Rail looks best").thinking("comparing fares").attributes(Map.of(signature, "sig-0")).build();
            ChatResponse response = client.getBean(ChatModel.class).chat(ChatRequest.builder().messages(
                    UserMessage.from("which way?"), earlier, UserMessage.from("and now?")).build());
            assertThat(response.aiMessage().thinking()).isEqualTo("weighing rail");
            assertThat(response.aiMessage().attributes()).containsEntry(signature, "sig-1");

            List<dev.langchain4j.data.message.ChatMessage> received = server.getBean(
                    ai.badmonkey.agentspaces.micronaut.langchain4j.support.ScriptedChatModel.class).requests().get(0)
                    .messages();
            assertThat(received).filteredOn(dev.langchain4j.data.message.AiMessage.class::isInstance).singleElement()
                    .satisfies(m -> {
                        dev.langchain4j.data.message.AiMessage ai = (dev.langchain4j.data.message.AiMessage) m;
                        assertThat(ai.thinking()).isEqualTo("comparing fares");
                        assertThat(ai.attributes()).containsEntry(signature, "sig-0");
                    });
        }
    }

    /**
     * srad/springai-callback-updates.md SCU-C-02 on Micronaut (model desk G10): with {@code model-server.card.publish}
     * the server's card reaches another peer, {@code leave} withdraws it there, and {@code rejoin} brings it back.
     */
    @Test
    @Timeout(120)
    void aPublishedCardIsWithdrawnOnLeaveAndBackOnRejoin() {
        int seedPort = Contexts.freePort();
        try (ApplicationContext server = Contexts.run(withModelSpace(Contexts.fleet(seedPort, 0)), Map.of(
                     "test.app", "server",
                     "agentspaces.micronaut.langchain4j.model-server.enabled", "true",
                     "agentspaces.micronaut.langchain4j.model-server.card.publish", "true"));
             ApplicationContext other = Contexts.run(withModelSpace(Contexts.fleet(Contexts.freePort(), seedPort)), Map.of())) {
            assertThat(server.containsBean(ModelCardPublisher.class)).isTrue();
            String serverPeer = server.getBean(FleetContext.class).peerId().value();
            var discovery = other.getBean(FleetContext.class).group().discovery();
            BooleanSupplier serves = () -> !discovery.find(ModelCard.class,
                    c -> c.issuer().value().equals(serverPeer) && c.serves("chat")).isEmpty();
            assertThat(Contexts.await(Duration.ofSeconds(30), serves)).as("the server's card on the other peer").isTrue();

            ModelServer models = server.getBean(ModelServer.class);
            models.leave(Duration.ofSeconds(5));
            assertThat(Contexts.await(Duration.ofSeconds(30), () -> !serves.getAsBoolean()))
                    .as("the card withdrawn on the other peer").isTrue();
            models.rejoin();
            assertThat(Contexts.await(Duration.ofSeconds(30), serves)).as("the card back on the other peer").isTrue();
        }
    }

    @Test
    void aServerPublishesNoCardsUnlessAsked() {
        try (ApplicationContext ctx = Contexts.run(withModelSpace(Contexts.fleet(Contexts.freePort(), 0)), Map.of(
                "test.app", "server",
                "agentspaces.micronaut.langchain4j.model-server.enabled", "true"))) {
            assertThat(ctx.containsBean(ModelServer.class)).isTrue();
            assertThat(ctx.containsBean(ModelCardPublisher.class)).isFalse();
        }
    }

    @Test
    void theModelServiceIsOffByDefault() {
        try (ApplicationContext ctx = Contexts.run(Contexts.fleet(Contexts.freePort(), 0), Map.of())) {
            assertThat(ctx.containsBean(FleetChatModel.class)).isFalse();
            assertThat(ctx.containsBean(ModelServer.class)).isFalse();
        }
    }
}
