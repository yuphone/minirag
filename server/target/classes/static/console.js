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

  /** 匹配回答正文里的引用标记：[36位uuid#序号]。 */
  const CITE_PATTERN = /\[([0-9a-fA-F-]{36})#(\d+)\]/g;

  /** 角标序号文案：1-9 用上标数字，10+ 用方括号数字，避免挤成一团。 */
  function citeLabel(n) {
    const sup = ['⁰', '¹', '²', '³', '⁴', '⁵', '⁶', '⁷', '⁸', '⁹'];
    return n <= 9 ? sup[n] : '[' + n + ']';
  }

  /**
   * 把完整回答里的 [docId#seq] 渲染成可点开原文的角标。
   *
   * 只在回答结束后调用（流式 token 可能把标记切碎，逐字渲染会闪现长 uuid）。
   * 纯文本片段用 textContent 写入，不解析 HTML，保持 XSS 防护。
   * 每个不同片段按首次出现顺序编号，重复引用复用同一编号。
   *
   * @param {Element} el     回答正文容器
   * @param {string} text    完整回答文本
   * @returns {Array}        按编号顺序的 {docId, seq, url} 列表，供底部引用条复用
   */
  function renderAnswerText(el, text) {
    el.textContent = '';
    const order = [];
    const indexOf = new Map();
    const pattern = new RegExp(CITE_PATTERN.source, 'g');
    let last = 0;
    let m;
    while ((m = pattern.exec(text)) !== null) {
      el.appendChild(document.createTextNode(text.slice(last, m.index)));
      const key = m[1] + '#' + m[2];
      if (!indexOf.has(key)) {
        indexOf.set(key, order.length);
        order.push({ docId: m[1], seq: Number(m[2]), url: '/api/v1/citations/' + m[1] + '/' + m[2] });
      }
      const n = indexOf.get(key) + 1;
      const a = document.createElement('a');
      a.href = order[n - 1].url;
      a.className = 'cite-mark';
      a.textContent = citeLabel(n);
      a.title = '查看原文片段 ' + key;
      a.setAttribute('aria-label', '引用 ' + n + '：查看原文片段');
      el.appendChild(a);
      last = m.index + m[0].length;
    }
    el.appendChild(document.createTextNode(text.slice(last)));
    return order;
  }

  /** 在指定容器里渲染可点开的引用角标（序号与正文一致）。 */
  function renderCitations(container, items) {
    container.textContent = '';
    (items || []).forEach((c, i) => {
      const a = document.createElement('a');
      a.href = c.url;
      a.className = 'cite-mark';
      a.textContent = citeLabel(i + 1);
      a.title = '查看原文片段 ' + c.docId + '#' + c.seq;
      a.setAttribute('aria-label', '引用 ' + (i + 1) + '：查看原文片段');
      container.appendChild(a);
      container.appendChild(document.createTextNode(' '));
    });
  }

  /** 读取当前登录用户名，用于生成用户头像首字母（模板通过 .who[data-username] 暴露）。 */
  function currentUsername() {
    const who = document.querySelector('.who');
    return (who && who.dataset.username) || '';
  }

  /**
   * 创建一枚圆形对话头像。
   *
   * 助手固定用品牌色「R」，用户取用户名首字母（中文取首字，英文转大写，兜底「我」）。
   * 纯装饰元素，对读屏隐藏，避免干扰消息正文朗读。
   *
   * @param {'assistant'|'user'} role 对话方标识，决定配色与文案
   * @returns {Element} 可直接插入消息行的头像节点
   */
  function createAvatar(role) {
    const el = document.createElement('span');
    el.className = 'msg-avatar ' + role;
    el.setAttribute('aria-hidden', 'true');
    el.textContent = role === 'assistant'
      ? 'R'
      : (currentUsername().trim().charAt(0).toUpperCase() || '我');
    return el;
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

    // 来源列表默认折叠：只露一个"来源 N"小开关，点开才展示逐条角标，减少干扰
    const cites = document.createElement('details');
    cites.className = 'msg-cites citations';
    cites.hidden = true;
    const citesSummary = document.createElement('summary');
    citesSummary.textContent = '来源';
    const citesBody = document.createElement('div');
    citesBody.className = 'msg-cites-body';
    cites.appendChild(citesSummary);
    cites.appendChild(citesBody);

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
    wrap.appendChild(createAvatar('assistant'));
    wrap.appendChild(bubble);
    log.appendChild(wrap);
    wrap.dataset.question = question;

    const user = document.createElement('div');
    user.className = 'msg user';
    const ub = document.createElement('div');
    ub.className = 'bubble';
    ub.textContent = question;
    user.appendChild(ub);
    user.appendChild(createAvatar('user'));
    log.insertBefore(user, wrap);
    scrollChat();

    return { wrap, thinking, pre, text, cites, citesSummary, citesBody, state, feedback, fbMsg };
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
            // 拒答不等于"资料没用"：给出可操作建议，避免生硬的终止式表述
            answer = '现有资料里找不到能可靠回答这个问题的内容，所以我没有直接作答，以免给你不准确的信息。'
              + '可以尝试换个更具体的问法，或联系管理员补充对应制度后再问。';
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
            const items = data.items || [];
            renderCitations(msg.citesBody, items);
            msg.citesSummary.textContent = '来源 · ' + items.length;
            msg.cites.hidden = items.length === 0;
            scrollChat();
          } else if (name === 'done') {
            // 回答结束后统一把正文里的 [docId#seq] 换成短角标；流式阶段保留纯文本避免标记被切碎
            renderAnswerText(msg.text, answer);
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

  /** 下拉候选最多展示条数：资料有 400+ 篇，全量渲染会拖慢输入响应，超出部分提示继续输入。 */
  const PICKER_MAX_OPTIONS = 30;

  /** 当前选中的资料对象（含 visibility）；由资料选择器回调维护，仅供发布/授权页使用。 */
  let selectedDoc = null;

  /**
   * 创建支持模糊搜索的选择器（单选或多选）。
   *
   * 职责：加载候选项、按输入关键字过滤并渲染下拉、维护选中项并以 chip 展示，
   * 同时把选中值同步到隐藏 input，使原有表单提交与接口逻辑无需改动。
   * 副作用：绑定 input/focus/keydown/document.pointerdown 事件；数据由 cfg.load 异步获取。
   * 无服务端写操作；加载失败仅在菜单显示错误态，不抛异常。
   *
   * @param {Object}   cfg              选择器配置
   * @param {Element}  cfg.root         选择器根元素，用于判断点击是否落在组件外
   * @param {Element}  cfg.input        搜索输入框，可输入关键字、方向键选择、回车确认
   * @param {Element}  cfg.chips        已选 chip 的容器
   * @param {Element}  cfg.menu         下拉菜单（ul），通过 hidden 属性控制显隐
   * @param {Element}  cfg.hidden       隐藏 input，同步选中值（单选一个值，多选逗号分隔）
   * @param {boolean}  cfg.multiple     true 多选，false 单选
   * @param {Function} cfg.load         异步加载候选项，返回数组；失败由本函数捕获
   * @param {Function} cfg.valueOf      候选项 -> 唯一值（docId / username）
   * @param {Function} cfg.labelOf      候选项 -> 显示文本（标题 / 用户名）
   * @param {Function} cfg.detailOf     候选项 -> 辅助说明（docId+状态 / 角色）
   * @param {Function} cfg.match        候选项与小写关键字的匹配判断
   * @param {Function} [cfg.onChange]   选中项变化时的回调，入参为当前选中项数组；用于联动其他控件
   * @returns {{reload: Function}} 选择器句柄，reload 用于重新拉取候选项
   */
  function createPicker(cfg) {
    /** 候选全集；加载后不再按输入重复请求，过滤只在前端内存进行。 */
    let items = [];
    /** 当前选中项列表；单选最多 1 项，多选可多项。 */
    let selected = [];
    /** 键盘高亮的候选项下标，-1 表示未高亮。 */
    let activeIndex = -1;

    /** 把选中项写回隐藏 input：单选写唯一值，多选写逗号分隔值（与 splitUsers 兼容）。 */
    function syncHidden() {
      cfg.hidden.value = selected.map(cfg.valueOf).join(',');
    }

    /** 渲染已选 chip；每个 chip 带移除按钮，点击后取消该项选中。 */
    function renderChips() {
      cfg.chips.textContent = '';
      selected.forEach((item, idx) => {
        const chip = document.createElement('span');
        chip.className = 'chip';
        const text = document.createElement('span');
        text.textContent = cfg.labelOf(item);
        chip.appendChild(text);
        const remove = document.createElement('button');
        remove.type = 'button';
        remove.className = 'chip-remove';
        remove.textContent = '×';
        remove.setAttribute('aria-label', '移除 ' + cfg.labelOf(item));
        remove.addEventListener('click', (e) => {
          e.stopPropagation();                 // 避免触发组件外的关闭逻辑
          selected.splice(idx, 1);
          renderChips();
          syncHidden();
          if (cfg.onChange) cfg.onChange(selected);
          cfg.input.focus();
        });
        chip.appendChild(remove);
        cfg.chips.appendChild(chip);
      });
    }

    /** 按当前输入关键字渲染候选菜单；已选项标记高亮，超出上限时提示继续输入。 */
    function renderMenu() {
      const q = cfg.input.value.trim().toLowerCase();
      const matched = items.filter((item) => !q || cfg.match(item, q));
      cfg.menu.textContent = '';
      activeIndex = -1;
      if (!matched.length) {
        const li = document.createElement('li');
        li.className = 'picker-empty';
        li.textContent = items.length ? '没有匹配的选项' : '暂无可选项';
        cfg.menu.appendChild(li);
        return;
      }
      matched.slice(0, PICKER_MAX_OPTIONS).forEach((item) => {
        const li = document.createElement('li');
        const btn = document.createElement('button');
        btn.type = 'button';
        const already = selected.some((s) => cfg.valueOf(s) === cfg.valueOf(item));
        if (already) btn.className = 'selected';
        const label = document.createElement('span');
        label.textContent = cfg.labelOf(item);
        const detail = document.createElement('span');
        detail.className = 'picker-detail';
        detail.textContent = cfg.detailOf(item);
        btn.appendChild(label);
        btn.appendChild(detail);
        btn.addEventListener('click', (e) => {
          e.preventDefault();                  // 防止点击候选项提交外层表单
          toggle(item);
        });
        li.appendChild(btn);
        cfg.menu.appendChild(li);
      });
      if (matched.length > PICKER_MAX_OPTIONS) {
        const li = document.createElement('li');
        li.className = 'picker-empty';
        li.textContent = '还有 ' + (matched.length - PICKER_MAX_OPTIONS) + ' 项，继续输入可缩小范围';
        cfg.menu.appendChild(li);
      }
    }

    /** 打开下拉并渲染候选。 */
    function open() {
      cfg.menu.hidden = false;
      renderMenu();
    }

    /** 关闭下拉。 */
    function close() {
      cfg.menu.hidden = true;
    }

    /** 选中或取消候选项；单选直接替换，多选按值切换；完成后清空输入并关闭菜单。 */
    function toggle(item) {
      const idx = selected.findIndex((s) => cfg.valueOf(s) === cfg.valueOf(item));
      if (cfg.multiple) {
        if (idx >= 0) selected.splice(idx, 1);
        else selected.push(item);
      } else {
        selected = idx >= 0 ? [] : [item];
      }
      cfg.input.value = '';
      renderChips();
      renderMenu();
      syncHidden();
      if (cfg.onChange) cfg.onChange(selected);
      close();
      cfg.input.focus();
    }

    cfg.input.addEventListener('input', open);
    cfg.input.addEventListener('focus', open);
    cfg.input.addEventListener('keydown', (e) => {
      if (e.key === 'Escape') {
        close();
        return;
      }
      const buttons = Array.from(cfg.menu.querySelectorAll('li button'));
      if (!buttons.length) return;
      if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
        e.preventDefault();
        activeIndex = e.key === 'ArrowDown'
          ? (activeIndex + 1) % buttons.length
          : (activeIndex - 1 + buttons.length) % buttons.length;
        buttons.forEach((b, i) => b.classList.toggle('active', i === activeIndex));
        buttons[activeIndex].scrollIntoView({ block: 'nearest' });
      } else if (e.key === 'Enter') {
        e.preventDefault();
        // 未用方向键时默认选第一项，输入关键字后回车即可确认
        buttons[activeIndex >= 0 ? activeIndex : 0].click();
      }
    });
    // 点击组件外部关闭下拉；用 pointerdown 保证在候选项 click 之前不提前关闭
    document.addEventListener('pointerdown', (e) => {
      if (!cfg.root.contains(e.target)) close();
    });

    return {
      /** 重新拉取候选项；失败时菜单显示错误态，允许后续重试。 */
      async reload() {
        try {
          items = await cfg.load();
        } catch (_) {
          items = [];
          cfg.menu.textContent = '';
          const li = document.createElement('li');
          li.className = 'picker-empty';
          li.textContent = '选项加载失败，请刷新页面重试';
          cfg.menu.appendChild(li);
          cfg.menu.hidden = false;
          return;
        }
        renderMenu();
      }
    };
  }

  /**
   * 初始化发布/授权页的两个选择器：资料单选、账号多选。
   * 仅管理员页面存在这些元素；账号列表过滤掉已停用账号，避免授权给无法登录的用户。
   * 两个接口均只读，加载失败时由 createPicker 显示错误态，不影响页面其他操作。
   */
  function initPickers() {
    createPicker({
      root: document.getElementById('doc-picker'),
      input: document.getElementById('doc-search'),
      chips: document.getElementById('doc-selected'),
      menu: document.getElementById('doc-menu'),
      hidden: document.getElementById('publish-doc'),
      multiple: false,
      // 选中/移除资料时同步当前资料对象并刷新可见性展示
      onChange: (selected) => {
        selectedDoc = selected[0] || null;
        refreshVisibilityDisplay();
      },
      load: async () => (await api('/api/v1/documents')).items || [],
      valueOf: (d) => d.doc_id,
      labelOf: (d) => d.title || d.doc_id,
      detailOf: (d) => d.doc_id + ' · ' + (d.published ? '已发布' : '未发布') + ' · ' + d.status,
      match: (d, q) => (d.title || '').toLowerCase().includes(q)
        || (d.doc_id || '').toLowerCase().includes(q)
    }).reload();
    createPicker({
      root: document.getElementById('user-picker'),
      input: document.getElementById('user-search'),
      chips: document.getElementById('user-selected'),
      menu: document.getElementById('user-menu'),
      hidden: document.getElementById('acl-users'),
      multiple: true,
      // 停用账号无法登录，授权给它们没有意义，故只保留 disabled_at 为空的账号
      load: async () => ((await api('/api/v1/admin/users')).items || []).filter((u) => !u.disabled_at),
      valueOf: (u) => u.username,
      labelOf: (u) => u.username,
      detailOf: (u) => u.role,
      match: (u, q) => (u.username || '').toLowerCase().includes(q)
        || (u.role || '').toLowerCase().includes(q)
    }).reload();
  }

  /**
   * 根据当前选中资料刷新可见范围展示与切换按钮。
   * 无选中资料时按钮禁用；external 显示"设为内部"，internal 显示"设为外发"。
   * 只读当前选择器状态，不发请求、不修改响应式数据。
   */
  function refreshVisibilityDisplay() {
    const docInput = document.getElementById('publish-doc');
    const badge = document.getElementById('visibility-current');
    const btn = document.getElementById('visibility-btn');
    if (!docInput || !badge || !btn) return;
    const docId = docInput.value.trim();
    if (!docId) {
      badge.textContent = '未选择资料';
      badge.className = 'vis-badge';
      btn.textContent = '设为外发';
      btn.disabled = true;
      return;
    }
    // 从模块变量读取当前选中资料的 visibility，避免为显示状态额外请求接口
    const vis = selectedDoc ? selectedDoc.visibility : null;
    badge.textContent = vis === 'external' ? '外发（internal + customer 可见）'
      : vis === 'internal' ? '内部（仅 internal + admin 可见）' : '未知';
    badge.className = 'vis-badge' + (vis === 'external' ? ' is-external' : '');
    btn.textContent = vis === 'external' ? '设为内部' : '设为外发';
    btn.disabled = !vis;
  }

  /**
   * 更新当前选中资料的可见范围（用于选择切换与授权自动外发后的本地状态同步）。
   *
   * @param {string} docId 资料 id，必须与当前选中项一致才更新
   * @param {string} vis   新的可见范围 internal/external
   */
  function updateLocalVisibility(docId, vis) {
    if (document.getElementById('publish-doc').value.trim() !== docId) return;
    if (selectedDoc) selectedDoc.visibility = vis;
    refreshVisibilityDisplay();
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
        msg.textContent = '请先选择资料';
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
        if (action === 'visibility') {
          const target = selectedDoc && selectedDoc.visibility === 'external' ? 'internal' : 'external';
          const r = await api('/api/v1/documents/' + encodeURIComponent(docId) + '/visibility', {
            method: 'POST',
            body: JSON.stringify({ visibility: target })
          });
          updateLocalVisibility(docId, r.visibility);
          msg.textContent = target === 'external' ? '已设为外发：内部人员照常可见，客户需已发布+已授权'
            : '已设为内部：客户不可见（即使有授权）';
          return;
        }
        if (action === 'acl') {
          const count = await refreshAcl(docId);
          msg.textContent = '当前授权 ' + count + ' 人';
          return;
        }
        const users = splitUsers(document.getElementById('acl-users').value);
        if (!users.length) {
          msg.textContent = '请先选择授权用户名';
          return;
        }
        const r = await api('/api/v1/documents/' + encodeURIComponent(docId)
          + '/acl/' + (action === 'grant' ? 'grant' : 'revoke'), {
          method: 'POST',
          body: JSON.stringify({ usernames: users })
        });
        const count = await refreshAcl(docId);
        // 先记下授权前可见范围，用于识别"给客户授权触发的自动外发"
        const before = selectedDoc ? selectedDoc.visibility : null;
        if (r.visibility) updateLocalVisibility(docId, r.visibility);
        let text = aclMessage(action === 'grant' ? '授权' : '取消授权', r) + '；当前 ' + count + ' 人';
        if (action === 'grant' && before === 'internal' && r.visibility === 'external') {
          text += '；已自动设为外发（客户仍需该资料已发布才可见）';
        }
        msg.textContent = text;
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
    initPickers();
    initPublish();
  }
})();
