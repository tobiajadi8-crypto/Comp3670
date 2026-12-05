/**
 * ============================================================
 * AutoCare Pro — Global JavaScript (main.js)
 * ============================================================
 * This file is loaded on every page of the site.
 * It handles:
 *   - Theme switching (6 themes, saved to localStorage)
 *   - Navigation hamburger menu for mobile
 *   - Toast notifications (success/error messages)
 *   - Modal open/close helpers
 *   - Form validation helpers
 *   - Auth session helpers (Auth object)
 *   - Utility functions (tracking codes, date formatting)
 * ============================================================
 */

// ── THEME MANAGER ─────────────────────────────────────────────
/**
 * ThemeManager — handles all 6 site themes.
 * Themes are applied via data-theme attribute on <html>.
 * CSS variables in global.css respond to this attribute.
 * The chosen theme is saved in localStorage so it persists
 * across page loads and browser sessions.
 */
const ThemeManager = (() => {
    const KEY = 'autocareTheme'; // localStorage key

    /* Maps theme name to the trigger button's background color */
    const triggerColors = {
        default: '#1a1a1a',
        dark:    '#111111',
        spring:  'linear-gradient(135deg,#5ca85c,#a8d5a2)',
        summer:  'linear-gradient(135deg,#f59e0b,#fde68a)',
        fall:    'linear-gradient(135deg,#c2410c,#fed7aa)',
        winter:  'linear-gradient(135deg,#2563eb,#bfdbfe)',
    };

    /**
     * Returns the current season as a theme name.
     * Mar–May = spring, Jun–Aug = summer,
     * Sep–Nov = fall,  Dec–Feb = winter
     */
    function getSeasonalTheme() {
        const m = new Date().getMonth(); // 0 = January
        if (m >= 2 && m <= 4) return 'spring';
        if (m >= 5 && m <= 7) return 'summer';
        if (m >= 8 && m <= 10) return 'fall';
        return 'winter';
    }

    /**
     * Applies a theme by name. Pass 'auto' to use current season.
     * Updates: html data-theme, localStorage, active swatch, trigger color.
     * @param {string} theme - Theme name or 'auto'
     */
    function apply(theme) {
        if (theme === 'auto') theme = getSeasonalTheme();

        // Apply theme to root element (CSS variables respond to this)
        document.documentElement.setAttribute('data-theme', theme);
        localStorage.setItem(KEY, theme);

        // Update the active state on swatch buttons
        document.querySelectorAll('.theme-btn').forEach(btn => {
            btn.classList.toggle('active', btn.dataset.theme === theme);
        });

        // Update the trigger button color to match selected theme
        const trigger = document.querySelector('.theme-trigger');
        if (trigger) {
            trigger.style.background = triggerColors[theme] || '#1a1a1a';
        }

        // Close the palette after selection
        document.querySelectorAll('.theme-palette').forEach(p => p.classList.remove('open'));
    }

    /**
     * Initializes the theme from localStorage on page load.
     * Falls back to 'default' if nothing is saved.
     */
    function init() {
        const saved = localStorage.getItem(KEY) || 'default';
        apply(saved);
    }

    // Public API
    return { apply, init, getSeasonalTheme };
})();


// ── THEME PALETTE TOGGLE ──────────────────────────────────────
/**
 * Sets up the click behavior for the theme trigger button.
 * Clicking the trigger opens/closes the palette dropdown.
 * Clicking outside any palette closes all open palettes.
 * Clicking a swatch button calls ThemeManager.apply().
 */
function initThemeSwitcher() {
    document.querySelectorAll('.theme-switcher').forEach(switcher => {
        const trigger = switcher.querySelector('.theme-trigger');
        const palette = switcher.querySelector('.theme-palette');
        if (!trigger || !palette) return;

        // Toggle palette open/closed on trigger click
        trigger.addEventListener('click', e => {
            e.stopPropagation(); // Prevent document click from closing immediately
            // Close any other open palettes first
            document.querySelectorAll('.theme-palette').forEach(p => {
                if (p !== palette) p.classList.remove('open');
            });
            palette.classList.toggle('open');
        });

        // Apply theme when a swatch is clicked
        switcher.querySelectorAll('.theme-btn').forEach(btn => {
            btn.addEventListener('click', () => ThemeManager.apply(btn.dataset.theme));
        });
    });

    // Click anywhere outside closes all palettes
    document.addEventListener('click', () => {
        document.querySelectorAll('.theme-palette').forEach(p => p.classList.remove('open'));
    });
}


// ── NAVIGATION ────────────────────────────────────────────────
/**
 * Sets up the mobile hamburger menu toggle.
 * Also highlights the current page's nav link as active
 * by comparing the link href to the current page filename.
 */
function initNav() {
    const hamburger = document.querySelector('.nav-hamburger');
    const navLinks  = document.querySelector('.nav-links');

    // Toggle mobile nav open/closed
    if (hamburger && navLinks) {
        hamburger.addEventListener('click', () => navLinks.classList.toggle('open'));
    }

    // Auto-highlight the active nav link based on current URL
    const page = window.location.pathname.split('/').pop();
    document.querySelectorAll('.nav-link').forEach(link => {
        const href = link.getAttribute('href') || '';
        if (href.endsWith(page) && page) link.classList.add('active');
    });
}


// ── TOAST NOTIFICATIONS ───────────────────────────────────────
/**
 * Shows a temporary toast notification at the bottom of the screen.
 * Creates the toast element if it doesn't exist yet.
 * Auto-hides after `duration` milliseconds.
 *
 * @param {string} message  - Text to display
 * @param {string} type     - 'success', 'error', or 'info'
 * @param {number} duration - How long to show (ms), default 3000
 */
function showToast(message, type = 'info', duration = 3000) {
    // Create toast element on first use
    let toast = document.getElementById('global-toast');
    if (!toast) {
        toast = document.createElement('div');
        toast.id = 'global-toast';
        toast.className = 'toast';
        document.body.appendChild(toast);
    }

    // Set content and show
    toast.className = `toast toast-${type} show`;
    toast.innerHTML = `<span>${message}</span>`;

    // Auto-hide after duration
    clearTimeout(toast._timer);
    toast._timer = setTimeout(() => toast.classList.remove('show'), duration);
}


// ── MODAL HELPERS ─────────────────────────────────────────────
/**
 * Opens a modal overlay by ID.
 * @param {string} id - The modal element's id attribute
 */
function openModal(id) {
    const el = document.getElementById(id);
    if (el) el.style.display = 'flex';
}

/**
 * Closes a modal overlay by ID.
 * @param {string} id - The modal element's id attribute
 */
function closeModal(id) {
    const el = document.getElementById(id);
    if (el) el.style.display = 'none';
}

/** Closes all open modal overlays on the page */
function closeAllModals() {
    document.querySelectorAll('.modal-overlay').forEach(m => m.style.display = 'none');
}

// Close any modal when clicking the dark backdrop behind it
document.addEventListener('click', e => {
    if (e.target.classList.contains('modal-overlay')) closeAllModals();
});


// ── UTILITY FUNCTIONS ─────────────────────────────────────────

/**
 * Generates a unique tracking code in the format AC######.
 * Used when adding a new vehicle to the shop.
 * @returns {string} e.g. "AC734821"
 */
function generateTrackingCode() {
    return 'AC' + Math.floor(100000 + Math.random() * 900000);
}

/**
 * Formats an ISO date string (YYYY-MM-DD) into a readable format.
 * @param {string} d - ISO date string
 * @returns {string} e.g. "Mar 27, 2026" or "—" if empty
 */
function formatDate(d) {
    if (!d) return '—';
    return new Date(d + 'T00:00:00').toLocaleDateString('en-CA', {
        month: 'short', day: 'numeric', year: 'numeric'
    });
}

/** Returns today's date as an ISO string (YYYY-MM-DD) */
function todayISO() {
    return new Date().toISOString().slice(0, 10);
}

/**
 * Validates a list of form field IDs — marks empty ones with .error class.
 * @param {string[]} ids - Array of element IDs to check
 * @returns {boolean} true if all fields have values, false otherwise
 */
function validateFields(ids) {
    let valid = true;
    ids.forEach(id => {
        const el = document.getElementById(id);
        if (!el) return;
        el.classList.remove('error');
        if (!el.value.trim()) {
            el.classList.add('error');
            valid = false;
        }
    });
    return valid;
}

/**
 * Returns an HTML badge element for a given job status string.
 * @param {string} status - e.g. 'in_progress', 'completed'
 * @returns {string} HTML string with badge span
 */
function statusBadge(status) {
    const map = {
        in_progress: ['In Progress', 'badge-blue'],
        scheduled:   ['Scheduled',   'badge-blue'],
        completed:   ['Completed',   'badge-green'],
        picked_up:   ['Picked Up',   'badge-green'],
        waiting:     ['Waiting',     'badge-yellow'],
        cancelled:   ['Cancelled',   'badge-red'],
    };
    const [label, cls] = map[status] || [status, 'badge-gray'];
    return `<span class="badge ${cls}">${label}</span>`;
}

/**
 * Lazily loads Chart.js from CDN, then runs a callback.
 * Avoids loading Chart.js on pages that don't need it.
 * @param {Function} cb - Callback to run once Chart.js is ready
 */
function loadChart(cb) {
    if (window.Chart) { cb(); return; }
    const s = document.createElement('script');
    s.src = 'https://cdn.jsdelivr.net/npm/chart.js';
    s.onload = cb;
    document.head.appendChild(s);
}


// ── AUTH HELPER ───────────────────────────────────────────────
/**
 * Auth — client-side session helper.
 * Note: real auth enforcement is done server-side via PHP sessions.
 * This object is only for UI convenience (e.g. reading the role).
 */
const Auth = {
    /** Store user info in sessionStorage after login */
    login(role, data = {}) {
        sessionStorage.setItem('ac_role', role);
        sessionStorage.setItem('ac_user', JSON.stringify(data));
    },
    /** Clear session and redirect to homepage */
    logout() {
        sessionStorage.clear();
        window.location.href = '/index.html';
    },
    /** Get the current user's role string */
    getRole() { return sessionStorage.getItem('ac_role'); },
    /** Get the current user object */
    getUser() {
        try { return JSON.parse(sessionStorage.getItem('ac_user')) || {}; }
        catch { return {}; }
    },
    /** Returns true if a user is logged in */
    isLoggedIn() { return !!sessionStorage.getItem('ac_role'); },
    /**
     * Redirect to login if not logged in or wrong role.
     * @param {string} role - Required role, or null for any logged-in user
     */
    require(role) {
        if (!this.isLoggedIn() || (role && this.getRole() !== role)) {
            window.location.href = '/index.html';
        }
    }
};


// ── INIT ON DOM READY ─────────────────────────────────────────
/**
 * Runs all initialization functions once the DOM is fully loaded.
 * Order matters: theme first so no flash of wrong theme.
 */
document.addEventListener('DOMContentLoaded', () => {
    ThemeManager.init();    // Apply saved theme immediately
    initNav();              // Set up hamburger + active link
    initThemeSwitcher();    // Wire up palette toggle
});
