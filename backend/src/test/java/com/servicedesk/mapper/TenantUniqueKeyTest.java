package com.servicedesk.mapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Transactional;

import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.Device;
import com.servicedesk.entity.Team;
import com.servicedesk.entity.Tenant;
import com.servicedesk.entity.Ticket;
import com.servicedesk.support.TenantTestSupport;

/**
 * 租户内唯一键：同一业务键跨租户可重复，同一租户内重复必须被唯一索引拒绝。
 *
 * <p>
 * 属于持久化层测试。唯一索引已由 {@code V15__tenant.sql} 重建为
 * {@code (tenant_id, 业务键)}，本类守住「索引真的按租户拆分」：
 * 跨租户同名团队、同序列号设备、相同工单号、相同会话键都能共存；
 * 回到同一租户再插一次，必须抛 {@link DuplicateKeyException}（业务层据此转 409）。
 * </p>
 */
@SpringBootTest
@Transactional
class TenantUniqueKeyTest extends TenantTestSupport {

    /** 团队 Mapper。 */
    @Autowired
    private TeamMapper teamMapper;

    /** 设备 Mapper。 */
    @Autowired
    private DeviceMapper deviceMapper;

    /** 工单 Mapper。 */
    @Autowired
    private TicketMapper ticketMapper;

    /** 会话 Mapper。 */
    @Autowired
    private ConversationMapper conversationMapper;

    /**
     * 跨租户允许重复，同租户重复冲突。
     */
    @Test
    @DisplayName("唯一键：同名团队/同 SN 设备/相同工单号/相同会话键跨租户共存，同租户重复抛唯一键冲突")
    void shouldAllowSameBusinessKeyAcrossTenants() {
        Tenant other = insertExtraTenant("uk", "ACTIVE");
        String teamName = "售后一组-" + System.nanoTime();
        String serialNo = "UK-SN-" + System.nanoTime();
        String ticketNo = "TK20990101" + String.format("%06d", System.nanoTime() % 1_000_000);
        String conversationKey = "UK-D-" + System.nanoTime();

        insertTeam(teamName);
        insertDevice(serialNo);
        Ticket ownTicket = insertTicket(ticketNo);
        insertConversation(conversationKey);

        runAsTenant(other, () -> {
            insertTeam(teamName);
            insertDevice(serialNo);
            insertTicket(ticketNo);
            insertConversation(conversationKey);
        });

        assertThat(ownTicket.getId()).isNotNull();
        assertThatThrownBy(() -> insertTeam(teamName)).isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> insertDevice(serialNo)).isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> insertTicket(ticketNo)).isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> insertConversation(conversationKey)).isInstanceOf(DuplicateKeyException.class);
    }

    /**
     * 插入一个团队。
     *
     * @param name 团队名
     */
    private void insertTeam(String name) {
        Team team = new Team();
        team.setName(name);
        teamMapper.insert(team);
    }

    /**
     * 插入一台设备，客户 ID 只需非空，物理层没有外键约束。
     *
     * @param serialNo 序列号
     */
    private void insertDevice(String serialNo) {
        Device device = new Device();
        device.setCustomerId(1L);
        device.setSerialNo(serialNo);
        deviceMapper.insert(device);
    }

    /**
     * 插入一张工单，只填非空列。
     *
     * @param ticketNo 工单号
     * @return 已落库的工单
     */
    private Ticket insertTicket(String ticketNo) {
        Ticket ticket = new Ticket();
        ticket.setTicketNo(ticketNo);
        ticket.setTitle("唯一键用例工单");
        ticket.setDescription("仅用于验证租户内唯一键");
        ticket.setCustomerId(1L);
        ticket.setReporterId(1L);
        ticketMapper.insert(ticket);
        return ticket;
    }

    /**
     * 插入一个直聊会话。
     *
     * @param conversationKey 会话唯一键
     */
    private void insertConversation(String conversationKey) {
        Conversation conversation = new Conversation();
        conversation.setType("DIRECT");
        conversation.setConversationKey(conversationKey);
        conversation.setParticipantAId(900001L);
        conversation.setParticipantBId(900002L);
        conversationMapper.insert(conversation);
    }
}
