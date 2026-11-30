package com.servicedesk.service.ai;

import java.util.List;

import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiChatResult;
import com.servicedesk.common.api.AiEmbeddingResult;

public interface AiGateway {
    AiChatResult chat(AiCallContext context, String systemPrompt, String userPrompt);

    AiChatResult chatWithImages(AiCallContext context, String systemPrompt,
            String userPrompt, List<String> imageUrls);

    AiEmbeddingResult embed(AiCallContext context, List<String> texts);
}
