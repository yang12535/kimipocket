/* 口袋Kimi 官网：少量原生 JS。
 * 唯一用途是把截图与流程图链接增强为原生 <dialog> 大图预览（带 Esc 关闭、焦点管理与宽图横滑放大）。
 * 未启用 JS 时，所有图片照常显示，点击链接在新标签打开本地高清原图。
 */
(function () {
  'use strict';

  var dialog = document.getElementById('lightbox');
  if (!dialog || typeof dialog.showModal !== 'function') return;

  var captionEl = dialog.querySelector('#lightbox-caption');
  var bodyEl = dialog.querySelector('[data-lightbox-body]');
  var externalEl = dialog.querySelector('[data-lightbox-external]');
  var closeBtn = dialog.querySelector('[data-lightbox-close]');
  var barEl = dialog.querySelector('.lightbox-bar');
  var controlsEl = dialog.querySelector('.lightbox-controls');
  if (!captionEl || !bodyEl || !externalEl || !closeBtn || !barEl || !controlsEl) return;

  var imgEl = document.createElement('img');
  imgEl.className = 'lightbox-img';
  imgEl.decoding = 'async';
  imgEl.alt = '';
  bodyEl.appendChild(imgEl);

  var zoomBtn = document.createElement('button');
  zoomBtn.type = 'button';
  zoomBtn.className = 'btn btn-zoom';
  zoomBtn.textContent = '放大查看';
  zoomBtn.hidden = true;
  controlsEl.insertBefore(zoomBtn, externalEl);

  var tipEl = document.createElement('p');
  tipEl.className = 'lightbox-tip';
  tipEl.textContent = '图片较宽：点「放大查看」后可左右滑动阅读图内文字，也可以「新标签打开」双指缩放。';
  tipEl.hidden = true;
  barEl.insertAdjacentElement('afterend', tipEl);

  zoomBtn.addEventListener('click', function () {
    var zoomed = bodyEl.classList.toggle('is-zoomed');
    zoomBtn.textContent = zoomed ? '适宽显示' : '放大查看';
  });

  Array.prototype.forEach.call(document.querySelectorAll('a[data-lightbox]'), function (trigger) {
    trigger.addEventListener('click', function (e) {
      e.preventDefault();
      var href = trigger.getAttribute('href');
      if (!href) return;

      var thumb = trigger.querySelector('img');
      var alt = thumb ? (thumb.getAttribute('alt') || '') : '';
      var isWide = trigger.getAttribute('data-wide') === 'true';

      captionEl.textContent = trigger.getAttribute('data-caption') || alt || '截图预览';
      externalEl.href = href;

      bodyEl.classList.toggle('lightbox-body--wide', isWide);
      bodyEl.classList.remove('is-zoomed');
      zoomBtn.hidden = !isWide;
      zoomBtn.textContent = '放大查看';
      tipEl.hidden = !isWide;

      imgEl.width = isWide ? 3727 : 1080;
      imgEl.height = isWide ? 1852 : 2400;
      imgEl.alt = alt;
      imgEl.src = href;

      bodyEl.scrollTop = 0;
      bodyEl.scrollLeft = 0;
      if (!dialog.open) dialog.showModal();
    });
  });

  closeBtn.addEventListener('click', function () {
    dialog.close();
  });

  dialog.addEventListener('click', function (e) {
    if (e.target !== dialog) return;
    var r = dialog.getBoundingClientRect();
    var inside = e.clientX >= r.left && e.clientX <= r.right && e.clientY >= r.top && e.clientY <= r.bottom;
    if (!inside) dialog.close();
  });
})();
