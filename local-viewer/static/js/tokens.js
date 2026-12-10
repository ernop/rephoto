/* Bridge design tokens (static/css/tokens.css) to Canvas, Leaflet and Plotly,
   which need literal colors. */
(function () {
    'use strict';
    const cache = new Map();
    function get(name) {
        if (!cache.has(name)) {
            cache.set(name, getComputedStyle(document.documentElement).getPropertyValue(name).trim());
        }
        return cache.get(name);
    }
    window.Tokens = {
        /* Tokens.get('--accent') returns the accent color for the page's theme. */
        get,
        /* Movement mode color, falling back to the unknown-mode color. */
        movement(mode) {
            return get(`--movement-${mode}`) || get('--movement-unknown');
        },
        /* Chart series color i (0-based), cycling through --series-1..12. */
        series(i) {
            return get(`--series-${(i % 12) + 1}`);
        },
    };
})();
