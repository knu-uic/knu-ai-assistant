import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const source = readFileSync(new URL('../androidApp/src/main/assets/portal-extraction.js', import.meta.url), 'utf8');

test('validates the integrated shell account without opening a data menu', () => {
  const origin = 'https://knuis-s.kongju.ac.kr';
  const frames = [];
  const frame = (path, body) => ({
    document: { body, querySelectorAll: () => [] },
    location: { href: origin + path },
  });
  const window = frame('/index.jsp');
  window.document.querySelectorAll = () => frames;
  const banner = frame('/View/MDI_S/mainMenuS.html', { innerText: '테스트 (20990001, 학부생)' });
  const left = frame('/View/MDI_S/leftMenuS.html');
  left.Page00 = { funcLeft: { fn_runFileMDI() { assert.fail('the connection must not open a data menu'); } } };
  const request = { op: 'session_status' };
  const run = () => JSON.parse(vm.runInNewContext(`(${source})(request)`, { window, request, URL }));

  frames.push({ id: 'MainFrame', contentWindow: banner });
  assert.deepEqual(run(), {});
  frames.push({ id: 'LeftFrame', contentWindow: left });
  assert.deepEqual(run(), { student_id: '20990001' });

  const start = frame('/View/HAKSA/HE/HECV/WHHECV0170.html');
  start.L_USER_ID = '20990002';
  frames.push({ id: 'WorkFrame', contentWindow: start });
  assert.deepEqual(run(), {});
  banner.document.body.innerText = '';
  assert.deepEqual(run(), { student_id: '20990002' });
  window.location.href = 'https://other.kongju.ac.kr/index.jsp';
  assert.deepEqual(run(), {});
});

test('the integrated portal opens the requested menu once its navigation frame is ready', () => {
  const host = 'https://knuis-s.kongju.ac.kr';
  const menuCalls = [];
  const frame = {
    location: { href: host + '/leftMenuS.html' },
    Page00: {},
    document: { querySelectorAll: () => [], getElementById: () => null },
  };
  const window = {
    location: { href: host + '/index.jsp' },
    document: {
      querySelectorAll: () => [{ id: 'LeftFrame', contentWindow: frame }],
    },
  };
  const request = { op: 'open_menu', menu: '1000000062' };
  const run = () => JSON.parse(vm.runInNewContext(`(${source})(request)`, { window, request, URL }));
  assert.deepEqual(run(), {});
  frame.Page00.funcLeft = { fn_runFileMDI(menu) { menuCalls.push(menu); } };
  assert.equal(run().menu_opened, true);
  assert.deepEqual(menuCalls, [request.menu]);
});

test('switching to a direct E-Class request detaches an unfinished reader before reloading', () => {
  const origin = 'https://knuis-s.kongju.ac.kr';
  const document = () => ({ querySelectorAll: () => [], getElementById: () => null });
  const oldRead = { key: 'automatic', document: document(), done: false };
  let reloaded = false;
  const eclass = {
    document: oldRead.document,
    location: {
      href: origin + '/View/HAKSA/HE/HECV/WHHECV0170.html',
      reload() {
        assert.equal(oldRead.detaching, true);
        reloaded = true;
      },
    },
  };
  const left = {
    document: document(), location: { href: origin + '/View/leftMenuS.html' },
    Page00: { funcLeft: { fn_runFileMDI() {} } },
  };
  const window = {
    location: { href: origin + '/index.jsp' },
    document: { querySelectorAll: () => [
      { id: 'LeftFrame', contentWindow: left }, { id: 'Eclass', contentWindow: eclass },
    ] },
    __knuPickEclassRead: oldRead,
  };
  const request = { op: 'open_menu', menu: '1000000086', frame: 'WHHECV0170',
    reuse_key: 'direct:0', tab_read_key: 'direct', await_tab: true, activate_tab: true };
  vm.runInNewContext(`(${source})(request)`, { window, request, URL });
  assert.equal(reloaded, true);
});

test('refreshes a reused Webcrea tab without reopening another tab or reading its old document', () => {
  const host = 'https://knuis-s.kongju.ac.kr';
  const opened = [];
  const refreshed = [];
  const tag = (id, contentWindow) => ({ id, contentWindow });
  const document = () => ({ querySelectorAll: () => [], getElementById: () => null });
  const tab = name => ({
    location: { href: host + '/View/' + name + '.html', reload: () => refreshed.push(name) },
    document: document(),
  });
  const timetable = tab('WHHSKV0580');
  const counseling = tab('WEESDV0050');
  const left = {
    location: { href: host + '/View/leftMenuS.html' }, document: document(),
    Page00: { funcLeft: { fn_runFileMDI: menu => opened.push(menu) } },
  };
  const window = {
    location: { href: host + '/index.jsp' },
    document: { querySelectorAll: () => [tag('LeftFrame', left), tag('first', timetable), tag('second', counseling)] },
  };
  const run = request => JSON.parse(vm.runInNewContext(`(${source})(request)`, { window, request, URL }));
  const timeRequest = { op: 'open_menu', menu: '1000000062', frame: 'WHHSKV0580', reuse_key: 'timetable:first' };
  const historyRequest = { op: 'open_menu', menu: '1000000249', frame: 'WEESDV0050', reuse_key: 'history:first' };

  assert.deepEqual(run(timeRequest), {});
  assert.deepEqual(run(historyRequest), {});
  assert.deepEqual(run(timeRequest), {});
  assert.deepEqual(refreshed, ['WHHSKV0580', 'WEESDV0050']);
  timetable.document = document();
  assert.equal(run(timeRequest).menu_opened, true);
  assert.deepEqual(run(historyRequest), {});
  counseling.document = document();
  assert.equal(run(historyRequest).menu_opened, true);
  assert.deepEqual(opened, []);
  assert.deepEqual(run({ ...historyRequest, reuse_key: 'history:next' }), {});
  assert.deepEqual(refreshed, ['WHHSKV0580', 'WEESDV0050', 'WEESDV0050']);
});

for (const [menu, frameId, path] of [
  ['1000000062', 'WHHSKV0580', '/View/HAKSA/HH/HHSK/WHHSKV0580.html'],
  ['1000000086', 'WHHECV0170', '/View/HAKSA/HE/HECV/WHHECV0170.html'],
]) {
  test(`portal menu ${frameId} waits for the actual frame after an early dispatch failure`, () => {
    const origin = 'https://knuis-s.kongju.ac.kr';
    let now = 0;
    let calls = 0;
    let tab = null;
    const left = {
      location: { href: origin + '/View/leftMenuS.html' },
      document: { querySelectorAll: () => [] },
      Page00: { funcLeft: { fn_runFileMDI(requestedMenu) {
        assert.equal(requestedMenu, menu);
        if (++calls === 1) throw new Error('Menu runtime has not initialized');
        tab = {
          id: frameId,
          contentWindow: { location: { href: 'about:blank' }, document: { querySelectorAll: () => [] } },
        };
      } } },
    };
    const window = {
      location: { href: origin + '/index.jsp' },
      document: {
        querySelectorAll: () => [{ id: 'LeftFrame', contentWindow: left }, ...(tab ? [tab] : [])],
        getElementById: id => id === frameId ? tab : null,
      },
    };
    const request = { op: 'open_menu', await_tab: true, menu, frame: frameId, reuse_key: 'portal-tab:1' };
    const run = () => JSON.parse(vm.runInNewContext(`(${source})(request)`, { window, request, URL, Date: { now: () => now } }));

    assert.deepEqual(run(), {});
    assert.deepEqual(run(), {});
    assert.equal(calls, 1);
    now = 2000;
    assert.deepEqual(run(), {});
    assert.equal(calls, 2);
    now = 4000;
    assert.deepEqual(run(), {});
    assert.equal(calls, 2);
    tab.contentWindow.location.href = origin + path;
    assert.equal(run().menu_opened, true);
    assert.equal(calls, 2);
  });
}

test('a stalled credits iframe with a network error reloads only its original school URL', () => {
  const origin = 'https://knuis-s.kongju.ac.kr';
  let reloads = 0;
  const url = origin + '/View/HAKSA/HH/HHJU/WHHJUV0910.html';
  const credits = {
    contentWindow: {location: {href: 'chrome-error://chromewebdata/'}, document: {querySelectorAll: () => []}},
    get src() { return url; },
    set src(value) { assert.equal(value, url); reloads++; },
  };
  const other = {
    contentWindow: {location: {href: 'about:blank'}, document: {querySelectorAll: () => []}},
    get src() { return origin + '/View/HAKSA/HH/HHSJ/WHHSJV0270.html'; },
    set src(_) { assert.fail('The grades tab must stay open'); },
  };
  const left = {
    location: {href: origin + '/View/MDI_S/leftMenuS.html'},
    document: {querySelectorAll: () => []},
    Page00: {funcLeft: {fn_runFileMDI() { assert.fail('The existing MDI tab already has a school URL'); }}},
  };
  const window = {
    location: {href: origin + '/index.jsp'},
    document: {querySelectorAll: () => [{id: 'LeftFrame', contentWindow: left}, credits, other]},
  };
  const request = {op: 'open_menu', menu: '1000000111', frame: 'WHHJUV0910',
    await_tab: true, reload_tab: true, reuse_key: 'credits:retry'};
  const run = () => JSON.parse(vm.runInNewContext(`(${source})(request)`, {window, request, URL}));
  assert.deepEqual(run(), {});
  assert.deepEqual(run(), {});
  assert.equal(reloads, 1);
  credits.contentWindow.location.href = url;
  assert.equal(run().menu_opened, true);
});

test('a selected semester can load from a blank default and captures only its own Webcrea response', () => {
  let year = 2026;
  let semester = '2';
  let searches = 0;
  const form = {
    GetValue: field => ({YYYY: year, SHTM: semester, STD_NO: 'student'})[field],
    SetValue: (field, value) => { assert.equal(field, 'YYYY'); year = Number(value); },
  };
  const grid = {
    arrData: { LTTM_CD: ['1교시'], MON: ['기본 수업'] },
    RecordCount() { return this.arrData?.LTTM_CD?.length || 0; },
  };
  const options = {
    querySelectorAll: () => [
      { getAttribute: () => '2', click: () => { semester = '2'; } },
      { getAttribute: () => '3', click: () => { semester = '3'; } },
    ],
  };
  const window = {
    location: { href: 'https://knuis-s.kongju.ac.kr/View/HAKSA/HH/HHSK/WHHSKV0580.html' },
    document: {
      readyState: 'complete',
      querySelectorAll: () => [],
      getElementById: id => id === 'F_TOPMENU.BTN_SRCH' ? { disabled: false } : options,
    },
    L_YYYY: 2026,
    L_SHTM: '2',
    FuncPage00_G1_OnQUERY() { window.selectedResponse = window.FuncPage00_G1_OnPOSTQUERY; },
    FuncPage00_G1_OnPOSTQUERY(response) { grid.arrData = response.dataset; },
    Webcrea: { GetObjectById: id => id === 'F_SRCH' ? form : grid },
    Page00: { F_TOPMENU: { BTN_SRCH: { OnCLICK: () => {
      searches++;
      window.L_YYYY = year;
      window.L_SHTM = semester;
      window.FuncPage00_G1_OnQUERY();
    } } } },
  };
  const defaultResponse = window.FuncPage00_G1_OnPOSTQUERY;
  const base = { kind: 1, frame: 'WHHSKV0580', student_id: 'student', specs: { TIMETABLE_DAYS: [['MON', '월요일']] } };
  const run = request => JSON.parse(vm.runInNewContext(`(${source})(request)`, { window, request, URL }));

  const current = run({ ...base, op: 'snapshot' });
  assert.deepEqual(current.data[0].term, { year: 2026, semester: 2 });
  assert.deepEqual(current.data[0].rows[1], ['1교시', '기본 수업']);
  const currentRegular = { ...base, op: 'snapshot', current_regular_term: {year: 2026, semester: 2}, reuse_key: 'default' };
  assert.equal(run(currentRegular).success, true);
  semester = '4';
  window.L_SHTM = semester;
  assert.deepEqual(run(currentRegular).data[0].term, {year: 2026, semester: 4});
  assert.equal(searches, 0);
  semester = '1';
  window.L_SHTM = semester;
  assert.deepEqual(run(currentRegular), {progress: 1});
  assert.equal(semester, '2');
  window.selectedResponse({status: 200, dataset: {LTTM_CD: ['1교시'], MON: ['2학기 수업']}});
  assert.deepEqual(run(currentRegular).data[0].rows[1], ['1교시', '2학기 수업']);
  assert.equal(searches, 1);
  year = 0;
  semester = '';
  window.L_YYYY = year;
  window.L_SHTM = semester;
  assert.deepEqual(run({ ...base, op: 'snapshot' }), {});
  const selected = { ...base, op: 'timetable_term', reuse_key: 'lookup', term: { year: 2025, semester: 3 } };
  assert.deepEqual(run({ ...selected, term: { year: 2025, semester: 5 } }), { invalid_timetable_term: true });
  assert.deepEqual(run({ ...selected, student_id: 'another-student' }), {});
  assert.deepEqual(run(selected), {progress: 1});
  defaultResponse({status: 200, dataset: {LTTM_CD: ['1교시'], MON: ['기본 수업']}});
  assert.deepEqual(run(selected), {progress: 1});
  assert.equal(searches, 2);
  assert.equal(year, 2025);
  assert.equal(semester, '3');

  window.selectedResponse({status: 200, dataset: {}});
  const result = run(selected);
  assert.equal(result.success, true);
  assert.deepEqual(result.data[0].term, selected.term);
  assert.deepEqual(result.data[0].rows, [['교시', '월요일']]);
  assert.equal(window.FuncPage00_G1_OnPOSTQUERY, defaultResponse);
  const retry = { ...selected, reuse_key: 'retry' };
  assert.deepEqual(run(retry), {progress: 1});
  window.selectedResponse({status: 500, dataset: {}});
  assert.deepEqual(run(retry), {retry_tab: true});
});

test('reusing the E-Class tab discards a finished read before starting a fresh one', () => {
  const host = 'https://knuis-s.kongju.ac.kr';
  let activations = 0;
  let reloads = 0;
  const emptyDocument = { querySelectorAll: () => [], getElementById: () => null };
  const eclass = {
    location: { href: host + '/View/HAKSA/HE/HECV/WHHECV0170.html', reload: () => reloads++ },
    document: emptyDocument,
    __knuEclassBoards: { done: true, snapshot: { courses: { old: {} } } },
  };
  const nav = {
    location: { href: host + '/View/leftMenuS.html' }, document: emptyDocument,
    Page00: { funcLeft: { fn_runFileMDI: () => activations++ } },
  };
  const window = {
    location: { href: host + '/index.jsp' }, document: { querySelectorAll: () => [
      { id: 'LeftFrame', contentWindow: nav }, { id: 'Eclass', contentWindow: eclass },
    ] },
  };
  const run = reuse_key => JSON.parse(vm.runInNewContext(`(${source})(request)`, {
    window, URL,
    request: { op: 'open_menu', menu: '1000000086', frame: 'WHHECV0170', reuse_key,
      activate_tab: true, reuse_eclass_reader: true },
  }));
  assert.equal(run('eclass:second').frame_reused, true);
  assert.equal(eclass.__knuEclassBoards, undefined);
  assert.equal(activations, 1);
  assert.equal(reloads, 0);

  eclass.__knuEclassBoards = { done: false };
  assert.deepEqual(run('eclass:unfinished_previous'), {});
  assert.equal(reloads, 1);
});

test('the all-semesters search waits for the loaded iframe, Webcrea grid and option', () => {
  let queries = 0;
  let grid = null;
  let student = '';
  const select = { value: 'current', options: [], dispatchEvent() {} };
  const window = {
    location: { href: 'https://knuis-s.kongju.ac.kr/View/WHHSJV0270.html' },
    Page00: { F_TOPMENU: { BTN_SRCH: { OnCLICK() { assert.equal(select.value, 'all'); queries++; } } } },
    Webcrea: { GetObjectById: id => id === 'G1' ? grid : null },
    _my_Page00_F_SRCH1: { GetValue: () => student },
    FuncPage00_G1_OnPOSTQUERY() { grid.arrData = {SUBJ_NM: ['전체 학기']}; },
    FuncPage00_G2_OnPOSTQUERY() {},
    FuncPage00_G3_OnPOSTQUERY() {},
    Event: class {},
    document: {
      readyState: 'loading',
      querySelectorAll: selector => selector === 'select' ? [select] : [],
      getElementById: () => null,
    },
  };
  const request = { op: 'search_all', kind: 3, frame: 'WHHSJV0270', student_id: 'student',
    specs: {CUMULATIVE_G1_SPEC: [['과목명', 'SUBJ_NM', false]]} };
  const run = () => JSON.parse(vm.runInNewContext(`(${source})(request)`, { window, request, URL }));
  assert.deepEqual(run(), {});
  window.document.readyState = 'complete';
  assert.deepEqual(run(), {});
  grid = {arrData: {SUBJ_NM: ['기존 학기']}};
  student = 'student';
  assert.deepEqual(run(), {});
  select.options.push({ value: 'all', text: '전체' });
  assert.deepEqual(run(), {progress: 1});
  assert.deepEqual(run(), {progress: 1});
  window.FuncPage00_G1_OnPOSTQUERY({status: 200}, grid, false);
  assert.deepEqual(run(), {progress: 2});
  window.FuncPage00_G2_OnPOSTQUERY({status: 200}, null, false);
  assert.deepEqual(run(), {progress: 3});
  window.FuncPage00_G3_OnPOSTQUERY({status: 200}, null, false);
  assert.deepEqual(run().data.grids.G1.rows, [['전체 학기']]);
  assert.equal(queries, 1);
});

test('the portal Webcrea semester control can select the empty code for all semesters', () => {
  let code = '02';
  let searches = 0;
  const semester = { value: '2학기', getAttribute: () => code };
  const all = {
    getAttribute: name => name === 'svalue' ? '전체' : '',
    click() { code = ''; semester.value = '전체'; },
  };
  const window = {
    location: { href: 'https://knuis-s.kongju.ac.kr/View/WHHSJV0270.html' },
    Page00: { F_TOPMENU: { BTN_SRCH: { OnCLICK() { assert.equal(code, ''); searches++; } } } },
    Webcrea: { GetObjectById: id => id === 'G1' ? {} : null },
    _my_Page00_F_SRCH1: { GetValue: () => 'student' },
    FuncPage00_G1_OnPOSTQUERY() {},
    FuncPage00_G2_OnPOSTQUERY() {},
    FuncPage00_G3_OnPOSTQUERY() {},
    document: {
      readyState: 'complete',
      querySelectorAll: () => [],
      getElementById: id => id === '_my_selectbox_items_F_SRCH1.S_SHTM' ? { querySelectorAll: () => [all] }
        : id === 'F_SRCH1.S_SHTM' ? semester : null,
    },
  };
  const request = { op: 'search_all', frame: 'WHHSJV0270', student_id: 'student' };
  const result = JSON.parse(vm.runInNewContext(`(${source})(request)`, { window, request, URL }));
  assert.equal(result.progress, 1);
  assert.equal(searches, 1);
});

function loginPage(host) {
  const id = { value: '', dispatchEvent() {} };
  const password = { value: '', dispatchEvent() {} };
  let submitted = 0;
  const submit = { click() { submitted++; } };
  const elements = new Map([
    ['input[id="frmIlban.sg_uid"]', id], ['input[id="frmIlban.sg_pwd"]', password],
    ['input[id="frmIlban.pb_i_login"]', submit],
  ]);
  const window = {
    location: { href: `https://${host}/login` }, Event: class {},
    document: { querySelectorAll: () => [], querySelector: selector => elements.get(selector) },
  };
  function run(request) {
    return JSON.parse(vm.runInNewContext(`(${source})(request)`, { window, request, URL }));
  }
  return { id, password, window, run, submissions: () => submitted };
}

for (const host of ['portal.kongju.ac.kr', 'login.kongju.ac.kr']) {
  test(`school login works after redirect to ${host}`, () => {
    const page = loginPage(host);
    const result = page.run({ op: 'login', student_id: '20990001', password: 'fixture-only' });
    assert.equal(result.login_submitted, true);
    assert.equal(page.id.value, '20990001');
    assert.equal(page.password.value, 'fixture-only');
    assert.equal(page.submissions(), 1);
  });
}

for (const host of ['portal.kongju.ac.kr.evil.example', 'unrelated.kongju.ac.kr']) {
  test(`credentials are never filled on ${host}`, () => {
    const page = loginPage(host);
    const result = page.run({ op: 'login', student_id: '20990001', password: 'fixture-only' });
    assert.equal(result.login_submitted, undefined);
    assert.equal(page.id.value, '');
    assert.equal(page.password.value, '');
    assert.equal(page.submissions(), 0);
  });
}

test('credentials containing source-like text remain literal form values', () => {
  const page = loginPage('login.kongju.ac.kr');
  const value = '"; globalThis.injected = true; //';
  page.run({ op: 'login', student_id: '20990001', password: value });
  assert.equal(page.password.value, value);
  assert.equal(page.submissions(), 1);
});

test('Webcrea internal controls are synchronized before login', () => {
  const page = loginPage('login.kongju.ac.kr');
  const controls = new Map();
  for (const id of ['frmIlban.sg_uid', 'frmIlban.sg_pwd']) {
    let value = '';
    controls.set(id, { GetValue: () => value, SetValue: next => { value = next; } });
  }
  page.window.Webcrea = { GetObjectById: id => controls.get(id) };
  const result = page.run({ op: 'login', student_id: '20990001', password: 'fixture-only' });
  assert.equal(result.runtime_was_synced, false);
  assert.equal(controls.get('frmIlban.sg_uid').GetValue(), '20990001');
  assert.equal(controls.get('frmIlban.sg_pwd').GetValue(), 'fixture-only');
  assert.equal(page.submissions(), 1);
});

test('a mismatched runtime password is never submitted', () => {
  const page = loginPage('login.kongju.ac.kr');
  page.window.Webcrea = { GetObjectById: () => ({ GetValue: () => '' }) };
  const result = page.run({ op: 'login', student_id: '20990001', password: 'fixture-only' });
  assert.equal(result.login_value_mismatch, true);
  assert.equal(page.submissions(), 0);
});

test('an expired session without a supplied password never submits an empty login', () => {
  const page = loginPage('login.kongju.ac.kr');
  assert.equal(page.run({ op: 'login', student_id: '20990001' }).login_ready, true);
  assert.equal(page.submissions(), 0);
  assert.equal(page.password.value, '');
});

function eclassFixture({ boardOnly = false, ownedPosts = false, stalledReportRow = -1, legacyEntries = false } = {}) {
  const grids = new Map();
  const selection = [];
  const actions = [];
  const controls = new Map([
    ['F5.BTN7', { value: '질의사항등록', click: () => actions.push('question') }],
    ['F5.BTN8', { value: '게시판등록', click: () => actions.push('board') }],
  ]);
  const submissionCell = {
    closest: () => ({ querySelector: () => ({ textContent: '1' }) }),
    getAttribute: () => '제출',
  };
  let selected = -1;
  let reportRow = -1;
  const reloadedGrids = [];
  const rows = {
    SUBJ_CD: ['101', '101', '102', '103'],
    SUBJ_NM: ['테스트 교과목', '테스트 교과목', '다른 교과목', '과거 강의'],
    DECS_NO: ['01', '02', '01', '01'],
  };
  grids.set('G1', {
    arrData: rows,
    _Set_RowNo(row) { selected = row; },
    GetValue(column) { return rows[column][selected]; },
  });
  for (const name of ['G2', 'G3', 'G4', 'G5']) {
    grids.set(name, { MSVDataParser(data) { this.arrData = data; } });
  }
  for (const name of ['G4', 'G5']) {
    Object.assign(grids.get(name), {
      _Set_RowNo(row) { this.row = row; },
      GetValue(column) { return this.arrData[column][this.row]; },
    });
  }
  Object.assign(grids.get('G3'), {
    _Set_RowNo(row) { reportRow = row; },
    GetValue(column) { return this.arrData[column][reportRow]; },
  });
  class UploadInput {
    type = 'file';
    click() { actions.push('file-chooser'); }
    dispatchEvent(event) {
      actions.push(event.type + ':' + this.files[0].name + ':' + this.files[0].size);
    }
  }
  class UploadTransfer {
    files = [];
    items = { add: file => this.files.push(file) };
  }
  const window = {
    location: { href: 'https://knuis-s.kongju.ac.kr/View/HAKSA/HE/HECV/WHHECV0170.html?v=3' },
    document: {
      readyState: 'complete',
      getElementById: id => controls.get(id),
      querySelectorAll: selector => selector === 'td[orgid="SUBMIT"]' ? [submissionCell] : [],
    },
    setTimeout: (callback, ms) => setTimeout(callback, stalledReportRow >= 0 && ms === 8000 ? 1 : ms), clearTimeout,
    L_USER_ID: '20990001', L_YYYY: 2026, L_SHTM: '2',
    Webcrea: { GetObjectById: name => grids.get(name), CreateObject: () => new UploadInput(), GetEventNode() {} },
    Master00: { commFunc: { fn_MsgBox() {} } },
    HTMLInputElement: UploadInput, DataTransfer: UploadTransfer, File, Event,
    fetch: async () => ({
      ok: true, headers: new Headers({ 'X-KNU-PICK-Local-File': '1' }),
      blob: async () => new Blob(['data']),
    }),
    G_CURRENT_DATE: '20261118',
    Page00: {
      G4: {
        Data: { OnCLICK() {} },
        UPT_YN: { OnCLICK: (_, grid) => actions.push('edit-question:' + grid.GetValue('QST_NO')) },
        QST_TTL: { OnCLICK: (_, grid) => actions.push('read-question:' + grid.GetValue('QST_NO')) },
      },
      G5: { Data: { OnCLICK() {} }, NOTFY_TTL: { OnCLICK: (_, grid) => actions.push('edit-board:' + grid.GetValue('NOTFY_NO')) } },
      G3: {
      Data: { OnCLICK: grid => actions.push('report-row-' + grid.GetValue('RPDC_NO')) },
      SUBMIT: { OnCLICK: () => window.Webcrea.CreateObject('upload file').click() },
    }, G1: { Data: { OnCLICK() {
      selection.push(selected);
      window.L_SUBJ_CD = rows.SUBJ_CD[selected];
      window.L_DECS_NO = rows.DECS_NO[selected];
      const data = { SUBJ_CD: [rows.SUBJ_CD[selected]], DECS_NO: [rows.DECS_NO[selected]] };
      if (boardOnly) {
        queueMicrotask(() => grids.get('G5').MSVDataParser({
          ...data, NOTFY_NO: ['42'], NOTFY_TTL: ['새 게시물'], NOTFY_CTNT: ['본문'],
        }));
        return;
      }
      const report = { ...data, RPDC_NO: ['1'], RPDC_TTL: ['리포트 제목'], RPDC_CTNT: ['리포트 본문'],
        SUBMT_YN: ['N'], SUBMIT: ['제출'], CLSE_DTTM: ['2026-12-05'], SUBMT_DTTM: [''] };
      if (ownedPosts) {
        const ownership = { SUBJ_CD: [...data.SUBJ_CD, ...data.SUBJ_CD], DECS_NO: [...data.DECS_NO, ...data.DECS_NO],
          IPTR_ID: ['20990001', '20990002'] };
        grids.get('G4').MSVDataParser({ ...ownership, QST_NO: ['7', '8'], QST_TTL: ['내 질의', '다른 질의'],
          UPT_YN: ['수정', ''], ANS_CNT: ['2', '1'] });
        grids.get('G5').MSVDataParser({ ...ownership, NOTFY_NO: ['7', '8'], NOTFY_TTL: ['내 글', '다른 글'] });
        grids.get('G2').MSVDataParser({ SUBJ_CD: [] });
        grids.get('G3').MSVDataParser(report);
        return;
      }
      for (const name of ['G2', 'G4', 'G5']) grids.get(name).MSVDataParser({ SUBJ_CD: [] });
      // A late response from the other section cannot satisfy this query.
      if (selected === 1) grids.get('G3').MSVDataParser({ ...report, DECS_NO: ['01'], RPDC_TTL: ['다른 분반 글'] });
      if (selected !== stalledReportRow) queueMicrotask(() => grids.get('G3').MSVDataParser(report));
    } } } },
  };
  window.location.reload = () => {
    const old = grids.get('G3');
    reloadedGrids.push(old);
    grids.set('G3', { ...old, arrData: undefined });
    window.document = { ...window.document };
  };
  function run(student = '20990001', override = {}) {
    const request = { op: 'eclass_boards', student_id: student, courses: [
      { course_id: 8, course_name: '테스트 교과목 02분반', term: '2026년 2학기' },
      { course_id: 9, course_name: '테스트 교과목 03분반', term: '2026년 2학기' },
      { course_id: 10, course_name: '다른 교과목 01분반', term: '2026년 2학기' },
      { course_id: 11, course_name: '[취업지원실] 특강', term: '2026년 2학기' },
      { course_id: 12, course_name: '과거 강의 01분반', term: '2026년 1학기' },
    ], ...override };
    const polyfill = legacyEntries ? 'Array.prototype.entries = Array.prototype.values;\n' : '';
    return JSON.parse(vm.runInNewContext(polyfill + '(' + source + ')(request)', { window, request, URL }));
  }
  const action = (action, report_id, course_name = '테스트 교과목 02분반', override = {}) =>
    run(undefined, { op: 'eclass_action', action, report_id, course: { course_name, term: '2026년 2학기' },
      upload: { path: '/View/HAKSA/HE/HECV/__knupick_report_' + '5'.repeat(32), size: 4, name: 'answer.txt', type: 'text/plain' },
      replacing: false, previous_submitted_at: '', ...override });
  function reportResponse(submittedAt, section = '02') {
    window.Master00.commFunc.fn_MsgBox('확인', 'OK', '', 'Message.InsCmpt');
    const grid = grids.get('G3');
    grid.MSVDataParser({ ...grid.arrData, DECS_NO: [section], SUBMT_YN: ['Y'], SUBMT_DTTM: [submittedAt] });
  }
  return { run, action, selection, actions, reportResponse, window, reloadedGrids, reload: window.location.reload };
}

test('e-class selects only matching term, name, and section and waits for all four boards', async () => {
  const page = eclassFixture();
  assert.deepEqual(page.run(), { working: true });
  await new Promise(resolve => setImmediate(resolve));
  const actual = page.run();
  assert.equal(actual.success, true);
  assert.deepEqual(page.selection, [1, 2]);
  assert.deepEqual(Object.keys(actual.data.courses), ['8', '10']);
  assert.deepEqual(Object.keys(actual.data.courses[8]), ['Board', 'LectureNotes', 'Questions', 'Reports']);
  assert.deepEqual(actual.data.courses[8].LectureNotes, []);
  assert.equal(actual.data.courses[8].Reports[0].title, '리포트 제목');
  assert.equal(actual.data.courses[8].Reports[0].body, '리포트 본문');
  assert.equal(actual.data.courses[8].Reports[0].submission, 'N');
});

test('e-class does not query a course for a different signed-in school account', () => {
  const page = eclassFixture();
  assert.deepEqual(page.run('20990002'), { error: 'account_mismatch' });
  assert.deepEqual(page.selection, []);
});

test('E-Class waits until the frame is fully loaded before selecting a course', async () => {
  const page = eclassFixture();
  const options = { tab_read_key: 'frame-wait' };
  page.window.document.readyState = 'loading';
  assert.deepEqual(page.run(undefined, options), { waiting_for: 'eclass_frame' });
  assert.deepEqual(page.selection, []);
  page.window.document.readyState = 'complete';
  assert.equal(page.run(undefined, options).working, true);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(page.run(undefined, options).success, true);
});

test('E-Class preserves loaded courses and requests a tab reopen for a stalled course', async () => {
  const page = eclassFixture({ stalledReportRow: 0, legacyEntries: true });
  const options = { category: 'Reports', tab_read_key: 'refresh-1', courses: [
    { course_id: 8, course_name: '테스트 교과목 02분반', term: '2026년 2학기' },
    { course_id: 13, course_name: '테스트 교과목 01분반', term: '2026년 2학기' },
    { course_id: 10, course_name: '다른 교과목 01분반', term: '2026년 2학기' },
  ] };
  assert.deepEqual(page.run(undefined, options), { working: true, progress: 0 });
  await new Promise(resolve => setTimeout(resolve, 15));
  assert.deepEqual(page.selection, [1, 0]);
  const partial = page.run(undefined, options);
  assert.equal(partial.progress, 1);
  assert.equal(partial.retry_tab, true);
  assert.deepEqual(Object.keys(partial.data.courses), ['8']);
  assert.equal(page.reloadedGrids.length, 0);
  page.reload();
  assert.equal(page.run(undefined, options).working, true);

  await new Promise(resolve => setTimeout(resolve, 15));
  assert.deepEqual(page.selection, [1, 0, 0]);
  const skipped = page.run(undefined, options);
  assert.equal(skipped.progress, 2);
  assert.equal(skipped.retry_tab, true);
  page.reload();
  assert.equal(page.run(undefined, options).working, true);
  for (const old of page.reloadedGrids) old.MSVDataParser({ SUBJ_CD: [] });
  await new Promise(resolve => setImmediate(resolve));
  const result = page.run(undefined, options);
  assert.equal(result.success, true);
  assert.equal(result.data.incomplete, true);
  assert.equal(result.skipped, 1);
  assert.deepEqual(page.selection, [1, 0, 0, 2]);
  assert.deepEqual(Object.keys(result.data.courses), ['8', '10']);
  assert.equal(result.data.courses[8].Reports.length, 1);
  assert.equal(result.data.courses[10].Reports.length, 1);
});

test('the portal answer count is captured only for the signed-in student’s own questions', async () => {
  const page = eclassFixture({ ownedPosts: true });
  assert.deepEqual(page.run(), { working: true });
  await new Promise(resolve => setImmediate(resolve));
  const questions = page.run().data.courses[8].Questions;
  assert.equal(questions[0].answer_count, 2);
  assert.equal(questions[1].answer_count, undefined);
});

test('reply lookup opens the exact owned question using the school reading control', async () => {
  const page = eclassFixture({ ownedPosts: true });
  const read = page.action.bind(null, 'ReadQuestion', null, undefined);
  const request = { year: 2026, semester: 2, post_id: '7' };
  assert.deepEqual(read(request), { working: true });
  await new Promise(resolve => setTimeout(resolve, 10));
  assert.deepEqual(read(request), {
    working: false, popup_requested: true,
    target: { year: 2026, semester: 2, code: '101', section: '02', post_id: '7', answer_count: 2 },
  });
  assert.deepEqual(page.actions, ['read-question:7']);

  const other = eclassFixture({ ownedPosts: true });
  const otherRequest = { ...request, post_id: '8' };
  other.action('ReadQuestion', null, undefined, otherRequest);
  await new Promise(resolve => setTimeout(resolve, 10));
  assert.equal(other.action('ReadQuestion', null, undefined, otherRequest).error, 'post_unavailable');
  assert.deepEqual(other.actions, []);
});

test('reply lookup waits for the detailed answer grid and ignores a different question', () => {
  const rows = {
    ANS_NO: ['91', '92'], QST_NO: ['7', '7'], SUBJ_CD: ['101', '101'], DECS_NO: ['02', '02'],
    ANS_CTNT: [' 첫 번째 본문 ', '두 번째 본문'], NM: ['담당 교원', '조교'], INPT_DTTM: ['2026-11-22', '2026-11-23'],
  };
  const window = {
    location: { href: 'https://knuis-s.kongju.ac.kr/View/HAKSA/HE/HECV/WHHECV0110.html' },
    document: { querySelectorAll: () => [] },
    P_YYYY: '2026', P_SHTM: '2', P_SUBJ_CD: '101', P_DECS_NO: '2', P_QST_NO: '7',
    Webcrea: { GetObjectById: name => name === 'G1' ? { arrData: rows } : undefined },
  };
  const request = { op: 'eclass_question_replies',
    target: { year: 2026, semester: 2, code: '101', section: '02', post_id: '7', answer_count: 2 } };
  const run = () => JSON.parse(vm.runInNewContext('(' + source + ')(request)', { window, request, URL }));
  assert.deepEqual(run(), {});
  window.rowCnt = '총2건';
  assert.deepEqual(run(), { success: true, replies: [
    { id: '91', body: '첫 번째 본문', author: '담당 교원', date: '2026-11-22' },
    { id: '92', body: '두 번째 본문', author: '조교', date: '2026-11-23' },
  ] });
  rows.QST_NO[1] = '8';
  assert.equal(run().error, 'replies_unavailable');
  rows.QST_NO[1] = '7';
  window.P_QST_NO = '8';
  assert.equal(run().error, 'replies_unavailable');
});

test('a scoped post-list refresh finishes without waiting for other boards', async () => {
  const page = eclassFixture({ boardOnly: true });
  const scope = {
    category: 'Board',
    courses: [{ course_id: 8, course_name: '테스트 교과목 02분반', term: '2026년 2학기' }],
  };
  assert.deepEqual(page.run(undefined, scope), { working: true });
  await new Promise(resolve => setImmediate(resolve));
  const result = page.run(undefined, scope);
  assert.equal(result.success, true);
  assert.equal(result.data.incomplete, true);
  assert.deepEqual(page.selection, [1]);
  assert.deepEqual(Object.keys(result.data.courses[8]), ['Board']);
  assert.equal(result.data.courses[8].Board[0].id, '42');
});

test('write actions open only the selected course form and do so once', () => {
  for (const [action, event] of [['Question', 'question'], ['BoardPost', 'board']]) {
    const page = eclassFixture();
    assert.equal(page.action(action).popup_requested, true);
    assert.equal(page.action(action).popup_requested, true);
    assert.deepEqual(page.selection, [1]);
    assert.deepEqual(page.actions, [event]);
  }
  const page = eclassFixture();
  assert.equal(page.action('BoardPost', null, '테스트 교과목 03분반').error, 'wrong_course');
  assert.deepEqual(page.actions, []);
});

test('existing post actions use the school edit control only for the signed-in author and exact row', async () => {
  for (const [action, event] of [['Question', 'edit-question:7'], ['BoardPost', 'edit-board:7']]) {
    const own = eclassFixture({ ownedPosts: true }), others = eclassFixture({ ownedPosts: true });
    own.action(action, null, undefined, { post_id: '7' });
    others.action(action, null, undefined, { post_id: '8' });
    await new Promise(resolve => setTimeout(resolve, 10));
    assert.equal(own.action(action, null, undefined, { post_id: '7' }).popup_requested, true);
    assert.deepEqual(own.actions, [event]);
    assert.equal(others.action(action, null, undefined, { post_id: '8' }).error, 'post_unavailable');
    assert.deepEqual(others.actions, []);
  }
});

test('synced board rows carry editability without exposing student identifiers', async () => {
  const page = eclassFixture({ ownedPosts: true });
  page.run();
  await new Promise(resolve => setImmediate(resolve));
  const result = page.run();
  for (const category of ['Board', 'Questions']) {
    assert.deepEqual(result.data.courses[8][category].map(post => post.can_edit), [true, false]);
  }
  assert.doesNotMatch(JSON.stringify(result), /2099000[12]/);
});

test('background report uses a single file, waits for the fresh school receipt and never opens a school picker', async () => {
  const page = eclassFixture();
  assert.equal(page.action('Report', '1').working, true);
  await new Promise(resolve => setTimeout(resolve, 10));
  assert.equal(page.action('Report', '1').report_status, 'uploading');
  assert.deepEqual(page.actions, ['report-row-1', 'change:answer.txt:4']);
  page.reportResponse('2026-11-18 22:00:00', '01');
  assert.equal(page.action('Report', '1').report_status, 'checking');
  page.reportResponse('2026-11-18 22:00:00');
  assert.equal(page.action('Report', '1').report_status, 'sent');
  assert.equal(page.action('Report', '1').submitted_at, '2026-11-18 22:00:00');
  assert.deepEqual(page.actions, ['report-row-1', 'change:answer.txt:4']);
});

test('a missing report and a closed deadline do not expose a submission control', async () => {
  const missing = eclassFixture(), closed = eclassFixture();
  closed.window.G_CURRENT_DATE = '20261206';
  missing.action('Report', '99');
  closed.action('Report', '1');
  await new Promise(resolve => setTimeout(resolve, 10));
  assert.equal(missing.action('Report', '99').error, 'report_unavailable');
  assert.equal(closed.action('Report', '1').error, 'report_unavailable');
  assert.deepEqual(missing.actions, []);
  assert.deepEqual(closed.actions, []);
});

test('background report refuses to overwrite a changed submission or pass an untrusted file response', async () => {
  const changed = eclassFixture(), staleReceipt = eclassFixture(), localFile = eclassFixture();
  localFile.window.fetch = async () => ({ ok: true, headers: new Headers() });
  changed.action('Report', '1', undefined, { replacing: true });
  staleReceipt.action('Report', '1', undefined, { previous_submitted_at: '2026-11-18 20:00:00' });
  localFile.action('Report', '1');
  await new Promise(resolve => setTimeout(resolve, 10));
  assert.equal(changed.action('Report', '1').error, 'report_status_changed');
  assert.equal(staleReceipt.action('Report', '1').error, 'report_status_changed');
  assert.equal(localFile.action('Report', '1').error, 'invalid_report_file');
  assert.deepEqual(changed.actions, []);
  assert.deepEqual(staleReceipt.actions, []);
  assert.deepEqual(localFile.actions, []);
});

function writerFixture(action, schoolResponse = ' 자료가 저장 되었습니다.', assignedNo = null, existingNo = null) {
  const question = action === 'Question';
  const titleField = question ? 'QST_TTL' : 'NOTFY_TTL';
  const bodyField = question ? 'QST_CTNT' : 'NOTFY_CTNT';
  const file = question ? 'WHHECV0090' : 'WHHECV0130';
  const fields = new Map([['YYYY', '2026'], ['SHTM', '2'], ['SUBJ_CD', '101'], ['DECS_NO', '02']]);
  const messages = [];
  const writes = [];
  const scope = { GetValue: key => fields.get(key) };
  const controls = { GetValue: scope.GetValue, SetValue: (key, value) => fields.set(key, value) };
  const numberField = question ? 'QST_NO' : 'NOTFY_NO';
  if (existingNo) fields.set(numberField, existingNo);
  class UploadInput {
    type = 'file';
    click() { throw Error('unexpected chooser'); }
    dispatchEvent() {
      fields.set('REAL_FILE_NM', this.files[0].name);
      window.L_UPLOAD_DIV = 1;
    }
  }
  class DataTransfer {
    files = [];
    items = { add: file => this.files.push(file) };
  }
  const window = {
    location: { href: 'https://knuis-s.kongju.ac.kr/View/HAKSA/HE/HECV/' + file + '.html?v=5' },
    document: { querySelectorAll: () => [], getElementById: id => ({
      'F_TOPMENU.BTN_SAVE': save, 'F_TOPMENU.BTN_DEL': remove, 'BTN.APPEND_BTN': attach,
    })[id] },
    P_DIV: existingNo ? 1 : 2,
    Webcrea: { GetObjectById: id => id === 'F_SRCH' ? scope : controls, CreateObject: () => new UploadInput(), GetEventNode() {} },
    Master00: { commFunc: { fn_MsgBox: (...args) => messages.push(args) },
      commFile: { fn_fileAttach: () => window.Webcrea.CreateObject('upload file').click() } },
    HTMLInputElement: UploadInput, DataTransfer, File, Event, setTimeout,
    fetch: async () => ({ ok: true, headers: new Headers({ 'X-KNU-PICK-Local-File': '1' }),
      blob: async () => new Blob(['data']) }),
    Page00: { funcMain: { fn_msgboxReturn(choice) {
      writes.push([choice, fields.get(titleField), fields.get(bodyField)]);
      if (assignedNo != null) fields.set(numberField, assignedNo);
      if (schoolResponse) window.Master00.commFunc.fn_MsgBox('확인', 'OK', schoolResponse);
    } } },
  };
  const save = { value: '저장', click() {
    window.g_MSGBOX_INDEX = question ? 'F_TOPMENU.BTN_SAVE' : 'BTN_SAVE';
    window.Master00.commFunc.fn_MsgBox('확인', 'YESNO', '자료를 저장 하시겠습니까?');
  } };
  const remove = { value: '삭제', click() {
    window.g_MSGBOX_INDEX = 'F_TOPMENU.BTN_DEL';
    window.Master00.commFunc.fn_MsgBox('확인', 'YESNO', question ? '삭제 처리 하시겠습니까?' : '자료를 삭제 하시겠습니까?');
  } };
  const attach = { value: '첨부', click() {
    window.g_MSGBOX_INDEX = question ? 'BTN.APPEND_BTN' : 'APPEND_BTN';
    window.Master00.commFunc.fn_MsgBox('확인', 'YESNO', '첨부파일을 삭제하시겠습니까?');
  } };
  function run(override = {}) {
    const request = { op: 'eclass_write', action, year: 2026, semester: 2, code: '101', section: '02',
      title: '테스트 제목', body: '첫 줄\n둘째 줄', ...override };
    return JSON.parse(vm.runInNewContext('(' + source + ')(request)', { window, request, URL }));
  }
  return { run, writes, messages, window, fields };
}

for (const action of ['Question', 'BoardPost']) {
  test(action + ' edit and delete validate the exact post before invoking the native confirm once', () => {
    const edit = writerFixture(action, undefined, null, '12');
    assert.equal(edit.run({ post_id: '13', prepare_only: true }).write_status, 'wrong_course');
    assert.equal(edit.run({ post_id: '12', prepare_only: true }).write_status, 'ready');
    assert.deepEqual(edit.writes, []);
    assert.deepEqual(edit.run({ post_id: '12' }), { post_id: '12', write_status: 'sent' });
    edit.run({ post_id: '12' });
    assert.equal(edit.writes.length, 1);

    const remove = writerFixture(action, '자료가 삭제 되었습니다.', null, '12');
    const deletion = { post_id: '12', operation: 'Delete' };
    assert.equal(remove.run({ ...deletion, prepare_only: true }).write_status, 'ready');
    assert.deepEqual(remove.writes, []);
    assert.equal(remove.run(deletion).write_status, 'sent');
    remove.run(deletion);
    assert.equal(remove.writes.length, 1);
  });

  test(action + ' attaches the selected file before saving and can remove an existing attachment', async () => {
    const writer = writerFixture(action, undefined, '57');
    const upload = { path: '/View/HAKSA/HE/HECV/__knupick_report_' + '5'.repeat(32), size: 4, name: 'file.txt', type: 'text/plain' };
    assert.equal(writer.run({ upload, prepare_only: true }).write_status, 'ready');
    assert.equal(writer.run({ upload }).write_status, 'attaching');
    await new Promise(resolve => setTimeout(resolve, 10));
    assert.deepEqual(writer.run({ upload }), { write_status: 'sent', post_id: '57' });
    assert.equal(writer.fields.get('REAL_FILE_NM'), 'file.txt');
    assert.equal(writer.writes.length, 1);

    const clear = writerFixture(action, null, null, '57');
    clear.fields.set('REAL_FILE_NM', 'file.txt');
    assert.equal(clear.run({ post_id: '57', operation: 'RemoveAttachment' }).write_status, 'awaiting_school');
    assert.equal(clear.writes.length, 1);
  });
}

for (const action of ['Question', 'BoardPost']) {
  test(action + ' sends the exact editor text to the native portal action once and waits for success', () => {
    const form = writerFixture(action, undefined, '57');
    assert.deepEqual(form.run(), { write_status: 'sent', post_id: '57' });
    assert.deepEqual(form.run(), { write_status: 'sent', post_id: '57' });
    assert.deepEqual(form.writes, [['YES', '테스트 제목', '첫 줄\n둘째 줄']]);
    assert.deepEqual(form.messages, []);
  });
}

test('school error or missing acknowledgement is distinct from success and is never retried', () => {
  const rejected = writerFixture('Question', '저장 중 오류가 발생하였습니다.');
  const unknown = writerFixture('BoardPost', null);
  assert.equal(rejected.run().write_status, 'school_error');
  assert.equal(unknown.run().write_status, 'awaiting_school');
  assert.equal(unknown.run().write_status, 'awaiting_school');
  assert.equal(unknown.writes.length, 1);
});

test('a portal board save that closes silently exposes a number for read-back verification', () => {
  const form = writerFixture('BoardPost', null, '57');
  assert.deepEqual(form.run(), { write_status: 'awaiting_school', post_id: '57' });
  assert.deepEqual(form.run(), { write_status: 'awaiting_school', post_id: '57' });
  assert.equal(form.writes.length, 1);
});

test('a school attachment callback starts read-back even when the form shows no success message', async () => {
  const form = writerFixture('BoardPost', null, '57');
  form.window.Page00.funcMain.fn_fileUploadStatus = () => {};
  const upload = {
    path: '/View/HAKSA/HE/HECV/__knupick_report_' + '5'.repeat(32), size: 4, name: 'file.txt', type: 'text/plain',
  };
  assert.equal(form.run({ upload }).write_status, 'attaching');
  await new Promise(resolve => setTimeout(resolve, 10));
  assert.equal(form.run({ upload }).write_status, 'uploading');
  form.window.Page00.funcMain.fn_fileUploadStatus(true);
  assert.deepEqual(form.run({ upload }), { write_status: 'awaiting_school', post_id: '57' });
  assert.equal(form.writes.length, 1);
});

test('new-post scripts reject a different course, existing post or oversized draft before clicking save', () => {
  const form = writerFixture('Question');
  assert.equal(form.run({ section: '01' }).write_status, 'wrong_course');
  assert.equal(form.run({ body: 'a'.repeat(1001) }).write_status, 'invalid_fields');
  form.fields.set('QST_NO', '23');
  assert.equal(form.run().write_status, 'wrong_course');
  assert.deepEqual(form.writes, []);
});
