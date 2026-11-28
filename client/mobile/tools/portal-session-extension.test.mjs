import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const source = readFileSync(new URL('../androidApp/src/main/assets/portal-session-extension.js', import.meta.url), 'utf8');
const origin = 'https://knuis-s.kongju.ac.kr';

function portal() {
  const tasks = [];
  let schedule;
  let frame = null;
  let now = 0;
  let remaining = 0;
  let clicks = 0;
  const root = {
    location: new URL(origin + '/index.jsp'),
    document: {
      body: {},
      getElementById(id) {
        if (id === '_my_endsessionFrame') return frame;
        if (id === '_my_endsession' && frame) return {contains: candidate => candidate === frame};
        return null;
      },
    },
    Webcrea: {bEndSession: false, cLayerObj: {bEndSessionShow: false}},
    WebcreaPack: {GetSessionTime: () => remaining},
    setTimeout(check) { tasks.push(check); return tasks.length; },
  };
  root.top = root;
  const run = () => vm.runInNewContext(`(${source})(request)`, {
    window: root, document: root.document, location: root.location, URL, request: {student_id: '209900001'},
    Date: {now: () => now},
    MutationObserver: class {
      constructor(callback) { schedule = callback; }
      observe() {}
    },
  });
  function warning({
    path = origin + '/View/CCMN/SESSION_ASK.html?_my_t=ES', account = '209900001',
    expired = false, enabled = true, count = 55, success = true,
  } = {}) {
    root.Webcrea.bEndSession = true;
    root.Webcrea.cLayerObj.bEndSessionShow = true;
    const button = {
      value: '연장하기', disabled: !enabled, getClientRects: () => [{}],
      click() {
        clicks++;
        if (success) {
          root.Webcrea.bEndSession = false;
          root.Webcrea.cLayerObj.bEndSessionShow = false;
          frame = null;
          remaining = 2400;
        }
      },
    };
    const dialog = {
      location: new URL(path), g_SESSION_TIMEOUT: expired,
      _my_Page01_bodyForm: {GetValue: () => count},
      _my_Page00_ProcSession: {GetValue: () => account},
      document: {getElementById: id => id === 'Form1.pb1' ? button : null},
    };
    frame = {contentWindow: dialog, contentDocument: dialog.document, getClientRects: () => [{}]};
    schedule();
  }
  return {root, run, warning, clicks: () => clicks, scheduled: () => tasks.length, tick(ms = 250) {
    now += ms;
    tasks.shift()?.();
  }};
}

test('extends the official integrated warning and confirms the new remaining time', () => {
  const current = portal();
  current.run();
  assert.equal(current.scheduled(), 0);
  current.warning();
  current.tick();
  assert.equal(current.clicks(), 1);
  assert.equal(current.root.__knuPickSessionExtension.last.before, 55);
  assert.equal(current.root.__knuPickSessionExtension.last.after, 2400);
  assert.equal(current.scheduled(), 0);
});

test('ignores warnings from the separate portal, expired or different accounts, and unavailable buttons', () => {
  for (const settings of [
    {path: 'https://portal.kongju.ac.kr/View/MDI_portal/sessionAskP.html?_my_t=ES'},
    {path: origin + '/View/CCMN/SESSION_ASK.html'},
    {account: '209900002'}, {expired: true}, {enabled: false}, {count: 0},
  ]) {
    const current = portal();
    current.run();
    current.warning(settings);
    current.tick();
    assert.equal(current.clicks(), 0);
    assert.equal(current.root.__knuPickSessionExtension.last, null);
  }
});

test('attempts a warning only once when the portal does not confirm the extension', () => {
  const current = portal();
  current.run();
  current.run();
  current.warning({success: false});
  current.tick();
  current.tick(11_000);
  current.tick();
  assert.equal(current.clicks(), 1);
  assert.equal(current.root.__knuPickSessionExtension.last, null);
  assert.equal(current.scheduled(), 0);
});
