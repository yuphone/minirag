// 内部工作台脚本：登录、资料、聊天问答、引用与反馈。
// 三个页面共用：/console（对话）、/documents（资料）、/admin/docs（发布/授权）。
// 安全约定：所有服务端文本用 textContent 写入，禁止 innerHTML；SSE 用 POST + fetch 流。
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

  /** 登录页逻辑：成功后跳对话页；失败只显示统一文案（不区分账号/口令）。 */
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

  /** 改密页：成功后服务端已轮换会话，直接进对话页。 */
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

  /** 退出：清会话并回登录页。 */
  function initLogout() {
    const btn = document.getElementById('logout');
    if (!btn) return;
    btn.addEventListener('click', async () => {
      try { await api('/api/v1/auth/logout', { method: 'POST' }); } catch (_) { /* 忽略 */ }
      location.assign('/login');
    });
  }

  // ---------------------------------------------------------------------------
  // 资料页：列表、筛选、上传（含自动授权）
  // ---------------------------------------------------------------------------

  /** 当前资料全集与轮询定时器；筛选只影响渲染，不重复请求。 */
  let allDocs = [];
  let pollTimer = null;

  /** 按标题或 docId 过滤并渲染资料列表。 */
  function applyDocFilter() {
    const ul = document.getElementById('doc-list');
    if (!ul) return;
    const q = (document.getElementById('doc-filter')?.value || '').trim().toLowerCase();
    const items = allDocs.filter((d) => !q
      || (d.title || '').toLowerCase().includes(q)
      || (d.doc_id || '').toLowerCase().includes(q));
    ul.textContent = '';
    if (!items.length) {
      const li = document.createElement('li');
      li.textContent = q ? '没有匹配的资料' : '暂无资料';
      ul.appendChild(li);
      return;
    }
    items.forEach((d) => {
      const li = document.createElement('li');
      const name = document.createElement('span');
      name.textContent = d.title || d.doc_id;
      const meta = document.createElement('span');
      meta.className = 'meta';
      meta.textContent = ' · ' + d.visibility + ' · ' + (d.published ? '已发布' : '未发布') + ' · ' + d.status;
      const id = document.createElement('span');
      id.className = 'meta mono';
      id.textContent = ' · ' + d.doc_id;
      li.appendChild(name);
      li.appendChild(meta);
      li.appendChild(id);
      ul.appendChild(li);
    });
  }

  /** 有 pending/processing 时 2 秒后刷新；成功/失败都停。 */
  function renderDocs(items) {
    allDocs = items;
    applyDocFilter();
    if (items.some((d) => d.status !== 'ready' && d.status !== 'failed')) {
      clearTimeout(pollTimer);
      pollTimer = setTimeout(loadDocs, 2000);
    }
  }

  /** 拉取资料列表；非资料页直接跳过。 */
  async function loadDocs() {
    if (!document.getElementById('doc-list')) return;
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

  /** 筛选框输入即过滤。 */
  function initDocFilter() {
    const input = document.getElementById('doc-filter');
    if (input) input.addEventListener('input', applyDocFilter);
  }

  /** 上传：展示回执（已收下/未收下+原因），随后轮询状态；管理员可同时授权。 */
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
            msg.textContent += '；授权失败，请在发布/授权页重试';
          }
        }
        loadDocs();
      } catch (err) {
        msg.textContent = '未收下：' + (err.message || '未知原因');
      }
    });
  }

  // ---------------------------------------------------------------------------
  // 对话页：消息气泡、连续多轮、思考过程与逐条反馈
  // ---------------------------------------------------------------------------

  /**
   * 逐行解析 SSE：event: <name> / data: <json>。
   * 冒号后的空格是可选的：Spring 的 SseEmitter 输出 "event:token" / "data:{...}"。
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

  /** 滚动到底部，让最新消息可见。 */
  function scrollChat() {
    const log = document.getElementById('chat-log');
    if (log) log.scrollTop = log.scrollHeight;
  }

  /** 在指定容器里渲染可点开的引用。 */
  function renderCitations(container, items) {
    container.textContent = '';
    (items || []).forEach((c) => {
      const a = document.createElement('a');
      a.href = c.url;
      a.textContent = '[' + c.docId + '#' + c.seq + ']';
      container.appendChild(a);
      container.appendChild(document.createTextNode(' '));
    });
  }

  /** 创建一条助手消息骨架，返回后续更新需要的节点。 */
  function createAssistantMessage(question) {
    const log = document.getElementById('chat-log');
    const wrap = document.createElement('div');
    wrap.className = 'msg assistant';
    wrap.dataset.answerId = '';

    const bubble = document.createElement('div');
    bubble.className = 'bubble';

    const thinking = document.createElement('details');
    thinking.className = 'thinking';
    thinking.hidden = true;
    const summary = document.createElement('summary');
    summary.textContent = '思考过程';
    const pre = document.createElement('pre');
    thinking.appendChild(summary);
    thinking.appendChild(pre);

    const text = document.createElement('div');
    text.className = 'msg-text';

    const cites = document.createElement('div');
    cites.className = 'msg-cites citations';

    const state = document.createElement('div');
    state.className = 'hint msg-state';
    state.textContent = '引用校验中…';

    const feedback = document.createElement('div');
    feedback.className = 'row msg-feedback';
    feedback.hidden = true;
    [['useful', '有用'], ['not_useful', '没用'], ['wrong_citation', '引用错了']]
      .forEach(([verdict, label]) => {
        const b = document.createElement('button');
        b.type = 'button';
        b.className = 'ghost';
        b.dataset.verdict = verdict;
        b.textContent = label;
        feedback.appendChild(b);
      });
    const fbMsg = document.createElement('span');
    fbMsg.className = 'hint';
    feedback.appendChild(fbMsg);

    bubble.appendChild(thinking);
    bubble.appendChild(text);
    bubble.appendChild(cites);
    bubble.appendChild(state);
    bubble.appendChild(feedback);
    wrap.appendChild(bubble);
    log.appendChild(wrap);
    wrap.dataset.question = question;

    const user = document.createElement('div');
    user.className = 'msg user';
    const ub = document.createElement('div');
    ub.className = 'bubble';
    ub.textContent = question;
    user.appendChild(ub);
    log.insertBefore(user, wrap);
    scrollChat();

    return { wrap, thinking, pre, text, cites, state, feedback, fbMsg };
  }

  /** 发送问题并流式更新当前助手气泡；每轮独立检索，不拼历史。 */
  function initAsk() {
    const form = document.getElementById('ask-form');
    if (!form) return;
    const questionEl = document.getElementById('question');
    const send = form.querySelector('button[type="submit"]');

    // Enter 发送，Shift+Enter 换行；中文输入法组合中不发送
    questionEl.addEventListener('keydown', (e) => {
      if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
        e.preventDefault();
        form.requestSubmit();
      }
    });

    form.addEventListener('submit', async (e) => {
      e.preventDefault();
      const question = questionEl.value.trim();
      if (!question || send.disabled) return;
      document.getElementById('chat-empty')?.remove();
      questionEl.value = '';
      const thinkingOn = document.getElementById('thinking').checked;
      const msg = createAssistantMessage(question);
      let answer = '';
      let answerStarted = false;
      send.disabled = true;

      try {
        const res = await fetch('/api/v1/ask/stream', {
          method: 'POST',
          credentials: 'same-origin',
          headers: { 'Content-Type': 'application/json', 'X-XSRF-TOKEN': csrf() },
          body: JSON.stringify({ question, thinking: thinkingOn })
        });
        if (!res.ok) throw new Error('HTTP ' + res.status);
        await readSse(res, (name, data) => {
          if (name === 'thinking') {
            msg.thinking.hidden = false;
            // 思考期间自动展开；正式回答一开始就收起，避免长思考挡住答案
            if (!answerStarted) msg.thinking.open = true;
            msg.pre.textContent += data.text || '';
            msg.thinking.querySelector('summary').textContent = '思考过程（' + msg.pre.textContent.length + ' 字）';
            scrollChat();
          } else if (name === 'token') {
            if (!answerStarted) {
              answerStarted = true;
              msg.thinking.open = false;
            }
            answer += data.text || '';
            msg.text.textContent = answer;           // textContent：不解析 HTML，天然防 XSS
            scrollChat();
          } else if (name === 'correction') {
            answerStarted = true;
            msg.thinking.open = false;
            answer = data.answer || '';
            msg.text.textContent = answer;           // 整段替换，不是追加
            scrollChat();
          } else if (name === 'refusal') {
            answer = '资料中没有可支撑该问题的内容。';
            msg.text.textContent = answer;
            msg.wrap.classList.add('refused');
            msg.thinking.open = false;
            msg.state.hidden = true;
            msg.feedback.hidden = true;
            scrollChat();
          } else if (name === 'unavailable') {
            // 已收到部分 token 后上游失败：保留已显示内容并明确标记未完成，不启用反馈
            answer = answer
              ? answer + '\n\n[回答未完成：服务异常，请稍后重试]'
              : '回答未完成：服务异常，请稍后重试';
            msg.text.textContent = answer;
            msg.wrap.classList.add('error');
            msg.thinking.open = false;
            msg.state.hidden = true;
            msg.feedback.hidden = true;
            scrollChat();
          } else if (name === 'citations') {
            renderCitations(msg.cites, data.items);
            scrollChat();
          } else if (name === 'done') {
            msg.wrap.dataset.answerId = data.answerId || '';
            msg.thinking.open = false;
            msg.state.hidden = true;
            msg.feedback.hidden = data.citationCheck === 'refused'
              || data.citationCheck === 'unavailable';
            scrollChat();
          }
        });
      } catch (_) {
        msg.text.textContent = '请求失败，请稍后重试';
        msg.wrap.classList.add('error');
        msg.state.hidden = true;
        msg.feedback.hidden = true;
      } finally {
        send.disabled = false;
        questionEl.focus();
      }
    });
  }

  /** 反馈：每条助手消息独立；同一回答只成功一次，重复会收到 409。 */
  function initFeedback() {
    const log = document.getElementById('chat-log');
    if (!log) return;
    log.addEventListener('click', async (e) => {
      const btn = e.target.closest('button[data-verdict]');
      if (!btn) return;
      const feedback = btn.closest('.msg-feedback');
      const wrap = btn.closest('.msg.assistant');
      const answerId = wrap && wrap.dataset.answerId;
      if (!feedback || !answerId) return;
      const hint = feedback.querySelector('.hint');
      try {
        await api('/api/v1/feedback', {
          method: 'POST',
          body: JSON.stringify({ answerId, verdict: btn.dataset.verdict })
        });
        hint.textContent = '已记录，谢谢';
      } catch (err) {
        hint.textContent = err.message === 'HTTP 409' ? '已反馈过' : '反馈失败';
      }
    });
  }

  // ---------------------------------------------------------------------------
  // 发布/授权页
  // ---------------------------------------------------------------------------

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

  // ---------------------------------------------------------------------------
  // 初始化：按页面存在的元素决定启用哪些模块
  // ---------------------------------------------------------------------------
  initLogin();
  initPassword();
  initLogout();
  if (document.getElementById('doc-list')) {
    initDocFilter();
    initUpload();
    loadDocs();
  }
  if (document.getElementById('ask-form')) {
    initAsk();
    initFeedback();
  }
  if (document.getElementById('publish-form')) {
    initPublish();
  }
})();
