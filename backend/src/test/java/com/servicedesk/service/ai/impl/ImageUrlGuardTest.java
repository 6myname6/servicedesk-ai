package com.servicedesk.service.ai.impl;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.storage.FileStorageService;
import com.sun.net.httpserver.HttpServer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 图片输入守卫的单元测试。
 *
 * <p>
 * 用 JDK 自带的 {@link HttpServer} 起一个本地服务代替 COS，不依赖外网、不引入新依赖：
 * 覆盖数量上限、白名单、可达性、类型校验与存储未配置五类分支。
 * </p>
 */
class ImageUrlGuardTest {

    /** 本地假 COS 服务。 */
    private HttpServer server;

    /** 假 COS 的公网前缀，形如 {@code http://127.0.0.1:port/}。 */
    private String prefix;

    /** 被测对象。 */
    private ImageUrlGuard guard;

    /**
     * 启动本地服务并构造守卫。
     *
     * @throws IOException 端口绑定失败
     */
    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // 正常图片：200 + image/png
        server.createContext("/img/ok.png", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        // 非图片资源：200 + text/html
        server.createContext("/img/page.html", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/html");
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        prefix = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        FileStorageService fileStorageService = mock(FileStorageService.class);
        when(fileStorageService.publicUrlPrefix()).thenReturn(prefix);
        guard = new ImageUrlGuard(fileStorageService);
    }

    /**
     * 关闭本地服务。
     */
    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    /**
     * 入参为空时直接返回空列表，不去取存储前缀。
     */
    @Test
    @DisplayName("空入参：返回空列表")
    void shouldReturnEmptyWhenNoImage() {
        assertThat(guard.filterAccessible(null)).isEmpty();
        assertThat(guard.filterAccessible(List.of())).isEmpty();
    }

    /**
     * 超过 5 张属于参数错误，返回 400。
     */
    @Test
    @DisplayName("数量超限：超过 5 张返回 400")
    void shouldRejectWhenMoreThanFiveImages() {
        List<String> urls = List.of(prefix + "a.png", prefix + "b.png", prefix + "c.png",
                prefix + "d.png", prefix + "e.png", prefix + "f.png");

        assertThatThrownBy(() -> guard.filterAccessible(urls))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(400);
                    assertThat(e.getMessage()).contains("5 张");
                });
    }

    /**
     * 非本系统存储的地址一律丢弃，不发请求。
     */
    @Test
    @DisplayName("白名单：外部地址被全部丢弃")
    void shouldDropUrlsOutsideStorage() {
        List<String> urls = List.of("https://evil.example.com/a.png", "http://127.0.0.1:1/x.png");

        assertThat(guard.filterAccessible(urls)).isEmpty();
    }

    /**
     * 白名单内逐张预检：正常图片保留，404 与非图片类型丢弃。
     */
    @Test
    @DisplayName("预检：正常图片保留，404 与非图片类型丢弃")
    void shouldKeepOnlyAccessibleImage() {
        List<String> urls = List.of(prefix + "img/ok.png", prefix + "img/missing.png",
                prefix + "img/page.html");

        assertThat(guard.filterAccessible(urls)).containsExactly(prefix + "img/ok.png");
    }

    /**
     * 列表里混入 null 时跳过，不抛空指针。
     */
    @Test
    @DisplayName("容错：列表中的 null 元素被跳过")
    void shouldSkipNullElement() {
        List<String> urls = new java.util.ArrayList<>();
        urls.add(null);
        urls.add(prefix + "img/ok.png");

        assertThat(guard.filterAccessible(urls)).containsExactly(prefix + "img/ok.png");
    }

    /**
     * 存储未配置时整体降级为无图，不阻断建单。
     */
    @Test
    @DisplayName("降级：存储未配置时返回空列表")
    void shouldDegradeWhenStorageNotConfigured() {
        FileStorageService unconfigured = mock(FileStorageService.class);
        when(unconfigured.publicUrlPrefix()).thenThrow(new BusinessException(503, "文件存储服务未配置"));
        ImageUrlGuard unconfiguredGuard = new ImageUrlGuard(unconfigured);

        assertThat(unconfiguredGuard.filterAccessible(List.of(prefix + "img/ok.png"))).isEmpty();
    }
}
