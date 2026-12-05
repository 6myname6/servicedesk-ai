package com.servicedesk.vo;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class KbArticleIndexVO {
    private final Long articleId;
    private final String status;
}
