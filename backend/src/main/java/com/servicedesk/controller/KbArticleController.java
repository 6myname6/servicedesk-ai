package com.servicedesk.controller;

import com.servicedesk.common.api.PageResult;
import com.servicedesk.common.api.Result;
import com.servicedesk.dto.request.kb.KbArticleQueryRequest;
import com.servicedesk.dto.request.kb.KbArticleSaveRequest;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.security.RequiredRole;
import com.servicedesk.service.KbArticleService;
import com.servicedesk.vo.KbArticleIndexVO;
import com.servicedesk.vo.KbArticleVO;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 知识文章接口，对应接口文档 6.1 - 6.5（K-01）。
 *
 * <p>
 * 属于接口层，只做参数接收、{@code @Valid} 校验与响应包装。5 个接口权限一致，
 * 均为主管与管理员，因此统一标注在类上；报修人与工程师只能走检索，不能维护文章。
 * </p>
 *
 * <p>
 * 路径不含 {@code /api}：{@code server.servlet.context-path} 在进入 DispatcherServlet
 * 前已被剥离。
 * </p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/kb/articles")
@RequiredRole({ Role.SUPERVISOR, Role.ADMIN })
public class KbArticleController {

    /** 知识文章服务。 */
    private final KbArticleService kbArticleService;

    /**
     * 分页查询文章列表，不含正文。
     *
     * @param query 查询条件，含关键字、分类、状态与分页参数
     * @return 分页结果
     */
    @GetMapping
    public Result<PageResult<KbArticleVO>> page(@Valid KbArticleQueryRequest query) {
        return Result.success(kbArticleService.page(query));
    }

    /**
     * 新增手工文章，初始状态 PENDING。
     *
     * @param request 新增入参
     * @return 新建文章
     */
    @PostMapping
    public Result<KbArticleVO> create(@RequestBody @Valid KbArticleSaveRequest request) {
        log.debug("收到新增知识文章请求, title={}", request.getTitle());
        return Result.success(kbArticleService.create(request));
    }

    /**
     * 查询文章详情，含正文与失败原因。
     *
     * @param id 文章 ID
     * @return 文章详情
     */
    @GetMapping("/{id}")
    public Result<KbArticleVO> detail(@PathVariable Long id) {
        return Result.success(kbArticleService.detail(id));
    }

    /**
     * 修改文章；正文或分类变化后状态回到 PENDING，等待重新索引。
     *
     * @param id      文章 ID
     * @param request 修改入参
     * @return 修改后的文章
     */
    @PutMapping("/{id}")
    public Result<KbArticleVO> update(@PathVariable Long id,
            @RequestBody @Valid KbArticleSaveRequest request) {
        log.debug("收到修改知识文章请求, articleId={}, title={}", id, request.getTitle());
        return Result.success(kbArticleService.update(id, request));
    }

    /**
     * 删除文章。
     *
     * @param id 文章 ID
     * @return 无数据成功响应
     */
    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        log.debug("收到删除知识文章请求, articleId={}", id);
        kbArticleService.delete(id);
        return Result.success();
    }

    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<KbArticleVO> upload(@RequestPart("file") MultipartFile file,
            @RequestParam(value = "title", required = false) String title,
            @RequestParam(value = "category", required = false) String category,
            @RequestParam(value = "source", required = false) String source) {
        log.debug("收到知识库上传请求，fileName={}，size={}", file.getOriginalFilename(), file.getSize());
        return Result.success(kbArticleService.upload(file, title, category, source));
    }

    @PostMapping("/{id}/index")
    public Result<KbArticleIndexVO> rebuild(@PathVariable Long id) {
        log.debug("收到重建索引请求，articleId={}", id);
        return Result.success(kbArticleService.rebuild(id));
    }

}
