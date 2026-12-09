package com.servicedesk.service.impl;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.domain.conversation.ConversationFacts;
import com.servicedesk.dto.request.conversation.ConversationDirectRequest;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.ConversationMessage;
import com.servicedesk.entity.SysUser;
import com.servicedesk.mapper.ConversationMessageMapper;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.service.ConversationDirectService;
import com.servicedesk.service.support.conversation.ConversationAssembler;
import com.servicedesk.service.support.conversation.ConversationFactsLoader;
import com.servicedesk.service.support.conversation.ConversationRelationResolver;
import com.servicedesk.service.support.conversation.ConversationWriter;
import com.servicedesk.vo.ConversationVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

/**
 * 组织直聊服务实现（F-07），对应接口文档 3.12。
 *
 * <p>
 * 属于业务实现层。判定顺序：登录账号有效 401 → 联系自己 400 →
 * 目标不存在/停用/不在白名单 404 → 幂等创建。目标越权与不存在统一 404，
 * 避免通过响应差异探测用户是否存在。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConversationDirectServiceImpl implements ConversationDirectService {

    /** 目标不存在、停用或不在关系白名单时的统一提示。 */
    private static final String MSG_USER_NOT_FOUND = "用户不存在";

    /** 用户 Mapper。 */
    private final SysUserMapper sysUserMapper;

    /** 关系判定器。 */
    private final ConversationRelationResolver relationResolver;

    /** 会话创建器。 */
    private final ConversationWriter conversationWriter;

    /** 事实加载器，用于回填只读标记。 */
    private final ConversationFactsLoader factsLoader;

    /** 消息 Mapper，用于回填最后一条消息。 */
    private final ConversationMessageMapper messageMapper;

    /** 出参装配器。 */
    private final ConversationAssembler assembler;

    /**
     * 发起或获取直聊会话。
     *
     * @param request 发起入参
     * @return 会话视图
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ConversationVO startDirect(ConversationDirectRequest request) {
        LoginUser loginUser = UserContext.getRequired();
        SysUser operator = sysUserMapper.selectById(loginUser.id());
        if (!isActive(operator)) {
            log.warn("发起直聊被拒绝：登录账号不可用, operatorId={}", loginUser.id());
            throw new BusinessException(401, "登录异常，请重新登录！");
        }
        SysUser target = sysUserMapper.selectById(request.getTargetUserId());
        if (!isActive(target)) {
            log.warn("发起直聊被拒绝：目标账号不可用, operatorId={}, targetUserId={}",
                    operator.getId(), request.getTargetUserId());
            throw new BusinessException(404, MSG_USER_NOT_FOUND);
        }
        if (Objects.equals(operator.getId(), target.getId())) {
            log.warn("发起直聊被拒绝：不能联系自己, operatorId={}", operator.getId());
            throw new BusinessException(400, "不能与自己发起会话");
        }
        if (!relationResolver.canStart(operator, target)) {
            log.warn("发起直聊被拒绝：不在关系白名单, operatorId={}, targetUserId={}",
                    operator.getId(), target.getId());
            throw new BusinessException(404, MSG_USER_NOT_FOUND);
        }

        Conversation conversation = conversationWriter.getOrCreateDirect(operator, target);
        ConversationFacts facts = factsLoader.load(conversation);
        ConversationMessage lastMessage = messageMapper
                .selectLastByConversationIds(List.of(conversation.getId()))
                .stream()
                .findFirst()
                .orElse(null);
        log.info("发起直聊成功, conversationId={}, operatorId={}, targetUserId={}",
                conversation.getId(), operator.getId(), target.getId());
        return assembler.toConversationVO(conversation, operator.getId(), target, null, facts,
                lastMessage);
    }

    /**
     * 判断账号是否存在且启用。
     *
     * @param user 账号，可为 null
     * @return true 表示可用
     */
    private boolean isActive(SysUser user) {
        return user != null && Integer.valueOf(1).equals(user.getStatus());
    }
}
