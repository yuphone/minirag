package com.example.d4a;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.CommandLineRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

/** 仅用于 D4a 演示的建表与种子数据；不是生产实现。 */
@Component
public class Schema implements CommandLineRunner {

    private final JdbcTemplate jdbc;

    public Schema(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(String... args) {
        jdbc.execute("CREATE TABLE IF NOT EXISTS app_user (id serial PRIMARY KEY, username text UNIQUE NOT NULL, pw text NOT NULL, role text NOT NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS sess (token text PRIMARY KEY, user_id int NOT NULL, created_at timestamptz DEFAULT now())");
        jdbc.execute("CREATE TABLE IF NOT EXISTS doc (doc_id text PRIMARY KEY, title text, visibility text NOT NULL, published boolean NOT NULL DEFAULT false)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS doc_acl (doc_id text NOT NULL, user_id int NOT NULL, PRIMARY KEY (doc_id, user_id))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS audit_log (id bigserial PRIMARY KEY, actor text, action text, target text, result text, ts timestamptz DEFAULT now())");

        BCryptPasswordEncoder enc = new BCryptPasswordEncoder();
        if (jdbc.queryForObject("SELECT count(*) FROM app_user", Integer.class) == 0) {
            jdbc.update("INSERT INTO app_user(username,pw,role) VALUES (?,?,?)", "internal_admin", enc.encode("Admin123!"), "admin");
            jdbc.update("INSERT INTO app_user(username,pw,role) VALUES (?,?,?)", "internal_user", enc.encode("User123!"), "internal");
            jdbc.update("INSERT INTO app_user(username,pw,role) VALUES (?,?,?)", "customer", enc.encode("Cust123!"), "customer");
        }

        // 用 D2 已入库的 chunks 派生文档表：标题取首行，可见性按白名单
        List<Map<String, Object>> docs = jdbc.queryForList(
                "SELECT doc_id, min(content) AS c FROM chunks GROUP BY doc_id ORDER BY doc_id");
        List<String> external = List.of("sla", "manual", "faq", "cs", "refund");
        for (Map<String, Object> d : docs) {
            String id = (String) d.get("doc_id");
            String content = (String) d.get("c");
            String title = content.startsWith("# ") ? content.substring(2, Math.min(content.length(), 40)).split("\\s{2}")[0] : id;
            boolean isExternal = external.contains(id);
            jdbc.update("INSERT INTO doc(doc_id,title,visibility,published) VALUES (?,?,?,?) ON CONFLICT (doc_id) DO NOTHING",
                    id, title, isExternal ? "external" : "internal", isExternal);
        }

        List<Integer> userIds = jdbc.queryForList("SELECT id FROM app_user", Integer.class);
        List<String> docIds = jdbc.queryForList("SELECT doc_id FROM doc", String.class);
        for (String docId : docIds) {
            String vis = jdbc.queryForObject("SELECT visibility FROM doc WHERE doc_id=?", String.class, docId);
            for (Integer uid : userIds) {
                String role = jdbc.queryForObject("SELECT role FROM app_user WHERE id=?", String.class, uid);
                boolean allow = "admin".equals(role) || "internal".equals(role) || "external".equals(vis);
                if (allow) {
                    jdbc.update("INSERT INTO doc_acl(doc_id,user_id) VALUES (?,?) ON CONFLICT DO NOTHING", docId, uid);
                }
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("users", jdbc.queryForObject("SELECT count(*) FROM app_user", Integer.class));
        out.put("docs", jdbc.queryForObject("SELECT count(*) FROM doc", Integer.class));
        out.put("external_docs", jdbc.queryForObject("SELECT count(*) FROM doc WHERE visibility='external'", Integer.class));
        out.put("acl_rows", jdbc.queryForObject("SELECT count(*) FROM doc_acl", Integer.class));
        System.out.println("[d4a] seeded " + out);
    }
}
