package com.servicedesk.service.impl;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.servicedesk.common.api.PageResult;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.common.tenant.TenantResolver;
import com.servicedesk.dto.request.conversation.ConversationMessageQueryRequest;
import com.servicedesk.dto.request.conversation.ConversationMessageSendRequest;
import com.servicedesk.dto.request.conversation.ConversationQueryRequest;
import com.servicedesk.dto.request.conversation.ConversationReadRequest;
import com.servicedesk.dto.request.conversation.PlatformConversationStartRequest;
import com.servicedesk.domain.conversation.ConversationFacts;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.ConversationMessage;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Tenant;
import com.servicedesk.entity.enums.ConversationType;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.mapper.ConversationMapper;
import com.servicedesk.mapper.ConversationMessageMapper;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TenantMapper;
import com.servicedesk.service.ConversationQueryService;
import com.servicedesk.service.ConversationService;
import com.servicedesk.service.ConversationUnreadService;
import com.servicedesk.service.PlatformConversationService;
import com.servicedesk.service.support.conversation.ConversationAccessGuard;
import com.servicedesk.service.support.conversation.ConversationAssembler;
import com.servicedesk.service.support.conversation.ConversationFactsLoader;
import com.servicedesk.service.support.conversation.ConversationWriter;
import com.servicedesk.vo.ConversationMessageVO;
import com.servicedesk.vo.ConversationVO;
import com.servicedesk.vo.PlatformConversationVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 平台会话服务实现（F-08），对应接口文档第 10.5 节与开发文档 7.23.7。
 *
 * <p>
 * 属于业务实现层。核心约束有三条：
 * </p>
 * <ul>
 * <li>会话归属企业租户：平台上下文插入会把 {@code tenant_id} 写成平台租户，企业侧将完全看不到，
 * 因此所有读写都在 {@link #runAsTenant} 里切到目标企业租户后执行；</li>
 * <li>跨租户查询只出现在「定位会话」与「展示名」两处，参与方校验一律显式比对，非参与方 404；</li>
 * <li>不提供红点汇总：平台侧没有未读入口，企业侧的未读仍走 3.13。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PlatformConversationServiceImpl implements PlatformConversationService {

    /** 租户不存在或不是企业租户的统一提示。 */
    private static final String MSG_TENANT_NOT_FOUND = "租户不存在";

    /** 企业联系人（租户首个管理员）缺失时的提示。 */
    private static final String MSG_CONTACT_NOT_FOUND = "企业联系人不存在";

    /** 白名单外的账号发起平台会话时的统一提示，与直聊一致，避免暴露联系人规则。 */
    private static final String MSG_USER_NOT_FOUND = "用户不存在";

    /** 平台管理员全部停用时的提示。 */
    private static final String MSG_PLATFORM_ADMIN_NOT_FOUND = "平台管理员不存在";

    /** 会话 Mapper。 */
    private final ConversationMapper conversationMapper;

    /** 消息 Mapper，回填会话摘要。 */
    private final ConversationMessageMapper messageMapper;

    /** 用户 Mapper，定位企业联系人与展示名。 */
    private final SysUserMapper sysUserMapper;

    /** 租户 Mapper；{@code tenant} 表不受租户注入约束，可跨租户查询。 */
    private final TenantMapper tenantMapper;

    /** 会话创建器。 */
    private final ConversationWriter conversationWriter;

    /** 事实加载器，企业侧发起后回填只读标记。 */
    private final ConversationFactsLoader factsLoader;

    /** 出参装配器，企业侧发起返回企业侧会话视图。 */
    private final ConversationAssembler assembler;

    /** 企业侧消息查询服务，切到企业租户后复用。 */
    private final ConversationQueryService conversationQueryService;

    /** 企业侧发送服务，切到企业租户后复用。 */
    private final ConversationService conversationService;

    /** 企业侧已读服务，切到企业租户后复用。 */
    private final ConversationUnreadService conversationUnreadService;

    /**
     * 分页查询当前平台管理员参与的平台会话。
     *
     * @param query 分页参数
     * @return 按最后消息时间倒序的会话分页
     */
    @Override
    public PageResult<PlatformConversationVO> page(ConversationQueryRequest query) {
        Long operatorId = UserContext.getUserId();
        long total = conversationMapper.countPlatform(operatorId);
        long offset = (long) (query.getPage() - 1) * query.getSize();
        List<Conversation> records = total == 0
                ? List.of()
                : conversationMapper.selectPlatformPage(operatorId, offset, query.getSize());
        Page<Conversation> page = new Page<>(query.getPage(), query.getSize());
        page.setTotal(total);
        page.setRecords(records);

        Map<Long, Tenant> tenants = loadTenants(records);
        Map<Long, SysUser> peers = loadPeers(records, operatorId);
        Map<Long, ConversationMessage> lastMessages = loadLastMessages(records);

        return PageResult.from(page, item -> toVO(item,
                peers.get(peerIdOf(item, operatorId)),
                tenants.get(item.getTenantId()),
                lastMessages.get(item.getId())));
    }

    /**
     * 发起或获取指定企业的平台会话。
     *
     * @param request 目标租户
     * @return 会话视图
     * @throws BusinessException 租户不存在或企业联系人缺失时抛出 404
     */
    @Override
    public PlatformConversationVO start(PlatformConversationStartRequest request) {
        LoginUser operator = UserContext.getRequired();
        Tenant tenant = requireTenant(request.getTenantId());
        SysUser platformUser = sysUserMapper.selectById(operator.id());
        if (platformUser == null) {
            log.warn("发起平台会话被拒绝：平台账号不可用, operatorId={}", operator.id());
            throw new BusinessException(401, "登录异常，请重新登录！");
        }
        return runAsTenant(tenant.getId(), () -> {
            SysUser contact = findTenantContact();
            if (contact == null) {
                log.warn("发起平台会话被拒绝：企业联系人缺失, tenantId={}, operatorId={}",
                        tenant.getId(), operator.id());
                throw new BusinessException(404, MSG_CONTACT_NOT_FOUND);
            }
            Conversation conversation = conversationWriter.getOrCreatePlatform(platformUser, contact);
            // 新建会话的 tenant_id 由租户拦截器写库，实体字段不会自动回填，这里按已知租户补齐
            conversation.setTenantId(tenant.getId());
            log.info("发起平台会话成功, conversationId={}, tenantId={}, operatorId={}",
                    conversation.getId(), tenant.getId(), operator.id());
            return toVO(conversation, contact, tenant,
                    loadLastMessages(List.of(conversation)).get(conversation.getId()));
        });
    }

    /**
     * 企业侧由企业联系人发起或获取平台会话。
     *
     * <p>
     * 当前租户上下文就是企业租户，插入的会话自然归属企业，不需要切换上下文；
     * 对方固定为平台租户中 ID 最小的启用平台管理员，企业侧不能指定。
     * </p>
     *
     * @return 会话视图
     * @throws BusinessException 当前账号不是企业联系人 404；无启用平台管理员 404
     */
    @Override
    public ConversationVO startByTenant() {
        LoginUser operator = UserContext.getRequired();
        if (Role.from(operator.role()) != Role.ADMIN) {
            log.warn("企业侧发起平台会话被拒绝：非管理员, operatorId={}, role={}",
                    operator.id(), operator.role());
            throw new BusinessException(404, MSG_USER_NOT_FOUND);
        }
        SysUser tenantContact = findTenantContact();
        if (tenantContact == null || !Objects.equals(tenantContact.getId(), operator.id())) {
            log.warn("企业侧发起平台会话被拒绝：不是企业联系人, operatorId={}", operator.id());
            throw new BusinessException(404, MSG_USER_NOT_FOUND);
        }
        SysUser platformAdmin = sysUserMapper.selectFirstPlatformAdmin();
        if (platformAdmin == null) {
            log.warn("企业侧发起平台会话被拒绝：无启用平台管理员, tenantId={}", tenantContact.getTenantId());
            throw new BusinessException(404, MSG_PLATFORM_ADMIN_NOT_FOUND);
        }
        Conversation conversation = conversationWriter.getOrCreatePlatform(platformAdmin, tenantContact);
        // 新建会话的 tenant_id 由租户拦截器写库，实体字段不会自动回填，这里按当前租户补齐
        conversation.setTenantId(TenantContext.getRequiredId());
        ConversationFacts facts = factsLoader.load(conversation);
        ConversationMessage lastMessage = messageMapper
                .selectLastByConversationIds(List.of(conversation.getId()))
                .stream()
                .findFirst()
                .orElse(null);
        log.info("企业侧发起平台会话成功, conversationId={}, tenantId={}, operatorId={}",
                conversation.getId(), conversation.getTenantId(), operator.id());
        return assembler.toConversationVO(conversation, operator.id(), platformAdmin, null, facts,
                lastMessage);
    }

    /**
     * 查询平台会话消息。
     *
     * @param conversationId 会话 ID
     * @param query          分页参数
     * @return 消息分页
     */
    @Override
    public PageResult<ConversationMessageVO> pageMessages(Long conversationId,
            ConversationMessageQueryRequest query) {
        Conversation conversation = requirePlatformConversation(conversationId);
        return runAsTenant(conversation.getTenantId(),
                () -> conversationQueryService.pageMessages(conversationId, query));
    }

    /**
     * 向平台会话发送消息。
     *
     * @param conversationId 会话 ID
     * @param request        发送入参
     * @return 已落库的消息
     */
    @Override
    public ConversationMessageVO send(Long conversationId,
            ConversationMessageSendRequest request) {
        Conversation conversation = requirePlatformConversation(conversationId);
        return runAsTenant(conversation.getTenantId(),
                () -> conversationService.send(conversationId, request));
    }

    /**
     * 推进平台会话的已读游标。
     *
     * @param conversationId 会话 ID
     * @param request        已读入参
     */
    @Override
    public void markRead(Long conversationId, ConversationReadRequest request) {
        Conversation conversation = requirePlatformConversation(conversationId);
        runAsTenant(conversation.getTenantId(), () -> {
            conversationUnreadService.markRead(conversationId, request);
            return null;
        });
    }

    /**
     * 定位并校验平台会话：必须存在、类型为 PLATFORM 且当前平台管理员是参与方。
     *
     * <p>越权与不存在统一 404，避免通过响应差异枚举他人会话。</p>
     *
     * @param conversationId 会话 ID
     * @return 会话实体，{@code tenantId} 已带出
     * @throws BusinessException 不满足条件时抛出 404
     */
    private Conversation requirePlatformConversation(Long conversationId) {
        Long operatorId = UserContext.getUserId();
        Conversation conversation = conversationMapper.selectByIdAcrossTenants(conversationId);
        boolean accessible = conversation != null
                && ConversationType.PLATFORM.name().equals(conversation.getType())
                && conversation.getTenantId() != null
                && (Objects.equals(conversation.getParticipantAId(), operatorId)
                || Objects.equals(conversation.getParticipantBId(), operatorId));
        if (!accessible) {
            log.warn("平台会话访问被拒绝, conversationId={}, operatorId={}", conversationId, operatorId);
            throw new BusinessException(404, ConversationAccessGuard.MSG_NOT_FOUND);
        }
        return conversation;
    }

    /**
     * 校验目标租户存在且为企业租户。
     *
     * @param tenantId 租户 ID
     * @return 租户实体
     * @throws BusinessException 不存在或为平台记录时抛出 404
     */
    private Tenant requireTenant(Long tenantId) {
        Tenant tenant = tenantMapper.selectById(tenantId);
        if (tenant == null || !TenantResolver.TYPE_TENANT.equals(tenant.getType())) {
            log.warn("平台会话被拒绝：租户不存在或为平台记录, tenantId={}", tenantId);
            throw new BusinessException(404, MSG_TENANT_NOT_FOUND);
        }
        return tenant;
    }

    /**
     * 在企业租户上下文中执行动作，结束后恢复原上下文。
     *
     * <p>
     * 必须恢复而不是直接清理：平台请求后续还要写日志、组装响应，
     * 上下文被清空会让同一请求里后续的持久层调用抛「租户上下文缺失」。
     * </p>
     *
     * @param tenantId 目标企业租户 ID
     * @param action   动作
     * @param <T>      返回类型
     * @return 动作结果
     */
    private <T> T runAsTenant(Long tenantId, Supplier<T> action) {
        Long previousId = TenantContext.get();
        String previousType = TenantContext.getType();
        String previousCode = TenantContext.getCode();
        TenantContext.set(tenantId, TenantResolver.TYPE_TENANT, previousCode);
        try {
            return action.get();
        } finally {
            if (previousId == null) {
                TenantContext.clear();
            } else {
                TenantContext.set(previousId, previousType, previousCode);
            }
        }
    }

    /**
     * 查找企业联系人：该租户 ID 最小的 ADMIN 账号，即开通租户时创建的那个。
     *
     * <p>必须已切到企业租户上下文，否则会查到平台自己的管理员。</p>
     *
     * @return 企业联系人账号，租户内没有管理员时为 null
     */
    private SysUser findTenantContact() {
        return sysUserMapper.selectList(Wrappers.<SysUser>lambdaQuery()
                        .eq(SysUser::getRole, Role.ADMIN.name())
                        .orderByAsc(SysUser::getId)
                        .last("LIMIT 1"))
                .stream()
                .findFirst()
                .orElse(null);
    }

    /**
     * 批量加载会话所属租户。
     *
     * @param conversations 当前页会话
     * @return 租户 ID 到租户实体的映射
     */
    private Map<Long, Tenant> loadTenants(List<Conversation> conversations) {
        Set<Long> tenantIds = conversations.stream()
                .map(Conversation::getTenantId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (tenantIds.isEmpty()) {
            return Map.of();
        }
        return tenantMapper.selectByIds(tenantIds).stream()
                .collect(Collectors.toMap(Tenant::getId, item -> item));
    }

    /**
     * 批量加载企业联系人账号（跨租户，仅用于展示名与启用状态）。
     *
     * @param conversations 当前页会话
     * @param operatorId    当前平台管理员 ID
     * @return 用户 ID 到账号的映射
     */
    private Map<Long, SysUser> loadPeers(List<Conversation> conversations, Long operatorId) {
        Set<Long> peerIds = conversations.stream()
                .map(item -> peerIdOf(item, operatorId))
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (peerIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, SysUser> peers = new HashMap<>();
        sysUserMapper.selectByIdsAcrossTenants(peerIds)
                .forEach(user -> peers.put(user.getId(), user));
        return peers;
    }

    /**
     * 批量加载会话最后一条消息（跨租户）。
     *
     * @param conversations 当前页会话
     * @return 会话 ID 到最后一条消息的映射
     */
    private Map<Long, ConversationMessage> loadLastMessages(List<Conversation> conversations) {
        if (conversations.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = conversations.stream().map(Conversation::getId).toList();
        return messageMapper.selectLastByConversationIdsAcrossTenants(ids).stream()
                .collect(Collectors.toMap(ConversationMessage::getConversationId, item -> item));
    }

    /**
     * 取会话中与企业联系人相对的另一方 ID（即企业联系人）。
     *
     * @param conversation 会话
     * @param operatorId   当前平台管理员 ID
     * @return 企业联系人用户 ID
     */
    private Long peerIdOf(Conversation conversation, Long operatorId) {
        return Objects.equals(conversation.getParticipantAId(), operatorId)
                ? conversation.getParticipantBId()
                : conversation.getParticipantAId();
    }

    /**
     * 实体转视图。
     *
     * @param conversation 会话实体
     * @param peer         企业联系人账号，可为 null
     * @param tenant       所属租户，可为 null
     * @param lastMessage  最后一条消息，可为 null
     * @return 平台会话视图
     */
    private PlatformConversationVO toVO(Conversation conversation, SysUser peer, Tenant tenant,
            ConversationMessage lastMessage) {
        ConversationVO.LastMessageBrief brief = lastMessage == null
                ? null
                : new ConversationVO.LastMessageBrief(
                        lastMessage.getContent(), lastMessage.getSenderId(),
                        lastMessage.getCreatedAt());
        boolean readonly = !isTenantActive(tenant) || !isActive(peer);
        return PlatformConversationVO.builder()
                .id(conversation.getId())
                .type(conversation.getType())
                .tenantId(conversation.getTenantId())
                .tenantCode(tenant == null ? null : tenant.getCode())
                .tenantName(tenant == null ? null : tenant.getName())
                .peerId(peer == null ? null : peer.getId())
                .peerName(peer == null ? null : peer.getDisplayName())
                .peerRole(peer == null ? null : peer.getRole())
                .lastMessage(brief)
                .readonly(readonly)
                .lastMessageAt(conversation.getLastMessageAt())
                .build();
    }

    /**
     * 判断租户是否启用。
     *
     * @param tenant 租户，可为 null
     * @return true 表示存在且状态为 ACTIVE
     */
    private boolean isTenantActive(Tenant tenant) {
        return tenant != null && TenantResolver.STATUS_ACTIVE.equals(tenant.getStatus());
    }

    /**
     * 判断账号是否启用。
     *
     * @param user 账号，可为 null
     * @return true 表示存在且 status=1
     */
    private boolean isActive(SysUser user) {
        return user != null && Integer.valueOf(1).equals(user.getStatus());
    }
}
