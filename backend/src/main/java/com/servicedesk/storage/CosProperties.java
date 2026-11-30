package com.servicedesk.storage;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 对象存储（腾讯云 COS）配置，对应 {@code application.yml} 的 {@code storage.cos} 前缀。
 *
 * <p>
 * 属于存储层配置。通过启动类的 {@code @ConfigurationPropertiesScan} 注册。
 * 四项必填配置都允许为空：为空时应用仍能启动，只是上传/删除接口返回 503，
 * 避免本地没有 COS 账号时整机不可用（集成测试也不需要真实 COS）。
 * </p>
 *
 * @param region          地域，例如 {@code ap-guangzhou}
 * @param bucket          存储桶名（含 APPID 后缀），例如 {@code servicedesk-ai-1510952277}
 * @param secretId        腾讯云 API 密钥 SecretId，生产环境用环境变量注入，禁止写进仓库
 * @param secretKey       腾讯云 API 密钥 SecretKey，只用于签名，不落日志
 * @param publicUrlPrefix 可选公网前缀（CDN / 自定义域名），为空时按
 *                        {@code https://{bucket}.cos.{region}.myqcloud.com/} 拼接
 */
@ConfigurationProperties(prefix = "storage.cos")
public record CosProperties(
    String region,
    String bucket,
    String secretId,
    String secretKey,
    String publicUrlPrefix) {

  /**
   * 判断必填四项（region / bucket / SecretId / SecretKey）是否齐备。
   *
   * @return true 表示可以创建 COS 客户端
   */
  public boolean configured() {
    return isNotBlank(region) && isNotBlank(bucket)
        && isNotBlank(secretId) && isNotBlank(secretKey);
  }

  /**
   * 判断字符串非空白。
   *
   * @param value 待判断字符串
   * @return true 表示存在非空白内容
   */
  private boolean isNotBlank(String value) {
    return value != null && !value.isBlank();
  }
}
