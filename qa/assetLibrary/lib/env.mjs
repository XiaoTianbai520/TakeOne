/**
 * M1 资产库验收测试的运行期配置。
 * 所有可变量走环境变量，脚本本身不含任何服务器地址/口令硬编码。
 */
import { fileURLToPath } from 'node:url';

const runId = process.env.ASSET_TEST_RUN_ID ?? `m1${Date.now().toString(36)}${Math.random().toString(36).slice(2, 6)}`;
// 报告目录按脚本位置解析，避免在不同工作目录下启动时生成重复层级（qa/assetLibrary/qa/assetLibrary/...）。
const defaultReportDir = fileURLToPath(new URL('../reports', import.meta.url));

export const config = {
  runId,
  baseUrl: (process.env.ASSET_TEST_BASE_URL ?? 'http://127.0.0.1:3000').replace(/\/+$/, ''),
  /** 统一给测试账号设置的密码（8–72 位，满足 PasswordPolicy）。 */
  userPassword: process.env.ASSET_TEST_PASSWORD ?? 'QaPassw0rd!23',
  /** 已有用户库时需要管理员会话来自建测试账号。 */
  adminUser: process.env.ASSET_ADMIN_USER ?? '',
  adminPassword: process.env.ASSET_ADMIN_PASSWORD ?? '',
  /** 可选：与被测服务同一台机器上的 data 目录，用于「彻底删除释放物理空间」断言。 */
  dataDir: process.env.ASSET_TEST_DATA_DIR ?? process.env.TOONFLOW_DATA_DIR ?? '',
  /** 只跑指定套件，逗号分隔，例如 ASSET_TEST_SUITE=canvas,upload。 */
  only: (process.env.ASSET_TEST_SUITE ?? '').trim(),
  /** 单个请求超时（毫秒）。 */
  timeoutMs: Number(process.env.ASSET_TEST_TIMEOUT_MS ?? 120000),
  /** 报告输出目录。 */
  reportDir: process.env.ASSET_TEST_REPORT_DIR ?? defaultReportDir,
  /** 失败即停（默认跑完所有用例）。 */
  failFast: process.env.ASSET_TEST_FAIL_FAST === '1',
  /**
   * M2 上限值：必须与被测服务同款配置一致，否则 413/批量越界断言会误判。
   * 服务端用 `toonflow.assets.max-image-bytes` 等覆盖时，这里用环境变量同步。
   */
  maxImageBytes: Number(process.env.ASSET_QA_MAX_IMAGE_BYTES ?? 52428800),
  maxMediaBytes: Number(process.env.ASSET_QA_MAX_MEDIA_BYTES ?? 524288000),
  maxBatch: Number(process.env.ASSET_QA_MAX_BATCH ?? 200),
  maxBatchDownload: Number(process.env.ASSET_QA_MAX_BATCH_DOWNLOAD ?? 100),
  /** 回收站保留天数；清理任务窗口用于判断本机是否能实测过期链路。 */
  trashRetentionDays: Number(process.env.ASSET_QA_TRASH_RETENTION_DAYS ?? 30),
  /** 服务端定时清理的执行间隔（毫秒）；0 表示未知，过期套件会跳过。 */
  expirySweepMs: Number(process.env.ASSET_QA_EXPIRY_SWEEP_MS ?? 0),
  /** 过期实测夹具：直连被测库把 deleted_at 回拨（仅测试工具使用，业务读写仍走 HTTP）。 */
  dbUrl: process.env.ASSET_QA_DB_URL ?? 'jdbc:postgresql://192.168.1.102:5432/toonflow',
  dbUser: process.env.ASSET_QA_DB_USER ?? 'root',
  dbPassword: process.env.ASSET_QA_DB_PASSWORD ?? process.env.TOONFLOW_DB_PASSWORD ?? '',
  pgJdbcJar: process.env.ASSET_QA_PG_JDBC_JAR ?? '',
  /**
   * 本地轻量 Mock 媒体供应商地址（tools/mockMediaServer.mjs）。
   * 服务端需 `toonflow.media.allow-private-network=true` 才允许 127.0.0.1 供应商；
   * 留空时 GEN-02/03 仍会跳过，不会把环境缺失记成后端缺陷。
   */
  mockMediaUrl: (process.env.ASSET_QA_MOCK_MEDIA_URL ?? '').trim(),
  /** Mock 供应商 id（模板 id，需匹配 ^[a-z][a-zA-Z0-9]{0,63}$）。 */
  mockProviderId: process.env.ASSET_QA_MOCK_PROVIDER_ID ?? 'qamock',
  /** 性能阈值与批量造数的规模。 */
  perf: {
    listMs: Number(process.env.ASSET_QA_PERF_LIST_MS ?? 1500),
    filterMs: Number(process.env.ASSET_QA_PERF_FILTER_MS ?? 500),
    checkRefsMs: Number(process.env.ASSET_QA_PERF_CHECKREFS_MS ?? 500),
    count: Number(process.env.ASSET_QA_PERF_COUNT ?? 1000),
    concurrency: Number(process.env.ASSET_QA_CONCURRENCY ?? 8),
  },
};

export const users = {
  owner: `qa_owner_${config.runId}`,
  manager: `qa_manager_${config.runId}`,
  editor: `qa_editor_${config.runId}`,
  stranger: `qa_stranger_${config.runId}`,
  other: `qa_other_${config.runId}`,
};

export const adminUser = { username: `qa_admin_${config.runId}` };
