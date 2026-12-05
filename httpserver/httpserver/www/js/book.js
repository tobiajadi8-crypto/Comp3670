/**
 * Book & Track page.
 * The original AutoCare Pro portal posted the form to PHP. Here the page talks to the
 * Java server's JSON API instead:
 *   GET  /api/services           fills the service dropdown and the price estimate
 *   POST /api/bookings           sends the form (application/x-www-form-urlencoded) -> 201 + tracking code
 *   GET  /api/track?code=...     shows the status of a booking (200, or 404 if unknown)
 */

let prices = {};

/** Escapes text before it goes into innerHTML (the data comes from users). */
function esc(s) {
    return String(s ?? '').replace(/[&<>"']/g, c =>
        ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c]);
}

// ── Tabs ───────────────────────────────────────────────────────
function switchTab(tab) {
    document.getElementById('viewBook').style.display  = tab === 'book'  ? 'block' : 'none';
    document.getElementById('viewTrack').style.display = tab === 'track' ? 'block' : 'none';
    document.getElementById('tabBook').classList.toggle('active',  tab === 'book');
    document.getElementById('tabTrack').classList.toggle('active', tab === 'track');
}

// ── Time slots appear once a date is chosen ────────────────────
function enableTimeSlots() {
    const sel   = document.getElementById('appt_time');
    const times = ['8:00 AM', '9:00 AM', '10:00 AM', '11:00 AM',
                   '12:00 PM', '1:00 PM', '2:00 PM', '3:00 PM', '4:00 PM'];
    sel.disabled = false;
    sel.innerHTML = '<option value="">Select a time</option>';
    times.forEach(t => {
        const o = document.createElement('option');
        o.value = t; o.textContent = t;
        sel.appendChild(o);
    });
}

// ── Services: GET /api/services ────────────────────────────────
function loadServices() {
    const sel = document.getElementById('service_type');
    fetch('/api/services')
        .then(r => r.json())
        .then(list => {
            sel.innerHTML = '<option value="">Select a service type</option>';
            list.forEach(s => {
                prices[s.name] = s.price;
                const o = document.createElement('option');
                o.value = s.name;
                o.textContent = `${s.name} — ${s.price}`;
                sel.appendChild(o);
            });
        })
        .catch(() => { sel.innerHTML = '<option value="">Could not load services</option>'; });
}

function updateQuote() {
    const svc = document.getElementById('service_type').value;
    const box = document.getElementById('quoteBox');
    if (prices[svc]) {
        document.getElementById('quoteText').textContent = prices[svc];
        box.style.display = 'block';
    } else {
        box.style.display = 'none';
    }
}

// ── Booking: POST /api/bookings ────────────────────────────────
function submitBooking(e) {
    e.preventDefault();
    const form = e.target;
    const required = ['cust_name', 'cust_email', 'cust_phone', 'car_make', 'car_model',
                      'car_year', 'car_plate', 'service_type', 'appt_date', 'appt_time'];
    let valid = true;
    required.forEach(id => {
        const el = document.getElementById(id);
        el.classList.remove('error');
        if (!el.value.trim()) { el.classList.add('error'); valid = false; }
    });
    if (!valid) {
        showToast('Please fill in all required fields', 'error');
        document.querySelector('.error')?.scrollIntoView({ behavior: 'smooth', block: 'center' });
        return;
    }

    const button = form.querySelector('button[type="submit"]');
    button.disabled = true;

    fetch('/api/bookings', {
        method: 'POST',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
        body: new URLSearchParams(new FormData(form)).toString()
    })
        .then(r => r.json().then(data => ({ status: r.status, data })))
        .then(({ status, data }) => {
            if (status !== 201) {
                showToast(data.error || 'Booking failed', 'error');
                button.disabled = false;
                return;
            }
            const name = document.getElementById('cust_name').value;
            form.closest('.card').innerHTML = `
                <div class="alert alert-success" style="margin-bottom:0;">
                    <h2 style="margin-bottom:8px;">Booking confirmed</h2>
                    <p>Hi ${esc(name)}, your appointment is booked. Keep this tracking code:</p>
                    <div style="font-family:var(--font-display);font-size:1.6rem;font-weight:800;margin:12px 0;">
                        ${esc(data.tracking)}
                    </div>
                    <a class="btn btn-primary" href="/book.html?tab=track&code=${encodeURIComponent(data.tracking)}">
                        Track this booking
                    </a>
                </div>`;
        })
        .catch(() => {
            showToast('Could not reach the server', 'error');
            button.disabled = false;
        });
}

// ── Tracking: GET /api/track?code=... ──────────────────────────
const STATUS = {
    scheduled:   { label: 'Scheduled',   cls: 'badge-blue',   next: 'Your appointment is confirmed. Bring your vehicle on the scheduled date.' },
    in_progress: { label: 'In Progress', cls: 'badge-blue',   next: "Your vehicle is being worked on. We'll notify you when it's ready." },
    waiting:     { label: 'Waiting',     cls: 'badge-yellow', next: "Work is paused — we're waiting for a part. You'll be contacted soon." },
    completed:   { label: 'Completed',   cls: 'badge-green',  next: 'Your vehicle is ready! Please come in to pick it up.' },
    picked_up:   { label: 'Picked Up',   cls: 'badge-green',  next: "You've already picked up your vehicle. Thank you!" },
    cancelled:   { label: 'Cancelled',   cls: 'badge-red',    next: 'This appointment was cancelled. Please contact us to rebook.' }
};

function trackVehicle() {
    const code   = document.getElementById('trackCodeInput').value.trim().toUpperCase();
    const result = document.getElementById('trackResult');
    if (!code) {
        result.innerHTML = '<div class="alert alert-danger">Please enter a tracking code.</div>';
        return;
    }
    result.innerHTML = '<p style="color:var(--text-muted);font-size:14px;">Looking up your vehicle...</p>';

    fetch('/api/track?code=' + encodeURIComponent(code))
        .then(r => r.json().then(data => ({ status: r.status, data })))
        .then(({ status, data }) => {
            if (status === 404) {
                result.innerHTML = `<div class="alert alert-danger">No record found for tracking code
                    <strong>${esc(code)}</strong>. Double-check the code and try again.</div>`;
                return;
            }
            if (status !== 200) {
                result.innerHTML = `<div class="alert alert-danger">${esc(data.error || 'Lookup failed')}</div>`;
                return;
            }
            const car = data;
            const s = STATUS[car.status] || { label: car.status, cls: 'badge-gray', next: '' };
            const item = (label, value) =>
                `<div class="info-item"><label>${label}</label><span>${esc(value || '—')}</span></div>`;
            result.innerHTML = `
            <div class="card" style="margin-top:0;animation:fadeIn .3s ease;">
                <div style="display:flex;justify-content:space-between;align-items:flex-start;flex-wrap:wrap;gap:12px;margin-bottom:20px;">
                    <div>
                        <div style="font-size:11px;text-transform:uppercase;font-weight:700;color:var(--text-muted);letter-spacing:.05em;margin-bottom:4px;">Tracking Code</div>
                        <div style="font-family:var(--font-display);font-size:1.4rem;font-weight:800;">${esc(car.tracking)}</div>
                    </div>
                    <span class="badge ${s.cls}" style="font-size:14px;padding:6px 16px;">${esc(s.label)}</span>
                </div>
                <div class="info-grid" style="margin-bottom:16px;">
                    ${item('Customer', car.customer)}
                    ${item('Vehicle', car.vehicle)}
                    ${item('License Plate', car.license)}
                    ${item('Service', car.service)}
                    ${item('Mechanic', car.mechanic || 'Unassigned')}
                    ${item('Est. Completion', car.estDate)}
                </div>
                ${s.next ? `<div class="alert alert-info" style="margin-bottom:0;">${s.next}</div>` : ''}
            </div>`;
        })
        .catch(() => {
            result.innerHTML = '<div class="alert alert-danger">Could not reach the server.</div>';
        });
}

// ── Page setup ─────────────────────────────────────────────────
document.addEventListener('DOMContentLoaded', () => {
    loadServices();
    document.getElementById('appt_date').min = new Date().toISOString().slice(0, 10);
    document.getElementById('bookingForm').addEventListener('submit', submitBooking);

    // book.html?tab=track&code=AC123456 opens the Track tab (and looks the code up)
    const params = new URLSearchParams(location.search);
    if (params.get('tab') === 'track') switchTab('track');
    if (params.get('code')) {
        switchTab('track');
        document.getElementById('trackCodeInput').value = params.get('code');
        trackVehicle();
    }
});
