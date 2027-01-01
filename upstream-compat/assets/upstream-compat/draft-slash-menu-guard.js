// KCC 2.11.0 会在技能列表刷新后为恢复的 / 草稿重新打开命令面板，
// 包括列表里找不到的新建会话 __new__。只在面板刚打开时复用编辑器的 Esc，
// 保留草稿、附件、光标和队列，不读写存储，也不影响已打开的菜单。
(function () {
  'use strict';
  if (window.__kimboxDraftSlashGuardV1) return 'already-installed';

  const editor = '.ProseMirror[contenteditable="true"]';
  const open = editor + '[aria-controls="composer-slash-menu"][aria-expanded="true"]';
  const search = 'input[aria-controls="composer-slash-menu"]';
  const lastEdit = new WeakMap();
  const active = new WeakSet();
  const stats = { autoClosed: 0, allowedManual: 0 };
  let buttonTime = -Infinity;

  function editing(event) {
    const el = event.target.closest?.(editor);
    if (el) lastEdit.set(el, performance.now());
  }
  for (const type of ['beforeinput', 'input', 'paste', 'compositionstart', 'compositionend']) {
    document.addEventListener(type, editing, true);
  }
  document.addEventListener('keydown', event => {
    if (event.key?.length === 1 || event.key === 'Backspace' || event.key === 'Delete') editing(event);
  }, true);
  document.addEventListener('click', event => {
    // 移动端「+ → 命令」会直接插入 /，并不派发文本输入事件。
    if (event.target.closest?.('.am-row, .composer button')) buttonTime = performance.now();
  }, true);

  function check(el) {
    if (!el.matches(open)) {
      active.delete(el);
      return;
    }
    if (active.has(el) || !el.isConnected) return;
    active.add(el);
    const now = performance.now();
    if (now - lastEdit.get(el) <= 700 || now - buttonTime <= 500) {
      stats.allowedManual++;
      return;
    }
    // KCC 的原生 Esc 会记住本次关闭的 token。避免冒泡到页面级停止任务快捷键。
    const target = document.activeElement?.matches(search) ? document.activeElement : el;
    const escape = new KeyboardEvent('keydown', {
      key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true, cancelable: true
    });
    const stop = event => { if (event === escape) event.stopPropagation(); };
    target.addEventListener('keydown', stop);
    try {
      target.dispatchEvent(escape);
      stats.autoClosed++;
    } finally {
      target.removeEventListener('keydown', stop);
    }
  }

  // 仅检查变化的编辑器和新插入的节点。SPA 切换后仍生效，空闲时无需定时轮询。
  const observer = new MutationObserver(records => {
    for (const record of records) {
      if (record.type === 'attributes') {
        if (record.target.matches(editor)) check(record.target);
        continue;
      }
      for (const node of record.addedNodes) {
        if (node.nodeType !== 1) continue;
        if (node.matches(open)) check(node);
        else if (node.childElementCount) node.querySelectorAll(open).forEach(check);
      }
    }
  });
  observer.observe(document, {
    subtree: true, childList: true, attributes: true, attributeFilter: ['aria-controls', 'aria-expanded']
  });
  window.__kimboxDraftSlashGuardV1 = stats;
  document.querySelectorAll(open).forEach(check);
  return 'installed';
})();
