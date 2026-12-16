package com.servicedesk.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.ConversationMessage;
import com.servicedesk.entity.ConversationRead;
import com.servicedesk.entity.Customer;
import com.servicedesk.entity.Device;
import com.servicedesk.entity.Tenant;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.TicketAttachment;
import com.servicedesk.entity.TicketEvent;
import com.servicedesk.entity.kb.KbArticle;
import com.servicedesk.entity.kb.KbChunk;
import com.servicedesk.entity.kb.KbChunkHit;
import com.servicedesk.pg.mapper.KbChunkMapper;
import com.servicedesk.support.TenantTestSupport;

/**
 * 多租户隔离矩阵：两个租户各造一套业务数据，当前租户读不到对方的任何一行。
 *
 * <p>
 * 属于持久化层测试。租户条件由 {@code TenantLineInnerInterceptor} 注入，
 * 本类不写任何 {@code tenant_id} 条件，只验证「注入是否真的生效」；
 * PostgreSQL 的 {@code kb_chunk} 不在注入范围内，由检索 SQL 的显式租户参数守住。
 * </p>
 *
 * <p>
 * 断言只看「按对方主键读是否为空」，不做全表计数：
 * 全表计数会被并行用例与开发库演示数据污染，无法稳定复现。
 * </p>
 */
@SpringBootTest
@Transactional
class TenantIsolationTest extends TenantTestSupport {

    /** PG 分块用例的文章 ID，MySQL 侧允许不存在，属于跨库逻辑外键。 */
    private static final long OTHER_CHUNK_ARTICLE_ID = 990101L;

    /** 与 {@code kb_chunk.embedding vector(1024)} 一致。 */
    private static final int DIMENSIONS = 1024;

    /** 工单 Mapper。 */
    @Autowired
    private TicketMapper ticketMapper;

    /** 工单事件 Mapper。 */
    @Autowired
    private TicketEventMapper ticketEventMapper;

    /** 工单附件 Mapper。 */
    @Autowired
    private TicketAttachmentMapper ticketAttachmentMapper;

    /** 知识文章 Mapper。 */
    @Autowired
    private KbArticleMapper kbArticleMapper;

    /** 会话 Mapper。 */
    @Autowired
    private ConversationMapper conversationMapper;

    /** 会话消息 Mapper。 */
    @Autowired
    private ConversationMessageMapper conversationMessageMapper;

    /** 已读游标 Mapper。 */
    @Autowired
    private ConversationReadMapper conversationReadMapper;

    /** 客户 Mapper，造工单关联数据。 */
    @Autowired
    private CustomerMapper customerMapper;

    /** 设备 Mapper，造工单关联数据。 */
    @Autowired
    private DeviceMapper deviceMapper;

    /** PG 分块 Mapper。 */
    @Autowired
    private KbChunkMapper kbChunkMapper;

    /** 对方租户的工单 ID。 */
    private Long otherTicketId;

    /** 对方租户的会话 ID。 */
    private Long otherConversationId;

    /** 对方租户的文章 ID。 */
    private Long otherArticleId;

    /**
     * 清理 PG 分块：PG 与 MySQL 不在同一事务，必须手工删除。
     */
    @AfterEach
    void clearPgChunks() {
        kbChunkMapper.deleteByArticleId(OTHER_CHUNK_ARTICLE_ID);
    }

    /**
     * 跨租户读取全部为 0：工单、事件、附件、文章、会话、消息、已读游标与分块。
     */
    @Test
    @DisplayName("隔离：当前租户读不到其他租户的工单、事件、附件、文章、会话、消息与已读游标")
    void shouldNotReadOtherTenantData() {
        Tenant other = insertExtraTenant("iso", "ACTIVE");
        runAsTenant(other, () -> seedOtherTenant(other));

        assertThat(otherTicketId).isNotNull();
        assertThat(otherConversationId).isNotNull();
        assertThat(otherArticleId).isNotNull();

        assertThat(ticketMapper.selectById(otherTicketId)).isNull();
        assertThat(ticketEventMapper.selectList(Wrappers.<TicketEvent>lambdaQuery()
                .eq(TicketEvent::getTicketId, otherTicketId))).isEmpty();
        assertThat(ticketAttachmentMapper.selectList(Wrappers.<TicketAttachment>lambdaQuery()
                .eq(TicketAttachment::getTicketId, otherTicketId))).isEmpty();
        assertThat(kbArticleMapper.selectById(otherArticleId)).isNull();
        assertThat(conversationMapper.selectById(otherConversationId)).isNull();
        assertThat(conversationMessageMapper.selectList(Wrappers.<ConversationMessage>lambdaQuery()
                .eq(ConversationMessage::getConversationId, otherConversationId))).isEmpty();
        assertThat(conversationReadMapper.selectList(Wrappers.<ConversationRead>lambdaQuery()
                .eq(ConversationRead::getConversationId, otherConversationId))).isEmpty();

        List<KbChunkHit> vectorHits = kbChunkMapper.searchByVector(vectorLiteral(),
                testTenant().getId(), 0.65, 20);
        List<KbChunkHit> keywordHits = kbChunkMapper.searchByKeyword("租户B专属关键词",
                testTenant().getId(), 20);
        assertThat(vectorHits).noneMatch(hit -> hit.getArticleId().equals(OTHER_CHUNK_ARTICLE_ID));
        assertThat(keywordHits).noneMatch(hit -> hit.getArticleId().equals(OTHER_CHUNK_ARTICLE_ID));
    }

    /**
     * 在对方租户上下文下造一套完整业务数据。
     *
     * @param other 对方租户
     */
    private void seedOtherTenant(Tenant other) {
        Customer customer = new Customer();
        customer.setName("租户B客户-" + System.nanoTime());
        customerMapper.insert(customer);

        Device device = new Device();
        device.setCustomerId(customer.getId());
        device.setSerialNo("ISO-SN-" + System.nanoTime());
        deviceMapper.insert(device);

        Ticket ticket = new Ticket();
        ticket.setTicketNo("TK20991231" + String.format("%06d", System.nanoTime() % 1_000_000));
        ticket.setTitle("租户B工单");
        ticket.setDescription("仅用于隔离测试");
        ticket.setCustomerId(customer.getId());
        ticket.setReporterId(1L);
        ticketMapper.insert(ticket);
        otherTicketId = ticket.getId();

        TicketEvent event = new TicketEvent();
        event.setTicketId(ticket.getId());
        event.setType("CREATE");
        ticketEventMapper.insert(event);

        TicketAttachment attachment = new TicketAttachment();
        attachment.setTicketId(ticket.getId());
        attachment.setUploaderId(1L);
        attachment.setFileName("租户B附件.jpg");
        attachment.setFileUrl("https://cos.example.com/tenant-b/attachment.jpg");
        ticketAttachmentMapper.insert(attachment);

        KbArticle article = new KbArticle();
        article.setTitle("租户B知识文章");
        article.setContent("租户B专属关键词");
        kbArticleMapper.insert(article);
        otherArticleId = article.getId();

        Conversation conversation = new Conversation();
        conversation.setType("DIRECT");
        conversation.setConversationKey("ISO-D-" + System.nanoTime());
        conversation.setParticipantAId(900001L);
        conversation.setParticipantBId(900002L);
        conversationMapper.insert(conversation);
        otherConversationId = conversation.getId();

        ConversationMessage message = new ConversationMessage();
        message.setConversationId(conversation.getId());
        message.setSenderId(900001L);
        message.setContent("租户B的消息");
        conversationMessageMapper.insert(message);

        conversationReadMapper.upsertLastReadMessageId(conversation.getId(), 900002L, message.getId());

        KbChunk chunk = new KbChunk();
        chunk.setTenantId(other.getId());
        chunk.setArticleId(OTHER_CHUNK_ARTICLE_ID);
        chunk.setChunkNo(1);
        chunk.setHeading("租户B分块");
        chunk.setContent("租户B专属关键词");
        chunk.setTokenCount(10);
        chunk.setEmbedding(vectorLiteral());
        kbChunkMapper.insertBatch(List.of(chunk));
    }

    /**
     * 生成 1024 维向量字面量，维度与 {@code kb_chunk.embedding} 一致。
     *
     * @return 每个分量均为 0.1 的向量
     */
    private String vectorLiteral() {
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < DIMENSIONS; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append("0.1");
        }
        return builder.append(']').toString();
    }
}
