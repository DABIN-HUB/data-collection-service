package com.wangbin.collector.core.debug;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.core.debug.DebugProtocol.Failure;
import com.wangbin.collector.core.debug.DebugProtocol.Reason;

import java.io.IOException;

/** 仅对小型 JSON 作确定性字段投影，不执行脚本、递归查询、通配或外部引用。 */
final class DebugScalar {
    /** 单条载荷上限，原文永不进入调试结果。 */
    static final int MAX_BYTES = 16384;
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder().streamReadConstraints(
            StreamReadConstraints.builder().maxNestingDepth(16).maxStringLength(MAX_BYTES).maxNumberLength(64).build())
            .build()).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private DebugScalar() { }

    static void validate(String field) {
        if (field == null || field.length() > 128 || !field.matches("(?:\\$\\.)?[a-zA-Z0-9_-]+(?:\\.[a-zA-Z0-9_-]+){0,7}")) {
            throw new IllegalArgumentException();
        }
    }

    static JsonNode parse(byte[] payload) throws Failure {
        if (payload.length > MAX_BYTES) throw new Failure(Reason.TOO_LARGE);
        try {
            JsonNode value = JSON.readTree(payload);
            if (value == null || value.isMissingNode()) throw new Failure(Reason.PROTOCOL);
            return value;
        } catch (IOException invalid) {
            throw new Failure(Reason.PROTOCOL);
        }
    }

    static Object select(JsonNode node, String field) throws Failure {
        if (field != null) {
            validate(field);
            for (String key : field.replaceFirst("^\\$\\.", "").split("\\.")) {
                node = node.path(key);
                if (node.isMissingNode()) throw new Failure(Reason.MISSING_FIELD);
            }
        }
        if (node.isNull()) return null;
        if (node.isBoolean()) return node.booleanValue();
        if (node.isNumber()) return node.numberValue();
        throw new Failure(Reason.UNSUPPORTED);
    }
}
