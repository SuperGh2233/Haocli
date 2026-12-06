package com.haocli.runtime.task;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.haocli.runtime.task.TaskExecution.Checkpoint;

/** Shared checkpoint format for the CLI queue and HTTP turns. */
public final class TaskCheckpointCodec {
    private static final JsonMapper JSON = JsonMapper.builder().disable(MapperFeature.AUTO_DETECT_IS_GETTERS).build();

    private TaskCheckpointCodec() {}

    public static String encode(Checkpoint checkpoint) throws JsonProcessingException {
        return JSON.writeValueAsString(checkpoint);
    }

    public static Checkpoint decode(String json) throws JsonProcessingException {
        return json == null ? null : JSON.readValue(json, Checkpoint.class);
    }
}
