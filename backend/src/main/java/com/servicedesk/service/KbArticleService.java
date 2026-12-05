package com.servicedesk.service;

import org.springframework.web.multipart.MultipartFile;

import com.servicedesk.common.api.PageResult;
import com.servicedesk.dto.request.kb.KbArticleQueryRequest;
import com.servicedesk.dto.request.kb.KbArticleSaveRequest;
import com.servicedesk.vo.KbArticleIndexVO;
import com.servicedesk.vo.KbArticleVO;

/**
 * 知识文章管理服务，对应接口文档 6.1 - 6.5（K-01）。
 *
 * <p>
 * 属于业务接口层，只声明契约，不写实现细节。权限与参数绑定在 Controller，
 * 入参归一化、状态回落与数据校验在实现类；K-02 的索引触发后续从本接口扩展。
 * </p>
 */
public interface KbArticleService {

    /**
     * 分页查询文章列表，不返回正文。
     *
     * @param query 查询条件，keyword / category / status 均可为空
     * @return 分页结果，records 中不含 content
     */
    PageResult<KbArticleVO> page(KbArticleQueryRequest query);

    /**
     * 新增手工文章，初始状态 PENDING，等待索引。
     *
     * @param request 新增入参
     * @return 新建文章，含数据库填充的创建/更新时间
     */
    KbArticleVO create(KbArticleSaveRequest request);

    /**
     * 查询文章详情，含正文与失败原因。
     *
     * @param id 文章 ID
     * @return 文章详情
     * @throws com.servicedesk.common.exception.BusinessException 文章不存在时抛出 404
     */
    KbArticleVO detail(Long id);

    /**
     * 修改文章。
     *
     * <p>
     * 只有正文或分类发生变化时才回到 PENDING、内容版本加一并清空失败原因；
     * 仅改标题或来源不影响索引状态。分类与来源允许清空。
     * </p>
     *
     * @param id      文章 ID
     * @param request 修改入参
     * @return 修改后的文章，含正文
     * @throws com.servicedesk.common.exception.BusinessException 文章不存在时抛出 404
     */
    KbArticleVO update(Long id, KbArticleSaveRequest request);

    /**
     * 删除文章。
     *
     * <p>
     * 本期只删除 MySQL 的 kb_article；PostgreSQL 的分块与向量清理由 K-02 接入后补上。
     * </p>
     *
     * @param id 文章 ID
     * @throws com.servicedesk.common.exception.BusinessException 文章不存在时抛出 404
     */
    void delete(Long id);

    KbArticleVO upload(MultipartFile file, String title, String category, String source);

    KbArticleIndexVO rebuild(Long id);
}
