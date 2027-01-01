/*
 * KimiPocket upstream-compat: consume Android back key for full SettingsDialog.
 * Issue #36.3.
 *
 * Returns a short non-empty token when the back press was consumed, or '' when
 * full settings is not open (caller should run its normal back handling):
 *   'subdialog'      - a later dialog (e.g. discard-changes confirm) is on top;
 *                      dispatch one Escape to close only that top dialog.
 *   'close-settings' - no child dialog on top; click SettingsDialog's own close
 *                      button so official requestClose()/confirmDiscard() runs
 *                      (preserves the AGENTS.md unsaved-changes confirmation).
 *
 * Note: intentionally no synthetic overlay click and no Escape when a subdialog
 * is absent, avoiding CloseOnOverlay side effects or closing background UI.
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

  function dispatchEscape(target) {
    if (!target || typeof target.dispatchEvent !== 'function') return;
    target.dispatchEvent(new KeyboardEvent('keydown', {
      key: 'Escape',
      code: 'Escape',
      keyCode: 27,
      which: 27,
      bubbles: true,
      cancelable: true
    }));
  }

  try {
    var deadline = (typeof window.__kpBackDeadlineMs === 'number') ? window.__kpBackDeadlineMs : 0;
    window.__kpBackDeadlineMs = 0;
    if (deadline > 0 && Date.now() > deadline) return '';

    var settings = findVisibleSettingsDialog();
    if (!settings) return '';

    var followingFlag = (typeof Node !== 'undefined' && Node.DOCUMENT_POSITION_FOLLOWING) || 4;
    var allDialogs = document.querySelectorAll('[role="dialog"]');
    var topOther = null;
    for (var i = 0; i < allDialogs.length; i++) {
      var d = allDialogs[i];
      if (d === settings || settings.contains(d)) continue;
      if (!(settings.compareDocumentPosition(d) & followingFlag)) continue;
      if (!isVisible(d)) continue;
      topOther = d;
    }

    if (topOther) {
      if (deadline > 0 && Date.now() > deadline) return '';
      var active = document.activeElement;
      var target = (active && active !== document.body && (topOther === active || topOther.contains(active)))
        ? active
        : topOther;
      dispatchEscape(target);
      return 'subdialog';
    }

    var closeBtn = settings.querySelector('.settings-topbar button') ||
      settings.querySelector('.settings-region-header button') ||
      settings.querySelector('.ui-dialog__close');
    if (deadline > 0 && Date.now() > deadline) return '';
    if (closeBtn) {
      closeBtn.click();
    } else {
      dispatchEscape(settings);
    }
    return 'close-settings';
  } catch (err) {
    return '';
  }
})()
