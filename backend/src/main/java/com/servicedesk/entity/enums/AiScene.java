package com.servicedesk.entity.enums;

/**
 * 模型调用场景（8 种），枚举名即 {@code llm_call.scene} 的存储值。
 *
 * <p>
 * 属于枚举字典层。取值与开发文档 12.1、数据库设计第 6 节保持一致；
 * 枚举名会直接写入历史调用记录与场景统计，因此只允许新增，不允许重命名或删值。
 * </p>
 *
 * <p>
 * 场景同时决定网关的调用超时，档位由 {@code application.yml} 的 {@code ai.timeout.*} 配置：
 * {@code PREPROCESS} 固定为 4s（超时由业务层 fail-open 按原文放行），其余场景见各自配置；
 * {@code NL2SQL} / {@code SUMMARY} 本期不接入网关。业务代码禁止用字符串字面量代替本枚举。
 * </p>
 */
public enum AiScene {
    /** 建单分类、定级与摘要（接口 7.1）。 */
    CLASSIFY,
    /** 工单知识推荐（接口 7.2）。 */
    SUGGEST,
    /** 知识库问答（接口 7.3）。 */
    RAG,
    /** Agent 对话与轨迹（接口 7.4 / 7.6）。 */
    AGENT,
    /** 自然语言转 SQL（P1，本期不实现）。 */
    NL2SQL,
    /** 工单摘要与质检（P2，本期不实现）。 */
    SUMMARY,
    /** 文本向量化（K-02 索引与检索共用）。 */
    EMBEDDING,
    /** 问题预处理：售后领域门控与书面化改写（对话模式与工作模式共用）。 */
    PREPROCESS
}
