package com.servicedesk.service.ai.impl;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import com.servicedesk.common.exception.BusinessException;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
public class ClassifyPromptLoader {
    /** 分类场景 system提示词位置 */
    private static final String PROMPT_PATH = "prompts/classify.md";
    /** 已加载的提示词 */
    private volatile String systemPrompt;

    public String load() {
        String loaded = systemPrompt;
        if (loaded != null) {
            return loaded;
        }
        synchronized (this) {
            if (systemPrompt == null) {
                systemPrompt = readPrompt();
            }
            return systemPrompt;
        }
    }

    private String readPrompt() {
        ClassPathResource resource = new ClassPathResource(PROMPT_PATH);
        try {
            InputStream in = resource.getInputStream();
            String content = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            if (content.isEmpty()) {
                log.error("分类提示词为空，path={}", PROMPT_PATH);
                throw new BusinessException(503, "AI服务暂不可用，请稍后重试");
            }
            return content;
        } catch (IOException e) {
            log.error("分类提示词加载失败，path={}", PROMPT_PATH, e);
            throw new BusinessException(503, "AI服务暂不可用，请稍后重试");
        }
    }
}
