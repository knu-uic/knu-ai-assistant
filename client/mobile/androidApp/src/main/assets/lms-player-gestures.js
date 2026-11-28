(() => {
    if (window.__knuVideoGestures) return;
    window.__knuVideoGestures = true;
    const debug = __KNU_PLAYER_DEBUG__;
    const log = message => { if (debug) console.info('KNU_PLAYER_UI: ' + message); };

    // These siblings are the school's custom control, touch-mask and icon
    // layers. They must not intercept touches meant for Chromium's controls.
    const style = document.createElement('style');
    style.textContent = '.knu-native-video-controls .vc-vplay-container > :not(video) { display: none !important; }';
    document.documentElement.appendChild(style);
    function updateNativeSurface() {
        document.documentElement.classList.toggle('knu-native-video-controls',
            !!document.querySelector('.vc-vplay-video[controls]'));
    }
    updateNativeSurface();
    new MutationObserver(updateNativeSurface).observe(document.documentElement,
        {subtree: true, childList: true, attributes: true, attributeFilter: ['controls']});

    const holdDelay = 450;
    const movementTolerance = 12;
    let previousTap = null;
    let pendingHold = null;
    let hold = null;
    let consumeRelease = false;
    let suppressedClick = null;

    function videoArea(event, point) {
        const video = event.target;
        if (!(video instanceof HTMLVideoElement) || !video.controls || video.readyState < 1) return null;
        const bounds = video.getBoundingClientRect();
        const x = point.clientX - bounds.left;
        const y = point.clientY - bounds.top;
        // Do not intercept the browser's bottom control bar.
        if (bounds.width <= 0 || x < 0 || x > bounds.width || y < 0 ||
            y > bounds.height - Math.max(56, bounds.height * 0.2)) return null;
        return {video, side: x < bounds.width * 0.4 ? -1 : x > bounds.width * 0.6 ? 1 : 0};
    }

    function showHold(active) {
        // This bridge can only show/hide a fixed native indicator. It has no
        // access to authentication, navigation or playback controls.
        try { window.KnuPlayerGestureUi?.setSpeedHold(active); } catch (_) {}
    }

    function cancelPendingHold() {
        if (pendingHold) clearTimeout(pendingHold.timer);
        pendingHold = null;
    }

    function finishHold(restore = true) {
        cancelPendingHold();
        const active = hold;
        hold = null;
        if (!active) return;
        showHold(false);
        // A school rejection or an explicit speed change takes precedence.
        // Restore only the temporary rate that this gesture still owns.
        if (restore && window.contentPlayer === active.controller &&
            Math.abs(active.video.playbackRate - 2) < 0.01) {
            try { active.controller.changePlaybackRate(active.originalRate); } catch (_) {}
        }
        log('hold end rate=' + active.video.playbackRate);
    }

    function beginHold(candidate) {
        if (pendingHold !== candidate) return;
        pendingHold = null;
        const video = candidate.video;
        if (!video.isConnected || video.paused || video.ended || document.hidden) return;
        const settings = window.uniPlayerConfig?.getUniPlayerSettingsData?.();
        const controller = window.contentPlayer;
        if (!settings?.usePlaybackRate || !settings.useMobilePlaybackRate ||
            Number(settings.maxPlaybackRate) < 2 || !Number.isFinite(Number(settings.maxPlaybackRate)) ||
            typeof controller?.changePlaybackRate !== 'function') return;
        if (Array.isArray(settings.playbackRateRange) && settings.playbackRateRange.length &&
            !settings.playbackRateRange.some(rate => Number(rate) === 2)) return;
        const originalRate = video.playbackRate;
        if (!Number.isFinite(originalRate) || originalRate <= 0) return;
        hold = {video, controller, originalRate, point: candidate};
        try {
            // Use the same media-controller method as the school speed menu.
            // Do not call uniPlayer.setPlaybackRate: it persists a preference
            // cookie, whereas this speed is only for the duration of a hold.
            controller.changePlaybackRate(2);
            if (Math.abs(video.playbackRate - 2) >= 0.01) { finishHold(); return; }
        } catch (_) { finishHold(); return; }
        previousTap = null;
        consumeRelease = true;
        showHold(true);
        log('hold begin ' + originalRate + ' -> ' + video.playbackRate);
    }

    document.addEventListener('touchstart', event => {
        if (event.touches.length !== 1) {
            previousTap = null;
            finishHold();
            return;
        }
        finishHold();
        consumeRelease = false;
        const point = event.touches[0];
        const area = videoArea(event, point);
        if (!area || area.video.paused || area.video.ended) return;
        const candidate = {video: area.video, id: point.identifier, x: point.clientX, y: point.clientY};
        candidate.timer = setTimeout(() => beginHold(candidate), holdDelay);
        pendingHold = candidate;
    }, {capture: true, passive: true});

    document.addEventListener('touchend', event => {
        if (hold || consumeRelease) {
            const video = hold?.video || event.target;
            finishHold();
            consumeRelease = false;
            previousTap = null;
            suppressedClick = {video, until: performance.now() + 500};
            event.preventDefault();
            event.stopImmediatePropagation();
            return;
        }
        cancelPendingHold();
        if (event.touches.length || event.changedTouches.length !== 1) { previousTap = null; return; }
        const point = event.changedTouches[0];
        const area = videoArea(event, point);
        if (!area?.side) { previousTap = null; return; }
        const {video, side} = area;
        const now = performance.now();
        const last = previousTap;
        previousTap = {video, side, x: point.clientX, y: point.clientY, time: now};
        if (!last || last.video !== video || last.side !== side || now - last.time > 350 ||
            Math.hypot(point.clientX - last.x, point.clientY - last.y) > 64) return;
        const player = window.uniPlayer;
        const method = side < 0 ? 'onMobileBackwardMove' : 'onMobileForwardMove';
        if (!player || typeof player[method] !== 'function' || typeof window.bcPlayController === 'undefined') return;
        previousTap = null;
        event.preventDefault();
        event.stopImmediatePropagation();
        const before = video.currentTime;
        player[method](event);
        log('double-tap ' + (side < 0 ? 'backward' : 'forward') + ' ' +
            before.toFixed(1) + ' -> ' + video.currentTime.toFixed(1));
    }, {capture: true, passive: false});

    document.addEventListener('touchmove', event => {
        previousTap = null;
        if (event.touches.length !== 1) { finishHold(); return; }
        const point = event.touches[0];
        const candidate = pendingHold;
        // Once active, retain the original touch position until release.
        const start = candidate || hold?.point;
        if (start && (point.identifier !== start.id ||
            Math.hypot(point.clientX - start.x, point.clientY - start.y) > movementTolerance)) finishHold();
    }, {capture: true, passive: true});

    document.addEventListener('touchcancel', () => {
        previousTap = null;
        finishHold();
        consumeRelease = false;
    }, {capture: true, passive: true});

    document.addEventListener('click', event => {
        if (suppressedClick && performance.now() < suppressedClick.until && event.target === suppressedClick.video) {
            event.preventDefault();
            event.stopImmediatePropagation();
        }
    }, true);
    document.addEventListener('contextmenu', event => {
        if (event.target === (hold?.video || pendingHold?.video)) event.preventDefault();
    });
    for (const type of ['pause', 'ended', 'emptied', 'loadstart']) {
        document.addEventListener(type, event => {
            if (event.target === (hold?.video || pendingHold?.video)) finishHold();
        }, true);
    }
    document.addEventListener('ratechange', event => {
        if (hold && event.target === hold.video && Math.abs(hold.video.playbackRate - 2) >= 0.01) finishHold(false);
    }, true);
    document.addEventListener('visibilitychange', () => { if (document.hidden) finishHold(); });
    document.addEventListener('fullscreenchange', () => finishHold());
    window.addEventListener('blur', () => finishHold());
    window.addEventListener('pagehide', () => finishHold());
    window.addEventListener('resize', () => finishHold());
    log('native surface hooks ready');
})();
