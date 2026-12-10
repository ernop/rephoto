/* Resizable splits. A container with data-split="<page key>" holds two panes and a
   .split-handle between them; dragging the handle, or focusing it and pressing the arrow
   keys, moves the divider. The first pane's share of the width goes into --split-share,
   and each page remembers its own share. Double-click resets it.
   Optional: data-split-initial, data-split-min, data-split-max (percent of the width).
   */
(function () {
    'use strict';
    const KEY_STEP = 2;

    function initSplit(container) {
        const handle = container.querySelector(':scope > .split-handle');
        if (!handle) {
            return;
        }
        const storageKey = `split.${container.dataset.split}`;
        const initial = Number(container.dataset.splitInitial) || 50;
        const min = Number(container.dataset.splitMin) || 20;
        const max = Number(container.dataset.splitMax) || 80;
        let share = initial;
        let resizeFrame = 0;

        handle.setAttribute('role', 'separator');
        handle.setAttribute('aria-orientation', 'vertical');
        handle.setAttribute('aria-valuemin', String(min));
        handle.setAttribute('aria-valuemax', String(max));
        handle.tabIndex = 0;
        if (!handle.title) {
            handle.title = 'Drag to resize; double-click to reset';
        }

        function setShare(percent, announce) {
            share = Math.min(max, Math.max(min, Math.round(percent * 10) / 10));
            container.style.setProperty('--split-share', `${share}%`);
            handle.setAttribute('aria-valuenow', String(Math.round(share)));
            // Leaflet maps and Plotly charts re-measure on window resize.
            if (announce && !resizeFrame) {
                resizeFrame = requestAnimationFrame(function () {
                    resizeFrame = 0;
                    window.dispatchEvent(new Event('resize'));
                });
            }
        }

        function storeShare() {
            try {
                window.localStorage.setItem(storageKey, String(share));
            } catch (error) {
                // Storage blocked or full: the share still applies until the page reloads.
            }
        }

        let stored = 0;
        try {
            stored = Number(window.localStorage.getItem(storageKey));
        } catch (error) {
            stored = 0;
        }
        setShare(stored > 0 ? stored : initial, false);

        handle.addEventListener('pointerdown', function (event) {
            if (event.button !== 0) {
                return;
            }
            event.preventDefault();
            handle.setPointerCapture(event.pointerId);
            handle.classList.add('is-dragging');
            container.classList.add('is-resizing');
        });
        handle.addEventListener('pointermove', function (event) {
            if (!handle.classList.contains('is-dragging')) {
                return;
            }
            const box = container.getBoundingClientRect();
            setShare(((event.clientX - box.left) / box.width) * 100, true);
        });
        ['pointerup', 'pointercancel'].forEach(function (type) {
            handle.addEventListener(type, function () {
                if (handle.classList.contains('is-dragging')) {
                    handle.classList.remove('is-dragging');
                    container.classList.remove('is-resizing');
                    storeShare();
                }
            });
        });
        handle.addEventListener('keydown', function (event) {
            const target = {
                ArrowLeft: share - KEY_STEP,
                ArrowRight: share + KEY_STEP,
                Home: min,
                End: max,
            }[event.key];
            if (target !== undefined) {
                event.preventDefault();
                setShare(target, true);
                storeShare();
            }
        });
        handle.addEventListener('dblclick', function () {
            setShare(initial, true);
            storeShare();
        });
    }

    document.querySelectorAll('[data-split]').forEach(initSplit);
    // For a split added later: the photo editor's (static/js/photo-editor/open.js).
    window.SplitResize = {init: initSplit};
})();
