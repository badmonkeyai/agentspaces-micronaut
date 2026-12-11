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

import ai.badmonkey.agentspaces.common.codec.CborCodec;
import ai.badmonkey.agentspaces.micronaut.FleetContext;
import ai.badmonkey.agentspaces.langchain4j.memory.FleetChatMemoryProvider;
import ai.badmonkey.agentspaces.langchain4j.memory.SpaceSessionStore;
import ai.badmonkey.agentspaces.langchain4j.model.WireMapping;
import ai.badmonkey.agentspaces.micronaut.langchain4j.support.Contexts;
import ai.badmonkey.agentspaces.springai.model.wire.ConversationSnapshot;
import ai.badmonkey.agentspaces.springai.model.wire.ModelRequest;
import ai.badmonkey.agentspaces.springai.model.wire.ModelResponse;
import ai.badmonkey.agentspaces.springai.model.wire.SessionEventRecord;
import ai.badmonkey.agentspaces.springai.model.wire.WirePart;
import ai.badmonkey.agentspaces.springai.model.wire.WireMessage;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import io.micronaut.context.ApplicationContext;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class MemoryAndWireTest {

    @Test
    void messagesRoundTripThroughTheWireWithSpringsConventions() {
        List<ChatMessage> messages = List.of(
                SystemMessage.from("You coordinate."),
                UserMessage.from("Plan the offsite"),
                AiMessage.from(ToolExecutionRequest.builder().id("c1").name("fleet_pricer").arguments("{\"a\":1}").build()),
                ToolExecutionResultMessage.from("c1", "fleet_pricer", "{\"total\":28.5}"),
                AiMessage.from("Done."));
        List<WireMessage> wire = WireMapping.toWire(messages);
        assertThat(wire).extracting(WireMessage::role).containsExactly("system", "user", "assistant", "tool", "assistant");
        assertThat(wire.get(2).toolCalls()).singleElement().satisfies(call -> {
            assertThat(call.type()).isEqualTo("function");
            assertThat(call.name()).isEqualTo("fleet_pricer");
        });
        assertThat(wire.get(3).toolResponses()).singleElement().satisfies(r -> assertThat(r.responseData()).contains("28.5"));
        List<ChatMessage> back = WireMapping.fromWire(wire);
        assertThat(back.get(2)).isInstanceOf(AiMessage.class);
        assertThat(((AiMessage) back.get(2)).toolExecutionRequests()).singleElement()
                .satisfies(r -> assertThat(r.arguments()).isEqualTo("{\"a\":1}"));
        assertThat(((ToolExecutionResultMessage) back.get(3)).toolName()).isEqualTo("fleet_pricer");
        assertThat(((UserMessage) back.get(1)).singleText()).isEqualTo("Plan the offsite");
    }

    @Test
    void parametersAndToolsRoundTrip() {
        ChatRequest request = ChatRequest.builder().messages(UserMessage.from("hi"))
                .parameters(ChatRequestParameters.builder().modelName("m").temperature(0.2).maxOutputTokens(100)
                        .toolSpecifications(ToolSpecification.builder().name("t").description("d")
                                .parameters(JsonObjectSchema.builder().addStringProperty("topic").required("topic").build())
                                .build())
                        .build())
                .build();
        var options = WireMapping.toWire(request.parameters());
        assertThat(options.model()).isEqualTo("m");
        assertThat(options.temperature()).isEqualTo(0.2);
        var tools = WireMapping.toolDefinitions(request);
        assertThat(tools).singleElement().satisfies(t -> assertThat(t.inputSchema()).contains("\"topic\""));
        ChatRequest back = WireMapping.fromWire(WireMapping.toWire(request.messages()), options, "m", tools);
        assertThat(back.parameters().maxOutputTokens()).isEqualTo(100);
        assertThat(back.toolSpecifications()).singleElement().satisfies(spec ->
                assertThat(spec.parameters().properties()).containsKey("topic"));
    }

    @Test
    void theSpringGoldenSnapshotReadsAsLangChain4jMessages() throws Exception {
        Properties golden = new Properties();
        try (InputStream in = getClass().getResourceAsStream("/wire-golden.properties")) {
            assertThat(in).as("golden vectors on the test classpath").isNotNull();
            golden.load(in);
        }
        ConversationSnapshot snapshot = CborCodec.defaultCodec().fromBytes(
                HexFormat.of().parseHex(golden.getProperty("ConversationSnapshot")), ConversationSnapshot.class);
        List<ChatMessage> messages = WireMapping.fromWire(snapshot.messages());
        assertThat(messages).singleElement().isInstanceOf(UserMessage.class);
        UserMessage user = (UserMessage) messages.get(0);
        assertThat(WireMapping.textOf(user)).isEqualTo("Plan the offsite");
        assertThat(user.contents()).hasSize(2); // the text and the golden image
        assertThat(WireMapping.toWire(user).media()).singleElement()
                .satisfies(m -> assertThat(m.mimeType()).isEqualTo("image/png"));
    }

    /**
     * The W2 vectors (srad/agentspaces-springai-agent.md §10.15, after spring-ai-2.md §10.4): the 0.8.0 request,
     * response and session event, whose assistant message carries a reasoning part with its summary and provider
     * signature beside a tool call, read through this module's wiring as LangChain4j messages and back.
     */
    @Test
    void theW2GoldenVectorsReadAsLangChain4jMessagesAndBack() throws Exception {
        Properties golden = new Properties();
        try (InputStream in = getClass().getResourceAsStream("/wire-golden.properties")) {
            assertThat(in).as("golden vectors on the test classpath").isNotNull();
            golden.load(in);
        }
        CborCodec codec = CborCodec.defaultCodec();
        String signature = WireMapping.PAYLOAD_PREFIX + "anthropic.signature";

        ModelRequest request = codec.fromBytes(HexFormat.of().parseHex(golden.getProperty("ModelRequest")),
                ModelRequest.class);
        List<ChatMessage> history = WireMapping.fromWire(request.messages());
        assertThat(history).extracting(m -> m.getClass().getSimpleName())
                .containsExactly("UserMessage", "AiMessage", "ToolExecutionResultMessage");
        AiMessage assistant = (AiMessage) history.get(1);
        assertThat(assistant.thinking()).isEqualTo("price the order first");
        assertThat(assistant.attributes()).containsEntry(signature, "sig-abc")
                .containsEntry(WireMapping.SUMMARY, "pricing");
        assertThat(assistant.toolExecutionRequests()).singleElement()
                .satisfies(call -> assertThat(call.name()).isEqualTo("fleet_pricer"));
        ToolExecutionResultMessage result = (ToolExecutionResultMessage) history.get(2);
        assertThat(result.text()).isEqualTo("{\"total\":28.5}");
        // not an error: LangChain4j's own builders leave the flag unset (null), and it goes back as false
        assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
        assertThat(WireMapping.toWire(result).toolResponses().get(0).isError()).isFalse();

        // Back to the wire, the reasoning part keeps its text, summary and signature.
        WireMessage again = WireMapping.toWire(assistant);
        WireMessage original = request.messages().get(1);
        assertThat(again.parts()).filteredOn(p -> WirePart.REASONING.equals(p.kind())).singleElement()
                .satisfies(p -> {
                    WirePart golden0 = original.parts().get(0);
                    assertThat(p.text()).isEqualTo(golden0.text());
                    assertThat(p.summary()).isEqualTo(golden0.summary());
                    assertThat(p.payload()).isEqualTo(golden0.payload());
                });

        ModelResponse response = codec.fromBytes(HexFormat.of().parseHex(golden.getProperty("ModelResponse")),
                ModelResponse.class);
        AiMessage answered = WireMapping.toResponse(response.generations(), response.usage(), response.model(),
                response.requestId()).aiMessage();
        assertThat(answered.thinking()).isEqualTo("price the order first");
        assertThat(answered.attributes()).containsEntry(signature, "sig-abc");

        SessionEventRecord event = codec.fromBytes(
                HexFormat.of().parseHex(golden.getProperty("SessionEventRecord_message")), SessionEventRecord.class);
        AiMessage logged = (AiMessage) WireMapping.fromWire(event.message());
        assertThat(logged.thinking()).isEqualTo("price the order first");
        assertThat(logged.attributes()).containsEntry(signature, "sig-abc");
    }

    @Test
    void theStoreKeepsTheSessionLogAndTheProviderWindowsIt() {
        Map<String, Object> props = new HashMap<>(Contexts.fleet(Contexts.freePort(), 0));
        props.put("agentspaces.groups[0].spaces[3].name", "conversations");
        try (ApplicationContext ctx = Contexts.run(props, Map.of(
                "agentspaces.micronaut.langchain4j.memory.enabled", "true",
                "agentspaces.micronaut.langchain4j.memory.conversation-id", "explicit"))) {
            SpaceSessionStore store = ctx.getBean(SpaceSessionStore.class);
            store.updateMessages("conv-1", List.of(UserMessage.from("one")));
            store.updateMessages("conv-1", List.of(UserMessage.from("one"), AiMessage.from("two")));
            assertThat(store.getMessages("conv-1")).hasSize(2);
            assertThat(store.events("conv-1")).extracting(e -> e.seq()).containsExactly(1L, 2L);
            assertThat(ctx.getBean(FleetContext.class).group().space("conversations")
                    .readAll(ai.badmonkey.agentspaces.api.space.Template.of(ConversationSnapshot.class), 100)).isEmpty();

            ChatMemory memory = ctx.getBean(FleetChatMemoryProvider.class).get("conv-1");
            assertThat(memory.messages()).hasSize(2);
            memory.add(UserMessage.from("three"));
            assertThat(store.getMessages("conv-1")).hasSize(3);

            store.deleteMessages("conv-1");
            assertThat(store.getMessages("conv-1")).isEmpty();
        }
    }
}
