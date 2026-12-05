package com.servicedesk.service.ai;

public interface KbIndexService {
    void index(Long articleId);

    void parseAndIndex(Long id);
}
