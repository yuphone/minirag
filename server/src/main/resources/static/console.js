// 内部工作台脚本：登录、上传、状态轮询、SSE 提问、引用与反馈。
// 安全约定：所有服务端文本用 textContent 写入，禁止 innerHTML；SSE 用 POST + fetch 流，
// 因为 EventSource 不支持 POST，也无法带 CSRF 头。
(function () {
  'use strict';

  /** 从 cookie 读 CSRF 令牌（登录时由服务端下发）。 */
  function csrf() {
    const m = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]+)/);
    return m ? decodeURIComponent(m[1]) : '';
  }

  /** 统一 fetch：带 cookie 与 CSRF，非 2xx 抛错。 */
  async function api(path, options) {
    const opt = Object.assign({ credentials: 'same-origin', headers: {} }, options || {});
    if (opt.method && opt.method !== 'GET') {
      opt.headers['X-XSRF-TOKEN'] = csrf();
    }
    if (opt.body && !(opt.body instanceof FormData)) {
      opt.headers['Content-Type'] = 'application/json';
    }
    const res = await fetch(path, opt);
    if (!res.ok) {
      throw new Error('HTTP ' + res.status);
    }
    const ct = res.headers.get('content-type') || '';
    return ct.includes('application/json') ? res.json() : res.text();
  }

  /** 把"张三,李四 王五"拆成去重后的用户名数组，中英文逗号与空白都兼容。 */
  function splitUsers(raw) {
    return Array.from(new Set((raw || '').split(/[,，\s]+/).map((s) => s.trim()).filter(Boolean)));
  }

  /** 把授权结果拼成一句可读提示；unknown 必须显式回显，不能静默。 */
  function aclMessage(prefix, r) {
    const unknown = r.unknown || [];
    return prefix + '：成功 ' + (r.granted || r.revoked || []).length
      + ' 人' + (unknown.length ? '；未知用户 ' + unknown.join('、') : '');
  }

  /** 登录页逻辑：成功后跳工作台；失败只显示统一文案（不区分账号/口令）。 */
  function initLogin() {
    const form = document.getElementById('login-form');
    if (!form) return;
    form.addEventListener('submit', async (e) => {
      e.preventDefault();
      const err = document.getElementById('login-error');
      err.hidden = true;
      try {
        const r = await api('/api/v1/auth/login', {
          method: 'POST',
          body: JSON.stringify({
            username: document.getElementById('username').value,
            password: document.getElementById('password').value
          })
        });
        // 首次登录（初始管理员）先强制改密
        location.assign(r.mustChangePassword ? '/password' : '/console');
      } catch (_) {
        err.textContent = '账号或口令错误';
        err.hidden = false;
      }
    });
  }

  /** 改密页：成功后服务端已轮换会话，直接进工作台。 */
  function initPassword() {
    const form = document.getElementById('password-form');
    if (!form) return;
    form.addEventListener('submit', async (e) => {
      e.preventDefault();
      const msg = document.getElementById('password-msg');
      const current = document.getElementById('current-password').value;
      const next = document.getElementById('new-password').value;
      const confirm = document.getElementById('confirm-password').value;
      if (next !== confirm) {
        msg.textContent = '两次输入的新口令不一致';
        return;
      }
      try {
        await api('/api/v1/auth/password', {
          method: 'POST',
          body: JSON.stringify({ currentPassword: current, newPassword: next })
        });
        location.assign('/console');
      } catch (err) {
        msg.textContent = err.message === 'HTTP 401' ? '当前口令不正确'
          : err.message === 'HTTP 400' ? '新口令至少 10 位且不能与当前口令相同'
            : '修改失败，请稍后重试';
      }
    });
  }

  /** 渲染资料列表；状态为 pending/processing 时触发轮询。 */
  function renderDocs(items) {
    const ul = document.getElementById('doc-list');
    ul.textContent = '';
    let needPoll = false;
    items.forEach((d) => {
      const li = document.createElement('li');
      const name = document.createElement('span');
      name.textContent = d.title || d.doc_id;
      const meta = document.createElement('span');
      meta.className = 'meta';
      meta.textContent = ' · ' + d.visibility + ' · ' + (d.published ? '已发布' : '未发布') + ' · ' + d.status;
      li.appendChild(name);
      li.appendChild(meta);
      if (d.status !== 'ready' && d.status !== 'failed') needPoll = true;
      ul.appendChild(li);
    });
    if (needPoll) setTimeout(loadDocs, 2000);
  }

  /** 拉取资料列表。 */
  async function loadDocs() {
    try {
      const data = await api('/api/v1/documents');
      renderDocs(data.items || []);
    } catch (_) {
      const ul = document.getElementById('doc-list');
      ul.textContent = '';
      const li = document.createElement('li');
      li.textContent = '资料加载失败';
      ul.appendChild(li);
    }
  }

  /** 上传：展示回执（已收下/未收下+原因），随后轮询状态。 */
  function initUpload() {
    const form = document.getElementById('upload-form');
    if (!form) return;
    form.addEventListener('submit', async (e) => {
      e.preventDefault();
      const msg = document.getElementById('upload-msg');
      const file = document.getElementById('file').files[0];
      if (!file) { msg.textContent = '请选择文件'; return; }
      const fd = new FormData();
      fd.append('file', file);
      try {
        const r = await api('/api/v1/documents', { method: 'POST', body: fd });
        msg.textContent = r.duplicate ? '已存在同一内容，复用 ' + r.docId : '已收下，处理中…';
        // 上传与授权一起做：docId 由回执给出，授权失败不影响已入库，但要明确提示
        const grantInput = document.getElementById('upload-grant');
        const users = splitUsers(grantInput ? grantInput.value : '');
        if (users.length) {
          try {
            const g = await api('/api/v1/documents/' + encodeURIComponent(r.docId) + '/acl/grant', {
              method: 'POST',
              body: JSON.stringify({ usernames: users })
            });
            msg.textContent += '；' + aclMessage('授权', g);
          } catch (_) {
            msg.textContent += '；授权失败，请在管理员区重试';
          }
        }
        loadDocs();
      } catch (err) {
        msg.textContent = '未收下：' + (err.message || '未知原因');
      }
    });
  }

  /**
   * 逐行解析 SSE：event: <name> / data: <json>。
   *
   * 冒号后的空格是可选的：Spring 的 SseEmitter 实际输出 "event:token" / "data:{...}"，
   * 只认带空格的写法会让整条流静默失效（页面空白）。两种都兼容，data 只剥一个前导空格。
   */
  async function readSse(response, onEvent) {
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buf = '';
    for (;;) {
      const { value, done } = await reader.read();
      if (done) break;
      buf += decoder.decode(value, { stream: true });
      const frames = buf.split('\n\n');
      buf = frames.pop();
      frames.forEach((f) => {
        const lines = f.split('\n');
        let name = 'message', data = '';
        lines.forEach((l) => {
          if (l.startsWith('event:')) name = l.slice(6).trim();
          if (l.startsWith('data:')) data += l.slice(5).replace(/^ /, '');
        });
        if (data) {
          try { onEvent(name, JSON.parse(data)); } catch (_) { /* 忽略坏帧 */ }
        }
      });
    }
  }

  /** 提问：先流式追加；done 前禁用反馈；correction/refusal 整段替换。 */
  function initAsk() {
    const form = document.getElementById('ask-form');
    if (!form) return;
    let answerId = null;
    form.addEventListener('submit', async (e) => {
      e.preventDefault();
      const question = document.getElementById('question').value.trim();
      if (!question) return;
      const box = document.getElementById('answer');
      const cites = document.getElementById('citations');
      const state = document.getElementById('answer-state');
      const fb = document.getElementById('feedback');
      box.textContent = '';
      cites.textContent = '';
      fb.hidden = true;
      state.hidden = false;
      let text = '';
      try {
        const res = await fetch('/api/v1/ask/stream', {
          method: 'POST',
          credentials: 'same-origin',
          headers: { 'Content-Type': 'application/json', 'X-XSRF-TOKEN': csrf() },
          body: JSON.stringify({ question })
        });
        if (!res.ok) throw new Error('HTTP ' + res.status);
        await readSse(res, (name, data) => {
          if (name === 'token') {
            text += data.text;
            box.textContent = text;           // textContent：不解析 HTML，天然防 XSS
          } else if (name === 'correction') {
            text = data.answer;               // 整段替换，不是追加
            box.textContent = text;
          } else if (name === 'refusal') {
            text = '资料中没有可支撑该问题的内容。';
            box.textContent = text;
            fb.hidden = true;
          } else if (name === 'unavailable') {
            // 已收到部分 token 后上游失败：保留已显示内容并明确标记未完成，不启用反馈
            text = text + '\n\n[回答未完成：服务异常，请稍后重试]';
            box.textContent = text;
            fb.hidden = true;
          } else if (name === 'citations') {
            cites.textContent = '';
            (data.items || []).forEach((c) => {
              const a = document.createElement('a');
              a.href = c.url;
              a.textContent = '[' + c.docId + '#' + c.seq + ']';
              cites.appendChild(a);
              cites.appendChild(document.createTextNode(' '));
            });
          } else if (name === 'done') {
            answerId = data.answerId;
            state.hidden = true;               // 校验结束，允许反馈
            fb.hidden = data.citationCheck === 'refused' || data.citationCheck === 'unavailable';
          }
        });
      } catch (_) {
        state.hidden = true;
        box.textContent = '请求失败，请稍后重试';
      }
      form.dataset.answerId = answerId || '';
    });
  }

  /** 反馈：同一回答只成功一次，重复会收到 409。 */
  function initFeedback() {
    const wrap = document.getElementById('feedback');
    if (!wrap) return;
    wrap.addEventListener('click', async (e) => {
      const btn = e.target.closest('button[data-verdict]');
      if (!btn) return;
      const answerId = document.getElementById('ask-form').dataset.answerId;
      if (!answerId) return;
      const msg = document.getElementById('feedback-msg');
      try {
        await api('/api/v1/feedback', {
          method: 'POST',
          body: JSON.stringify({ answerId: answerId, verdict: btn.dataset.verdict })
        });
        msg.textContent = '已记录，谢谢';
      } catch (err) {
        msg.textContent = err.message === 'HTTP 409' ? '已反馈过' : '反馈失败';
      }
    });
  }

  /** 退出：清会话并回登录页。 */
  function initLogout() {
    const btn = document.getElementById('logout');
    if (!btn) return;
    btn.addEventListener('click', async () => {
      try { await api('/api/v1/auth/logout', { method: 'POST' }); } catch (_) { /* 忽略 */ }
      location.assign('/login');
    });
  }

  /** 渲染授权名单；空名单也要给明确提示。 */
  function renderAcl(items) {
    const ul = document.getElementById('acl-items');
    ul.textContent = '';
    if (!items || !items.length) {
      const li = document.createElement('li');
      li.textContent = '暂无授权';
      ul.appendChild(li);
      return;
    }
    items.forEach((u) => {
      const li = document.createElement('li');
      li.textContent = u.username + '（' + u.role + '）';
      ul.appendChild(li);
    });
  }

  /** 拉取并渲染某份资料的授权名单，返回人数。 */
  async function refreshAcl(docId) {
    const r = await api('/api/v1/documents/' + encodeURIComponent(docId) + '/acl');
    renderAcl(r.items || []);
    return (r.items || []).length;
  }

  /** 发布/下线/授权：仅管理员页面存在该表单；服务端仍会二次校验角色。 */
  function initPublish() {
    const form = document.getElementById('publish-form');
    if (!form) return;
    form.addEventListener('submit', async (e) => {
      e.preventDefault();
      const action = e.submitter && e.submitter.dataset.action;
      if (!action) {
        return;                       // 回车不默认发布；必须点明确的按钮
      }
      const docId = document.getElementById('publish-doc').value.trim();
      const msg = document.getElementById('publish-msg');
      if (!docId) {
        msg.textContent = '请填写资料 docId';
        return;
      }
      try {
        if (action === 'publish' || action === 'unpublish') {
          await api('/api/v1/documents/' + encodeURIComponent(docId) + '/publish', {
            method: 'POST',
            body: JSON.stringify({ published: action === 'publish' })
          });
          msg.textContent = action === 'publish' ? '已发布' : '已下线';
          loadDocs();
          return;
        }
        if (action === 'acl') {
          const count = await refreshAcl(docId);
          msg.textContent = '当前授权 ' + count + ' 人';
          return;
        }
        const users = splitUsers(document.getElementById('acl-users').value);
        if (!users.length) {
          msg.textContent = '请填写授权用户名';
          return;
        }
        const r = await api('/api/v1/documents/' + encodeURIComponent(docId)
          + '/acl/' + (action === 'grant' ? 'grant' : 'revoke'), {
          method: 'POST',
          body: JSON.stringify({ usernames: users })
        });
        const count = await refreshAcl(docId);
        msg.textContent = aclMessage(action === 'grant' ? '授权' : '取消授权', r)
          + '；当前 ' + count + ' 人';
      } catch (err) {
        msg.textContent = err.message === 'HTTP 403' ? '无权限'
          : err.message === 'HTTP 404' ? '资料不存在' : '操作失败';
      }
    });
  }

  initLogin();
  initPassword();
  if (document.getElementById('doc-list')) {
    initUpload();
    initAsk();
    initFeedback();
    initPublish();
    initLogout();
    loadDocs();
  }
})();
