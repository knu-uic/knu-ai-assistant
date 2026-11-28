(function (request) {
    const origin = 'https://knuis-s.kongju.ac.kr';
    if (location.origin !== origin || location.pathname !== '/index.jsp' || window.top !== window ||
        window.__knuPickSessionExtension) return;

    const state = window.__knuPickSessionExtension = {attempts: 0, last: null};
    const attempted = new WeakSet();
    const frameId = '_my_endsessionFrame';
    let timer;
    let pending;

    function schedule() {
        if (timer == null && (pending || document.getElementById(frameId))) {
            timer = window.setTimeout(check, 250);
        }
    }

    function countdown(dialog) {
        return Number(dialog._my_Page01_bodyForm?.GetValue('counter'));
    }

    function confirmExtension() {
        if (!pending) return;
        const remaining = Number(window.WebcreaPack?.GetSessionTime());
        if (!window.Webcrea?.bEndSession && !document.getElementById(frameId) && remaining > pending.before) {
            state.last = {before: pending.before, after: Math.floor(remaining)};
            pending = null;
        } else if (Date.now() >= pending.deadline) {
            pending = null;
        }
    }

    function extendWarning(frame) {
        if (!window.Webcrea?.bEndSession || !window.Webcrea.cLayerObj?.bEndSessionShow) return;
        const layer = document.getElementById('_my_endsession');
        if (!layer?.contains(frame) || !frame.getClientRects().length) return;

        const dialog = frame.contentWindow;
        if (dialog.location.origin !== origin || dialog.location.pathname !== '/View/CCMN/SESSION_ASK.html' ||
            new URL(dialog.location.href).searchParams.get('_my_t') !== 'ES' || dialog.g_SESSION_TIMEOUT === true) return;
        const page = dialog.document;
        if (attempted.has(page)) return;
        const button = page.getElementById('Form1.pb1');
        const title = String(button?.value || button?.textContent || '').replace(/\s+/g, '');
        const before = countdown(dialog);
        const verifiedStudent = String(dialog._my_Page00_ProcSession?.GetValue('userid') || '').trim();
        if (title !== '연장하기' || button.disabled || !button.getClientRects().length ||
            !(before > 0 && before <= 60) || verifiedStudent !== request.student_id) return;

        attempted.add(page);
        state.attempts++;
        pending = {before, deadline: Date.now() + 10_000};
        button.click();
        confirmExtension();
    }

    function check() {
        timer = undefined;
        try {
            confirmExtension();
            const frame = document.getElementById(frameId);
            if (frame && !pending) {
                extendWarning(frame);
                if (frame.contentDocument && attempted.has(frame.contentDocument) && !pending) return;
            }
        } catch (_) {
            // The warning iframe can be unloaded while the page signs out or closes the dialog.
        }
        schedule();
    }

    // The portal creates the warning locally. An idle page needs no polling or network requests.
    new MutationObserver(schedule).observe(document.body, {childList: true, subtree: true});
    schedule();
})
