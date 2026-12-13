import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;

/**
 * AGT 辅助工具：为 QA 账号写入一条指向本地 Mock LLM 的语言模型供应商配置。
 *
 * 为什么需要：/api/agent 要求 providerId+modelId，而用户级供应商配置只有设置页写入口，
 * 测试侧用最小 SQL 精确落一行（user_id+provider_id 复合主键，V2 迁移后结构），
 * 不改业务代码、不绕过服务端鉴权——Agent 运行期仍由 AgentModelFactory 自行校验 enabled 与模型。
 *
 * 用法（仓库根目录）：
 *   java -cp "<postgresql.jar>" qa/assetLibrary/tools/seedLanguageProvider.java ^
 *        "jdbc:postgresql://192.168.1.102:5432/toonflow" root <DB_PASSWORD> ^
 *        <userId> <providerId> <label> <apiUrl> <apiKey> <modelsJson>
 */
public final class seedLanguageProvider {
    public static void main(String[] args) throws Exception {
        if (args.length < 8) {
            System.err.println("用法: seedLanguageProvider <jdbcUrl> <user> <password> <userId> <providerId> <label> <apiUrl> <apiKey> <modelsJson>");
            System.exit(2);
        }
        String url = args[0];
        String user = args[1];
        String password = args[2];
        long userId = Long.parseLong(args[3]);
        String providerId = args[4];
        String label = args[5];
        String apiUrl = args[6];
        String apiKey = args[7];
        String modelsJson = args.length > 8 ? args[8] : "[{\"id\":\"qa-mock-llm\",\"contextWindow\":32000,\"maxOutputTokens\":4096}]";

        String sql = "INSERT INTO ai_language_provider (user_id, provider_id, label, api_url, protocol, api_key, models, enabled, updated_at) "
                + "VALUES (?, ?, ?, ?, 'openai-completions', ?, CAST(? AS jsonb), true, now()) "
                + "ON CONFLICT (user_id, provider_id) DO UPDATE SET label = EXCLUDED.label, api_url = EXCLUDED.api_url, "
                + "protocol = 'openai-completions', api_key = EXCLUDED.api_key, models = EXCLUDED.models, enabled = true, updated_at = now()";

        try (Connection connection = DriverManager.getConnection(url, user, password);
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, userId);
            statement.setString(2, providerId);
            statement.setString(3, label);
            statement.setString(4, apiUrl);
            statement.setString(5, apiKey);
            statement.setString(6, modelsJson);
            int updated = statement.executeUpdate();
            System.out.println("upserted=" + updated + " userId=" + userId + " providerId=" + providerId + " apiUrl=" + apiUrl);
        }
    }
}
