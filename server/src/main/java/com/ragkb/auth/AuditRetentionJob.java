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
 * 默认每天 03:30 清理 180 天前的记录，可用 ragkb.audit.* 调整。
 */
@Component
public class AuditRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(AuditRetentionJob.class);

    private final JdbcTemplate jdbc;
    /** 保留天数；<=0 视为关闭清理。 */
    private final int retentionDays;
    /** 是否启用清理。 */
    private final boolean enabled;

    public AuditRetentionJob(JdbcTemplate jdbc,
                            @Value("${ragkb.audit.retention-days:180}") int retentionDays,
                            @Value("${ragkb.audit.purge-enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.retentionDays = retentionDays;
        this.enabled = enabled;
    }

    /** 每天 03:30 跑一次；失败只记日志，不阻塞其他任务。 */
    @Scheduled(cron = "${ragkb.audit.purge-cron:0 30 3 * * *}")
    public void purge() {
        if (!enabled || retentionDays < 1) {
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
