package io.github.dglearner.shop.order.flashsale;

import io.github.dglearner.shop.order.redis.RedisFailureLog;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Sample even on a producer-only instance. Scrapes never call Redis or substitute zero for unavailable data. */
@Component
public class FlashSaleQueueMetrics {

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> SNAPSHOT = RedisScript.of(
            new ClassPathResource("flashsale/queue-snapshot.lua"), List.class);
    private static final String PREFIX = "shop.flash_sale.queue.";

    private record Sample(double lag, double pending, double ageSeconds) {
        static final Sample UNKNOWN = new Sample(Double.NaN, Double.NaN, Double.NaN);

        double outstanding() {
            return lag + pending;
        }
    }

    private final StringRedisTemplate redis;
    private final RedisFailureLog failures;
    private volatile Sample sample = Sample.UNKNOWN;

    public FlashSaleQueueMetrics(StringRedisTemplate redis, RedisFailureLog failures, MeterRegistry registry) {
        this.redis = redis;
        this.failures = failures;
        Gauge.builder(PREFIX + "lag", this, m -> m.sample.lag())
                .description("Accepted orders not yet delivered to a consumer").register(registry);
        Gauge.builder(PREFIX + "pending", this, m -> m.sample.pending())
                .description("Delivered orders not yet acknowledged").register(registry);
        Gauge.builder(PREFIX + "outstanding", this, m -> m.sample.outstanding())
                .description("Unread plus unacknowledged orders across all sales").register(registry);
        Gauge.builder(PREFIX + "oldest.age", this, m -> m.sample.ageSeconds())
                .description("Time since the oldest outstanding order was accepted").baseUnit("seconds").register(registry);
    }

    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.SECONDS)
    public void refresh() {
        try {
            List<?> values = redis.execute(SNAPSHOT, List.of(FlashSaleStore.QUEUE), FlashSaleStore.GROUP);
            sample = values.size() == 3
                    ? new Sample((long) values.get(0), (long) values.get(1), (long) values.get(2) / 1000.0)
                    : Sample.UNKNOWN;
        } catch (DataAccessException e) {
            sample = Sample.UNKNOWN;
            failures.failed("sample_queue", e);
        }
    }
}
