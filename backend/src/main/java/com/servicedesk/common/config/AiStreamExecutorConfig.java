package com.servicedesk.common.config;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 对话模式流式问答的并发配置：SSE 编排线程池与流式超时调度器。
 *
 * <p>
 * 属于公共配置层。流式问答是长耗时请求，不能占用 Tomcat 请求线程，也不能与同步 AI 调用共用线程池：
 * 流式任务可能持续数十秒，混用会把同步分类/推荐请求的线程吃光。
 * </p>
 *
 * <p>
 * 两条约束：
 * </p>
 * <ul>
 * <li>拒绝策略使用 {@link ThreadPoolExecutor.AbortPolicy}，队列满时由调用方在写出第一帧前返回 503，
 * 不静默排队让前端长时间无响应；</li>
 * <li>超时调度器是单线程守护调度线程，只负责触发流式调用的场景超时，不承载业务逻辑。</li>
 * </ul>
 */
@Configuration
public class AiStreamExecutorConfig {

    /** 核心线程数：常规并发下的常驻流式任务数 */
    private static final int CORE_POOL_SIZE = 4;

    /** 最大线程数：突发并发上限 */
    private static final int MAX_POOL_SIZE = 8;

    /** 非核心线程空闲存活时间（秒） */
    private static final long KEEP_ALIVE_SECONDS = 60L;

    /** 等待队列容量 */
    private static final int QUEUE_CAPACITY = 100;

    /**
     * 流式问答专用线程池。
     *
     * @return 线程池，关闭时由 Spring 调用 shutdown
     */
    @Bean(name = "aiStreamExecutor", destroyMethod = "shutdown")
    public ExecutorService aiStreamExecutor() {
        AtomicInteger seq = new AtomicInteger();
        return new ThreadPoolExecutor(
                CORE_POOL_SIZE,
                MAX_POOL_SIZE,
                KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                runnable -> {
                    Thread thread = new Thread(runnable, "ai-stream-" + seq.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * 流式调用超时调度器：按场景超时触发取消与失败回调。
     *
     * @return 单线程调度器，守护线程避免阻塞应用退出
     */
    @Bean(name = "aiStreamScheduler", destroyMethod = "shutdownNow")
    public ScheduledExecutorService aiStreamScheduler() {
        return Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ai-stream-timer");
            thread.setDaemon(true);
            return thread;
        });
    }
}
