package com.feijimiao.xianyuassistant.config;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;

class FeatureSchemaMigrationTest {
    @Test void upgradingExistingOrderPreservesDataAndAddsFeatureTables() throws Exception {
        var ds = new SingleConnectionDataSource("jdbc:sqlite::memory:",true);
        try {
            var jdbc = new JdbcTemplate(ds);
            var schema = new SqlSchemaParser().parseSchemaFile("sql/schema.sql");
            String previousTable = schema.getTables().get("xianyu_goods_order").getCreateSql()
                    .replaceAll("(?m)^.*delivered_count.*\n", "").replaceAll("(?m)^.*delivery_payload.*\n", "");
            jdbc.execute(previousTable);
            jdbc.execute(schema.getTables().get("xianyu_automation_config").getCreateSql()
                    .replaceAll("(?m)^.*(?:low_credit_message|repeat_account_message|repeat_global_message|unconfirmed_message|blacklist_message|auto_deliver_when_unconfirmed_cleared).*\n", ""));
            jdbc.update("INSERT INTO xianyu_automation_config(xianyu_account_id,unconfirmed_threshold) VALUES(2,3)");
            jdbc.execute(schema.getTables().get("xianyu_kami_config").getCreateSql().replaceAll("(?m)^.*scope VARCHAR.*\n", ""));
            jdbc.update("INSERT INTO xianyu_kami_config(id,xianyu_account_id,alias_name) VALUES(1,1,'old-stock')");
            jdbc.update("INSERT INTO xianyu_goods_order (id,xianyu_account_id,xy_goods_id,pnm_id,content) VALUES (1,1,'goods','original','original-card')");
            var listener = new DatabaseInitListener();
            try (var conn = ds.getConnection(); var statement = conn.createStatement()) {
                ReflectionTestUtils.invokeMethod(listener,"checkAndCreateTables",statement,schema);
                ReflectionTestUtils.invokeMethod(listener,"checkAndAddColumns",statement,schema);
                ReflectionTestUtils.invokeMethod(listener,"checkAndCreateIndexes",statement,schema);
            }
            assertEquals("PRIVATE",jdbc.queryForObject("SELECT scope FROM xianyu_kami_config WHERE id=1",String.class));
            assertEquals(3,jdbc.queryForObject("SELECT unconfirmed_threshold FROM xianyu_automation_config WHERE xianyu_account_id=2",Integer.class));
            assertEquals(0,jdbc.queryForObject("SELECT auto_deliver_when_unconfirmed_cleared FROM xianyu_automation_config WHERE xianyu_account_id=2",Integer.class));
            for (String column : java.util.List.of("low_credit_message","repeat_account_message","repeat_global_message","unconfirmed_message","blacklist_message"))
                assertEquals("",jdbc.queryForObject("SELECT " + column + " FROM xianyu_automation_config WHERE xianyu_account_id=2",String.class));
            assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM xianyu_delivery_protection_record",Integer.class));
            jdbc.update("INSERT INTO xianyu_automation_config(xianyu_account_id) VALUES(1)");
            assertEquals(24,jdbc.queryForObject("SELECT polish_interval_hours FROM xianyu_automation_config WHERE xianyu_account_id=1",Integer.class));
            assertEquals(0,jdbc.queryForObject("SELECT polish_enabled FROM xianyu_automation_config WHERE xianyu_account_id=1",Integer.class));
            assertEquals("original-card",jdbc.queryForObject("SELECT content FROM xianyu_goods_order WHERE id=1",String.class));
            assertEquals(0,jdbc.queryForObject("SELECT delivered_count FROM xianyu_goods_order WHERE id=1",Integer.class));
            assertNull(jdbc.queryForObject("SELECT delivery_payload FROM xianyu_goods_order WHERE id=1",String.class));
            jdbc.update("INSERT INTO xianyu_buyer_interaction_config (xianyu_account_id) VALUES (1)");
            assertEquals(0,jdbc.queryForObject("SELECT auto_rate + auto_flower + auto_receive_flower + auto_thanks FROM xianyu_buyer_interaction_config",Integer.class));
        } finally { ds.destroy(); }
    }
}
