package com.servicedesk.common.config;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;

@Component
public class KbIndexExecutorConfig {
    private static final int CORE_POOL_SIZE = 2;
    private static final int MAX_POOLSIZE = 4;
    private static final long KEEP_ALIVE_SECONDS = 60L;
    private static final int QUEUE_CAPACITY = 50;

    @Bean(name = "kbIndexExecutor", destroyMethod = "shutdown")
    public ThreadPoolExecutor kbIndexExecutor() {
        AtomicInteger seq = new AtomicInteger();
        return new ThreadPoolExecutor(CORE_POOL_SIZE,
                MAX_POOLSIZE,
                KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                runnable -> {
                    Thread thread = new Thread(runnable, "kb-index-" + seq.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }
}
