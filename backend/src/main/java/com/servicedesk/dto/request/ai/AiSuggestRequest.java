package com.servicedesk.dto.request.ai;

import lombok.Data;

/**
 * 工单知识推荐入参（接口文档 7.2）。
 *
 * <p>
 * 只有一个可选字段，因此不继承分页基类，也不加校验注解：
 * 区间校验放在 Service，越界返回 400 而不是静默截断。
 * </p>
 */
@Data
public class AiSuggestRequest {

    /** 引用条数，不传按 5 处理，合法区间 1-10 */
    private Integer topK;
}
