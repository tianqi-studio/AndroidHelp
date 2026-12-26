// settings.js —— 设置页：修改密码、设备 Token（查看/复制/重新生成）、会话时长、接入信息、关于

import { h, clear, toast, errorText, modal, copyText } from './ui.js';
import * as api from './api.js';

export async function createSettingsView(container) {
  clear(container);
  const root = h('div', { class: 'page settings-page' });
  container.appendChild(root);
  root.appendChild(h('div', { class: 'empty-state' }, '正在读取设置…'));

  let s;
  try {
    s = await api.getSettings();
  } catch (e) {
    clear(root);
    root.appendChild(h('div', { class: 'empty-state' },
      h('div', { class: 'error-text' }, '读取设置失败：' + errorText(e)),
      h('div', { style: { marginTop: '10px' } },
        h('button', { class: 'btn btn-sm', onclick: () => createSettingsView(container) }, '重试')),
    ));
    return;
  }
  clear(root);

  // ------------------------------------------------------------------
  // 1. 修改管理员密码
  // ------------------------------------------------------------------
  {
    const oldInput = h('input', { class: 'input', type: 'password', autocomplete: 'current-password', placeholder: '当前密码' });
    const newInput = h('input', { class: 'input', type: 'password', autocomplete: 'new-password', placeholder: '新密码（至少 8 位）' });
    const confirmInput = h('input', { class: 'input', type: 'password', autocomplete: 'new-password', placeholder: '再次输入新密码' });
    const errEl = h('div', { class: 'error-banner hidden' });
    const btn = h('button', {
      class: 'btn btn-primary',
      onclick: async () => {
        errEl.classList.add('hidden');
        const oldPw = oldInput.value;
        const newPw = newInput.value;
        const confirmPw = confirmInput.value;
        if (!oldPw) { showErr(errEl, '请输入当前密码'); return; }
        if (newPw.length < 8) { showErr(errEl, '新密码至少需要 8 位'); return; }
        if (newPw !== confirmPw) { showErr(errEl, '两次输入的新密码不一致'); return; }
        btn.disabled = true;
        try {
          await api.changePassword(oldPw, newPw);
          oldInput.value = ''; newInput.value = ''; confirmInput.value = '';
          toast('密码修改成功；其它已登录会话已失效', 'success');
        } catch (e) {
          showErr(errEl, errorText(e));
        } finally {
          btn.disabled = false;
        }
      },
    }, '修改密码');
    root.appendChild(h('div', { class: 'card settings-card' },
      h('div', { class: 'card-title' }, '修改管理员密码'),
      h('div', { class: 'form-grid' },
        h('label', { class: 'field-label' }, '当前密码'), oldInput,
        h('label', { class: 'field-label' }, '新密码'), newInput,
        h('label', { class: 'field-label' }, '确认新密码'), confirmInput,
      ),
      errEl,
      h('div', { class: 'card-actions' }, btn),
      h('div', { class: 'hint' }, '密码使用 bcrypt 哈希存储，绝不明文保存或写入日志。修改密码后，其它浏览器上的登录会话会立即失效（当前会话保持登录）。'),
    ));
  }

  // ------------------------------------------------------------------
  // 2. 设备接入 Token
  // ------------------------------------------------------------------
  {
    const tokenInput = h('input', { class: 'input mono', type: 'password', readonly: true, value: s.deviceToken || '', spellcheck: 'false' });
    const toggleBtn = h('button', { class: 'btn btn-sm', onclick: () => { tokenInput.type = tokenInput.type === 'password' ? 'text' : 'password'; toggleBtn.textContent = tokenInput.type === 'password' ? '显示' : '隐藏'; } }, '显示');
    const copyBtn = h('button', {
      class: 'btn btn-sm',
      onclick: async () => {
        const ok = await copyText(s.deviceToken || '');
        toast(ok ? '设备 Token 已复制到剪贴板' : '复制失败，请点击「显示」后手动选择复制', ok ? 'success' : 'error');
      },
    }, '复制');
    const regenBtn = h('button', {
      class: 'btn btn-sm btn-danger',
      onclick: async () => {
        const ok = await modal({
          title: '重新生成设备 Token', danger: true, confirmText: '重新生成',
          body: h('div', { class: 'modal-message pre-line' },
            '重新生成后：\n· 旧 Token 立即失效；\n· 所有已连接的设备会被立即断开；\n· 需要在每台手机的 AndroidHelp App「设置」中填入新的 Token 才能重新连接。\n\n确定继续吗？'),
        });
        if (ok !== true) return;
        regenBtn.disabled = true;
        try {
          const res = await api.regenerateToken();
          s.deviceToken = res.deviceToken;
          tokenInput.value = res.deviceToken;
          tokenInput.type = 'password';
          toggleBtn.textContent = '显示';
          toast(`已重新生成设备 Token，并断开 ${res.disconnected} 台在线设备`, 'success', 5000);
        } catch (e) {
          toast('重新生成失败：' + errorText(e), 'error');
        } finally {
          regenBtn.disabled = false;
        }
      },
    }, '重新生成');
    root.appendChild(h('div', { class: 'card settings-card' },
      h('div', { class: 'card-title' }, '设备接入 Token'),
      h('div', { class: 'input-row' }, tokenInput, toggleBtn, copyBtn, regenBtn),
      h('div', { class: 'hint' }, '手机 App 连接服务端时在请求头携带 Authorization: Bearer <Token>。请通过可信渠道把 Token 填到手机里，不要发到公开群聊或截图外传。重新生成会使旧 Token 与所有在线连接立即失效。'),
    ));
  }

  // ------------------------------------------------------------------
  // 3. 会话时长
  // ------------------------------------------------------------------
  {
    const daysInput = h('input', { class: 'input input-sm', type: 'number', min: '1', max: '30', step: '1', value: String(s.sessionTtlDays ?? 7), style: { width: '96px' } });
    const saveBtn = h('button', {
      class: 'btn btn-sm btn-primary',
      onclick: async () => {
        const days = parseInt(daysInput.value, 10);
        if (!Number.isInteger(days) || days < 1 || days > 30) { toast('会话有效期必须是 1~30 之间的整数（天）', 'error'); return; }
        saveBtn.disabled = true;
        try {
          const res = await api.setSessionTTL(days);
          s.sessionTtlDays = res.sessionTtlDays;
          toast(`会话有效期已保存为 ${res.sessionTtlDays} 天（对新登录的会话生效）`, 'success');
        } catch (e) {
          toast('保存失败：' + errorText(e), 'error');
        } finally {
          saveBtn.disabled = false;
        }
      },
    }, '保存');
    root.appendChild(h('div', { class: 'card settings-card' },
      h('div', { class: 'card-title' }, '控制台登录会话有效期'),
      h('div', { class: 'input-row' }, h('span', null, '登录后 '), daysInput, h('span', null, ' 天内免登录'), saveBtn),
      h('div', { class: 'hint' }, '允许 1~30 天，默认 7 天。修改后对之后新登录的会话生效；已登录的会话仍按各自到期时间失效。也可以随时点左下角「退出登录」。'),
    ));
  }

  // ------------------------------------------------------------------
  // 4. 接入信息
  // ------------------------------------------------------------------
  {
    const wsUrls = Array.isArray(s.deviceWsUrls) ? s.deviceWsUrls : [];
    const consoleUrls = Array.isArray(s.consoleUrls) ? s.consoleUrls : [];
    const urlRow = (label, urls) => h('div', { class: 'url-list' },
      h('div', { class: 'field-label' }, label),
      urls.length ? urls.map((u) => h('div', { class: 'url-item mono' }, u)) : h('div', { class: 'hint' }, '（无）'),
    );
    root.appendChild(h('div', { class: 'card settings-card' },
      h('div', { class: 'card-title' }, '客户端接入说明'),
      urlRow('本机 / 局域网设备接入地址（手机 App「设置 → 服务器地址」）', wsUrls),
      urlRow('控制台访问地址（浏览器）', consoleUrls),
      h('ol', { class: 'steps' },
        h('li', null, '在手机安装 AndroidHelp 客户端并打开 App；'),
        h('li', null, '「权限」页：完成 Root 授权，或安装并启动 Shizuku 后点「请求授权」；'),
        h('li', null, '「设置」页填写服务器地址与上面的设备 Token：'),
        h('li', { class: 'no-marker' }, h('ul', { class: 'sub-list' },
          h('li', null, '同局域网直连：填 ', h('code', null, 'ws://<电脑局域网IP>:<端口>/ws'), '，并在手机 App 设置中打开「允许明文 ws（仅局域网/调试）」开关；'),
          h('li', null, '公网经 frp HTTPS 转发：填 ', h('code', null, 'wss://你的域名/ws'), '，不需要打开明文 ws 开关；'),
          h('li', null, 'Token 填上方的「设备接入 Token」；'),
        )),
        h('li', null, '「权限」页点「授权投屏」并允许系统录屏弹窗（Android 14+ 每次授权只能投屏一次，停止后需重新授权）；'),
        h('li', null, '回到首页点「连接」；连接成功后左侧设备列表会出现这台设备（在线）。'),
      ),
      h('div', { class: 'hint' }, '提示：Windows 防火墙可能拦截局域网访问，如手机连不上请允许 AndroidHelpServer.exe 入站，或使用 frp 转发。'),
    ));
  }

  // ------------------------------------------------------------------
  // 5. 关于
  // ------------------------------------------------------------------
  {
    const kv = (k, v) => h('div', { class: 'kv' }, h('div', { class: 'kv-k' }, k), h('div', { class: 'kv-v mono break' }, v));
    root.appendChild(h('div', { class: 'card settings-card' },
      h('div', { class: 'card-title' }, '关于'),
      h('div', { class: 'kv-grid' },
        kv('服务端版本', 'AndroidHelpServer ' + (s.version || '-')),
        kv('协议版本', String(s.protocolVersion ?? 1)),
        kv('监听地址', s.listenAddr || '-'),
        kv('内置 HTTPS', s.tlsEnabled ? '已启用' : '未启用（由 frp / 反代终结 TLS）'),
        kv('信任反向代理头', s.trustProxy ? '开启（读取 X-Forwarded-For/Proto/Host）' : '关闭'),
        kv('数据目录', s.dataDir || '-'),
        kv('配置文件', s.configPath || '-'),
      ),
    ));
  }
}

function showErr(el, msg) {
  el.textContent = msg;
  el.classList.remove('hidden');
}