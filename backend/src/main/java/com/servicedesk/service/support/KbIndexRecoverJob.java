package com.servicedesk.service.support;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.common.tenant.TenantResolver;
import com.servicedesk.entity.enums.KbArticleStatus;
import com.servicedesk.entity.kb.KbArticle;
import com.servicedesk.mapper.KbArticleMapper;
import com.servicedesk.service.ai.KbIndexService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 知识库索引任务的补偿扫描（K-02）。
 *
 * <p>
 * 属于 service.support 的补偿任务。索引任务投递在内存线程池中，进程重启、投递被拒或
 * 任务异常都会让文章永久停在 PARSING / INDEXING；本任务按 {@code updated_at} 找出超时的
 * 文章重投，与 SLA 超时升级「队列为主、扫描兜底」的口径一致。
 * </p>
 *
 * <p>
 * 重复投递防护：重投前先用条件更新把 {@code updated_at} 推到当前（相当于续租），
 * 受影响行数为 1 才投递，因此同一篇文章在一个 stale 窗口内只会被重投一次。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KbIndexRecoverJob {

    /** 超过该分钟数仍未推进状态，视为任务丢失。 */
    private static final int STALE_MINUTE = 30;

    /** 单轮最多处理条数，避免一次扫描压满线程池。 */
    private static final int BATCH_SIZE = 20;

    /** 文章 Mapper。 */
    private final KbArticleMapper kbArticleMapper;

    /** 索引线程池，重投复用同一有界池。 */
    private final ThreadPoolExecutor kbIndexExecutor;

    /** 索引服务。 */
    private final KbIndexService kbIndexService;

    /** 业务时钟，禁止使用系统默认时区。 */
    private final Clock clock;

    /** 租户解析器，补偿扫描按启用租户逐个遍历。 */
    private final TenantResolver tenantResolver;

    /**
     * 每 5 分钟扫描一次卡住的文章并重投。
     *
     * <p>
     * 定时任务没有用户上下文，按启用租户逐个设置后再扫描；平台租户没有业务数据，跳过。
     * 单轮每租户上限 {@link #BATCH_SIZE} 条；没有待处理数据时不打日志，避免空转刷屏。
     * </p>
     */
    @Scheduled(cron = "0 */5 * * * *", zone = "Asia/Shanghai")
    public void recoverStaleArticles() {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime cutoff = now.minusMinutes(STALE_MINUTE);
        for (Long tenantId : tenantResolver.listActiveTenantIds()) {
            TenantContext.set(tenantId, TenantResolver.TYPE_TENANT, null);
            try {
                recoverForTenant(tenantId, now, cutoff);
            } finally {
                TenantContext.clear();
            }
        }
    }

    /**
     * 扫描并重投单个租户的卡住文章。
     *
     * @param tenantId 租户 ID
     * @param now      本轮基准时刻
     * @param cutoff   超出该时刻未推进视为任务丢失
     */
    private void recoverForTenant(Long tenantId, LocalDateTime now, LocalDateTime cutoff) {
        List<KbArticle> stale = kbArticleMapper.selectPage(new Page<>(1, BATCH_SIZE, false),
                new LambdaQueryWrapper<KbArticle>()
                        .select(KbArticle::getId, KbArticle::getStatus)
                        .in(KbArticle::getStatus, KbArticleStatus.PARSING.name(), KbArticleStatus.INDEXING.name())
                        .lt(KbArticle::getUpdatedAt, cutoff)
                        .orderByAsc(KbArticle::getUpdatedAt))
                .getRecords();
        if (stale.isEmpty()) {
            return;
        }
        int resubmitted = 0;
        for (KbArticle kbArticle : stale) {
            int affected = kbArticleMapper.update(null, new LambdaUpdateWrapper<KbArticle>()
                    .eq(KbArticle::getId, kbArticle.getId())
                    .in(KbArticle::getStatus, KbArticleStatus.PARSING.name(), KbArticleStatus.INDEXING.name())
                    .lt(KbArticle::getUpdatedAt, cutoff)
                    .set(KbArticle::getUpdatedAt, now));
            if (affected == 0) {
                continue;
            }
            resubmitted += submit(kbArticle, tenantId);
        }
        log.warn("知识库索引补偿扫描, tenantId={}, scanned={}, resubmitted={}",
                tenantId, stale.size(), resubmitted);
    }

    /**
     * 按当前状态重投对应入口，异步任务内恢复租户上下文。
     *
     * @param kbArticle 待重投文章
     * @param tenantId  租户 ID
     * @return 投递成功返回 1，被拒返回 0
     */
    private int submit(KbArticle kbArticle, Long tenantId) {
        boolean parsing = KbArticleStatus.PARSING.name().equals(kbArticle.getStatus());
        try {
            kbIndexExecutor.execute(() -> runWithTenant(tenantId, kbArticle.getId(), parsing));
            return 1;
        } catch (RejectedExecutionException e) {
            // 池满时不改状态：updated_at 已续租，下一轮窗口再试
            log.warn("知识库索引补偿投递被拒，articleId={}，status={}", kbArticle.getId(), kbArticle.getStatus());
            return 0;
        }
    }

    /**
     * 在线程池线程内恢复租户上下文后执行索引，执行完立即清理。
     *
     * @param tenantId  租户 ID
     * @param articleId 文章 ID
     * @param parsing   true 走解析入口，false 走重建索引入口
     */
    private void runWithTenant(Long tenantId, Long articleId, boolean parsing) {
        TenantContext.set(tenantId, TenantResolver.TYPE_TENANT, null);
        try {
            if (parsing) {
                kbIndexService.parseAndIndex(articleId);
            } else {
                kbIndexService.index(articleId);
            }
        } finally {
            TenantContext.clear();
        }
    }
}
