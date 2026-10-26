package dev.loyalty.platform.webcard;

import org.springframework.jdbc.core.JdbcTemplate;

final class WebCardReads {

    private WebCardReads() {
    }

    static long loyaltyScans(JdbcTemplate jdbc) {
        Long scans = jdbc.queryForObject("""
                select coalesce(sum(seq_scan + idx_scan), 0)
                from pg_stat_user_tables
                where schemaname = 'loyalty'
                """, Long.class);
        return scans == null ? 0L : scans;
    }
}
