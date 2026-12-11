package com.example;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

public class DbCheck {
    public static void main(String[] args) throws Exception {
        String url = System.getenv("DB_URL");
        String user = System.getenv("DB_USER");
        String pass = System.getenv("DB_PASSWORD");
        if (url == null || user == null) { System.out.println("缺少 DB_URL/DB_USER"); System.exit(2); }
        try (Connection c = DriverManager.getConnection(url, user, pass);
             Statement s = c.createStatement()) {
            try (ResultSet r = s.executeQuery("select current_database(), current_user, version()")) {
                r.next();
                System.out.println("db=" + r.getString(1) + " user=" + r.getString(2));
                System.out.println("server=" + r.getString(3).split(" ")[0] + " " + r.getString(3).split(" ")[1]);
            }
            try (ResultSet r = s.executeQuery("select extversion from pg_extension where extname='vector'")) {
                System.out.println(r.next() ? "vector=" + r.getString(1) : "vector=NOT_INSTALLED");
            }
            try (ResultSet r = s.executeQuery("select 1")) { r.next(); System.out.println("select1=ok"); }
        }
    }
}
