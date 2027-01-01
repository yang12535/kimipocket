/* CI 开发版页渐进增强：复制校验值/命令、批量展开/收起版本。
 * 未启用 JS 时，所有版本与原文仍可正常用原生 <details> 展开，下载与跳转照常可用。
 */
(function () {
  'use strict';

  function fallbackCopy(text) {
    var area = document.createElement('textarea');
    area.value = text;
    area.setAttribute('readonly', '');
    area.style.position = 'fixed';
    area.style.top = '-1000px';
    document.body.appendChild(area);
    area.select();
    var ok = false;
    try {
      ok = document.execCommand('copy');
    } catch (e) {
      ok = false;
    }
    document.body.removeChild(area);
    return ok;
  }

  function copyText(text) {
    if (navigator.clipboard && window.isSecureContext) {
      return navigator.clipboard.writeText(text).then(function () { return true; }, function () {
        return fallbackCopy(text);
      });
    }
    return Promise.resolve(fallbackCopy(text));
  }

  Array.prototype.forEach.call(document.querySelectorAll('[data-copy]'), function (btn) {
    btn.hidden = false;
    btn.addEventListener('click', function () {
      var text = btn.getAttribute('data-copy') || '';
      if (!text) return;
      copyText(text).then(function (ok) {
        var old = btn.textContent;
        btn.textContent = ok ? '已复制' : '请手动复制';
        btn.disabled = true;
        setTimeout(function () {
          btn.textContent = old;
          btn.disabled = false;
        }, 1800);
      });
    });
  });

  var list = document.getElementById('ci-history-list');
  if (!list) return;
  var expandBtn = document.querySelector('[data-expand-all]');
  var collapseBtn = document.querySelector('[data-collapse-all]');
  var items = Array.prototype.slice.call(list.querySelectorAll('details.ci-item'));

  if (expandBtn) {
    expandBtn.hidden = false;
    expandBtn.addEventListener('click', function () {
      items.forEach(function (d) { d.open = true; });
    });
  }
  if (collapseBtn) {
    collapseBtn.hidden = false;
    collapseBtn.addEventListener('click', function () {
      items.forEach(function (d) { d.open = false; });
    });
  }
})();
