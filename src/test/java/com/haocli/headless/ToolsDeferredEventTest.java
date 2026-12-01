package com.haocli.headless;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.haocli.agent.event.AgentEvent;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** tools_deferred 事件写进 stream-json 的格式（对外格式，字段名要和文档一致）。 */
class ToolsDeferredEventTest {
    @Test
    void theEventIsWrittenWithStableFieldNames() {
        AgentEvent.ToolsDeferred event = new AgentEvent.ToolsDeferred(40, 3, 12_000, 2_500);
        assertEquals(9_500, event.savedTokens());
        ObjectNode node = AgentEventJson.toJson(event);
        assertEquals("tools_deferred", node.path("type").asText());
        assertEquals(40, node.path("deferred").asInt());
        assertEquals(3, node.path("loaded").asInt());
        assertEquals(12_000, node.path("before_tokens").asLong());
        assertEquals(2_500, node.path("after_tokens").asLong());
    }

    @Test
    void savedTokensNeverGoesNegative() {
        assertEquals(0, new AgentEvent.ToolsDeferred(1, 1, 100, 300).savedTokens());
    }
}
