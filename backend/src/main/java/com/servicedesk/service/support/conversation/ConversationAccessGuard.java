package com.servicedesk.service.support.conversation;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.domain.conversation.ConversationFacts;
import com.servicedesk.entity.Conversation;
import com.servicedesk.mapper.ConversationMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 会话访问守卫：回答「这个会话能不能读、能不能写」，不负责装配与写库。
 *
 * <p>
 * 属于业务支撑层。判定顺序是契约的一部分：先参与方 404，再只读 409；
 * 两个分支的「不存在」提示必须一致，避免通过状态码枚举他人会话。
 * </p>
 *
 * <p>
 * 事实只加载一次，通过 {@link Access} 一并返回给 Service 复用，
 * 避免 require 与 assert 各查一遍工单、账号与团队。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ConversationAccessGuard {

    /** 会话不存在或非参与方的统一提示，两个分支必须一字不差。 */
    public static final String MSG_NOT_FOUND = "会话不存在";

    /** 只读会话发送消息的统一提示。 */
    public static final String MSG_CLOSED = "会话已关闭";

    /** 会话 Mapper。 */
    private final ConversationMapper conversationMapper;

    /** 事实加载器。 */
    private final ConversationFactsLoader factsLoader;

    /**
     * 校验当前用户是该会话的参与方，否则 404。
     *
     * @param conversationId 会话 ID
     * @param operator       当前登录用户
     * @return 会话与判定事实，供后续判定复用
     * @throws BusinessException 会话不存在或非参与方时抛出 404
     */
    public Access requireParticipant(Long conversationId, LoginUser operator) {
        Conversation conversation = conversationMapper.selectById(conversationId);
        if (conversation == null) {
            log.warn("会话不存在, conversationId={}, operatorId={}", conversationId, operator.id());
            throw new BusinessException(404, MSG_NOT_FOUND);
        }
        ConversationFacts facts = factsLoader.load(conversation);
        if (!facts.includes(operator.id())) {
            log.warn("会话越权访问被拒绝, conversationId={}, operatorId={}",
                    conversationId, operator.id());
            throw new BusinessException(404, MSG_NOT_FOUND);
        }
        return new Access(conversation, facts);
    }

    /**
     * 校验会话可写，只读时 409。
     *
     * @param access   已通过参与方校验的会话
     * @param operator 当前登录用户，用于日志
     * @throws BusinessException 会话只读时抛出 409
     */
    public void assertWritable(Access access, LoginUser operator) {
        if (access.facts().isReadOnly()) {
            log.warn("会话只读，拒绝发送, conversationId={}, type={}, operatorId={}",
                    access.conversation().getId(), access.conversation().getType(), operator.id());
            throw new BusinessException(409, MSG_CLOSED);
        }
    }

    /**
     * 一步完成「参与方 + 可写」校验，发送消息统一走这里。
     *
     * @param conversationId 会话 ID
     * @param operator       当前登录用户
     * @return 会话与判定事实
     * @throws BusinessException 不存在/非参与方 404；只读 409
     */
    public Access requireWritable(Long conversationId, LoginUser operator) {
        Access access = requireParticipant(conversationId, operator);
        assertWritable(access, operator);
        return access;
    }

    /**
     * 通过校验的会话与事实。
     *
     * @param conversation 会话实体
     * @param facts        判定事实，Service 可直接用于组装只读标记
     */
    public record Access(Conversation conversation, ConversationFacts facts) {
    }
}
