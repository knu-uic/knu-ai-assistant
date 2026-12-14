import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import vm from 'node:vm';

const source = readFileSync(new URL('../androidApp/src/main/assets/counseling-extraction.js', import.meta.url), 'utf8');
const origin = 'https://knuis-s.kongju.ac.kr';
const application = {
    advisor: '김교수', advisor_department: '컴퓨터공학과', mode: 'visit', title: '학업 상담', content: '수강 계획을 상의하고 싶습니다.',
    date: '2026-12-04', time: '9:00 ~ 9:30', topics: ['학업'],
};
const request = {advisor: application.advisor, department: application.advisor_department, mode: application.mode, application};

function fixture(name, legacyArrayFrom = false) {
    const elements = new Map(), selectors = new Map(), events = [];
    const document = {
        body: {innerText: ''}, querySelectorAll: selector => selectors.get(selector) || [], getElementById: id => elements.get(id),
        querySelector: selector => selectors.get(selector),
    };
    const window = {
        location: {href: `${origin}/View/${name}.html`}, document,
        Webcrea: {OnCLICK(element) { events.push(element.id); }},
        MouseEvent: class { constructor(type) { this.type = type; } },
        Event: class { constructor(type) { this.type = type; } },
    };
    const element = (id, value = '') => {
        const item = {id, value, click() {}, dispatchEvent(event) { events.push(id + ':' + event.type); }};
        elements.set(id, item);
        return item;
    };
    let now = 3000;
    const prelude = legacyArrayFrom ? 'Array.from = value => Array.prototype.slice.call(value);\n' : '';
    const run = (op, payload = request) => JSON.parse(vm.runInNewContext(`${prelude}${source}(request)`, {
        request: {op, ...payload}, window, URL, Date: {now: () => now},
    }));
    return {window, document, selectors, events, element, run, advance: () => { now += 3000; }};
}

function grid(page, name, rows, counter) {
    const [pageName, group] = name.split('_');
    for (const [field, values] of Object.entries(rows)) assert.equal(values.length, rows.KOR_NM.length, field);
    let current = 0;
    const instance = {
        arrRows: rows.KOR_NM.map(() => ({})), arrData: rows,
        SetRowNo(row) { current = row; },
        GetValue(field) { return this.arrData[field]?.[current]; },
        GetCellNode(field) { return page.document.getElementById(group + '.' + field + current); },
    };
    page.window['_my_' + name] = instance;
    page.window[pageName] ||= {};
    page.window[pageName][group] = {Data: {
        OnCLICK(form) { page.events.push(group + ':' + form.GetValue('STF_MNGT_NO')); },
        OnDBLCLK() { page.events.push(group + ':selected'); },
    }};
    if (counter) page.window[counter] = '총 ' + instance.arrRows.length + '건';
    return instance;
}

function picker() {
    const page = fixture('WEESDV0080');
    page.selectors.set('#T1ItemRoot label', ['학부/과 교수', '일반교수', '지도/멘토 교수'].map(label => ({
        textContent: label, querySelector: () => ({click() {}}),
    })));
    return page;
}

test('the counseling picker uses the selected department when professors have the same name', () => {
    const page = picker();
    grid(page, 'Page01_G1', {KOR_NM: [application.advisor], DEPT_NM: ['전자공학과'], STF_MNGT_NO: ['123']}, 'rnoCnt1');
    grid(page, 'Page04_G4', {KOR_NM: [application.advisor], DEPT_NM: [application.advisor_department], STF_MNGT_NO: ['456']}, 'rnoCnt4');
    const list = page.run('ReadAdvisors', {});
    assert.equal(list.advisors.length, 2);
    assert.deepEqual(page.events, []);
    assert.equal(page.run('ReadAdvisors').selected, true);
    assert.deepEqual(page.events, ['G4:456', 'G4:selected']);
});

test('the directory reads every returned row, including rows outside the rendered grid', () => {
    const page = picker();
    const names = Array.from({length: 13}, (_, index) => '교수 ' + index);
    const ids = names.map((_, index) => 'id-' + index);
    grid(page, 'Page01_G1', {KOR_NM: names, DEPT_NM: names.map(() => '학과'), STF_MNGT_NO: ids}, 'rnoCnt1');
    assert.deepEqual(page.run('ReadAdvisors', {}), {});
    grid(page, 'Page04_G4', {KOR_NM: []}, 'rnoCnt4');
    const list = page.run('ReadAdvisors', {}).advisors;
    assert.equal(list.length, 13);
    assert.deepEqual(list[12], {name: names[12], department: '학과', portal_id: ids[12], source: 'department'});
    assert.deepEqual(page.run('ReadAdvisors', {advisor: names[12], advisor_id: ids[12], advisor_source: 'department'}),
        {selected: true});
    assert.deepEqual(page.events, ['G1:id-12', 'G1:selected']);
});

test('general search calls the portal once, waits for its result, and selects an exact professor', () => {
    const page = picker();
    let query;
    page.element('Form1.pb1');
    page.window._my_Page02_F_SRCH = {
        SetValue(field, value) { assert.equal(field, 'S_NAME'); query = value; },
        GetValue() { return query; },
    };
    page.window.FuncPage02_G2_OnPOSTQUERY = () => {
        grid(page, 'Page02_G2',
            {KOR_NM: ['박상담', '박상담'], DEPT_NM: ['학과', '학과'], STF_MNGT_NO: ['1', '2']}, 'rnoCnt2');
    };
    assert.deepEqual(page.run('ReadAdvisors', {name_query: '박'}), {error: 'advisor_search_failed'});
    const search = {name_query: '박상'};
    assert.deepEqual(page.run('ReadAdvisors', search), {});
    assert.deepEqual(page.run('ReadAdvisors', search), {});
    assert.equal(query, '박상');
    assert.deepEqual(page.events, ['Form1.pb1']);
    page.window.FuncPage02_G2_OnPOSTQUERY({status: 200});
    assert.equal(page.run('ReadAdvisors', search).advisors.length, 2);
    assert.deepEqual(page.run('ReadAdvisors', {advisor: '박상담', advisor_id: '2', advisor_source: 'general'}),
        {selected: true});
    assert.deepEqual(page.events, ['Form1.pb1', 'G2:2', 'G2:selected']);
});

test('an empty general search result differs from a failed portal lookup', () => {
    for (const status of [200, 503]) {
        const page = picker();
        page.element('Form1.pb1');
        page.window._my_Page02_F_SRCH = {SetValue() {}, GetValue: () => '없는'};
        page.window.FuncPage02_G2_OnPOSTQUERY = () => grid(page, 'Page02_G2', {KOR_NM: []}, 'rnoCnt2');
        assert.deepEqual(page.run('ReadAdvisors', {name_query: '없는'}), {});
        page.window.FuncPage02_G2_OnPOSTQUERY({status});
        assert.deepEqual(page.run('ReadAdvisors', {name_query: '없는'}),
            status === 200 ? {advisors: []} : {error: 'advisor_search_failed'});
    }
});

test('a closed picker can be confirmed through the exact professor returned to the counseling form', () => {
    const page = fixture('WEESDV0060');
    const names = [application.advisor];
    // The portal's JavaScript framework supplies a different entries() implementation.
    names.entries = () => [[application.advisor, 'unused']];
    grid(page, 'Page00_G1', {
        KOR_NM: names, DEPT_NM: [application.advisor_department], STF_MNGT_NO: ['123'],
    });
    assert.deepEqual(page.run('ReadAdvisors', request), {});
    page.window.C_STF_MNGT_NO = '123';
    assert.deepEqual(page.run('ReadAdvisors', {...request, advisor_id: '456'}), {});
    assert.deepEqual(page.run('ReadAdvisors', {...request, advisor_id: '123'}), {selected: true});
});

test('the school form prepares the exact visit and can save only once per dispatch', () => {
    const page = fixture('WEESDV0060');
    grid(page, 'Page00_G1', {KOR_NM: [application.advisor], DEPT_NM: [application.advisor_department]});
    page.element('G1.KOR_NM0', application.advisor);
    page.element('G1.DEPT_NM0', application.advisor_department);
    page.element('G1.OFF_CNSL0');
    page.window.Page00.G1.OFF_CNSL = {OnCLICK(button) {
        assert.equal(button.id, 'G1.OFF_CNSL0');
        page.window.P_TYPE = 'OFF';
    }};
    page.element('G2.ONE_NM0', '학업');
    page.element('G2.ONE0');
    page.element('G3.OFF_CNSL0');
    page.window.visitGrid = {arrRows: [{}], arrData: {RESER_DT: ['20261204'], TM: ['9:00~9:30']}, divPos: 'G3'};
    const title = page.element('F1.CNSL_TTL_my_inputBox');
    const body = page.element('body-input');
    page.selectors.set('#F1 > table > tbody > tr:nth-child(7) > td.mi75 > div > div', body);
    page.element('F_TOPMENU.BTN_SAVE');
    page.element('frmBtn5.btnOk');
    assert.deepEqual(page.run('Save'), {});
    assert.equal(page.run('SetMode').set, true);
    assert.deepEqual(page.run('ReadOptions'), {topics: ['학업'], slots: [{date: application.date, time: application.time}]});
    assert.equal(page.run('Prepare').ready, true);
    assert.equal(title.value, application.title);
    assert.equal(body.value, application.content);
    assert.equal(page.events.includes('F_TOPMENU.BTN_SAVE'), false);
    assert.equal(page.run('Save').saving, true);
    assert.equal(page.run('Save').saving, true);
    assert.equal(page.events.filter(id => id === 'F_TOPMENU.BTN_SAVE').length, 1);
    page.document.body.innerText = '데이터를 삭제하시겠습니까?';
    assert.deepEqual(page.run('Confirm'), {});
    page.document.body.innerText = '상담 신청을 하시겠습니까?';
    assert.equal(page.run('ConfirmReady').ready, true);
    assert.equal(page.events.includes('frmBtn5.btnOk'), false);
    assert.equal(page.run('Confirm').confirmed, true);
    assert.deepEqual(page.run('Confirm'), {});
});

test('receipt verification can start on a fresh inquiry before the grid has results', () => {
    const page = fixture('WEESDV0050');
    page.element('F_TOPMENU.BTN_SRCH');
    page.element('F_TOPMENU.BTN_SAVE');
    page.window._my_Page00_F_SRCH = {GetValue: field => field === 'S_SYM' ? '20260101' : '20261231'};
    page.window.FuncPage00_G1_OnPOSTQUERY = () => grid(page, 'Page00_G1', {
        CNSL_TTL: Array(5).fill(application.title),
        ASK_CTNT: Array(5).fill(application.content),
        KOR_NM: Array(5).fill(application.advisor),
        CNS_DIV: Array(5).fill('P'),
        STF_MNGT_NO: ['101', '202', '202', '202', '202'],
        CNSL_SEQ: ['7', '7', '8', '9', '10'],
        CNSL_TYPE_CD: ['G4B001', 'G4B001', 'G4B001', 'G4B001', 'G4B002'],
        CNSL_DTTM: ['20261204090000', '20261204090000', '20261204100000', '20261204090000', '20261204090000'],
        CNSL_STT_CD: ['G4C001', 'G4C001', 'G4C001', 'G4C003', 'G4C001'],
    }, 'rnoCnt');
    const baseline = {...request, reuse_key: 'baseline', collect_existing_keys: true};
    assert.deepEqual(page.run('InquiryRead', baseline), {});
    assert.equal(page.run('InquirySearch', baseline).searched, true);
    assert.equal(page.run('InquirySearch', baseline).searched, true);
    assert.deepEqual(page.run('InquiryRead', baseline), {});
    page.window.FuncPage00_G1_OnPOSTQUERY({status: 200}, null, false);
    assert.deepEqual(page.run('InquiryRead', baseline).receipt_keys, [
        '["P","101","7",""]', '["P","202","7",""]', '["P","202","8",""]', '["P","202","9",""]', '["P","202","10",""]',
    ]);
    // The other professor has the same displayed name, title, content, and time.
    const receipt = {...baseline, collect_existing_keys: false, advisor_id: '202'};
    assert.deepEqual(page.run('InquiryRead', receipt).receipt_keys, ['["P","202","7",""]']);
    assert.deepEqual(page.run('InquiryRead', {...receipt, advisor_id: '101'}).receipt_keys, ['["P","101","7",""]']);
    assert.deepEqual(page.run('InquiryRead', {...receipt, advisor_id: '303'}).receipt_keys, []);
    assert.deepEqual(page.run('InquiryRead', {...baseline, reuse_key: 'verification'}), {});
    assert.deepEqual(page.events, ['F_TOPMENU.BTN_SRCH']);
});

test('portal counseling history applies dates and reads the entire completed result grid', () => {
    const page = fixture('WEESDV0050');
    const fields = new Map([['S_SYM', '20260101'], ['S_EYM', '20261127']]);
    page.window._my_Page00_F_SRCH = {
        GetValue: field => fields.get(field),
        SetValue: (field, value) => fields.set(field, value),
    };
    page.element('F_TOPMENU.BTN_SRCH');
    page.element('F_TOPMENU.BTN_DEL');
    page.window._my_Page00_G1_CNSLR_FG_CD = {arrData: {CMN_CD: ['G4D003'], CD_NM: ['일반교수']}};
    const copied = Array.from({length: 13}, (_, index) => '교수 ' + (index + 1));
    page.window.FuncPage00_G1_OnPOSTQUERY = () => grid(page, 'Page00_G1', {
        KOR_NM: copied,
        CNSLR_FG_CD: copied.map(() => 'G4D003'),
        CNSL_DTTM: copied.map(() => '20220502120500'),
        INPT_DTTM: copied.map(() => '2022-05-01'),
        CNSL_STT_CD: copied.map(() => 'G4C002'),
        STD_CFM_YN: copied.map(() => 'Y'),
        STD_CFM_DTTM: copied.map(() => '2022-05-03 10:22:00'),
        ASK_CTNT: copied.map(() => 'private detail'),
    }, 'rnoCnt');
    assert.deepEqual(page.run('HistorySearch', {from: '2027-01-01'}), {error: 'invalid_history_range'});
    assert.deepEqual(page.run('HistorySearch', {from: '2022-01-01', to: '2026-11-27'}), {searched: true});
    assert.equal(fields.get('S_SYM'), '20220101');
    assert.equal(fields.get('S_EYM'), '20261127');
    assert.deepEqual(page.run('ReadHistory', {}), {});
    page.window.FuncPage00_G1_OnPOSTQUERY({status: 200});
    const result = page.run('ReadHistory', {});
    assert.equal(result.from, '2022-01-01');
    assert.equal(result.to, '2026-11-27');
    assert.equal(result.items.length, 13);
    assert.deepEqual(result.items[12], {
        advisor: '교수 13', advisor_type: '일반교수', counseling_date: '2022-05-02', applied_date: '2022-05-01',
        status: '완료', result_confirmed: true, result_confirmed_at: '2022-05-03 10:22',
        portal_key: null,
    });
    assert.deepEqual(page.events, ['F_TOPMENU.BTN_SRCH']);
});

test('history detail resolves the full portal record identity and invokes only the read form', () => {
    const page = fixture('WEESDV0050', true);
    const fields = new Map([['S_SYM', '20220101'], ['S_EYM', '20261127']]);
    page.window._my_Page00_F_SRCH = {GetValue: field => fields.get(field), SetValue: (field, value) => fields.set(field, value)};
    page.element('F_TOPMENU.BTN_SRCH');
    page.element('F1.pb_cfm');
    page.window.FuncPage00_G1_OnPOSTQUERY = () => grid(page, 'Page00_G1', {
        KOR_NM: ['교수', '교수'], CNS_DIV: ['P', 'S'], STF_MNGT_NO: ['101', '101'], CNSL_SEQ: ['7', '7'],
        act_cd: ['', 'different-activity'], CNSL_STT_CD: ['G4C002', 'G4C002'],
    }, 'rnoCnt');
    page.window.FuncPage00_F1_OnPOSTQUERY = () => {
        const form = {CNSL_TTL: '학업 제목', ASK_CTNT: '학업 문의',
            REPLY_CTNT: page.window.L_CNS_DIV === 'P' ? '다른 답변' : '상담 답변', CNSL_TYPE_CD: 'G4B002'};
        page.window._my_Page00_F1 = {GetValue: field => form[field], RecordCount: () => 1};
    };
    page.window.Webcrea.Refresh = name => page.events.push(name);
    assert.equal(page.run('HistorySearch', {}).searched, true);
    page.window.FuncPage00_G1_OnPOSTQUERY({status: 200});
    const items = page.run('ReadHistory', {}).items;
    const key = items[1].portal_key;
    assert.equal(key, '["S","101","7","different-activity"]');
    assert.deepEqual(page.run('OpenHistoryDetail', {portal_key: 'wrong'}), {error: 'history_detail_missing'});
    assert.deepEqual(page.run('OpenHistoryDetail', {portal_key: key}), {opened: true});
    assert.equal(page.window.L_CNS_DIV, 'S');
    assert.deepEqual(page.run('ReadHistoryDetail', {portal_key: key}), {});
    assert.deepEqual(page.run('OpenHistoryDetail', {portal_key: items[0].portal_key}), {});
    page.window.FuncPage00_F1_OnPOSTQUERY({status: 200});
    assert.deepEqual(page.run('ReadHistoryDetail', {portal_key: key}), {detail: {
        title: '학업 제목', request: '학업 문의', reply: '상담 답변', canceled: false, mode: '온라인상담',
    }});
    assert.deepEqual(page.run('OpenHistoryDetail', {portal_key: items[0].portal_key}), {opened: true});
    assert.deepEqual(page.run('ReadHistoryDetail', {portal_key: key}), {});
    page.window.FuncPage00_F1_OnPOSTQUERY({status: 200});
    assert.equal(page.run('ReadHistoryDetail', {portal_key: items[0].portal_key}).detail.reply, '다른 답변');
    assert.deepEqual(page.events, ['F_TOPMENU.BTN_SRCH', 'F1', 'F1']);
});

const cancellationTarget = {from: '2022-01-01', to: '2026-11-27', portal_key: '["P","101","7",""]'};

function cancellationPage(status) {
    const page = fixture('WEESDV0050', true);
    const fields = new Map([['S_SYM', '20220101'], ['S_EYM', '20261127']]);
    page.window._my_Page00_F_SRCH = {GetValue: field => fields.get(field), SetValue: (field, value) => fields.set(field, value)};
    page.element('F_TOPMENU.BTN_SRCH');
    page.element('F_TOPMENU.BTN_DEL', '삭제');
    page.window.FuncPage00_G1_OnPOSTQUERY = () => grid(page, 'Page00_G1', {
        KOR_NM: status ? ['같은 교수', '같은 교수'] : ['같은 교수'],
        CNS_DIV: status ? ['P', 'P'] : ['P'],
        STF_MNGT_NO: status ? ['101', '101'] : ['101'],
        CNSL_SEQ: status ? ['8', '7'] : ['8'],
        CNSL_STT_CD: status ? ['G4C001', status] : ['G4C001'],
    }, 'rnoCnt');
    const detail = {STF_MNGT_NO: '101', CNSL_SEQ: '7', CNSL_STT_CD: status};
    page.window.FuncPage00_F1_OnPOSTQUERY = () => {
        page.window._my_Page00_F1 = {GetValue: field => detail[field], RecordCount: () => 1};
    };
    page.window.Webcrea.Refresh = name => page.events.push(name);
    page.window.Master00 = {commFunc: {fn_MsgBox() { assert.fail('Cancellation prompt must be handled in the tab'); }}};
    const confirmations = [];
    page.window.Page00 = {funcMain: {fn_msgboxReturn(answer) { confirmations.push(answer); }}};
    const prompt = {style: 'YESNO', index: 'BTN_DEL', text: '상담 신청 내역을 정말 삭제하시겠습니까?'};
    page.window.Webcrea.OnCLICK = item => {
        page.events.push(item.id);
        if (item.id === 'F_TOPMENU.BTN_DEL') {
            page.window.g_MSGBOX_INDEX = prompt.index;
            page.window.Master00.commFunc.fn_MsgBox('확인', prompt.style, prompt.text);
        }
    };
    return {page, detail, confirmations, prompt};
}

test('cancellation prepares the exact pending record and confirms the official prompt at most once', () => {
    const {page, detail, confirmations} = cancellationPage('G4C001');
    const run = (operation, payload = cancellationTarget) => page.run(operation, payload);
    assert.equal(run('HistorySearch').searched, true);
    assert.deepEqual(run('CheckCancellation'), {});
    page.window.FuncPage00_G1_OnPOSTQUERY({status: 200});
    assert.deepEqual(run('CheckCancellation'), {cancellation_status: 'applied'});
    assert.deepEqual(run('OpenHistoryDetail'), {opened: true});
    assert.deepEqual(run('PrepareCancellation'), {});
    page.window.FuncPage00_F1_OnPOSTQUERY({status: 200});
    assert.deepEqual(run('PrepareCancellation'), {ready: true});
    assert.deepEqual(confirmations, []);
    detail.CNSL_SEQ = '8';
    assert.deepEqual(run('SendCancellation'), {error: 'cancellation_unavailable'});
    detail.CNSL_SEQ = '7';
    assert.deepEqual(run('SendCancellation'), {sent: true});
    assert.deepEqual(run('SendCancellation'), {});
    assert.deepEqual(confirmations, ['YES']);
    assert.equal(page.events.filter(id => id === 'F_TOPMENU.BTN_DEL').length, 1);
});

test('checking a lost cancellation receipt only searches a fresh, complete history for the original key and period', () => {
    for (const [status, expected] of [['G4C001', 'applied'], ['G4C003', 'canceled'], [null, 'missing']]) {
        const {page, confirmations} = cancellationPage(status);
        assert.equal(page.run('HistorySearch', cancellationTarget).searched, true);
        assert.deepEqual(page.run('CheckCancellation', cancellationTarget), {});
        page.window.FuncPage00_G1_OnPOSTQUERY({status: 200});
        assert.deepEqual(page.run('CheckCancellation', {...cancellationTarget, to: '2026-11-26'}), {error: 'invalid_history_range'});
        assert.deepEqual(page.run('CheckCancellation', cancellationTarget), {cancellation_status: expected});
        assert.deepEqual(page.events, ['F_TOPMENU.BTN_SRCH']);
        assert.deepEqual(confirmations, []);
    }
    for (const response of [{status: 500}, {status: 200, responseText: '<html>학교 로그인</html>'}]) {
        const {page} = cancellationPage(null);
        assert.equal(page.run('HistorySearch', cancellationTarget).searched, true);
        page.window.FuncPage00_G1_OnPOSTQUERY(response);
        assert.deepEqual(page.run('CheckCancellation', cancellationTarget), {error: 'history_search_failed'});
    }
    const {page} = cancellationPage(null);
    assert.equal(page.run('HistorySearch', cancellationTarget).searched, true);
    page.window.FuncPage00_G1_OnPOSTQUERY({status: 200});
    page.window._my_Page00_G1.arrData.CNSL_SEQ[0] = '';
    assert.deepEqual(page.run('CheckCancellation', cancellationTarget), {cancellation_status: 'unknown'});
});

test('an unexpected cancellation dialog does not call the write handler', () => {
    const {page, confirmations, prompt} = cancellationPage('G4C001');
    page.run('HistorySearch', cancellationTarget);
    page.window.FuncPage00_G1_OnPOSTQUERY({status: 200});
    page.run('OpenHistoryDetail', cancellationTarget);
    page.window.FuncPage00_F1_OnPOSTQUERY({status: 200});
    prompt.text = '상담 내용을 정말 수정하시겠습니까?';
    assert.deepEqual(page.run('SendCancellation', cancellationTarget), {sent: false});
    assert.deepEqual(confirmations, []);
});
