package ru.terracraft.economy.db;

import cc.carm.plugin.minesql.MineSQL;
import cc.carm.lib.easysql.api.SQLManager;
import org.bukkit.plugin.Plugin;
import ru.terracraft.economy.config.PluginConfig;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

public class DatabaseProvider {

    /** Должно быть >= максимального economy.fractional-digits (валидируется в ConfigLoader). */
    public static final int DB_SCALE = 8;

    private final Plugin plugin;
    private final PluginConfig config;
    private SQLManager sqlManager;

    public DatabaseProvider(Plugin plugin, PluginConfig config) {
        this.plugin = plugin;
        this.config = config;
    }

    public boolean initialize() {
        String datasourceId = config.database.sourceId;

        try {
            this.sqlManager = MineSQL.getRegistry().get(datasourceId);
        } catch (NullPointerException npe) {
            plugin.getLogger().severe(
                    "MineSQL содержит баг с NPE при отсутствии источника '%s'. "
                            + "Проверьте plugins/MineSQL/config.yml. Детали: %s"
                            .formatted(datasourceId, npe.getMessage()));
            return false;
        } catch (Throwable t) {
            plugin.getLogger().severe(
                    "Не удалось получить источник данных MineSQL '%s': %s"
                            .formatted(datasourceId, t.getMessage()));
            return false;
        }

        if (this.sqlManager == null) {
            plugin.getLogger().severe(
                    "Не удалось получить источник данных MineSQL '%s'. Проверьте plugins/MineSQL/config.yml"
                            .formatted(datasourceId));
            return false;
        }

        try (Connection c = getConnection()) {
            createTables(c);
            migrateColumns(c);
            migrateIndexes(c);
            return true;
        } catch (SQLException e) {
            plugin.getLogger().severe("Ошибка инициализации таблиц: " + e.getMessage());
            return false;
        }
    }

    private void createTables(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("""
                CREATE TABLE IF NOT EXISTS players (
                    uuid VARCHAR(36) PRIMARY KEY,
                    name VARCHAR(16),
                    balance DECIMAL(20,%d) NOT NULL DEFAULT 0,
                    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """.formatted(DB_SCALE));

            st.execute("""
                CREATE TABLE IF NOT EXISTS pending_payments (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    operation_id CHAR(36) NOT NULL,
                    recipient_uuid VARCHAR(36) NOT NULL,
                    sender_uuid VARCHAR(36) NOT NULL,
                    amount DECIMAL(20,%d) NOT NULL,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE KEY uq_pending_operation (operation_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """.formatted(DB_SCALE));

            st.execute("""
                CREATE TABLE IF NOT EXISTS transactions (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    operation_id CHAR(36) NOT NULL,
                    actor_uuid VARCHAR(36),
                    from_uuid VARCHAR(36),
                    to_uuid VARCHAR(36),
                    amount DECIMAL(20,%d) NOT NULL,
                    balance_after DECIMAL(20,%d),
                    type VARCHAR(32) NOT NULL,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    UNIQUE KEY uq_transactions_operation (operation_id, type)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """.formatted(DB_SCALE, DB_SCALE));
        }
    }

    private void migrateColumns(Connection c) {
        // players.balance — с DEFAULT 0 (соответствует CREATE TABLE).
        migrateColumnScale(c, "players", "balance", true);
        // amount в pending/transactions — без DEFAULT (сумма обязательна).
        migrateColumnScale(c, "pending_payments", "amount", false);
        migrateColumnScale(c, "transactions", "amount", false);

        // Идемпотентность (повтор после неопределённого результата коммита).
        ensureColumn(c, "pending_payments", "operation_id",
                "ALTER TABLE pending_payments ADD COLUMN operation_id CHAR(36) NULL");
        backfillOperationIds(c, "pending_payments");
        ensureColumn(c, "transactions", "operation_id",
                "ALTER TABLE transactions ADD COLUMN operation_id CHAR(36) NULL");
        backfillOperationIds(c, "transactions");

        // Аудит: кто выполнил операцию и каким стал баланс.
        ensureColumn(c, "transactions", "actor_uuid",
                "ALTER TABLE transactions ADD COLUMN actor_uuid VARCHAR(36) NULL");
        ensureColumn(c, "transactions", "balance_after",
                "ALTER TABLE transactions ADD COLUMN balance_after DECIMAL(20,%d) NULL".formatted(DB_SCALE));
    }

    private void backfillOperationIds(Connection c, String table) {
        try (Statement st = c.createStatement()) {
            int updated = st.executeUpdate(
                    "UPDATE " + table + " SET operation_id = UUID() WHERE operation_id IS NULL");
            if (updated > 0) {
                plugin.getLogger().info("Миграция: %s — заполнено operation_id для %d строк"
                        .formatted(table, updated));
            }
        } catch (SQLException e) {
            plugin.getLogger().warning("Не удалось заполнить operation_id в %s: %s"
                    .formatted(table, e.getMessage()));
        }
    }

    private void migrateColumnScale(Connection c, String table, String column, boolean hasDefault) {
        try {
            Integer currentScale = readNumericScale(c, table, column);
            if (currentScale == null) return;
            if (currentScale >= DB_SCALE) return;

            String alterSql = "ALTER TABLE " + table + " MODIFY " + column
                    + " DECIMAL(20," + DB_SCALE + ") NOT NULL"
                    + (hasDefault ? " DEFAULT 0" : "");
            try (Statement st = c.createStatement()) {
                st.execute(alterSql);
                plugin.getLogger().info(
                        "Миграция: %s.%s DECIMAL(20,%d) → DECIMAL(20,%d)"
                                .formatted(table, column, currentScale, DB_SCALE));
            }
        } catch (SQLException e) {
            plugin.getLogger().warning("Не удалось мигрировать %s.%s: %s"
                    .formatted(table, column, e.getMessage()));
        }
    }

    private Integer readNumericScale(Connection c, String table, String column)
            throws SQLException {
        String sql = """
            SELECT NUMERIC_SCALE
            FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = ?
              AND COLUMN_NAME = ?
        """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                int scale = rs.getInt(1);
                if (rs.wasNull()) return null;
                return scale;
            }
        }
    }

    private void ensureColumn(Connection c, String table, String column, String alterSql) {
        try {
            if (columnExists(c, table, column)) return;
            try (Statement st = c.createStatement()) {
                st.execute(alterSql);
                plugin.getLogger().info("Миграция: добавлена колонка %s.%s".formatted(table, column));
            }
        } catch (SQLException e) {
            plugin.getLogger().warning("Не удалось добавить колонку %s.%s: %s"
                    .formatted(table, column, e.getMessage()));
        }
    }

    private boolean columnExists(Connection c, String table, String column) throws SQLException {
        String sql = """
            SELECT 1 FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = ?
              AND COLUMN_NAME = ?
            LIMIT 1
        """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private void migrateIndexes(Connection c) throws SQLException {
        ensureIndex(c, "players", "idx_players_name",
                "CREATE INDEX idx_players_name ON players(name)");
        // Индекс (balance, updated_at) покрывает выборки по balance (левый префикс),
        // поэтому отдельный idx_players_balance избыточен.
        ensureIndex(c, "players", "idx_players_balance_updated",
                "CREATE INDEX idx_players_balance_updated ON players(balance, updated_at)");
        ensureIndex(c, "pending_payments", "idx_pending_recipient_time",
                "CREATE INDEX idx_pending_recipient_time ON pending_payments(recipient_uuid, created_at)");
        ensureIndex(c, "pending_payments", "idx_pending_sender",
                "CREATE INDEX idx_pending_sender ON pending_payments(sender_uuid)");
        ensureIndex(c, "pending_payments", "idx_pending_created_at",
                "CREATE INDEX idx_pending_created_at ON pending_payments(created_at)");
        ensureIndex(c, "pending_payments", "uq_pending_operation",
                "CREATE UNIQUE INDEX uq_pending_operation ON pending_payments(operation_id)");
        ensureIndex(c, "transactions", "idx_tx_from_time",
                "CREATE INDEX idx_tx_from_time ON transactions(from_uuid, created_at)");
        ensureIndex(c, "transactions", "idx_tx_to_time",
                "CREATE INDEX idx_tx_to_time ON transactions(to_uuid, created_at)");
        ensureIndex(c, "transactions", "idx_tx_created_at",
                "CREATE INDEX idx_tx_created_at ON transactions(created_at)");
        ensureIndex(c, "transactions", "uq_transactions_operation",
                "CREATE UNIQUE INDEX uq_transactions_operation ON transactions(operation_id, type)");
    }

    private void ensureIndex(Connection c, String tableName, String indexName, String createSql)
            throws SQLException {
        if (indexExists(c, tableName, indexName)) return;
        try (Statement st = c.createStatement()) {
            st.execute(createSql);
            plugin.getLogger().info("Создан индекс '%s' на таблице '%s'"
                    .formatted(indexName, tableName));
        } catch (SQLException e) {
            if (e.getErrorCode() == 1061) {
                plugin.getLogger().info(
                        "Индекс '%s' уже существует (создан параллельно).".formatted(indexName));
                return;
            }
            if (e.getErrorCode() == 1062) {
                plugin.getLogger().warning("""
                        Не удалось создать уникальный индекс '%s' на '%s' (есть дубликаты). \
                        Очистите дубликаты и перезапустите сервер."""
                        .formatted(indexName, tableName));
                return;
            }
            throw e;
        }
    }

    private boolean indexExists(Connection c, String tableName, String indexName)
            throws SQLException {
        String sql = """
            SELECT 1 FROM information_schema.STATISTICS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = ?
              AND INDEX_NAME = ?
            LIMIT 1
        """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, tableName);
            ps.setString(2, indexName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    public Connection getConnection() throws SQLException {
        if (sqlManager == null) {
            throw new SQLException("MineSQL не инициализирован.");
        }
        return sqlManager.getConnection();
    }

    public void close() {
        // Пул соединений управляется MineSQL.
    }
}
