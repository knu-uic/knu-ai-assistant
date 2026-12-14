import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {runInNewContext} from 'node:vm';

const script = readFileSync(new URL('../androidApp/src/main/assets/lms-player-gestures.js', import.meta.url), 'utf8')
    .replace('__KNU_PLAYER_DEBUG__', 'false');

function fixture(options = {}) {
    class Events {
        listeners = new Map();
        addEventListener(type, fn) {
            if (!this.listeners.has(type)) this.listeners.set(type, []);
            this.listeners.get(type).push(fn);
        }
        emit(type, fields = {}) {
            const event = {target: video, touches: [], changedTouches: [], prevented: false,
                preventDefault() { this.prevented = true; }, stopImmediatePropagation() {}, ...fields};
            for (const fn of this.listeners.get(type) || []) fn(event);
            return event;
        }
    }
    const videoClasses = new Set();
    class Video {
        classList = {
            contains: name => videoClasses.has(name),
            remove: name => videoClasses.delete(name),
            toggle(name) {
                if (videoClasses.delete(name)) return false;
                videoClasses.add(name);
                return true;
            },
        };
        controls = true;
        readyState = 4;
        isConnected = true;
        paused = false;
        ended = false;
        currentTime = 40;
        playbackRate = options.rate ?? 1.25;
        getBoundingClientRect() { return {left: 0, top: 0, width: 400, height: 240}; }
    }
    const video = new Video();
    const document = new Events();
    document.hidden = false;
    document.documentElement = {appendChild() {}, classList: {toggle() {}}};
    document.createElement = () => ({});
    document.querySelector = () => video;
    const window = new Events();
    const rates = [], feedback = [], seeks = [];
    window.uniPlayerConfig = {getUniPlayerSettingsData: () => ({
        usePlaybackRate: true, useMobilePlaybackRate: true, maxPlaybackRate: 2,
        playbackRateRange: [1, 1.25, 1.5, 2], ...options.settings,
    })};
    window.contentPlayer = {changePlaybackRate(rate) {
        rates.push(rate); video.playbackRate = rate;
        document.emit('ratechange');
    }};
    window.KnuPlayerGestureUi = {setSpeedHold: active => feedback.push(active)};
    window.uniPlayer = {
        onMobileBackwardMove: () => seeks.push('backward'),
        onMobileForwardMove: () => seeks.push('forward'),
        setPlaybackRate: () => assert.fail('Temporary speed must not persist a school preference'),
    };
    window.bcPlayController = {};
    let now = 0, serial = 0;
    const timers = new Map();
    function tick(amount) {
        const end = now + amount;
        while (true) {
            const next = [...timers.entries()].sort((a, b) => a[1].at - b[1].at)[0];
            if (!next || next[1].at > end) break;
            timers.delete(next[0]); now = next[1].at; next[1].fn();
        }
        now = end;
    }
    runInNewContext(script, {document, window, HTMLVideoElement: Video,
        MutationObserver: class { observe() {} }, console,
        performance: {now: () => now},
        setTimeout: (fn, delay) => { const id = ++serial; timers.set(id, {fn, at: now + delay}); return id; },
        clearTimeout: id => timers.delete(id),
    });
    const point = (x = 50, y = 50) => ({identifier: 1, clientX: x, clientY: y});
    const start = (x, y) => document.emit('touchstart', {touches: [point(x, y)]});
    const end = (x, y) => document.emit('touchend', {changedTouches: [point(x, y)]});
    const hidden = () => videoClasses.has('knu-paused-controls-hidden');
    return {document, window, video, rates, feedback, seeks, tick, point, start, end, hidden};
}

test('hold applies 2x only after the delay and restores the actual previous speed on release', () => {
    const f = fixture();
    f.start(); f.tick(449); assert.equal(f.video.playbackRate, 1.25);
    f.tick(1); assert.equal(f.video.playbackRate, 2); assert.deepEqual(f.feedback, [true]);
    assert.equal(f.end().prevented, true);
    assert.equal(f.video.playbackRate, 1.25);
    assert.deepEqual(f.rates, [2, 1.25]); assert.deepEqual(f.feedback, [true, false]);
    assert.equal(f.document.emit('click').prevented, true);
    f.tick(501); assert.equal(f.document.emit('click').prevented, false);
});

test('an active speed hold follows the same finger until it lifts', () => {
    const f = fixture(); f.start(); f.tick(450);
    for (const [x, y] of [[90, 80], [230, 190], [420, 260]]) {
        const move = f.document.emit('touchmove', {touches: [f.point(x, y)]});
        assert.equal(move.prevented, true);
        assert.equal(f.video.playbackRate, 2);
    }
    f.end(420, 260);
    assert.equal(f.video.playbackRate, 1.25);
    assert.deepEqual(f.feedback, [true, false]);
});

for (const kind of ['touchcancel', 'pinch', 'blur', 'pagehide', 'resize', 'hidden', 'fullscreenchange', 'pause', 'ended', 'emptied']) {
    test(`active hold restores speed on ${kind}`, () => {
        const f = fixture(); f.start(); f.tick(450);
        if (kind === 'pinch') f.document.emit('touchstart', {touches: [f.point(), {...f.point(), identifier: 2}]});
        else if (kind === 'hidden') { f.document.hidden = true; f.document.emit('visibilitychange'); }
        else if (['blur', 'pagehide', 'resize'].includes(kind)) f.window.emit(kind);
        else f.document.emit(kind);
        assert.equal(f.video.playbackRate, 1.25);
        assert.deepEqual(f.feedback, [true, false]);
        f.end(); assert.deepEqual(f.rates, [2, 1.25]);
    });
}

test('drag or cancellation before the threshold never changes speed', () => {
    for (const kind of ['touchmove', 'touchcancel']) {
        const f = fixture(); f.start(); f.tick(300);
        f.document.emit(kind, {touches: kind === 'touchmove' ? [f.point(90, 50)] : []});
        f.tick(1000); f.end(); assert.deepEqual(f.rates, []);
    }
});

test('school restrictions and paused videos prevent a speed hold', () => {
    for (const settings of [{usePlaybackRate: false}, {useMobilePlaybackRate: false},
        {maxPlaybackRate: 1.5}, {maxPlaybackRate: NaN}, {playbackRateRange: [1, 1.5]}]) {
        const f = fixture({settings}); f.start(); f.tick(900); f.end();
        assert.deepEqual(f.rates, []);
    }
    const f = fixture(); f.video.paused = true; f.start(); f.tick(900); f.end();
    assert.deepEqual(f.rates, []);
});

test('the browser bottom controls keep their own touch behavior', () => {
    const f = fixture(); f.start(200, 220); f.tick(900);
    assert.equal(f.end(200, 220).prevented, false);
    assert.deepEqual(f.rates, []);
});

test('school speed corrections are not overwritten with a stale previous speed', () => {
    const f = fixture(); f.start(); f.tick(450);
    f.video.playbackRate = 1; f.document.emit('ratechange'); f.end();
    assert.deepEqual(f.rates, [2]); assert.equal(f.video.playbackRate, 1);
    assert.deepEqual(f.feedback, [true, false]);
});

test('ordinary double taps still use the school seek handlers', () => {
    for (const [x, direction] of [[50, 'backward'], [350, 'forward']]) {
        const f = fixture(); f.start(x); f.tick(50); f.end(x);
        f.tick(70); f.start(x); f.tick(50); f.end(x); f.tick(1000);
        assert.deepEqual(f.seeks, [direction]); assert.deepEqual(f.rates, []);
    }
});

test('a paused video can hide its controls and restore them with a second tap', () => {
    const f = fixture(); f.video.paused = true;
    f.start(); assert.equal(f.end().prevented, true);
    f.tick(350); assert.equal(f.hidden(), true);
    f.start(200, 220); assert.equal(f.end(200, 220).prevented, true);
    assert.equal(f.hidden(), false);
    assert.equal(f.video.paused, true);
    assert.deepEqual(f.seeks, []);
});

test('paused taps leave the visible play button and progress controls usable', () => {
    const f = fixture(); f.video.paused = true;
    for (const [x, y] of [[200, 108], [200, 220]]) {
        f.start(x, y); assert.equal(f.end(x, y).prevented, false);
    }
    f.tick(1000); assert.equal(f.hidden(), false);
});

test('a double tap while paused seeks without hiding the controls', () => {
    const f = fixture(); f.video.paused = true;
    f.start(); f.end(); f.tick(100); f.start(); f.end(); f.tick(350);
    assert.deepEqual(f.seeks, ['backward']);
    assert.equal(f.hidden(), false);
});

test('dragging or holding while paused leaves the controls visible', () => {
    const f = fixture(); f.video.paused = true;
    f.start(); f.document.emit('touchmove', {touches: [f.point(80, 50)]}); f.end(80, 50);
    f.tick(350); assert.equal(f.hidden(), false);
    f.start(); f.tick(450); f.end();
    f.tick(350); assert.equal(f.hidden(), false);
});

test('resuming playback restores controls and cancels a pending hide', () => {
    for (const delay of [100, 350]) {
        const f = fixture(); f.video.paused = true;
        f.start(); f.end(); f.tick(delay);
        f.video.paused = false; f.document.emit('play');
        f.video.paused = true; f.document.emit('pause');
        f.tick(350); assert.equal(f.hidden(), false);
    }
});

test('holding suppresses the long-press menu without affecting normal taps', () => {
    const f = fixture(); f.start(); assert.equal(f.document.emit('contextmenu').prevented, true);
    f.tick(450); assert.equal(f.document.emit('contextmenu').prevented, true);
    f.end(); assert.equal(f.document.emit('contextmenu').prevented, false);
});
