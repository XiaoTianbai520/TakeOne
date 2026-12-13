import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;

/**
 * A30 辅助工具：把指定 QA 账号在 sys_user 里的 role 临时调整为 admin（或还原为 user）。
 *
 * 为什么需要：admin 迁移接口只对系统管理员开放，而 QA 夹具账号走普通注册（role=user），
 * 仓库没有「提升为管理员」的用户态接口。测试侧用最小 SQL 精确改这一行、跑完立刻还原，
 * 不改业务代码、不绕过服务端鉴权——接口仍由 requireAdmin() 自行判定。
 *
 * 用法（仓库根目录）：
 *   java -cp "<postgresql.jar>" qa/assetLibrary/tools/setUserRole.java ^
 *        "jdbc:postgresql://192.168.1.102:5432/toonflow" root <DB_PASSWORD> <userId> <role>
 */
public final class setUserRole {
    public static void main(String[] args) throws Exception {
        if (args.length < 5) {
            System.err.println("用法: setUserRole <jdbcUrl> <user> <password> <userId> <role>");
            System.exit(2);
        }
        String url = args[0];
        String user = args[1];
        String password = args[2];
        long userId = Long.parseLong(args[3]);
        String role = args[4];
        try (Connection connection = DriverManager.getConnection(url, user, password);
                PreparedStatement statement = connection.prepareStatement(
                        "UPDATE sys_user SET role = ? WHERE id = ?")) {
            statement.setString(1, role);
            statement.setLong(2, userId);
            int updated = statement.executeUpdate();
            if (updated != 1) {
                System.err.println("未命中用户行: userId=" + userId);
                System.exit(3);
            }
        }
        System.out.println("role=" + role + " userId=" + userId);
    }
}
