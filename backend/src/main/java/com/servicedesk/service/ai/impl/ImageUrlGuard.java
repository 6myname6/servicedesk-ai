package com.servicedesk.service.ai.impl;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.storage.FileStorageService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 视觉输入守卫：判断图片地址能否交给视觉模型。
 *
 * <p>
 * 属于 AI 场景的输入校验：只做「白名单 + 可达性 + 类型 + 大小」四项判定，
 * 不下载图片正文。图片仍以 URL 形式透传给供应商，由供应商自行拉取，
 * 因此本服务不占带宽、不占内存，也不需要图片压缩能力。
 * </p>
 *
 * <p>
 * 为什么用 HEAD 而不是 GET：只需要 Content-Type 与 Content-Length，
 * HEAD 没有响应体，单张耗时在几十毫秒级；超时或失败一律按「无图」处理，
 * 与开发文档 7.5「单张失败不影响建单」保持一致。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ImageUrlGuard {

    /** 单次分类最多接受的图片数，与接口文档 7.1 的入参约束一致。 */
    private static final int MAX_IMAGES = 5;

    /** 单张图片大小上限，与工单附件 10MB 保持一致，超出即按无图处理。 */
    private static final long MAX_IMAGE_BYTES = 10L * 1024 * 1024;

    /** 单张 HEAD 预检超时；同地域 COS 通常 20~50ms，给 500ms 足够，宁快勿慢。 */
    private static final Duration HEAD_TIMEOUT = Duration.ofMillis(500);

    /** 文件存储抽象，用于取「本系统 COS」的公网前缀。 */
    private final FileStorageService fileStorageService;

    /** 仅用于 HEAD 预检的 HTTP 客户端，不跟随跳转，避免被外部地址引导。 */
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(HEAD_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    /**
     * 过滤出真正可以交给视觉模型的图片地址。
     *
     * <p>
     * 处理顺序：数量校验 → 存储未配置时整体降级 → 逐张白名单与 HEAD 预检。
     * 返回空列表表示「本次按无图处理」，调用方应退回纯文本模型，而不是报错。
     * </p>
     *
     * @param imageUrls 调用方传入的图片地址，可为 null
     * @return 通过校验的地址，顺序与原列表一致
     * @throws BusinessException 图片数量超过 5 张时抛出 400
     */
    public List<String> filterAccessible(List<String> imageUrls) {
        if (imageUrls == null || imageUrls.isEmpty()) {
            return List.of();
        }
        if (imageUrls.size() > MAX_IMAGES) {
            throw new BusinessException(400, "图片最多 5 张");
        }
        String prefix;
        try {
            prefix = fileStorageService.publicUrlPrefix();
        } catch (BusinessException e) {
            // 存储未配置时不可能存在合法图片，整体降级为无图，不阻断建单
            log.warn("对象存储未配置，本次图片输入全部忽略");
            return List.of();
        }
        List<String> accessible = new ArrayList<>(imageUrls.size());
        for (String url : imageUrls) {
            if (url == null || !url.startsWith(prefix)) {
                log.warn("图片地址不属于本系统存储，已忽略");
                continue;
            }
            if (probe(url)) {
                accessible.add(url);
            }
        }
        return accessible;
    }

    /**
     * 用 HEAD 预检单张图片是否可用。
     *
     * @param url 已通过白名单的图片地址
     * @return true 表示状态码 200、类型为图片且大小未超限
     */
    private boolean probe(String url) {
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(url))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .timeout(HEAD_TIMEOUT)
                    .build();
        } catch (IllegalArgumentException e) {
            log.warn("图片地址格式非法，已忽略");
            return false;
        }
        try {
            HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            long contentLength = response.headers().firstValueAsLong("Content-Length").orElse(-1L);
            // 长度为 -1 表示供应商未返回该头（分块传输），此时不做大小判定
            boolean usable = response.statusCode() == 200
                    && contentType.startsWith("image/")
                    && (contentLength <= 0 || contentLength <= MAX_IMAGE_BYTES);
            if (!usable) {
                log.warn("图片预检未通过，按无图处理, status={}, contentType={}, contentLength={}",
                        response.statusCode(), contentType, contentLength);
            }
            return usable;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("图片预检被中断，按无图处理");
            return false;
        } catch (IOException e) {
            log.warn("图片预检请求失败，按无图处理", e);
            return false;
        }
    }
}
