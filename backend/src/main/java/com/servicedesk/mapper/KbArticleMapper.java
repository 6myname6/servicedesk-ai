package com.servicedesk.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.servicedesk.entity.kb.KbArticle;

/**
 * 知识文章 Mapper，继承 {@link BaseMapper} 获得单表 CRUD 能力。
 *
 * <p>
 * 属于持久化层，走 MySQL。接口由启动类上的 {@code @MapperScan("com.servicedesk.mapper")}
 * 生成代理。文章与分块分属两库：本 Mapper 只管 {@code kb_article}，
 * PostgreSQL 的 {@code kb_chunk} 由单独的 Mapper 绑定 PG 会话，禁止在这里混写。
 * </p>
 */
public interface KbArticleMapper extends BaseMapper<KbArticle> {
}
