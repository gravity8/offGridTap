package com.offgridtap.platform.settlement;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Raises an alert: recorded once per (code, ref) and logged. Codes and refs are IDs only, never
 * personal data. Delivery (paging, notifications) is out of scope for Phase 3.
 */
@Component
public class Alerts {

    private static final Logger LOG = LoggerFactory.getLogger(Alerts.class);

    private final JdbcClient db;

    public Alerts(JdbcClient db) {
        this.db = db;
    }

    public void raise(String code, String ref) {
        int n = db.sql("INSERT INTO alerts (code, ref) VALUES (?, ?) ON CONFLICT (code, ref) DO NOTHING")
                .params(code, ref).update();
        if (n == 1) {
            LOG.warn("ALERT {} {}", code, ref);
        }
    }

    public boolean raised(String code, String ref) {
        return db.sql("SELECT count(*) FROM alerts WHERE code = ? AND ref = ?").params(code, ref)
                .query(Long.class).single() > 0;
    }
}
