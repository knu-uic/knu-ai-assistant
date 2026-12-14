(function (request) {
    const frames = [], visited = new Set();
    function visit(w) {
        if (visited.has(w)) return;
        visited.add(w);
        try {
            const url = new URL(w.location.href);
            if (url.origin !== 'https://knuis-s.kongju.ac.kr') return;
            const d = w.document;
            frames.push({w, d, path: url.pathname});
            for (const child of d.querySelectorAll('iframe,frame')) visit(child.contentWindow);
        } catch (_) { /* The portal can replace or close a frame during collection. */ }
    }
    visit(window);

    function frameFor(name) {
        return frames.find(frame => frame.path.startsWith('/View/') && frame.path.endsWith('/' + name + '.html'));
    }
    function node(frame, id) { return frame?.d.getElementById(id); }
    function text(element) {
        return String(element?.value || element?.textContent || element?.getAttribute?.('value') || '').trim();
    }
    function activate(frame, item) {
        if (!item || item.disabled) return false;
        if (frame.w.Webcrea?.OnCLICK) frame.w.Webcrea.OnCLICK(item);
        else item.click();
        return true;
    }
    function date(value) {
        const raw = String(value || '').trim();
        const parts = raw.match(/^(\d{4})\D+(\d{1,2})\D+(\d{1,2})(?:\D|$)/);
        if (parts) return parts[1] + '-' + parts[2].padStart(2, '0') + '-' + parts[3].padStart(2, '0');
        const digits = raw.match(/^\d{8}/)?.[0];
        return digits ? digits.slice(0, 4) + '-' + digits.slice(4, 6) + '-' + digits.slice(6, 8) : '';
    }
    function dateAndTime(value) {
        const raw = String(value || '').trim();
        const day = date(raw);
        if (!day) return null;
        const clock = raw.match(/^\d{8}(\d{2})(\d{2})/) || raw.match(/[T\s](\d{2}):(\d{2})/);
        return clock ? day + ' ' + clock[1] + ':' + clock[2] : day;
    }
    const time = value => String(value || '').trim().replace(/\s*~\s*/g, ' ~ ');
    const person = value => String(value || '').trim().replace(/\s*교수님?$/, '').trim();
    const plain = value => String(value || '').replace(/\r\n/g, '\n').trim();
    const advisorTabs = {
        department: {label: '학부/과 교수', page: 'Page01', group: 'G1', count: 'rnoCnt1'},
        mentor: {label: '지도/멘토 교수', page: 'Page04', group: 'G4', count: 'rnoCnt4'},
        general: {label: '일반교수', page: 'Page02', group: 'G2', count: 'rnoCnt2'},
    };
    function advisorTab(popup, spec) {
        const label = Array.from(popup.d.querySelectorAll('#T1ItemRoot label')).find(item =>
            text(item).replace(/\s+/g, '') === spec.label.replace(/\s+/g, ''));
        return label?.querySelector('div > div') || label;
    }
    function advisorRows(popup, source) {
        const spec = advisorTabs[source];
        const grid = popup.w['_my_' + spec.page + '_' + spec.group];
        // These counters are populated by Webcrea after each grid's query completes.
        const count = /^총\s*(\d+)\s*건$/.exec(plain(popup.w[spec.count]));
        if (!grid || !count || grid.arrRows?.length !== Number(count[1])) return null;
        if (!grid.arrRows.length) return [];
        const data = grid.arrData;
        const rows = grid.arrRows.map((_, row) => ({
            row, spec, grid, advisor: {
                name: plain(data?.KOR_NM?.[row]),
                department: plain(data?.DEPT_NM?.[row]) || null,
                portal_id: plain(data?.STF_MNGT_NO?.[row]) || null,
                source,
            },
        }));
        return rows.every(item => item.advisor.name) ? rows : null;
    }
    function searchAdvisors(popup, query) {
        if (query.replace(/\s/g, '').length < 2) return {error: 'advisor_search_failed'};
        const win = popup.w;
        let search = win.__knuCounselingAdvisorSearch;
        if (search) return !search.done ? {} : search.failed ? {error: 'advisor_search_failed'} :
            {rows: advisorRows(popup, 'general')};
        const tab = advisorTab(popup, advisorTabs.general);
        const fields = win._my_Page02_F_SRCH;
        const button = node(popup, 'Form1.pb1');
        const complete = win.FuncPage02_G2_OnPOSTQUERY;
        if (!tab || !fields?.SetValue || !button || button.disabled || typeof complete !== 'function') return {};
        tab.click();
        fields.SetValue('S_NAME', query);
        if (plain(fields.GetValue('S_NAME')) !== query) return {error: 'advisor_search_failed'};
        search = win.__knuCounselingAdvisorSearch = {done: false, failed: false};
        win.FuncPage02_G2_OnPOSTQUERY = function (response, grid, serviceError) {
            try {
                const result = complete.call(this, response, grid, serviceError);
                search.failed = Boolean(serviceError) || (response && response.status !== 200 &&
                    !(response.status === 0 && response.responseText));
                search.done = true;
                return result;
            } finally {
                win.FuncPage02_G2_OnPOSTQUERY = complete;
            }
        };
        activate(popup, button);
        return {};
    }
    const app = request.application;
    const form = frameFor('WEESDV0060') || frames.find(frame => node(frame, 'F_SRCH.BTN_SRCH') &&
        (node(frame, 'F1.CNSL_TTL_my_inputBox') || node(frame, 'F1.CNSL_TTL')));
    function formAdvisorRows(staffId) {
        const data = form?.w._my_Page00_G1?.arrData;
        const rows = [];
        const names = data?.KOR_NM || [];
        for (let row = 0; row < names.length; row++) {
            const name = names[row];
            const department = plain(data.DEPT_NM?.[row]);
            if (name && person(name) === person(request.advisor) &&
                (!staffId || plain(data.STF_MNGT_NO?.[row]) === staffId) &&
                (!request.department || !department || department === request.department)) rows.push(row);
        }
        return rows;
    }

    function watchHistoryQuery(win, name, state) {
        const complete = win[name];
        if (typeof complete !== 'function') return false;
        win[name] = function (response, grid, serviceError) {
            try {
                const result = complete.call(this, response, grid, serviceError);
                state.failed = Boolean(serviceError) || (response && (response.status !== 200 &&
                    !(response.status === 0 && response.responseText) ||
                    /^\s*(?:<!doctype\s+html|<html\b)/i.test(response.responseText || '')));
                state.done = true;
                return result;
            } finally {
                win[name] = complete;
            }
        };
        return true;
    }

    function historyKey(get) {
        const division = plain(get('CNS_DIV'));
        const sequence = plain(get('CNSL_SEQ'));
        if (!['P', 'A', 'S', 'C'].includes(division) || !sequence) return null;
        const activity = plain(get('act_cd') || get('ACT_CD'));
        return JSON.stringify([division, plain(get('STF_MNGT_NO')), sequence, division === 'S' ? activity : '']);
    }

    if (['HistorySearch', 'ReadHistory', 'OpenHistoryDetail', 'ReadHistoryDetail',
        'CheckCancellation', 'PrepareCancellation', 'SendCancellation'].includes(request.op)) {
        const inquiry = frameFor('WEESDV0050');
        if (!inquiry) return '{}';
        const win = inquiry.w;
        if (request.op === 'HistorySearch') {
            if (win.__knuCounselingHistory) return '{"searched":true}';
            const fields = win._my_Page00_F_SRCH;
            const button = node(inquiry, 'F_TOPMENU.BTN_SRCH');
            if (inquiry.d.readyState === 'loading' || !fields?.GetValue || !fields.SetValue || !button || button.disabled) return '{}';
            const portalFrom = date(fields.GetValue('S_SYM'));
            const portalTo = date(fields.GetValue('S_EYM'));
            if (!portalFrom || !portalTo) return '{}';
            const from = request.from || portalFrom;
            const to = request.to || portalTo;
            if (from > to || !/^\d{4}-\d{2}-\d{2}$/.test(from) || !/^\d{4}-\d{2}-\d{2}$/.test(to)) {
                return '{"error":"invalid_history_range"}';
            }
            fields.SetValue('S_SYM', from.replace(/-/g, ''));
            fields.SetValue('S_EYM', to.replace(/-/g, ''));
            if (date(fields.GetValue('S_SYM')) !== from || date(fields.GetValue('S_EYM')) !== to) {
                return '{"error":"invalid_history_range"}';
            }
            const history = {from, to, done: false, failed: false};
            if (!watchHistoryQuery(win, 'FuncPage00_G1_OnPOSTQUERY', history)) return '{}';
            win.__knuCounselingHistory = history;
            activate(inquiry, button);
            return '{"searched":true}';
        }
        const history = win.__knuCounselingHistory;
        if (!history?.done) return '{}';
        if (history.failed) return '{"error":"history_search_failed"}';
        const grid = win._my_Page00_G1;
        const count = /^총\s*(\d+)\s*건$/.exec(plain(win.rnoCnt));
        if (!count || grid?.arrRows?.length !== Number(count[1])) return '{}';
        const data = grid.arrData;
        const rowKey = row => historyKey(field => data?.[field]?.[row]);
        const locateRecord = () => {
            let row = -1;
            let complete = true;
            for (let index = 0; index < grid.arrRows.length; index++) {
                const key = rowKey(index);
                if (key == null) complete = false;
                else if (key === request.portal_key) {
                    if (row >= 0) return {row: -1, missing: false};
                    row = index;
                }
            }
            return {row, missing: row < 0 && complete};
        };
        if (!['ReadHistory', 'OpenHistoryDetail', 'ReadHistoryDetail'].includes(request.op)) {
            if (!request.portal_key || history.from !== request.from || history.to !== request.to) {
                return '{"error":"invalid_history_range"}';
            }
            const {row, missing} = locateRecord();
            if (request.op === 'CheckCancellation') {
                if (missing) return '{"cancellation_status":"missing"}';
                const status = row >= 0 ? plain(data.CNSL_STT_CD?.[row]) : '';
                if (status === 'G4C001') return '{"cancellation_status":"applied"}';
                if (status === 'G4C003') return '{"cancellation_status":"canceled"}';
                return '{"cancellation_status":"unknown"}';
            }
            const detail = history.detail;
            if (!detail?.done) return '{}';
            const fields = win._my_Page00_F1;
            const sameTarget = () => {
                if (row < 0 || detail.key !== request.portal_key || !fields?.GetValue || !grid.GetValue) return false;
                const select = field => plain(grid.GetValue(field));
                return historyKey(select) === request.portal_key && !!select('STF_MNGT_NO') &&
                    plain(fields.GetValue('STF_MNGT_NO')) === select('STF_MNGT_NO') &&
                    plain(fields.GetValue('CNSL_SEQ')) === select('CNSL_SEQ') &&
                    plain(win.L_CNS_DIV) === select('CNS_DIV') &&
                    plain(data.CNSL_STT_CD?.[row]) === 'G4C001' && plain(fields.GetValue('CNSL_STT_CD')) === 'G4C001';
            };
            if (detail.failed || !sameTarget()) return '{"error":"cancellation_unavailable"}';
            const button = node(inquiry, 'F_TOPMENU.BTN_DEL');
            const dialog = win.Master00?.commFunc;
            const form = win.Page00?.funcMain;
            if (!button || button.disabled || plain(button.value || button.title || button.textContent) !== '삭제' ||
                typeof dialog?.fn_MsgBox !== 'function' || typeof form?.fn_msgboxReturn !== 'function') return '{}';
            if (request.op === 'PrepareCancellation') return '{"ready":true}';
            if (win.__knuCounselingCancellationIssued) return '{}';
            win.__knuCounselingCancellationIssued = true;
            let sent = false;
            const original = dialog.fn_MsgBox;
            try {
                dialog.fn_MsgBox = function (_, style, message) {
                    if (sent || style !== 'YESNO' || win.g_MSGBOX_INDEX !== 'BTN_DEL' ||
                        String(message).replace(/\s+/g, '') !== '상담신청내역을정말삭제하시겠습니까?' || !sameTarget()) return;
                    sent = true;
                    form.fn_msgboxReturn('YES');
                };
                activate(inquiry, button);
            } finally {
                dialog.fn_MsgBox = original;
            }
            return JSON.stringify({sent});
        }
        if (request.op === 'OpenHistoryDetail') {
            if (history.detail?.key === request.portal_key) return '{"opened":true}';
            if (history.detail && !history.detail.done) return '{}';
            const {row} = locateRecord();
            if (row < 0) return '{"error":"history_detail_missing"}';
            if (!grid.SetRowNo || !grid.GetValue || !win.Webcrea?.Refresh) return '{}';
            grid.SetRowNo(row);
            if (historyKey(field => grid.GetValue(field)) !== request.portal_key) return '{}';
            const detail = {
                key: request.portal_key,
                done: false,
                failed: false,
                canceled: plain(data.CNSL_STT_CD?.[row]) === 'G4C003',
                cancellation: plain(data.CNCL_CTNT?.[row]),
            };
            if (!watchHistoryQuery(win, 'FuncPage00_F1_OnPOSTQUERY', detail)) return '{}';
            history.detail = detail;
            // Select the same read-only detail form as the portal without acknowledging the result.
            win.L_CNS_DIV = grid.GetValue('CNS_DIV');
            win.Webcrea.Refresh('F1');
            return '{"opened":true}';
        }
        if (request.op === 'ReadHistoryDetail') {
            const detail = history.detail;
            if (!detail?.done || detail.key !== request.portal_key) return '{}';
            const fields = win._my_Page00_F1;
            if (detail.failed || !fields?.GetValue || fields.RecordCount?.() === 0) {
                return '{"error":"history_detail_failed"}';
            }
            const mode = plain(fields.GetValue('CNSL_TYPE_CD'));
            return JSON.stringify({detail: {
                title: plain(fields.GetValue('CNSL_TTL')) || null,
                request: plain(fields.GetValue('ASK_CTNT')) || null,
                reply: (detail.canceled && detail.cancellation || plain(fields.GetValue('REPLY_CTNT'))) || null,
                mode: {G4B001: '방문상담', G4B002: '온라인상담'}[mode] || (/[가-힣]/.test(mode) ? mode : null),
                canceled: detail.canceled,
            }});
        }
        const label = (field, raw, fallback = {}) => {
            const code = plain(raw);
            if (!code) return null;
            const codes = win['_my_Page00_G1_' + field]?.arrData;
            const position = codes?.CMN_CD?.indexOf(code) ?? -1;
            return plain(codes?.CD_NM?.[position]) || fallback[code] ||
                (/^[A-Z0-9]+$/.test(code) ? null : code);
        };
        const items = [];
        for (let row = 0; row < grid.arrRows.length; row++) {
            const confirmed = plain(data?.STD_CFM_YN?.[row]);
            items.push({
                advisor: plain(data?.KOR_NM?.[row]),
                advisor_type: label('CNSLR_FG_CD', data?.CNSLR_FG_CD?.[row]),
                counseling_date: date(data?.CNSL_DTTM?.[row]) || null,
                applied_date: date(data?.INPT_DTTM?.[row]) || null,
                status: label('CNSL_STT_CD', data?.CNSL_STT_CD?.[row], {G4C001: '신청', G4C002: '완료', G4C003: '취소'}),
                result_confirmed: confirmed === 'Y' ? true : confirmed === 'N' ? false : null,
                result_confirmed_at: dateAndTime(data?.STD_CFM_DTTM?.[row]),
                portal_key: rowKey(row),
            });
        }
        return JSON.stringify({from: history.from, to: history.to, items});
    }

    if (request.op === 'InquirySearch' || request.op === 'InquiryRead') {
        const inquiry = frameFor('WEESDV0050');
        if (!inquiry) return '{}';
        const win = inquiry.w;
        const pending = win.__knuCounselingReceiptQuery;
        if (request.op === 'InquirySearch') {
            if (pending && pending.key === request.reuse_key) return '{"searched":true}';
            const button = node(inquiry, 'F_TOPMENU.BTN_SRCH');
            if (inquiry.d.readyState === 'loading' || !button || button.disabled) return '{}';
            // A newly opened inquiry has no result counter until its first search.
            const fields = win._my_Page00_F_SRCH;
            if (!date(fields?.GetValue?.('S_SYM')) || !date(fields?.GetValue?.('S_EYM'))) return '{}';
            const query = {key: request.reuse_key, done: false, failed: false};
            if (!watchHistoryQuery(win, 'FuncPage00_G1_OnPOSTQUERY', query)) return '{}';
            win.__knuCounselingReceiptQuery = query;
            activate(inquiry, button);
            return '{"searched":true}';
        }
        if (!pending?.done || pending.key !== request.reuse_key) return '{}';
        if (pending.failed) return '{"error":"inquiry_search_failed"}';
        const grid = win._my_Page00_G1;
        const values = grid?.arrData;
        const count = /^총\s*(\d+)\s*건$/.exec(plain(win.rnoCnt));
        if (!count || grid?.arrRows?.length !== Number(count[1])) return '{}';
        const collectExisting = request.collect_existing_keys === true;
        const adviserId = plain(request.advisor_id);
        if (!collectExisting && !adviserId) return '{"error":"inquiry_identity_unavailable"}';
        const mode = app.mode === 'visit' ? 'G4B001' : 'G4B002';
        const slotStart = time(app.time).match(/^(\d{1,2}):(\d{2})(?:\s*~|$)/);
        const appointment = slotStart ? date(app.date) + ' ' + slotStart[1].padStart(2, '0') + ':' + slotStart[2] : '';
        const keys = new Set();
        const duplicates = new Set();
        const matches = new Set();
        for (let row = 0; row < grid.arrRows.length; row++) {
            const key = historyKey(field => values?.[field]?.[row]);
            if (!key) {
                if (collectExisting) return '{"error":"inquiry_identity_unavailable"}';
                continue;
            }
            if (keys.has(key)) duplicates.add(key);
            keys.add(key);
            const status = plain(values.CNSL_STT_CD?.[row]);
            if (!collectExisting && plain(values.STF_MNGT_NO?.[row]) === adviserId &&
                plain(values.CNSL_TTL?.[row]) === app.title && plain(values.ASK_CTNT?.[row]) === app.content &&
                plain(values.CNSL_TYPE_CD?.[row]) === mode && (status === 'G4C001' || status === 'G4C002') &&
                (app.mode !== 'visit' || (appointment && dateAndTime(values.CNSL_DTTM?.[row]) === appointment))) {
                matches.add(key);
            }
        }
        for (const key of duplicates) matches.delete(key);
        return JSON.stringify({receipt_keys: [...(collectExisting ? keys : matches)]});
    }

    if (request.op === 'OpenAdvisors') {
        return activate(form, node(form, 'F_SRCH.BTN_SRCH')) ? '{"opened":true}' : '{}';
    }

    if (request.op === 'ReadAdvisors') {
        const popup = frameFor('WEESDV0080');
        if (!popup) {
            // Closing the picker can drop the WebView callback. Verify its returned professor on the form.
            const returnedId = plain(form?.w.C_STF_MNGT_NO);
            return request.advisor && returnedId && (!request.advisor_id || returnedId === request.advisor_id) &&
                formAdvisorRows(returnedId).length === 1 ? '{"selected":true}' : '{}';
        }
        let rows;
        if (request.name_query || request.advisor_source === 'general') {
            const search = searchAdvisors(popup, plain(request.name_query || request.advisor));
            if (search.error) return JSON.stringify({error: search.error});
            if (!search.rows) return '{}';
            rows = search.rows;
        } else {
            const sources = request.advisor_source ? [request.advisor_source] : ['department', 'mentor'];
            const groups = sources.map(source => advisorRows(popup, source));
            if (groups.some(group => !group)) return '{}';
            rows = groups.flat();
        }
        if (!request.advisor) return JSON.stringify({advisors: rows.map(item => item.advisor)});
        let matches = rows.filter(({advisor}) => person(advisor.name) === person(request.advisor) &&
            (!request.department || advisor.department === request.department) &&
            (!request.advisor_id || advisor.portal_id === request.advisor_id));
        if (matches.length > 1 && matches[0].advisor.portal_id &&
            matches.every(item => item.advisor.portal_id === matches[0].advisor.portal_id)) matches = matches.slice(0, 1);
        if (matches.length !== 1) return '{"error":"advisor_unavailable"}';
        const {advisor, grid, row, spec} = matches[0];
        const tab = advisorTab(popup, spec);
        const events = popup.w[spec.page]?.[spec.group]?.Data;
        if (!tab || !grid.SetRowNo || !events?.OnCLICK || !events?.OnDBLCLK) return '{}';
        tab.click();
        grid.SetRowNo(row);
        if (person(grid.GetValue('KOR_NM')) !== person(advisor.name) ||
            (advisor.portal_id && plain(grid.GetValue('STF_MNGT_NO')) !== advisor.portal_id)) return '{}';
        events.OnCLICK(grid);
        events.OnDBLCLK();
        return '{"selected":true}';
    }

    if (request.op === 'ConfirmReady' || request.op === 'Confirm') {
        if (!form?.w.__knuCounselingSaving) return '{}';
        for (const frame of frames) {
            const button = node(frame, 'frmBtn5.btnOk');
            const message = (frame.d.body?.innerText || '').replace(/\s+/g, '');
            const expected = /(?:상담신청(?:을)?|자료를저장|저장)하시겠습니까\?/.test(message);
            if (button && !button.disabled && expected && !frame.w.__knuCounselingConfirmed) {
                if (request.op === 'ConfirmReady') return '{"ready":true}';
                frame.w.__knuCounselingConfirmed = true;
                if (activate(frame, button)) return '{"confirmed":true}';
                frame.w.__knuCounselingConfirmed = false;
            }
        }
        return '{}';
    }

    if (!form) return '{}';
    if (request.op === 'SetMode') {
        const staffId = request.advisor_id || plain(form.w.C_STF_MNGT_NO);
        const matchedRows = formAdvisorRows(staffId);
        const grid = form.w._my_Page00_G1;
        if (matchedRows.length !== 1) return '{}';
        grid.SetRowNo(matchedRows[0]);
        if (person(grid.GetValue('KOR_NM')) !== person(request.advisor) ||
            (staffId && plain(grid.GetValue('STF_MNGT_NO')) !== staffId)) return '{}';
        const mode = request.mode === 'visit' ? 'OFF' : 'ON';
        const column = mode + '_CNSL';
        const button = grid.GetCellNode(column);
        const event = form.w.Page00?.G1?.[column];
        if (!button || button.disabled || !event?.OnCLICK) return '{}';
        event.OnCLICK(button, grid);
        return form.w.P_TYPE === mode ? JSON.stringify({set: true, advisor_id: plain(grid.GetValue('STF_MNGT_NO'))}) : '{}';
    }

    const topicControls = new Map();
    for (let row = 0; row < 10; row++) {
        for (const column of ['ONE', 'TWO', 'THREE', 'FOUR']) {
            const label = text(node(form, 'G2.' + column + '_NM' + row));
            if (label) topicControls.set(label, node(form, 'G2.' + column + row));
        }
    }
    const slots = [];
    if (request.mode === 'visit') {
        const grid = Object.values(form.w).find(value => value?.arrRows && value?.arrData && value?.divPos === 'G3');
        for (let row = 0; row < (grid ? grid.arrRows.length : 200); row++) {
            const day = date(grid?.arrData.RESER_DT?.[row] || text(node(form, 'G3.RESER_DT' + row)));
            const hour = time(grid?.arrData.TM?.[row] || text(node(form, 'G3.TM' + row)));
            if (day && hour) slots.push({date: day, time: hour, row});
        }
    }
    if (request.op === 'ReadOptions') {
        if (!topicControls.size) return '{}';
        return JSON.stringify({topics: [...topicControls.keys()], slots: slots.map(({date, time}) => ({date, time}))});
    }

    if (request.op === 'Prepare') {
        if (!app || !app.title || app.title.length > 100 || !app.content || app.content.length > 2000 ||
            !Array.isArray(app.topics) || app.topics.length < 1 || app.topics.length > 4) return '{"error":"invalid_fields"}';
        const visitSlot = slots.find(slot => slot.date === date(app.date) && slot.time === time(app.time));
        if (app.mode === 'visit' && !visitSlot) return '{"error":"slot_unavailable"}';
        if (!topicControls.size) return '{}';
        if (app.topics.some(topic => !topicControls.get(topic))) return '{"error":"topics_unavailable"}';
        const title = node(form, 'F1.CNSL_TTL_my_inputBox') || node(form, 'F1.CNSL_TTL');
        const body = form.d.querySelector('#F1 > table > tbody > tr:nth-child(7) > td.mi75 > div > div');
        const save = node(form, 'F_TOPMENU.BTN_SAVE');
        if (!title || !body || !save) return '{}';
        if (visitSlot) {
            const grid = Object.values(form.w).find(value => value?.divPos === 'G3' && value?.arrData);
            grid?.SetRowNo?.(visitSlot.row);
            if (!activate(form, node(form, 'G3.OFF_CNSL' + visitSlot.row))) return '{"error":"slot_unavailable"}';
        }
        const controls = form.w.Webcrea?.GetObjectById?.('F1');
        const write = (element, field, value) => {
            if (controls?.SetValue && controls?.GetValue) {
                try {
                    controls.SetValue(field, value);
                    if (plain(controls.GetValue(field)) === value) return true;
                } catch (_) { /* The form can expose only the generated DOM input. */ }
            }
            if ('value' in element) element.value = value;
            else {
                const editable = element.isContentEditable ? element :
                    element.querySelector('textarea,input,[contenteditable="true"],[contenteditable="plaintext-only"]');
                if (!editable) return false;
                editable.focus();
                if ('value' in editable) editable.value = value;
                else editable.textContent = value;
                element = editable;
            }
            element.dispatchEvent(new form.w.Event('input', {bubbles: true}));
            element.dispatchEvent(new form.w.Event('change', {bubbles: true}));
            return plain('value' in element ? element.value : element.textContent) === value;
        };
        if (!write(title, 'CNSL_TTL', app.title) || !write(body, 'ASK_CTNT', app.content)) return '{"error":"invalid_fields"}';
        for (const topic of app.topics) {
            if (!activate(form, topicControls.get(topic))) return '{"error":"topics_unavailable"}';
        }
        form.w.__knuCounselingPrepared = true;
        return '{"ready":true}';
    }

    if (request.op === 'Save' && form.w.__knuCounselingPrepared) {
        if (form.w.__knuCounselingSaving) return '{"saving":true}';
        form.w.__knuCounselingSaving = true;
        return activate(form, node(form, 'F_TOPMENU.BTN_SAVE')) ? '{"saving":true}' : '{"error":"invalid_fields"}';
    }
    return '{}';
})
