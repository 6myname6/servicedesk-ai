package com.servicedesk.common.api;

import java.util.List;

public record AiEmbeddingResult(List<float[]> vectors, String model,
                int promptTokens, long latencyMs, String traceId) {

}
