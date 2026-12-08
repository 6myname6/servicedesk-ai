package com.servicedesk.controller;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.servicedesk.common.api.Result;
import com.servicedesk.dto.request.ai.AiSuggestRequest;
import com.servicedesk.service.ai.AiSuggestService;
import com.servicedesk.vo.AiSuggestVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 工单知识推荐入口（接口文档 7.2）。
 *
 * <p>
 * 属于接口层，只做参数绑定与调用 Service，不判权限、不拼提示词。
 * 路径前缀由 {@code server.servlet.context-path=/api} 提供，这里不再写 {@code /api}。
 * </p>
 *
 * <p>
 * 权限是「数据范围内用户」，不是某个角色：报修人能看到自己的单就能取建议，
 * 越权与不存在统一由 Service 返回 404。
 * </p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/ai")
public class AiSuggestController {

    /** 知识推荐业务服务 */
    private final AiSuggestService aiSuggestService;

    /**
     * 按工单内容检索知识库，返回建议与引用。
     *
     * <p>
     * 请求体可以为空：只传路径不传 topK 时按默认 5 条处理，
     * 因此用 {@code required = false} 而不是给 {@link AiSuggestRequest} 加空对象。
     * </p>
     *
     * @param id      工单 ID
     * @param request 入参，只含 topK，可为 null
     * @return 建议正文、引用列表与无命中标记
     */
    @PostMapping("/tickets/{id}/suggest")
    public Result<AiSuggestVO> suggest(@PathVariable Long id,
            @RequestBody(required = false) AiSuggestRequest request) {
        Integer topK = request == null ? null : request.getTopK();
        log.debug("收到知识推荐请求，ticketId={}，topK={}", id, topK);
        return Result.success(aiSuggestService.suggest(id, topK));
    }
}
