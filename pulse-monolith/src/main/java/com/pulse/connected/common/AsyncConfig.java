package com.pulse.connected.common;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * Thread pools for {@code @Async} methods and outbox listeners. Without them Spring starts a new
 * thread per call: Boot sets up its own pool only if no other executor exists, and the WebSocket
 * broker defines several. (Forcing Boot's pool would also move all WebSocket traffic onto it.)
 *
 * <p>Each task uses at most one database connection at a time, so together the pools take at most 8
 * of the 10 in the connection pool. Tasks beyond the pool size wait in memory; outbox events are in
 * the database too, so a restart doesn't lose them.
 */
@Configuration
public class AsyncConfig {

    /** For listeners that wait for Kafka, so that a slow Kafka holds up nothing else. */
    public static final String KAFKA_SENDS = "kafkaSendExecutor";

    private static final int THREADS = 4;

    /** Spring uses the bean with this name for every {@code @Async} that names no other. */
    @Bean
    ThreadPoolTaskExecutor taskExecutor() {
        return pool("async-");
    }

    @Bean(KAFKA_SENDS)
    ThreadPoolTaskExecutor kafkaSendExecutor() {
        return pool("kafka-send-");
    }

    private static ThreadPoolTaskExecutor pool(String threadNamePrefix) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(THREADS);
        executor.setMaxPoolSize(THREADS);
        executor.setThreadNamePrefix(threadNamePrefix);
        return executor;
    }
}
