package com.ragkb.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 审计保留期清理。
 *
 * 应用账号没有 DELETE 权限，删除通过 SECURITY DEFINER 函数 ragkb.audit_purge 完成；
 * 触发器只在函数显式开启本地 GUC 时放行 DELETE。
 *
 * 需求 3.4 要求操作审计与反馈留痕保留 ≥ 12 个月，因此下限写死 365 天：
 * 配置更小的值会被抬回 365 并告警，避免"默认值与需求不一致"。
 */
@Component
public class AuditRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(AuditRetentionJob.class);

    /** 需求下限：12 个月。配置更小会被抬回该值。 */
    static final int MIN_RETENTION_DAYS = 365;

    private final JdbcTemplate jdbc;
    /** 保留天数；不低于 {@link #MIN_RETENTION_DAYS}。 */
    private final int retentionDays;
    /** 是否启用清理。 */
    private final boolean enabled;

    public AuditRetentionJob(JdbcTemplate jdbc,
                            @Value("${ragkb.audit.retention-days:365}") int retentionDays,
                            @Value("${ragkb.audit.purge-enabled:true}") boolean enabled) {
        if (retentionDays < MIN_RETENTION_DAYS) {
            log.warn("audit retention {} days is below the required {} days; using {}",
                    retentionDays, MIN_RETENTION_DAYS, MIN_RETENTION_DAYS);
            retentionDays = MIN_RETENTION_DAYS;
        }
        this.jdbc = jdbc;
        this.retentionDays = retentionDays;
        this.enabled = enabled;
    }

    /** 测试用：实际生效的保留天数（已按 365 天下限抬升）。 */
    int effectiveRetentionDays() {
        return retentionDays;
    }

    /** 每天 03:30 跑一次；失败只记日志，不阻塞其他任务。 */
    @Scheduled(cron = "${ragkb.audit.purge-cron:0 30 3 * * *}")
    public void purge() {        if (!enabled || retentionDays < 1) {
            return;
        }
        try {
            Long removed = jdbc.queryForObject("SELECT ragkb.audit_purge(?)", Long.class, retentionDays);
            if (removed != null && removed > 0) {
                log.info("purged {} audit rows older than {} days", removed, retentionDays);
            }
        } catch (Exception e) {
            log.warn("audit purge failed: {}", e.getMessage());
        }
    }
}
