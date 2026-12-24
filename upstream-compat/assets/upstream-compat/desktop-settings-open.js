/*
 * KimiPocket upstream-compat: open KCC's full SettingsDialog on mobile UI.
 * Issue #36.3. Remove together with upstream-compat once KCC exposes full
 * settings in its mobile UI (see DESKTOP-SETTINGS.md for removal criteria).
 *
 * KCC 2.11.0 has no /settings route: SettingsDialog is a local state in App.vue
 * (`v-if="showSettings"`, not gated by `isMobile`). App.vue provides an
 * internal-page navigator under `Symbol('internal-page')` whose
 * `open('settings/general')` calls `openSettingsAt` and sets `showSettings=true`
 * without touching `isMobile` (so the native mobile shell stays underneath).
 *
 * Return values (plain short strings, JSON-encoded by evaluateJavascript):
 *   'opened'       - open command accepted
 *   'already-open' - full settings dialog already visible
 *   'not-ready'    - Vue root / container not mounted yet (caller may retry)
 *   'unsupported'  - internal-page navigator missing or cannot open settings
 *   'error'        - unexpected exception
 */
(function () {
  'use strict';

  function isVisible(el) {
    if (!el || el.nodeType !== 1) return false;
    var style = window.getComputedStyle(el);
    if (style.display === 'none' || style.visibility === 'hidden') return false;
    var rect = el.getBoundingClientRect();
    return rect.width > 0 && rect.height > 0;
  }

  function findVisibleSettingsDialog() {
    var list = document.querySelectorAll('.ui-dialog.settings-dialog');
    for (var i = list.length - 1; i >= 0; i--) {
      if (isVisible(list[i])) return list[i];
    }
    return null;
  }

  function closeMobileSettingsSheetIfOpen() {
    // Native Android Ui.Sheet is invisible to JS (dismissed by MainActivity).
    // Only close KCC's own MobileSettingsSheet (BottomSheet class="m-pref-sheet").
    // Never touch other BottomSheets such as project rename (.ms-ws-sheet) that
    // may hold unsaved drafts. Clicking its own `.sheet-scrim` calls close() emit
    // directly without dispatching Escape.
    var roots = document.querySelectorAll('.m-pref-sheet');
    for (var i = 0; i < roots.length; i++) {
      var root = roots[i];
      if (root.closest('.settings-dialog')) continue;
      var panel = root.classList.contains('sheet-panel') ? root : root.querySelector('.sheet-panel');
      if (!isVisible(panel)) continue;
      var container = root.classList.contains('sheet-root') ? root : (root.closest('.sheet-root') || root.parentElement);
      var scrim = container ? container.querySelector('.sheet-scrim') : null;
      if (scrim) {
        scrim.click();
      } else {
        var closeBtn = panel.querySelector('.pref-close') || panel.querySelector('.sheet-grab');
        if (closeBtn) closeBtn.click();
      }
    }
  }

  function findInternalPageNavigator() {
    var appEl = document.querySelector('#app');
    if (!appEl) return { status: 'not-ready' };
    var app = appEl.__vue_app__;
    if (!app) return { status: 'not-ready' };
    var containerVnode = app._container && app._container._vnode;
    var root = containerVnode && containerVnode.component;
    if (!root) return { status: 'not-ready' };

    var stores = [root.provides, root.appContext && root.appContext.provides];
    for (var s = 0; s < stores.length; s++) {
      var store = stores[s];
      if (!store) continue;
      var symbols = Object.getOwnPropertySymbols(store);
      for (var i = 0; i < symbols.length; i++) {
        var value = store[symbols[i]];
        if (!value || typeof value.open !== 'function' || typeof value.canOpen !== 'function') continue;
        if (symbols[i].toString() === 'Symbol(internal-page)' || value.canOpen('settings/general')) {
          return { status: 'ok', navigator: value };
        }
      }
    }
    return { status: 'unsupported' };
  }

  try {
    if (findVisibleSettingsDialog()) return 'already-open';

    var found = findInternalPageNavigator();
    if (found.status === 'not-ready') return 'not-ready';
    if (found.status !== 'ok' || !found.navigator) return 'unsupported';

    var nav = found.navigator;
    if (!nav.canOpen('settings/general')) return 'unsupported';

    closeMobileSettingsSheetIfOpen();
    nav.open('settings/general');
    return 'opened';
  } catch (err) {
    return 'error';
  }
})()
