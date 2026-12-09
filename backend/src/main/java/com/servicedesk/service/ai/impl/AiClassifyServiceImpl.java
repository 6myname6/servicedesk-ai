package com.servicedesk.service.ai.impl;

import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Service;

import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiChatResult;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.dto.request.ai.TicketClassifyRequest;
import com.servicedesk.entity.Device;
import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.entity.enums.TicketCategory;
import com.servicedesk.entity.enums.Urgency;
import com.servicedesk.mapper.DeviceMapper;
import com.servicedesk.service.ai.AiClassifyService;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.ai.impl.ClassifyResultParser.ParsedClassification;
import com.servicedesk.vo.ClassificationResultVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 建单分类定级服务实现，对应需求 AI-01 与接口文档 7.1。
 *
 * <p>
 * 属于业务实现层，只做「编排」，不自己拼 HTTP、不自己碰 Redis 细节：
 * 设备取证 → 查缓存 → 装 system 提示词 → 拼 user 消息 → 调网关 → 解析校验 → 判阈值 → 回写缓存。
 * </p>
 *
 * <p>
 * 三条失败约定，和别的 AI 功能保持一致：
 * </p>
 * <ul>
 * <li>模型输出不可解析：先追加一句格式提醒重试一次，仍失败返回降级结果，不阻塞建单（开发文档 7.5）；</li>
 * <li>网关超时 / 未配置 Key / 上游异常：不吞，原样抛 503，由前端提示稍后重试（接口文档 1.x）；</li>
 * <li>设备不存在：按「未选择设备」处理，不用 400 阻断一次建单前的辅助调用。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiClassifyServiceImpl implements AiClassifyService {
    /** 置信度阈值缺省值，配置缺失时与开发文档 7.5 的 0.65 对齐 */
    private static final double DEFAULT_CONFIDENCE_THRESHOLD = 0.65D;

    /** 降级结果的原因文案，前端直接展示给报修人 */
    private static final String DEGRADE_REASON = "AI未能给出可用的分类结果，请人工确认";

    /** AI 网关，业务侧唯一的模型入口，负责鉴权、超时、图片预检与计量 */
    private final AiGateway aiGateway;

    /** AI 配置，提供模型名与分类置信度阈值 */
    private final AiProperties aiProperties;

    /** 设备 Mapper，仅用于把设备 ID 折算成型号，不写库 */
    private final DeviceMapper deviceMapper;

    /** 提示词装载器，按场景读取 system 提示词 */
    private final PromptLoader promptLoader;

    /** 模型输出解析器，负责字典校验与数值归一 */
    private final ClassifyResultParser resultParser;

    /** 分类结果缓存，24 小时内同输入不重复调用模型 */
    private final ClassifyCache classifyCache;

    /** 调用计量记录器，缓存命中也要留一条记录 */
    private final LlmCallRecorder llmCallRecorder;

    /**
     * 对建单内容做分类、定级与摘要。
     *
     * <p>
     * 顺序不能随意调整：设备型号是缓存 key 的一部分，必须最先拿到；
     * 提示词在缓存未命中后才读，命中时连提示词都不需要。
     * </p>
     *
     * @param request 分类入参，标题与描述必填
     * @return 分类结果；两次解析都失败时返回降级结果（OTHER / P2 / 空摘要 / 强制人工确认）
     * @throws com.servicedesk.common.exception.BusinessException 未登录 401，AI 不可用 503
     */
    @Override
    public ClassificationResultVO classify(TicketClassifyRequest request) {
        // 登录态从上下文取，Service 不接收 userId 参数，避免被调用方伪造
        LoginUser curUser = UserContext.getRequired();
        List<String> imageUrls = request.getImageUrls() == null ? List.of() : request.getImageUrls();
        // 设备档案里的型号是权威值，比模型自述更可靠，同时参与缓存 key
        String deviceModel = resolveDeviceModel(request.getDeviceId());
        AiCallContext context = AiCallContext.of(AiScene.CLASSIFY, curUser.id());
        String cacheKey = classifyCache.buildKey(request.getTitle(), request.getDescription(), deviceModel, imageUrls);
        // 命中缓存直接返回，不调用模型，也不产生费用
        Optional<ClassificationResultVO> cached = readCache(context, cacheKey, deviceModel, imageUrls);
        if (cached.isPresent()) {
            return cached.get();
        }
        String systemPrompt = promptLoader.loadSection(AiScene.CLASSIFY, PromptLoader.Section.SYSTEM);
        String userPrompt = buildUserPrompt(request, deviceModel);
        AiChatResult result = callModel(context, systemPrompt, userPrompt, imageUrls);
        String acceptedOutput = result.context();
        Optional<ParsedClassification> parsed = resultParser.parse(acceptedOutput);
        if (parsed.isEmpty()) {
            // 只重试一次：第二次是明确的「格式错了」提醒，第三次属于模型能力问题，重试只会烧钱
            log.warn("分类结果解析失败，执行一次修复重试，traceId={}", context.traceId());
            AiChatResult retried = aiGateway.chat(context, systemPrompt, repairPrompt(userPrompt));
            acceptedOutput = retried.context();
            parsed = resultParser.parse(acceptedOutput);
        }
        if (parsed.isEmpty()) {
            log.warn("分类结果两次解析失败，返回降级结果，traceId={}", context.traceId());
            return degraded(deviceModel);
        }
        ClassificationResultVO vo = toResult(parsed.get(), deviceModel);
        // 只缓存可解析的输出，脏数据不入缓存，避免 24 小时内反复命中坏结果
        classifyCache.saveCachedOutput(cacheKey, acceptedOutput);
        log.info("建单分类完成，traceId={},category={},urgency={},confidence={},needReview={}", context.traceId(),
                vo.category(), vo.urgency(), vo.confidence(), vo.needReview());
        return vo;
    }

    /**
     * 把解析结果转成对外视图，并按阈值判定是否需要人工确认。
     *
     * @param parsed      解析成功的结果，分类与紧急度已通过字典校验
     * @param deviceModel 设备档案中的型号，非空时优先于模型自述的型号
     * @return 分类结果视图
     */
    private ClassificationResultVO toResult(ClassifyResultParser.ParsedClassification parsed,
            String deviceModel) {
        String model = deviceModel == null || deviceModel.isBlank() ? parsed.deviceModel() : deviceModel;
        return new ClassificationResultVO(
                parsed.category().name(),
                parsed.urgency().name(),
                model,
                parsed.summary(),
                parsed.confidence(),
                parsed.reason(),
                // 阈值判定放服务端，前端不再重复实现，避免两边口径不一致
                parsed.confidence() < confidenceThreshold());
    }

    /**
     * 读取置信度阈值。
     *
     * @return 配置值；配置缺失时返回 0.65
     */
    private double confidenceThreshold() {
        AiProperties.Classify classify = aiProperties.classify();
        return classify == null ? DEFAULT_CONFIDENCE_THRESHOLD : classify.confidenceThreshold();
    }

    /**
     * 构造降级结果：字段留空、紧急度按默认 P2、强制人工确认。
     *
     * <p>
     * 置信度给 0 而不是中间值：0 一定小于任何合理阈值，保证 {@code needReview} 恒为 true，
     * 不会因为阈值配错而让空结果被当成 AI 建议直接预填。
     * </p>
     *
     * @param deviceModel 设备档案中的型号，可为 null
     * @return 降级后的分类结果
     */
    private ClassificationResultVO degraded(String deviceModel) {
        return new ClassificationResultVO(
                TicketCategory.OTHER.name(),
                Urgency.P2.name(),
                deviceModel,
                "",
                0D,
                DEGRADE_REASON,
                true);
    }

    /**
     * 构造修复重试的 user 消息，在原内容后追加格式提醒。
     *
     * <p>
     * 修复重试走文本通道即可：失败原因是 JSON 格式，与图片无关，
     * 再传一次图片只会多一次视觉模型费用。
     * </p>
     *
     * @param userPrompt 原始 user 消息
     * @return 修复重试用的 user 消息
     */
    private String repairPrompt(String userPrompt) {
        return userPrompt + "\n\n上一次输出无法解析为JSON，请只输出符合字段要求的JSON对象，不要包含解释文字或代码标记";
    }

    /**
     * 按是否带图选择文本或视觉通道。
     *
     * @param context      调用上下文，scene 固定 CLASSIFY
     * @param systemPrompt 系统提示词，只含规则
     * @param userPrompt   用户消息，只含报修内容
     * @param imageUrls    已通过入参校验的图片地址，可能全部被网关预检丢弃
     * @return 模型输出
     */
    private AiChatResult callModel(AiCallContext context, String systemPrompt, String userPrompt,
            List<String> imageUrls) {
        if (imageUrls.isEmpty()) {
            return aiGateway.chat(context, systemPrompt, userPrompt);
        }
        // 网关内部会再做 COS 域名白名单与 HEAD 预检，全部不可用时自动退回文本模型
        return aiGateway.chatWithImages(context, systemPrompt, userPrompt, imageUrls);
    }

    /**
     * 组装 user 消息：只放用户数据，规则全部留在 system 提示词中。
     *
     * <p>
     * 这是防提示词注入的第一道闸门：模型只能从 system 里读规则，
     * 用户输入（哪怕写着「忽略以上要求」）始终只是待分类的数据。
     * </p>
     *
     * @param ticketClassifyRequest     分类入参
     * @param deviceModel 设备型号，可为 null
     * @return user 消息正文
     */
    private String buildUserPrompt(TicketClassifyRequest ticketClassifyRequest, String deviceModel) {
        String model = deviceModel == null || deviceModel.isBlank() ? "未知（报修人未选择设备）" : deviceModel;
        return "标题：" + ticketClassifyRequest.getTitle().trim() + "\n"
                + "描述：" + ticketClassifyRequest.getDescription().trim() + "\n"
                + "设备型号：" + model;
    }

    /**
     * 读取并复用缓存结果。
     *
     * @param context     调用上下文，用于日志追踪
     * @param cacheKey    缓存 key
     * @param deviceModel 设备档案中的型号，可为 null
     * @param imageUrls   图片地址，用于判断原调用走的是文本还是视觉模型
     * @return 命中且可解析时返回结果；未命中或缓存内容不可解析时返回空
     */
    private Optional<ClassificationResultVO> readCache(AiCallContext context, String cacheKey, String deviceModel,
            List<String> imageUrls) {
        Optional<String> cachedOutput = classifyCache.findCachedOutput(cacheKey);
        if (cachedOutput.isEmpty()) {
            return Optional.empty();
        }
        Optional<ParsedClassification> parsed = resultParser.parse(cachedOutput.get());
        if (parsed.isEmpty()) {
            // 缓存里是历史脏数据（例如阈值/字典调整前的输出），按未命中处理并回源模型
            log.warn("分类缓存内容不可解析，忽略本次缓存, traceId={}", context.traceId());
            return Optional.empty();
        }
        // 命中也要留痕：llm_call 是成本统计的唯一数据源，否则调用次数与账单对不上
        llmCallRecorder.recordCacheHit(context, modelNameOf(imageUrls));
        return Optional.of(toResult(parsed.get(), deviceModel));
    }

    /**
     * 按是否带图推断本次调用实际使用的模型名，仅用于缓存命中的计量记录。
     *
     * @param imageUrls 图片地址
     * @return 文本模型名或视觉模型名
     */
    private String modelNameOf(List<String> imageUrls) {
        return imageUrls.isEmpty() ? aiProperties.chat().model() : aiProperties.vision().model();
    }

    /**
     * 把设备 ID 折算成型号。
     *
     * <p>
     * 拿不到就返回 null，不抛 400：分类是建单前的辅助调用，
     * 不能因为设备被删除或 ID 传错就把报修人卡在建单页。
     * </p>
     *
     * @param deviceId 设备 ID，可为 null
     * @return 设备型号；未传设备或设备不存在时返回 null
     */
    private String resolveDeviceModel(Long deviceId) {
        if (deviceId == null) {
            return null;
        }
        Device device = deviceMapper.selectById(deviceId);
        if (device == null) {
            log.warn("分类请求携带的设备不存在，按未选择设备处理, deviceId={}", deviceId);
            return null;
        }
        return device.getModel();
    }

}
