package cn.ksj.gateway.usage;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 用量记录器：请求线程只做一件事——把记录放进内存队列（offer，永不阻塞）。
 * 独立的落库线程每隔 flushIntervalMs 取出一批写入存储。
 *
 * <p>取舍：进程崩溃时最多丢失队列里尚未落库的那部分（最多约 flushIntervalMs 内的记录 + 队列上限）。
 * 用量统计是辅助功能，这个损失可以接受；换取的是主链路完全不受数据库抖动影响。
 */
@Component
public class UsageRecorder {

    private static final Logger log = LoggerFactory.getLogger(UsageRecorder.class);

    private final UsageStore store;
    private final GatewayMetrics metrics;
    private final BlockingQueue<UsageRecord> queue;
    private final int batchSize;
    private final AtomicLong dropped = new AtomicLong();
    private final ScheduledExecutorService flusher = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "usage-flusher");
        t.setDaemon(true);
        return t;
    });

    public UsageRecorder(UsageStore store, GatewayMetrics metrics, cn.ksj.gateway.config.GatewayProperties properties) {
        this.store = store;
        this.metrics = metrics;
        this.batchSize = properties.getUsage().getBatchSize();
        this.queue = new ArrayBlockingQueue<>(Math.max(1, properties.getUsage().getQueueSize()));
        long interval = properties.getUsage().getFlushIntervalMs();
        flusher.scheduleWithFixedDelay(this::flushSafely, interval, interval, TimeUnit.MILLISECONDS);
    }

    @PostConstruct
    void logStart() {
        log.info("usage recorder started: store={}, batchSize={}", store.getClass().getSimpleName(), batchSize);
    }

    /** 记录一次请求。队列满时丢弃并计数，绝不阻塞请求线程。指标在这里打点，所以即使明细被丢弃，请求数也不会少算。 */
    public void record(UsageRecord record) {
        metrics.requestCompleted(record);
        if (!queue.offer(record)) {
            long lost = dropped.incrementAndGet();
            metrics.usageDropped();
            if (lost == 1 || lost % 1000 == 0) {
                log.warn("usage queue full, dropped {} record(s) so far", lost);
            }
        }
    }

    /** 立即把队列里的记录全部写出（测试和关闭时使用）。 */
    public void flush() {
        List<UsageRecord> batch = new ArrayList<>();
        while (queue.drainTo(batch, batchSize) > 0) {
            save(batch);
            batch.clear();
        }
    }

    private void flushSafely() {
        try {
            flush();
        } catch (RuntimeException e) {
            log.warn("usage flush failed, will retry on next tick", e);
        }
    }

    private void save(List<UsageRecord> batch) {
        try {
            store.saveBatch(List.copyOf(batch));
        } catch (RuntimeException e) {
            log.warn("usage batch of {} record(s) could not be saved and was dropped", batch.size(), e);
        }
    }

    public long dropped() {
        return dropped.get();
    }

    public int pending() {
        return queue.size();
    }

    @PreDestroy
    void shutdown() {
        flushSafely();
        flusher.shutdownNow();
    }
}
