package com.ragkb.ingest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.ragkb.auth.AuditService;

/**
 * 孤儿文件清理。
 *
 * 定义：落在存储目录里、但库中已无对应 doc 记录的文件（删除失败、上传中途崩溃等）。
 * 只清理超过保留时长的文件，避免把"刚上传、还没来得及写库"的文件误删。
 */
@Component
public class OrphanCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(OrphanCleanupJob.class);

    /** 库句柄：用于取出在用文件的绝对路径。 */
    private final JdbcTemplate jdbc;
    /** 存储目录。 */
    private final StorageService storage;
    /** 审计：清理了多少个文件要留痕。 */
    private final AuditService audit;
    /** 保留时长（小时），默认 24；测试可设 0 直接清理。 */
    private final long retentionHours;
    /** 定时开关：测试用手动调用。 */
    private final boolean scheduled;

    public OrphanCleanupJob(JdbcTemplate jdbc, StorageService storage, AuditService audit,
                            @Value("${ragkb.cleanup.retention-hours:24}") long retentionHours,
                            @Value("${ragkb.worker.scheduled:true}") boolean scheduled) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.audit = audit;
        this.retentionHours = retentionHours;
        this.scheduled = scheduled;
    }

    /** 每天凌晨 3 点跑一次；生产由 @EnableScheduling 驱动。 */
    @Scheduled(cron = "${ragkb.cleanup.cron:0 0 3 * * *}")
    public void tick() {
        if (scheduled) {
            cleanup();
        }
    }

    /**
     * 执行一次清理。
     *
     * @return 删除的文件数
     */
    public int cleanup() {
        Path root = storage.root();
        if (!Files.isDirectory(root)) {
            return 0;
        }
        Set<String> inUse = new HashSet<>(jdbc.queryForList(
                "SELECT storage_path FROM ragkb.doc WHERE storage_path IS NOT NULL", String.class));
        Instant cutoff = Instant.now().minus(Duration.ofHours(retentionHours));
        int removed = 0;
        try (Stream<Path> files = Files.list(root)) {
            List<Path> candidates = files.filter(Files::isRegularFile).toList();
            for (Path f : candidates) {
                if (inUse.contains(f.toAbsolutePath().normalize().toString())) {
                    continue;
                }
                try {
                    if (Files.getLastModifiedTime(f).toInstant().isAfter(cutoff)) {
                        continue;                        // 太新，可能正在上传
                    }
                    Files.deleteIfExists(f);
                    removed++;
                } catch (IOException e) {
                    log.warn("orphan cleanup failed for {}: {}", f, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("orphan cleanup scan failed: {}", e.getMessage());
        }
        if (removed > 0) {
            audit.append("system", "cleanup", "orphan-files", "removed=" + removed);
        }
        return removed;
    }
}
