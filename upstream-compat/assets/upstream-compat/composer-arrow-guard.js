/*
 * KimiPocket upstream-compat: IME horizontal-arrow cursor guard (Issue #36.1).
 * Remove this file together with the upstream-compat directory once upstream
 * KCC / Chromium WebView stops spatial navigation from stealing composer focus.
 *
 * Why window bubble phase (capture = false) and no composition pass-through:
 * - ProseMirror's handleKeyDown runs on the editor first. If KCC consumes the
 *   key (e.g. accepting prompt prediction on empty ArrowRight), defaultPrevented
 *   is true and we leave it alone.
 * - Keys IME wants for candidate navigation (arrows while a candidate window is
 *   open, letters, Space, digit pick keys) are consumed inside the IME's own
 *   onKeyDown before WebView sees them (verified on RMX3700 WeChat IME simulated
 *   keyboard candidate mode: 10x ArrowRight + 3x ArrowLeft while candidates were
 *   open produced 0 DOM keydown events). Anything that still reaches window
 *   bubble on .ProseMirror with !defaultPrevented is left for editor cursor
 *   movement (including InputConnection.sendKeyEvent(DPAD_*) from keyboard
 *   left/right swipe, which bypasses IME onKeyDown entirely).
 * - Blink spatial navigation can fire even when keydown.isComposing is true
 *   (at composition boundaries), and the first unhandled arrow often ends
 *   composition (compositionend). Backlogged sendKeyEvent arrows then arrive
 *   1-3ms apart with isComposing=false: any post-compositionend grace window
 *   lets that burst escape to .send / .ctx-group / composer-attach and closes
 *   the keyboard. So every unconsumed horizontal arrow in the composer is
 *   preventDefault()-ed and moved via Selection.modify, without a composing
 *   mute flag or grace timer that could get stuck or leak queued keys.
 */
(function () {
  'use strict';

  var FLAG = '__kimboxImeArrowGuardV1';
  if (window[FLAG]) return;

  var state = {
    intercepted: 0
  };

  // Returns -1 (left), +1 (right), 0 (other). Supports IME events that report
  // key='Unidentified' but still carry legacy keyCode 37/39. keyCode 229 with
  // key='Unidentified' is an IME process-key marker, not an arrow, so it is 0.
  function arrowDirection(e) {
    if (e.key === 'ArrowLeft' || (e.key === 'Unidentified' && (e.keyCode === 37 || e.which === 37))) return -1;
    if (e.key === 'ArrowRight' || (e.key === 'Unidentified' && (e.keyCode === 39 || e.which === 39))) return 1;
    return 0;
  }

  function composerFrom(node) {
    if (!node || node.nodeType !== 1 || !node.closest) return null;
    return node.closest('.ProseMirror[contenteditable="true"]');
  }

  function moveInComposer(ed, dir, extend, steps) {
    var sel = window.getSelection();
    if (!sel || !sel.rangeCount || !ed) return false;

    var anchorEl = sel.anchorNode && (sel.anchorNode.nodeType === 1 ? sel.anchorNode : sel.anchorNode.parentElement);
    var focusEl = sel.focusNode && (sel.focusNode.nodeType === 1 ? sel.focusNode : sel.focusNode.parentElement);
    if (!anchorEl || !focusEl || !ed.contains(anchorEl) || !ed.contains(focusEl)) return false;

    var n = Math.max(1, Math.min(Math.abs(steps || 1), 256));
    var alter = extend ? 'extend' : 'move';
    var gran = dir < 0 ? 'backward' : 'forward';
    for (var i = 0; i < n; i++) sel.modify(alter, gran, 'character');
    return true;
  }

  function onKeydown(e) {
    if (e.defaultPrevented || e.altKey || e.ctrlKey || e.metaKey) return;
    var dir = arrowDirection(e);
    if (!dir) return;
    var ed = composerFrom(e.target);
    if (!ed) return;

    e.preventDefault();
    moveInComposer(ed, dir, !!e.shiftKey, 1);
    state.intercepted++;
  }

  window.addEventListener('keydown', onKeydown, false);

  // Optional hook for a native InputConnection batch bridge (not required by
  // the default fix). Refuses to steal focus from menus/dialogs.
  window.__kimboxImeMove = function (dx, extend) {
    if (typeof dx !== 'number' || !isFinite(dx) || dx === 0) return false;
    var ed = composerFrom(document.activeElement);
    if (!ed) return false;
    var delta = Math.max(-256, Math.min(256, Math.trunc(dx)));
    return moveInComposer(ed, delta < 0 ? -1 : 1, !!extend, Math.abs(delta));
  };

  window[FLAG] = state;
})();
