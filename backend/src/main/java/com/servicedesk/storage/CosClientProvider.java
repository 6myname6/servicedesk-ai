package com.servicedesk.storage;

import com.qcloud.cos.COSClient;
import com.qcloud.cos.ClientConfig;
import com.qcloud.cos.auth.BasicCOSCredentials;
import com.qcloud.cos.auth.COSCredentials;
import com.qcloud.cos.region.Region;
import com.servicedesk.common.exception.BusinessException;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * COS 客户端提供者：首次使用时才创建并缓存 {@link COSClient} 实例。
 *
 * <p>
 * 属于存储层基础设施。延迟创建有两个原因：一是 COS 配置为空时应用仍能启动，
 * 只有真正上传/删除时才报 503；二是单元测试可以整体 mock 本类，不触网。
 * </p>
 *
 * <p>
 * 关键约束：客户端内部持有连接池，全应用共用一个实例，禁止每次调用新建；
 * 容器关闭时由 {@link #shutdown()} 释放。日志只记录桶名与地域，不记录 SecretId/SecretKey。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CosClientProvider {

  /** COS 配置。 */
  private final CosProperties properties;

  /** 双检锁对象，保证并发首次调用只创建一个客户端。 */
  private final Object lock = new Object();

  /** 缓存的 COS 客户端，未初始化时为 null。 */
  private volatile COSClient client;

  /**
   * 获取 COS 客户端，首次调用时创建。
   *
   * @return 可用的 COS 客户端
   * @throws BusinessException 配置缺失时抛出 503
   */
  public COSClient getClient() {
    if (!properties.configured()) {
      log.error("对象存储未配置，region/bucket/secretId 缺失，拒绝访问 COS");
      throw new BusinessException(503, "文件存储服务未配置，请联系管理员");
    }
    COSClient current = client;
    if (current == null) {
      synchronized (lock) {
        current = client;
        if (current == null) {
          COSCredentials credentials =
              new BasicCOSCredentials(properties.secretId(), properties.secretKey());
          current = new COSClient(credentials, new ClientConfig(new Region(properties.region())));
          client = current;
          log.info("COS 客户端初始化完成, region={}, bucket={}", properties.region(), properties.bucket());
        }
      }
    }
    return current;
  }

  /**
   * 容器关闭时释放 COS 客户端连接池。
   *
   * <p>
   * 未创建过客户端时什么都不做，避免空指针。
   * </p>
   */
  @PreDestroy
  public void shutdown() {
    COSClient current = client;
    if (current != null) {
      current.shutdown();
      client = null;
      log.info("COS 客户端已释放, bucket={}", properties.bucket());
    }
  }
}
