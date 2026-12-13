import { ApiClient } from './http.mjs';
import { config, users, adminUser } from './env.mjs';

export class ProvisionError extends Error {
  constructor(message) {
    super(message);
    this.name = 'ProvisionError';
  }
}

const PASSWORD = () => config.userPassword;

function client(label, leaks) {
  return new ApiClient({ baseUrl: config.baseUrl, label, leaks, timeoutMs: config.timeoutMs });
}

function expectOk(res, label) {
  if (res.status >= 200 && res.status < 300 && res.body?.code === 200) return res.body.data;
  throw new ProvisionError(`${label} 失败：HTTP ${res.status} ${res.text?.slice(0, 300)}`);
}

async function login(api, username, password, label) {
  const res = await api.post('/api/auth/login', { json: { username, password }, label });
  if (res.status !== 200 || res.body?.code !== 200) {
    throw new ProvisionError(
      `${label} 登录失败（${username}）：HTTP ${res.status} ${res.text?.slice(0, 300)}；`
      + '请确认密码为该账号的已知密码，或用 ASSET_ADMIN_USER / ASSET_ADMIN_PASSWORD 提供管理员账号。',
    );
  }
  return res.body.data;
}

async function register(api, username, password, label) {
  const res = await api.post('/api/auth/register', { json: { username, password }, label });
  if (res.status === 200 && res.body?.code === 200) return res.body.data;
  if (res.body?.data?.code === 'EEXIST' || res.status === 409) return null;
  throw new ProvisionError(`${label} 注册失败（${username}）：HTTP ${res.status} ${res.text?.slice(0, 300)}`);
}

/**
 * 账号与项目夹具：
 * 1. 空库时首个注册者即管理员，直接用它自建 5 个测试身份；
 * 2. 已有用户库时优先用 ASSET_ADMIN_USER/ASSET_ADMIN_PASSWORD；
 * 3. 都没有但开放注册时，用 /api/auth/register 自建 5 个普通测试身份（不依赖管理员）。
 */
export async function provision(leaks) {
  const anon = client('anonymous', leaks);
  let boot;
  try {
    boot = await anon.get('/api/auth/bootstrap', { label: 'GET /api/auth/bootstrap(probe)' });
  } catch (error) {
    throw new ProvisionError(
      `后端不可用或地址错误：${config.baseUrl} 连接失败（${error.message}）。`
      + '请先启动 apps/server，并把 TOONFLOW_DB_URL 指向 192.168.1.102 上的隔离测试库。',
    );
  }
  if (boot.status === 401) {
    throw new ProvisionError('GET /api/auth/bootstrap 未列入公开路径：契约 §1.2 要求未登录可探测注册开关。');
  }
  if (boot.status !== 200) {
    throw new ProvisionError(
      `后端不可用或地址错误：${config.baseUrl} 返回 HTTP ${boot.status}。`
      + '请先启动 apps/server（TOONFLOW_DB_URL 指向 192.168.1.102 上的隔离测试库）。',
    );
  }
  const { hasUsers, allowRegistration } = boot.body?.data ?? {};

  const provisioner = client('provisioner', leaks);
  let mode = 'self-register';

  if (!hasUsers) {
    await register(provisioner, adminUser.username, PASSWORD(), '首管理员注册');
    await login(provisioner, adminUser.username, PASSWORD(), '首管理员');
    mode = 'bootstrap-admin';
  } else if (config.adminUser && config.adminPassword) {
    await login(provisioner, config.adminUser, config.adminPassword, '管理员');
    mode = 'admin';
  } else if (!allowRegistration) {
    throw new ProvisionError(
      '当前库已有用户且注册关闭：请用 ASSET_ADMIN_USER/ASSET_ADMIN_PASSWORD 提供管理员账号，'
      + '或把后端指向隔离测试库（TOONFLOW_DB_URL=jdbc:postgresql://192.168.1.102:5432/toonflow_asset_test）。',
    );
  }

  const clients = { anon, admin: provisioner };
  const accounts = {};
  for (const [role, username] of Object.entries(users)) {
    const api = client(role, leaks);
    if (mode === 'self-register') {
      await register(api, username, PASSWORD(), `注册 ${role}`);
    } else {
      const res = await provisioner.post('/api/admin/users', { json: { username, password: PASSWORD(), role: 'user' }, label: `创建 ${role}` });
      if (!(res.status === 200 && res.body?.code === 200) && res.body?.data?.code !== 'EEXIST' && res.status !== 409) {
        throw new ProvisionError(`创建测试账号 ${role} 失败：HTTP ${res.status} ${res.text?.slice(0, 300)}`);
      }
    }
    accounts[role] = await login(api, username, PASSWORD(), role);
    api.userId = accounts[role]?.id ?? null;
    clients[role] = api;
  }

  const owner = clients.owner;
  const projectName = `QA-${config.runId}`;
  const project = await owner.post('/api/workspaces/projects', {
    json: { name: projectName },
    label: '创建测试项目',
    allowLeak: true,
  });
  const projectView = expectOk(project, '创建测试项目');

  const members = [
    [users.manager, 'manager'],
    [users.editor, 'editor'],
  ];
  for (const [username, role] of members) {
    const res = await owner.post(`/api/workspaces/projects/${projectView.id}/members`, {
      json: { username, role },
      label: `加入成员 ${username}`,
    });
    if (!(res.status === 200 && res.body?.code === 200)) {
      throw new ProvisionError(`添加项目成员失败（${role}）：HTTP ${res.status} ${res.text?.slice(0, 300)}`);
    }
  }

  return {
    mode,
    projectId: projectView.id,
    projectName,
    // 迁移套件要在物理目录里铺「旧世界」夹具，直接复用服务端返回的规范目录。
    projectDirectory: projectView.directory ?? null,
    clients,
    session: accounts,
    async relogin() {
      for (const [role, username] of Object.entries(users)) {
        await login(clients[role], username, PASSWORD(), role);
      }
    },
    async cleanup() {
      // 项目目录 + 数据库记录一并删除（owner 权限）；个人库资产走回收站彻底删除。
      const res = await owner.delete(`/api/workspaces/projects/${projectView.id}`, { label: '删除测试项目', allowLeak: true });
      if (!(res.status === 200 && res.body?.code === 200) && res.status !== 404) {
        console.warn(`  ! 测试项目 ${projectView.id} 清理失败：HTTP ${res.status} ${res.text?.slice(0, 200)}`);
      }
      for (const role of ['owner', 'manager', 'editor', 'stranger', 'other']) {
        const api = clients[role];
        if (!api?.authed) continue;
        await api.delete('/api/assets/trash', {
          json: { scope: 'personal', emptyAll: true },
          label: `${role} 清空个人回收站`,
        }).catch(() => {});
      }
    },
  };
}
