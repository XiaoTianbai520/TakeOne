import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

/**
 * EXP-03 辅助工具：把回收站资产的 deleted_at 回拨 N 天，用于验证 30 天过期清理任务。
 *
 * 后端把保留期写成常量（AssetTrashCleanupJob.DEFAULT_RETENTION_DAYS = 30，仅 cron 可配），
 * HTTP 接口无法制造「已过期」状态，因此测试侧用最小 SQL 直接回拨时间戳；不改业务代码、
 * 不绕过任何服务端校验——清理动作仍由 AssetTrashCleanupJob 自己执行。
 *
 * 用法（仓库根目录）：
 *   java -cp "$env:USERPROFILE\.m2\repository\org\postgresql\postgresql\42.7.11\postgresql-42.7.11.jar" `
 *        qa/assetLibrary/tools/backdateTrash.java `
 *        "jdbc:postgresql://192.168.1.102:5432/toonflow" root <DB_PASSWORD> <assetId> 31
 */
public final class backdateTrash {
    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.err.println("用法: backdateTrash <jdbcUrl> <user> <password> <assetId> [days=31]");
            System.exit(2);
        }
        String url = args[0];
        String user = args[1];
        String password = args[2];
        String assetId = args[3];
        int days = args.length > 4 ? Integer.parseInt(args[4]) : 31;

        try (Connection connection = DriverManager.getConnection(url, user, password)) {
            int updated;
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE asset_item SET deleted_at = now() - (? || ' days')::interval "
                            + "WHERE id = ? AND deleted_at IS NOT NULL")) {
                statement.setInt(1, days);
                statement.setString(2, assetId);
                updated = statement.executeUpdate();
            }
            System.out.println("updated=" + updated + " assetId=" + assetId + " backdatedDays=" + days);
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT id, deleted_at FROM asset_item WHERE id = ?")) {
                query.setString(1, assetId);
                try (ResultSet rows = query.executeQuery()) {
                    if (rows.next()) {
                        System.out.println("deleted_at=" + rows.getObject(2));
                    } else {
                        System.out.println("asset_item 记录已不存在（可能已被清理）");
                    }
                }
            }
            if (updated == 0) {
                System.exit(1);
            }
        }
    }
}
