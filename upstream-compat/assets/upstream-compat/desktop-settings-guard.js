/*
 * KimiPocket upstream-compat: guard Ctrl/Cmd+, while full SettingsDialog is open.
 * Issue #36.3.
 *
 * On mobile UA, App.vue's `runShortcutAction('openSettings')` toggles
 * MobileSettingsSheet instead of SettingsDialog. Without this capture-phase
 * window listener, pressing Ctrl+, while the full SettingsDialog is open would
 * stack MobileSettingsSheet underneath/on top of it. Listener is idempotent.
 */
(function () {
  'use strict';

  var FLAG = '__kimboxDesktopSettingsGuard';
  if (window[FLAG]) return 'already-installed';

  function isSettingsDialogVisible() {
    var list = document.querySelectorAll('.ui-dialog.settings-dialog');
    for (var i = 0; i < list.length; i++) {
      var el = list[i];
      var style = window.getComputedStyle(el);
      if (style.display === 'none' || style.visibility === 'hidden') continue;
      var rect = el.getBoundingClientRect();
      if (rect.width > 0 && rect.height > 0) return true;
    }
    return false;
  }

  var state = { intercepted: 0 };

  window.addEventListener('keydown', function (e) {
    if (!(e.ctrlKey || e.metaKey) || e.altKey) return;
    var isComma = e.key === ',' || e.code === 'Comma' || e.keyCode === 188 || e.which === 188;
    if (!isComma) return;
    if (!isSettingsDialogVisible()) return;

    e.preventDefault();
    e.stopImmediatePropagation();
    state.intercepted += 1;
  }, true);

  // 2.12 moved plugins out of the dialog. MobileAppShell (z-index 10)
  // otherwise intercepts taps on the standalone extensions view.
  var style = document.createElement('style');
  style.textContent =
    '.app.mobile > .ext-page { position:absolute; inset:0; z-index:11; }' +
    '.app.mobile > .ext-page .ext-topbar { height:0; }';
  document.head.appendChild(style);

  window[FLAG] = state;
  return 'installed';
})()
