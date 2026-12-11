package com.ragkb.auth;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 审计写入。只提供 append：没有 update/delete 方法，数据库侧还有触发器兜底。
 *
 * 记录口径：谁（actor）、动作、对象、结果、时间；拒绝也要记，否则无法复盘越权尝试。
 */
@Service
public class AuditService {

    /** 直接执行 INSERT；审计表不允许更新删除，所以这里只需要一个方法。 */
    private final JdbcTemplate jdbc;

    public AuditService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 追加一条审计。
     *
     * @param actor  操作者用户名；未登录写 anonymous
     * @param action login / query / publish / unpublish / export
     * @param target 操作对象（用户名、文档 id、doc-list 等）
     * @param result 结果与原因，如 ok / denied-role / locked
     */
    public void append(String actor, String action, String target, String result) {
        jdbc.update("INSERT INTO ragkb.audit_log(actor,action,target,result) VALUES (?,?,?,?)",
                actor, action, target, result);
    }
}
