package com.servicedesk.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.servicedesk.common.api.PageResult;
import com.servicedesk.common.config.KbIndexExecutorConfig;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.dto.request.kb.KbArticleQueryRequest;
import com.servicedesk.dto.request.kb.KbArticleSaveRequest;
import com.servicedesk.entity.enums.FileBizType;
import com.servicedesk.entity.enums.KbArticleStatus;
import com.servicedesk.entity.kb.KbArticle;
import com.servicedesk.mapper.KbArticleMapper;
import com.servicedesk.service.KbArticleService;
import com.servicedesk.service.ai.KbIndexService;
import com.servicedesk.service.support.QdrantKbStore;
import com.servicedesk.storage.FileStorageService;
import com.servicedesk.storage.StoredFile;
import com.servicedesk.vo.KbArticleIndexVO;
import com.servicedesk.vo.KbArticleVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 知识文章管理服务实现（K-01）。
 *
 * <p>
 * 属于业务实现层，只操作 MySQL 的 {@code kb_article}；Qdrant 的知识分块
 * 由 K-02 的索引流程负责。四条约定：
 * </p>
 *
 * <ul>
 * <li>状态、分块数、版本在新增时显式赋值，不依赖数据库默认值，保证响应字段完整；</li>
 * <li>只有正文或分类变化才把状态置回 PENDING、内容版本加一并清空失败原因，
 * 仅改标题/来源不影响索引；</li>
 * <li>分类与来源允许清空，因此更新走 {@code LambdaUpdateWrapper.set}，
 * 不能使用会跳过 null 的 {@code updateById}；</li>
 * <li>标题不要求唯一，同主题允许多个版本，不在这里查重。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KbArticleServiceImpl implements KbArticleService {

    /** 知识文章 Mapper，只操作 MySQL 的 kb_article。 */
    private final KbArticleMapper kbArticleMapper;

    private final FileStorageService fileStorageService;
    private final ThreadPoolExecutor kbIndexExecutor;
    private final KbIndexService kbIndexService;

    /** 知识分块向量存储：删除文章时同步清理 Qdrant 分块，避免残留块被检索命中。 */
    private final QdrantKbStore qdrantKbStore;

    /**
     * 分页查询文章列表。
     *
     * <p>
     * 三个筛选条件都为空即不过滤。排序以更新时间倒序为主、id 倒序兜底，
     * 避免同一秒更新的记录在翻页时顺序漂移。列表项不装配正文。
     * </p>
     *
     * @param query 查询条件
     * @return 分页结果
     */
    @Override
    public PageResult<KbArticleVO> page(KbArticleQueryRequest query) {
        LambdaQueryWrapper<KbArticle> wrapper = Wrappers.<KbArticle>lambdaQuery()
                .orderByDesc(KbArticle::getUpdatedAt)
                .orderByDesc(KbArticle::getId);

        String keyword = trimToNull(query.getKeyword());
        if (keyword != null) {
            wrapper.like(KbArticle::getTitle, keyword);
        }

        String category = trimToNull(query.getCategory());
        if (category != null) {
            wrapper.eq(KbArticle::getCategory, category);
        }

        // 状态先归一化再比对：库里只存大写枚举名，前端传小写也能命中
        String status = trimToNull(query.getStatus());
        if (status != null) {
            wrapper.eq(KbArticle::getStatus, KbArticleStatus.from(status).name());
        }

        IPage<KbArticle> page = kbArticleMapper.selectPage(
                new Page<>(query.getPage(), query.getSize()), wrapper);
        return PageResult.from(page, article -> toVO(article, false));
    }

    /**
     * 新增手工文章。
     *
     * <p>
     * 状态、分块数、版本由业务显式赋值；插入后回查一次，补齐数据库生成的
     * 创建/更新时间，保证响应与接口 6.2 的样例一致。正文不做 trim，
     * 保留 Markdown 的前导空格与代码块缩进。
     * </p>
     *
     * @param request 新增入参
     * @return 新建文章
     */
    @Override
    @Transactional
    public KbArticleVO create(KbArticleSaveRequest request) {
        KbArticle article = new KbArticle();
        article.setTitle(request.getTitle().trim());
        article.setCategory(trimToNull(request.getCategory()));
        article.setContent(request.getContent());
        article.setSource(trimToNull(request.getSource()));
        article.setStatus(KbArticleStatus.PENDING.name());
        article.setChunkCount(0);
        article.setVersion(1);
        kbArticleMapper.insert(article);

        // 数据库默认值不会回填到实体，回查一次拿 created_at / updated_at
        KbArticle saved = kbArticleMapper.selectById(article.getId());
        log.info("新增知识文章成功, articleId={}, title={}, operatorId={}",
                saved.getId(), saved.getTitle(), UserContext.getUserId());
        return toVO(saved, true);
    }

    /**
     * 查询文章详情。
     *
     * @param id 文章 ID
     * @return 文章详情，含正文
     * @throws BusinessException 文章不存在时抛出 404
     */
    @Override
    public KbArticleVO detail(Long id) {
        return toVO(requireArticle(id), true);
    }

    /**
     * 修改文章。
     *
     * <p>
     * 正文或分类变化时回到 PENDING、内容版本加一并清空失败原因；都未变化时
     * 只更新标题与来源，不动索引状态。使用 {@code LambdaUpdateWrapper} 显式赋值，
     * 保证分类、来源可以被清空成 null。
     * </p>
     *
     * @param id      文章 ID
     * @param request 修改入参
     * @return 修改后的文章
     * @throws BusinessException 文章不存在时抛出 404
     */
    @Override
    @Transactional
    public KbArticleVO update(Long id, KbArticleSaveRequest request) {
        KbArticle article = requireArticle(id);

        String title = request.getTitle().trim();
        String category = trimToNull(request.getCategory());
        String content = request.getContent();
        String source = trimToNull(request.getSource());

        // 分类按归一化后的值比较，避免 null 与空串被当成"有变化"
        boolean contentChanged = !Objects.equals(article.getContent(), content)
                || !Objects.equals(article.getCategory(), category);

        LambdaUpdateWrapper<KbArticle> update = Wrappers.<KbArticle>lambdaUpdate()
                .eq(KbArticle::getId, id)
                .set(KbArticle::getTitle, title)
                .set(KbArticle::getCategory, category)
                .set(KbArticle::getContent, content)
                .set(KbArticle::getSource, source);
        if (contentChanged) {
            update.set(KbArticle::getStatus, KbArticleStatus.PENDING.name())
                    .set(KbArticle::getVersion, article.getVersion() + 1)
                    .set(KbArticle::getErrorMessage, null);
        }
        kbArticleMapper.update(null, update);

        KbArticle saved = kbArticleMapper.selectById(id);
        log.info("修改知识文章成功, articleId={}, title={}, contentChanged={}, status={}, version={}, operatorId={}",
                id, saved.getTitle(), contentChanged, saved.getStatus(), saved.getVersion(),
                UserContext.getUserId());
        return toVO(saved, true);
    }

    /**
     * 删除文章。
     *
     * <p>
     * 三步顺序固定：先清 Qdrant 分块（跨库无事务，失败直接上抛让用户重试，
     * 否则残留块会被检索命中），再尽力删除 COS 原文件（失败只记日志，开发文档 7.17
     * 要求不阻断文章删除），最后删 MySQL 行。
     * </p>
     *
     * @param id 文章 ID
     * @throws BusinessException 文章不存在时抛出 404
     */
    @Override
    @Transactional
    public void delete(Long id) {
        KbArticle article = requireArticle(id);
        qdrantKbStore.deleteByArticle(article.getTenantId(), id);
        if (article.getFileUrl() != null && !article.getFileUrl().isBlank()) {
            try {
                fileStorageService.deleteByUrl(article.getFileUrl());
            } catch (RuntimeException e) {
                log.warn("删除知识文档原文件失败，需人工清理，fileUrl={}", article.getFileUrl(), e);
            }
        }
        kbArticleMapper.deleteById(id);
        log.info("删除知识文章成功, articleId={}, title={}, operatorId={}",
                id, article.getTitle(), UserContext.getUserId());
    }

    @Override
    public KbArticleVO upload(MultipartFile file, String title, String category, String source) {
        FileBizType type = FileBizType.KB;
        if (file == null || file.isEmpty()) {
            throw new BusinessException(400, "文件不能为空");
        }
        String fileName = normalizeFileName(file);
        String extension = extensionOf(fileName);
        if (!type.supports(extension)) {
            throw new BusinessException(400, "不支持的文件类型");
        }
        if (file.getSize() > type.getMaxSizeBytes()) {
            throw new BusinessException(413, "文件大小超限，单个文件不能超过" + type.getMaxSizeMb() + "MB");
        }
        StoredFile stored = fileStorageService.upload(type.getObjectDir(), fileName, file.getContentType(),
                readBytes(file));
        KbArticle article = new KbArticle();
        article.setTitle(title == null || title.isBlank() ? fileName : title.trim());
        article.setCategory(trimToNull(category));
        article.setContent("");
        article.setSource(trimToNull(source));
        article.setFileUrl(stored.url());
        article.setStatus(KbArticleStatus.PARSING.name());
        article.setChunkCount(0);
        article.setVersion(1);
        try {
            kbArticleMapper.insert(article);
        } catch (RuntimeException e) {
            try {
                fileStorageService.deleteByUrl(stored.url());
            } catch (RuntimeException ex) {
                log.error("补偿删除COS对象失败，需人工清理，fileUrl={}", stored.url(), ex);
            }
            log.error("知识文档落库失败，fileName={}，operatorId = {}", fileName, UserContext.getUserId(), e);
            throw new BusinessException(500, "知识文档保存失败，请稍后重试");
        }
        try {
            kbIndexExecutor.execute(wrapWithTenantContext(() -> kbIndexService.parseAndIndex(article.getId())));
        } catch (RejectedExecutionException e) {
            kbArticleMapper.update(null, Wrappers.<KbArticle>lambdaUpdate()
                    .eq(KbArticle::getId, article.getId())
                    .set(KbArticle::getStatus, KbArticleStatus.FAILED.name())
                    .set(KbArticle::getErrorMessage, "索引任务排队已满，请稍后重建"));
            log.warn("索引任务投递被拒，articleId={}", article.getId());
        }
        KbArticle saved = kbArticleMapper.selectById(article.getId());
        return toVO(saved, false);
    }

    @Override
    public KbArticleIndexVO rebuild(Long id) {
        requireArticle(id);
        int affected = kbArticleMapper.update(
                new LambdaUpdateWrapper<KbArticle>()
                        .eq(KbArticle::getId, id)
                        .in(KbArticle::getStatus,
                                KbArticleStatus.PENDING.name(),
                                KbArticleStatus.READY.name(),
                                KbArticleStatus.FAILED.name())
                        .set(KbArticle::getStatus, KbArticleStatus.INDEXING.name())
                        .set(KbArticle::getErrorMessage, null));
        if (affected == 0) {
            KbArticle latest = kbArticleMapper.selectById(id);
            if (latest == null) {
                throw new BusinessException(404, "知识文章不存在");
            }
            log.warn("重建索引被拒绝：状态冲突，articleId = {}，status={}，operatorId={}", id, latest.getStatus(),
                    UserContext.getUserId());
            throw new BusinessException(409, " 文章正在索引中，请稍后重试");
        }
        try {
            kbIndexExecutor.execute(wrapWithTenantContext(() -> kbIndexService.index(id)));
        } catch (RejectedExecutionException e) {
            kbArticleMapper.update(new LambdaUpdateWrapper<KbArticle>()
                    .eq(KbArticle::getId, id)
                    .set(KbArticle::getStatus, KbArticleStatus.FAILED.name())
                    .set(KbArticle::getErrorMessage, "索引任务排队已满，请稍后重试"));
            log.warn("索引任务投递被拒，articleId={}", id);
            throw new BusinessException(503, "索引任务繁忙，请稍后重试");
        }
        log.info("重建索引已投递, articleId={}, operatorId={}", id, UserContext.getUserId());
        return KbArticleIndexVO.builder()
                .articleId(id)
                .status(KbArticleStatus.INDEXING.name())
                .build();
    }

    private String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return null;
        }
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private byte[] readBytes(MultipartFile file) {
        try {
            return file.getBytes();
        } catch (IOException e) {
            log.warn("知识文档读取失败，fileName={},operatorId={}", file.getOriginalFilename(), UserContext.getUserId());
            throw new BusinessException(400, "文件读取失败，请重新上传");
        }
    }

    private String normalizeFileName(MultipartFile file) {
        String raw = file.getOriginalFilename();
        if (raw == null || raw.isBlank()) {
            return "document";
        }
        String trimmed = raw.trim();
        int separator = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        String name = separator >= 0 ? trimmed.substring(separator + 1) : trimmed;
        if (name.isBlank()) {
            return "document";
        }
        return name.length() > 255 ? name.substring(0, 255) : name;
    }

    /**
     * 给索引任务带上提交线程的租户上下文。
     *
     * <p>
     * 索引线程池是普通 {@link ThreadPoolExecutor}，不继承调用线程的 {@code ThreadLocal}；
     * 而索引过程要读写 MySQL，缺失上下文会被 {@code TenantLineHandler} 直接拒绝。
     * 因此在提交线程捕获快照，池线程内设置，执行完必须清理，
     * 否则线程复用时会把上一个租户串到下一个索引任务上。
     * </p>
     *
     * @param task 索引任务
     * @return 带租户上下文的任务
     */
    private Runnable wrapWithTenantContext(Runnable task) {
        Long tenantId = TenantContext.get();
        String tenantType = TenantContext.getType();
        String tenantCode = TenantContext.getCode();
        return () -> {
            TenantContext.set(tenantId, tenantType, tenantCode);
            try {
                task.run();
            } finally {
                TenantContext.clear();
            }
        };
    }

    /**
     * 按 ID 查询文章，不存在时抛 404。
     *
     * @param id 文章 ID
     * @return 文章实体
     * @throws BusinessException 文章不存在时抛出 404
     */
    private KbArticle requireArticle(Long id) {
        KbArticle article = kbArticleMapper.selectById(id);
        if (article == null) {
            log.warn("知识文章不存在, articleId={}, operatorId={}", id, UserContext.getUserId());
            throw new BusinessException(404, "知识文章不存在");
        }
        return article;
    }

    /**
     * 实体转视图对象。
     *
     * @param article     文章实体
     * @param withContent 是否输出正文；列表传 false，详情与写操作传 true
     * @return 文章视图
     */
    private KbArticleVO toVO(KbArticle article, boolean withContent) {
        return KbArticleVO.builder()
                .id(article.getId())
                .title(article.getTitle())
                .category(article.getCategory())
                .content(withContent ? article.getContent() : null)
                .source(article.getSource())
                .fileUrl(article.getFileUrl())
                .status(article.getStatus())
                .errorMessage(article.getErrorMessage())
                .chunkCount(article.getChunkCount())
                .version(article.getVersion())
                .createdAt(article.getCreatedAt())
                .updatedAt(article.getUpdatedAt())
                .build();
    }

    /**
     * 空白字符串转 null，供可空字段落库使用。
     *
     * @param value 原始值
     * @return 去首尾空白后的值；原值为 null 或全空白时返回 null
     */
    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

}
