(function (request) {
    const windows = [], seen = new Set();
    function visit(w, id) {
        if (seen.has(w)) return;
        seen.add(w);
        try {
            const d = w.document;
            const u = new URL(w.location.href);
            if (u.protocol !== 'https:' || !(u.hostname === 'kongju.ac.kr' || u.hostname.endsWith('.kongju.ac.kr'))) return;
            windows.push({ w, d, id, path: u.origin + u.pathname });
            for (const el of d.querySelectorAll('iframe,frame')) {
                try { visit(el.contentWindow, el.id || el.name || ''); } catch (_) { /* cross-origin frame */ }
            }
        } catch (_) { /* cross-origin frame */ }
    }
    visit(window, 'top');
    function arr(frame, grid) {
        try {
            const source = frame.w.Webcrea?.GetObjectById(grid)?.arrData;
            if (!source) return null;
            const out = {};
            for (const k of Object.keys(source)) if (k !== '_my_data_seq_') out[k] = source[k];
            return out;
        } catch (_) { return null; }
    }
    function count(a) { return a ? Math.max(0, ...Object.values(a).filter(Array.isArray).map(v => v.length)) : 0; }
    function value(a, col, i = 0) { return a?.[col]?.[i] == null ? '' : String(a[col][i]); }
    function plainText(document, text) {
        if (!/<\/?[a-z][^>]*>|&(?:#\w+|\w+);/i.test(text)) return text.trim();
        const template = document.createElement('template');
        template.innerHTML = text.replace(/<br\s*\/?>|<\/(?:p|div|li|tr)>/gi, '\n');
        template.content.querySelectorAll('script,style').forEach(el => el.remove());
        return template.content.textContent.trim();
    }
    function grid(a, spec, codeMap, title) {
        const n = Math.max(0, ...spec.map(([, col]) => a?.[col]?.length || 0));
        const rows = [];
        // The portal replaces Array.from with a legacy implementation that ignores mapFn.
        // Do not depend on mutable page-level polyfills when converting the extracted dataset.
        for (let i = 0; i < n; i++) {
            rows.push(spec.map(([, col, code]) => {
                const v = value(a, col, i);
                return code && v && Object.prototype.hasOwnProperty.call(codeMap, v) ? codeMap[v] : v;
            }));
        }
        return { title, columns: spec.map(([label]) => label), rows };
    }
    if (request.op === 'login') {
        for (const f of windows) {
            if (!['portal.kongju.ac.kr', 'login.kongju.ac.kr'].includes(new URL(f.path).hostname)) continue;
            const id = f.d.querySelector('input[id="frmIlban.sg_uid"]');
            const password = f.d.querySelector('input[id="frmIlban.sg_pwd"]');
            const submit = f.d.querySelector('input[id="frmIlban.pb_i_login"]');
            if (!id || !password || !submit) continue;
            if (!request.password) return JSON.stringify({ login_ready: true });
            let idControl, passwordControl;
            try {
                idControl = f.w.Webcrea?.GetObjectById('frmIlban.sg_uid');
                passwordControl = f.w.Webcrea?.GetObjectById('frmIlban.sg_pwd');
            } catch (_) { /* standard HTML inputs remain available */ }
            id.value = request.student_id;
            password.value = request.password;
            const runtimeWasSynced = !passwordControl?.GetValue || passwordControl.GetValue() === request.password;
            if (idControl?.SetValue) idControl.SetValue(request.student_id);
            else id.dispatchEvent(new f.w.Event('input', { bubbles: true }));
            if (passwordControl?.SetValue) passwordControl.SetValue(request.password);
            else password.dispatchEvent(new f.w.Event('input', { bubbles: true }));
            if (passwordControl?.GetValue && passwordControl.GetValue() !== request.password) {
                return JSON.stringify({ login_ready: true, login_value_mismatch: true });
            }
            submit.click();
            return JSON.stringify({ login_submitted: true, runtime_was_synced: runtimeWasSynced });
        }
        return JSON.stringify({ login_ready: false, window_count: windows.length, host: window.location.hostname });
    }
    if (request.op === 'open_knuis') {
        const now = Date.now();
        if (window.__knuPortalClickedAt && now - window.__knuPortalClickedAt < 3000) {
            return JSON.stringify({ waiting: true });
        }
        for (const f of windows) {
            const b = f.d.querySelector('img[id="frmsystem.imgsys1"]') || f.d.querySelector('img[id="frmsystem_s.imgsys1"]') || f.d.querySelector('img[alt="통합정보시스템"]');
            if (b) {
                window.__knuPortalClickedAt = now;
                try {
                    if (f.w.Webcrea?.OnCLICK) f.w.Webcrea.OnCLICK(b);
                    else b.click();
                } catch (_) {
                    b.click();
                }
                return JSON.stringify({ clicked: true });
            }
        }
        return '{}';
    }
    if (request.op === 'session_status') {
        const origin = 'https://knuis-s.kongju.ac.kr';
        if (!windows.some(f => f.w === window && f.path === origin + '/index.jsp')) return '{}';
        if (!windows.some(f => f.id === 'LeftFrame' && f.path === origin + '/View/MDI_S/leftMenuS.html' &&
            typeof f.w.Page00?.funcLeft?.fn_runFileMDI === 'function')) return '{}';

        // The integrated shell displays the signed-in account in its header.
        const banner = windows.find(f => f.path === origin + '/View/MDI_S/mainMenuS.html');
        const identity = new Set();
        const headerText = banner?.d.body?.innerText || '';
        for (const match of headerText.matchAll(/\(\s*(\d{5,16})\s*,\s*(?:학부생|대학원생|학생)\s*\)/g)) {
            identity.add(match[1]);
        }
        // Alternate portal layouts may expose the login only in their built-in start page.
        const startPage = windows.find(f => f.path === origin + '/View/HAKSA/HE/HECV/WHHECV0170.html');
        const viewer = String(startPage?.w.L_USER_ID ?? '').trim();
        if (/^\d{5,16}$/.test(viewer)) identity.add(viewer);
        if (identity.size !== 1) return '{}';
        return JSON.stringify({ student_id: identity.values().next().value });
    }
    if (request.op === 'open_menu') {
        const left = windows.find(f => f.id === 'LeftFrame' && f.w.Page00?.funcLeft?.fn_runFileMDI);
        if (!left) return '{}';
        if (request.reuse_key) {
            const matches = path => path?.startsWith('https://knuis-s.kongju.ac.kr/View/') &&
                path.endsWith('/' + request.frame + '.html');
            const opened = window.__knuPickMenuOpens ||= Object.create(null);
            const previous = opened[request.menu];
            const frame = windows.find(f => matches(f.path));
            const awaitTab = request.await_tab === true;
            if (previous?.key === request.reuse_key) {
                if ((frame && frame.d !== previous.document) || (!awaitTab && !previous.document)) {
                    opened[request.menu] = {key: request.reuse_key};
                    return '{"menu_opened":true}';
                }
                if (!awaitTab || previous.document || previous.frameElement || window.document.getElementById(request.frame) ||
                    Date.now() - previous.attemptedAt < 1500) return '{}';
            }
            if (frame) {
                if (request.activate_tab) left.w.Page00.funcLeft.fn_runFileMDI(request.menu, 0);
                if (!request.reload_tab && request.reuse_eclass_reader &&
                    frame.w.__knuEclassBoards?.done && !frame.w.__knuEclassAction) {
                    delete frame.w.__knuEclassBoards;
                    opened[request.menu] = {key: request.reuse_key};
                    return '{"menu_opened":true,"frame_reused":true}';
                }
                const reader = window.__knuPickEclassRead;
                if (reader?.document === frame.d && !reader.done) {
                    reader.detaching = true;
                }
                // Refresh this frame's data and per-operation Webcrea callbacks while retaining its MDI tab.
                opened[request.menu] = {key: request.reuse_key, document: frame.d};
                frame.w.location.reload();
                return '{}';
            }
            if (awaitTab) {
                if (request.reload_tab && previous?.key !== request.reuse_key) {
                    const tab = windows.flatMap(f => Array.from(f.d.querySelectorAll('iframe,frame')))
                        .find(element => matches(element.src));
                    if (tab) {
                        // A network error can replace the frame document while the MDI tab retains its URL.
                        opened[request.menu] = {key: request.reuse_key, frameElement: tab};
                        tab.src = tab.src;
                        return '{}';
                    }
                }
                // The integrated shell can be visible before the menu's data has initialized.
                // Wait for the requested frame instead of treating an early dispatch as success.
                opened[request.menu] = {key: request.reuse_key, attemptedAt: Date.now()};
                try { left.w.Page00.funcLeft.fn_runFileMDI(request.menu, 0); } catch (_) {}
                return '{}';
            }
            opened[request.menu] = {key: request.reuse_key};
        }
        left.w.Page00.funcLeft.fn_runFileMDI(request.menu, 0);
        return '{"menu_opened":true}';
    }
    if (request.op === 'eclass_write') {
        const w = window;
        const forms = {
            Question: ['WHHECV0090.html', 'QST', 'F_TOPMENU.BTN_SAVE', 1000],
            BoardPost: ['WHHECV0130.html', 'NOTFY', 'BTN_SAVE', 2000],
        };
        if (!Object.prototype.hasOwnProperty.call(forms, request.action)) return '{}';
        const [file, prefix, confirmationId, maxBody] = forms[request.action];
        if (!windows.some(f => f.w === w && f.path === 'https://knuis-s.kongju.ac.kr/View/HAKSA/HE/HECV/' + file)) return '{}';
        if (w.__knuEclassWrite) return JSON.stringify(w.__knuEclassWrite);
        const operation = request.operation ?? 'Save';
        if (!['Save', 'Delete', 'RemoveAttachment'].includes(operation)) return '{"write_status":"form_changed"}';
        const modifying = request.post_id != null;
        if ((modifying && !/^[0-9]+$/.test(request.post_id)) || (!modifying && operation !== 'Save')) {
            return '{"write_status":"wrong_course"}';
        }
        const portal = w.Webcrea;
        const scope = portal?.GetObjectById('F_SRCH');
        const title = portal?.GetObjectById('F1');
        const body = portal?.GetObjectById('F2');
        const save = w.document.getElementById('F_TOPMENU.BTN_SAVE');
        const remove = w.document.getElementById('F_TOPMENU.BTN_DEL');
        const attach = w.document.getElementById('BTN.APPEND_BTN');
        const trigger = operation === 'Delete' ? remove : operation === 'RemoveAttachment' ? attach : save;
        const fileForm = portal?.GetObjectById('F3');
        const dialog = w.Master00?.commFunc;
        const form = w.Page00?.funcMain;
        const onConfirm = form?.fn_msgboxReturn;
        if (!scope?.GetValue || !title?.SetValue || !body?.SetValue ||
            typeof dialog?.fn_MsgBox !== 'function' || typeof onConfirm !== 'function' ||
            !scope.GetValue('SUBJ_CD') || !scope.GetValue('DECS_NO')) return '{"write_status":"loading"}';
        if (String(w.P_DIV) !== (modifying ? '1' : '2') ||
            String(title.GetValue(prefix + '_NO') ?? '').trim() !== (request.post_id ?? '') ||
            Number(scope.GetValue('YYYY')) !== request.year || Number(scope.GetValue('SHTM')) !== request.semester ||
            String(scope.GetValue('SUBJ_CD')) !== request.code ||
            String(scope.GetValue('DECS_NO')).padStart(2, '0') !== request.section) {
            return JSON.stringify({ write_status: 'wrong_course' });
        }
        if (!trigger || trigger.disabled || (operation === 'Save' && save.value !== '저장') ||
            (operation === 'Delete' && remove.value !== '삭제') ||
            (operation === 'RemoveAttachment' && !fileForm?.GetValue('REAL_FILE_NM'))) {
            return '{"write_status":"form_changed"}';
        }
        if (operation === 'Save' && (typeof request.title !== 'string' || typeof request.body !== 'string' ||
            !request.title.trim() || !request.body.trim() || request.title.length > 250 || request.body.length > maxBody ||
            /[\x00-\x08\x0b\x0c\x0e-\x1f]/.test(request.title + request.body))) {
            return JSON.stringify({ write_status: 'invalid_fields' });
        }
        const upload = request.upload;
        if (upload && (operation !== 'Save' || !attach || attach.disabled ||
            !/^\/View\/HAKSA\/HE\/HECV\/__knupick_report_[a-f0-9]{32}$/.test(upload.path) ||
            !Number.isSafeInteger(upload.size) || upload.size < 1 || upload.size > 30720000 ||
            typeof upload.name !== 'string' || !upload.name || typeof w.DataTransfer !== 'function' ||
            typeof w.Master00?.commFile?.fn_fileAttach !== 'function' || !portal.CreateObject || !portal.GetEventNode)) {
            return '{"write_status":"invalid_file"}';
        }
        if (request.prepare_only) return '{"write_status":"ready"}';

        const job = w.__knuEclassWrite = { write_status: 'preparing' };
        const oldDialog = dialog.fn_MsgBox;
        const setPostId = () => {
            const postId = String(title.GetValue(prefix + '_NO') ?? '').trim();
            if (/^[0-9]+$/.test(postId)) job.post_id = postId;
        };
        const confirmId = operation === 'Delete' ? 'F_TOPMENU.BTN_DEL' : operation === 'RemoveAttachment'
            ? (request.action === 'Question' ? 'BTN.APPEND_BTN' : 'APPEND_BTN') : confirmationId;
        const prompt = operation === 'Delete' ? /^(삭제처리|자료를삭제)하시겠습니까\?$/ :
            operation === 'RemoveAttachment' ? /^첨부파일을삭제하시겠습니까\?$/ : /^자료를저장하시겠습니까\?$/;
        const click = () => {
            trigger.click();
            if (job.write_status === 'preparing') job.write_status = 'form_changed';
        };
        try {
            if (operation === 'Save') {
                title.SetValue(prefix + '_TTL', request.title);
                body.SetValue(prefix + '_CTNT', request.body);
                const normalize = value => String(value ?? '').replace(/\r\n/g, '\n');
                if (title.GetValue(prefix + '_TTL') !== request.title ||
                    normalize(body.GetValue(prefix + '_CTNT')) !== normalize(request.body)) {
                    job.write_status = 'invalid_fields';
                    return JSON.stringify(job);
                }
            }
            dialog.fn_MsgBox = function (_, style, message) {
                const compact = String(message).replace(/\s/g, '');
                if (job.write_status === 'preparing' && String(style).toUpperCase() === 'YESNO' &&
                    prompt.test(compact) && w.g_MSGBOX_INDEX === confirmId) {
                    job.write_status = upload ? 'uploading' : 'awaiting_school';
                    onConfirm.call(form, 'YES');
                    setPostId();
                } else if (['awaiting_school', 'uploading'].includes(job.write_status) &&
                    /^자료가(저장|삭제)되었습니다\.?$/.test(compact)) {
                    setPostId();
                    job.write_status = 'sent';
                } else if (['awaiting_school', 'uploading'].includes(job.write_status) && /^(저장|삭제)중오류/.test(compact)) {
                    job.write_status = 'school_error';
                } else if (['awaiting_school', 'uploading'].includes(job.write_status) &&
                    compact.endsWith('제대로입력되었는지확인하시기바랍니다.')) {
                    job.write_status = 'invalid_fields';
                } else if (['attaching', 'uploading'].includes(job.write_status) &&
                    /파일명|첨부파일|확장자/.test(compact)) {
                    job.write_status = job.write_status === 'attaching' ? 'attachment_rejected' : 'invalid_file';
                }
            };
            if (upload) {
                const onUploadFinished = form.fn_fileUploadStatus;
                if (typeof onUploadFinished === 'function') {
                    form.fn_fileUploadStatus = function (success, ...args) {
                        const result = onUploadFinished.call(this, success, ...args);
                        if (job.write_status === 'uploading') {
                            setPostId();
                            job.write_status = success === true ? 'awaiting_school' : 'invalid_file';
                        }
                        return result;
                    };
                }
                job.write_status = 'attaching';
                (async () => {
                    try {
                        const response = await w.fetch(upload.path, { cache: 'no-store', redirect: 'error', credentials: 'same-origin' });
                        if (!response.ok || response.headers.get('X-KNU-PICK-Local-File') !== '1') throw Error('file_response');
                        const blob = await response.blob();
                        if (blob.size !== upload.size) throw Error('file_size');
                        const transfer = new w.DataTransfer();
                        transfer.items.add(new w.File([blob], upload.name, { type: upload.type }));
                        const create = portal.CreateObject;
                        const event = portal.GetEventNode;
                        let input;
                        portal.CreateObject = function (kind, ...args) {
                            const node = create.call(this, kind, ...args);
                            if (kind === 'upload file' && node instanceof w.HTMLInputElement && node.type === 'file') {
                                input = node;
                                input.click = () => {};
                            }
                            return node;
                        };
                        portal.GetEventNode = function (...args) { return args.length ? event.apply(this, args) : attach; };
                        try { w.Master00.commFile.fn_fileAttach(80, 30720000); }
                        finally { portal.CreateObject = create; portal.GetEventNode = event; }
                        if (!input) throw Error('file_input');
                        delete input.click;
                        input.files = transfer.files;
                        input.dispatchEvent(new w.Event('change', { bubbles: true }));
                        for (let check = 0; check < 20 && job.write_status === 'attaching'; check++) {
                            if (Number(w.L_UPLOAD_DIV) === 1 && fileForm?.GetValue('REAL_FILE_NM') === upload.name) {
                                job.write_status = 'preparing';
                                click();
                                return;
                            }
                            await new Promise(resolve => w.setTimeout(resolve, 150));
                        }
                        if (job.write_status === 'attaching') job.write_status = 'attachment_rejected';
                    } catch (_) { job.write_status = job.write_status === 'attaching' ? 'attachment_rejected' : 'unconfirmed'; }
                })();
            } else click();
        } catch (_) {
            job.write_status = job.write_status === 'preparing' ? 'form_changed' : 'unconfirmed';
        } finally {
            if (!['attaching', 'uploading'].includes(job.write_status)) dialog.fn_MsgBox = oldDialog;
        }
        return JSON.stringify(job);
    }
    if (request.op === 'eclass_question_replies') {
        const frame = windows.find(f => f.path === 'https://knuis-s.kongju.ac.kr/View/HAKSA/HE/HECV/WHHECV0110.html');
        if (!frame) return '{}';
        const { w, d } = frame;
        const target = request.target;
        const identity = [w.P_YYYY, w.P_SHTM, w.P_SUBJ_CD, w.P_DECS_NO, w.P_QST_NO];
        if (identity.some(v => v == null || String(v).trim() === '')) return '{}';
        const normalizeSection = v => String(v ?? '').trim().padStart(2, '0');
        if (Number(w.P_YYYY) !== target.year || Number(w.P_SHTM) !== target.semester ||
            String(w.P_SUBJ_CD) !== target.code || normalizeSection(w.P_DECS_NO) !== target.section ||
            String(w.P_QST_NO) !== target.post_id) return JSON.stringify({ error: 'replies_unavailable' });

        const rows = arr(frame, 'G1');
        const rowCount = String(w.rowCnt ?? '').match(/^총\s*(\d+)\s*건$/);
        if (!rowCount || !Array.isArray(rows?.ANS_NO) || rows.ANS_NO.length !== Number(rowCount[1]) ||
            (rows.ANS_NO.length === 0 && target.answer_count > 0)) return '{}';
        if (rows.ANS_NO.length && rows.ANS_CTNT?.length !== rows.ANS_NO.length) return '{}';
        const replies = [];
        const seenIds = new Set();
        for (let i = 0; i < rows.ANS_NO.length; i++) {
            const id = value(rows, 'ANS_NO', i);
            const questionId = value(rows, 'QST_NO', i);
            const courseCode = value(rows, 'SUBJ_CD', i);
            const section = value(rows, 'DECS_NO', i);
            if (!id || seenIds.has(id) || (questionId && questionId !== target.post_id) ||
                (courseCode && courseCode !== target.code) || (section && normalizeSection(section) !== target.section)) {
                return JSON.stringify({ error: 'replies_unavailable' });
            }
            seenIds.add(id);
            replies.push({
                id, body: plainText(d, value(rows, 'ANS_CTNT', i)),
                author: value(rows, 'NM', i), date: value(rows, 'INPT_DTTM', i),
            });
        }
        return JSON.stringify({ success: true, replies });
    }
    if (request.op === 'eclass_boards' || request.op === 'eclass_action') {
        const frame = windows.find(f => f.path === 'https://knuis-s.kongju.ac.kr/View/HAKSA/HE/HECV/WHHECV0170.html');
        if (!frame || (request.tab_read_key && frame.d.readyState !== 'complete')) {
            return '{"waiting_for":"eclass_frame"}';
        }
        const w = frame.w;
        const viewer = String(w.L_USER_ID ?? '').trim();
        if (!viewer) return '{"waiting_for":"eclass_viewer"}';
        if (viewer !== request.student_id) return JSON.stringify({ error: 'account_mismatch' });
        const portal = w.Webcrea;
        const courseGrid = portal?.GetObjectById('G1');
        const courseRows = courseGrid?.arrData;
        const year = Number(w.L_YYYY), semester = Number(w.L_SHTM);
        if (!year || ![1, 2].includes(semester) || !Array.isArray(courseRows?.SUBJ_CD)) return '{"waiting_for":"eclass_courses"}';
        const name = s => String(s ?? '').normalize('NFC').replace(/\s+/g, ' ').trim();
        const section = s => String(s ?? '').trim().padStart(2, '0');
        const portalKeys = courseRows.SUBJ_CD.map((code, i) => ({
            row: i, code: String(code), name: name(value(courseRows, 'SUBJ_NM', i)),
            section: section(value(courseRows, 'DECS_NO', i)),
        }));
        function matchCourse(canvas) {
            const term = String(canvas.term ?? '').match(/^(\d{4})년(?:도)?\s*([12])학기$/);
            const label = name(canvas.course_name).match(/^(.*?)\s+(\d{1,2})\s*분반$/);
            if (!term || !label || Number(term[1]) !== year || Number(term[2]) !== semester) return null;
            const options = portalKeys.filter(row => row.name === label[1] && row.section === section(label[2]));
            return options.length === 1 ? { id: canvas.course_id, ...options[0] } : null;
        }
        function selectCourse(course) {
            courseGrid._Set_RowNo(course.row);
            if (String(courseGrid.GetValue('SUBJ_CD')) !== course.code ||
                section(courseGrid.GetValue('DECS_NO')) !== course.section) throw Error('wrong_course');
            w.Page00.G1.Data.OnCLICK(courseGrid);
        }
        if (request.op === 'eclass_action') {
            if (!courseRows.SUBJ_CD.length || !w.Page00?.G1?.Data?.OnCLICK || !courseGrid._Set_RowNo) return '{}';
            if (w.__knuEclassAction) return JSON.stringify(w.__knuEclassAction);
            const course = matchCourse(request.course);
            if (!course) return JSON.stringify({ error: 'wrong_course' });
            const actions = {
                Question: { id: 'F5.BTN7', label: '질의사항등록' },
                BoardPost: { id: 'F5.BTN8', label: '게시판등록' },
            };
            const job = w.__knuEclassAction = { working: true };
            const belongs = () => String(w.L_USER_ID ?? '').trim() === request.student_id &&
                Number(w.L_YYYY) === year && Number(w.L_SHTM) === semester &&
                String(w.L_SUBJ_CD) === course.code && section(w.L_DECS_NO) === course.section;
            function failAction(error) { Object.assign(job, { working: false, error }); }

            const readQuestion = request.action === 'ReadQuestion';
            if (readQuestion || Object.prototype.hasOwnProperty.call(actions, request.action)) {
                if (request.post_id != null) {
                    if (readQuestion && (request.year !== year || request.semester !== semester)) {
                        failAction('wrong_course');
                        return JSON.stringify(job);
                    }
                    const question = readQuestion || request.action === 'Question';
                    const gridId = question ? 'G4' : 'G5';
                    const numberField = question ? 'QST_NO' : 'NOTFY_NO';
                    const controlField = readQuestion ? 'QST_TTL' : question ? 'UPT_YN' : 'NOTFY_TTL';
                    const grid = portal.GetObjectById(gridId);
                    const view = w.Page00[gridId];
                    if (!/^[0-9]+$/.test(request.post_id) || !grid?._Set_RowNo ||
                        typeof grid.MSVDataParser !== 'function' || !view?.Data?.OnCLICK || !view?.[controlField]?.OnCLICK) {
                        failAction('action_unavailable');
                        return JSON.stringify(job);
                    }
                    const parser = grid.MSVDataParser;
                    const timer = w.setTimeout(() => {
                        grid.MSVDataParser = parser;
                        failAction('action_unavailable');
                    }, 8000);
                    grid.MSVDataParser = function (...args) {
                        const result = parser.apply(this, args);
                        const rows = this.arrData;
                        if (!Array.isArray(rows?.SUBJ_CD) || !rows.SUBJ_CD.every((code, i) =>
                            String(code) === course.code && section(value(rows, 'DECS_NO', i)) === course.section)) return result;
                        grid.MSVDataParser = parser;
                        w.clearTimeout(timer);
                        w.setTimeout(() => {
                            try {
                                const i = rows.SUBJ_CD.findIndex((_, row) => value(rows, numberField, row) === request.post_id);
                                if (i < 0 || !belongs() || value(rows, 'IPTR_ID', i).trim() !== viewer) {
                                    failAction('post_unavailable');
                                    return;
                                }
                                grid._Set_RowNo(i);
                                if (String(grid.GetValue(numberField)) !== request.post_id ||
                                    String(grid.GetValue('IPTR_ID')).trim() !== viewer) throw Error('wrong_post');
                                view.Data.OnCLICK(grid);
                                if (question && !readQuestion && String(grid.GetValue('UPT_YN')).trim() !== '수정') throw Error('not_editable');
                                const target = { year, semester, code: course.code, section: course.section };
                                if (readQuestion) {
                                    const count = value(rows, 'ANS_CNT', i).trim();
                                    if (/^0+$/.test(count)) {
                                        Object.assign(job, { working: false, success: true, replies: [] });
                                        return;
                                    }
                                    target.post_id = request.post_id;
                                    if (/^\d{1,9}$/.test(count)) target.answer_count = Number(count);
                                }
                                view[controlField].OnCLICK(null, grid);
                                Object.assign(job, { working: false, popup_requested: true, target });
                            } catch (_) { failAction('action_unavailable'); }
                        }, 0);
                        return result;
                    };
                    try { selectCourse(course); }
                    catch (_) {
                        grid.MSVDataParser = parser;
                        w.clearTimeout(timer);
                        failAction('wrong_course');
                    }
                    return JSON.stringify(job);
                }
                if (readQuestion) {
                    failAction('replies_unavailable');
                    return JSON.stringify(job);
                }
                const action = actions[request.action];
                const control = frame.d.getElementById(action.id);
                if (!control || control.disabled || control.value !== action.label) failAction('action_unavailable');
                else {
                    try {
                        selectCourse(course);
                        if (!belongs()) throw Error('wrong_course');
                        control.click();
                        Object.assign(job, { working: false, popup_requested: true, target: {
                            year, semester, code: course.code, section: course.section,
                        } });
                    } catch (_) { failAction('action_unavailable'); }
                }
                return JSON.stringify(job);
            }
            if (request.action !== 'Report' || !/^[0-9]+$/.test(request.report_id)) {
                failAction('action_unavailable');
                return JSON.stringify(job);
            }

            const reports = portal.GetObjectById('G3');
            if (typeof reports?.MSVDataParser !== 'function' || !reports._Set_RowNo ||
                !w.Page00?.G3?.Data?.OnCLICK || !w.Page00.G3.SUBMIT?.OnCLICK) {
                failAction('action_unavailable');
                return JSON.stringify(job);
            }
            const parser = reports.MSVDataParser;
            const ready = () => {
                const rows = reports.arrData;
                const candidates = (rows.RPDC_NO || []).map((_, i) => i).filter(i =>
                    value(rows, 'RPDC_NO', i) === request.report_id &&
                    value(rows, 'SUBJ_CD', i) === course.code &&
                    section(value(rows, 'DECS_NO', i)) === course.section);
                if (!belongs() || candidates.length !== 1) { failAction('report_unavailable'); return; }
                const i = candidates[0];
                const label = value(rows, 'SUBMIT', i);
                const deadline = value(rows, 'CLSE_DTTM', i).replace(/\D/g, '').slice(0, 8);
                const schoolToday = String(w.G_CURRENT_DATE ?? '');
                if (!['제출', '제출(수정)'].includes(label) ||
                    (/^\d{8}$/.test(schoolToday) && deadline.length === 8 && deadline < schoolToday)) {
                    failAction('report_unavailable');
                    return;
                }
                const file = request.upload;
                if (!file || !/^\/View\/HAKSA\/HE\/HECV\/__knupick_report_[a-f0-9]{32}$/.test(file.path) ||
                    !Number.isSafeInteger(file.size) || file.size < 1 || file.size > 30720000 ||
                    typeof file.name !== 'string' || !file.name || typeof w.DataTransfer !== 'function') {
                    failAction('invalid_report_file');
                    return;
                }
                if ((label === '제출(수정)') !== request.replacing) {
                    failAction('report_status_changed');
                    return;
                }
                const previousTime = value(rows, 'SUBMT_DTTM', i);
                if (typeof request.previous_submitted_at === 'string' && previousTime !== request.previous_submitted_at) {
                    failAction('report_status_changed');
                    return;
                }
                const dialog = w.Master00?.commFunc;
                if (!dialog?.fn_MsgBox || !portal.CreateObject || !portal.GetEventNode) {
                    failAction('action_unavailable');
                    return;
                }

                async function submitFile() {
                    let dispatched = false;
                    try {
                        const response = await w.fetch(file.path, { cache: 'no-store', redirect: 'error', credentials: 'same-origin' });
                        if (!response.ok || response.headers.get('X-KNU-PICK-Local-File') !== '1') throw Error('local_file');
                        const blob = await response.blob();
                        if (blob.size !== file.size) throw Error('file_size');
                        const transfer = new w.DataTransfer();
                        transfer.items.add(new w.File([blob], file.name, { type: file.type }));
                        if (!belongs()) throw Error('wrong_course');
                        reports._Set_RowNo(i);
                        if (String(reports.GetValue('RPDC_NO')) !== request.report_id ||
                            String(reports.GetValue('SUBJ_CD')) !== course.code ||
                            section(reports.GetValue('DECS_NO')) !== course.section) throw Error('wrong_report');
                        const control = [...frame.d.querySelectorAll('td[orgid="SUBMIT"]')].find(cell => {
                            const number = cell.closest('tr')?.querySelector('[orgid="RPDC_NO"]');
                            return number?.textContent.trim() === request.report_id && cell.getAttribute('value') === label;
                        });
                        if (!control) throw Error('report_button_missing');

                        const originalDialog = dialog.fn_MsgBox;
                        dialog.fn_MsgBox = function (_, style, message, profile) {
                            const text = String(message ?? '').replace(/\s/g, '');
                            if (profile === 'Message.InsCmpt' && dispatched) {
                                job.report_status = 'checking';
                                // The school refreshes G3 after marking the report as submitted.
                            } else if (profile === 'Message.InsErr' || /첨부파일업로드가실패/.test(text)) {
                                failAction('report_upload_failed');
                            } else if (/제출기간이종료/.test(text)) {
                                failAction('report_unavailable');
                            } else if (/파일명|첨부파일의사이즈|확장자는허용/.test(text)) {
                                failAction('report_file_rejected');
                            } else if (String(style).toUpperCase() === 'YESNO' &&
                                !(request.replacing && text === '이미제출하셨습니다다시제출하시겠습니까?')) {
                                failAction('action_unavailable');
                            }
                        };

                        let readRetries = 0;
                        reports.MSVDataParser = function (...args) {
                            const result = parser.apply(this, args);
                            if (job.report_status !== 'checking') return result;
                            const fresh = this.arrData;
                            const row = (fresh.RPDC_NO || []).findIndex((_, j) =>
                                value(fresh, 'RPDC_NO', j) === request.report_id &&
                                value(fresh, 'SUBJ_CD', j) === course.code &&
                                section(value(fresh, 'DECS_NO', j)) === course.section);
                            const status = value(fresh, 'SUBMT_YN', row);
                            const submittedAt = value(fresh, 'SUBMT_DTTM', row);
                            if (row >= 0 && ['Y', '1', '제출'].includes(status) &&
                                submittedAt && submittedAt !== previousTime) {
                                Object.assign(job, { working: false, report_status: 'sent', submission: status,
                                    submitted_at: submittedAt });
                                reports.MSVDataParser = parser;
                                dialog.fn_MsgBox = originalDialog;
                            } else if (readRetries < 2 && typeof portal.Refresh === 'function') {
                                readRetries++;
                                w.setTimeout(() => {
                                    if (job.report_status === 'checking') portal.Refresh('G3');
                                }, 800);
                            }
                            return result;
                        };

                        const originalCreate = portal.CreateObject;
                        const originalEvent = portal.GetEventNode;
                        let input;
                        portal.CreateObject = function (kind, ...args) {
                            const element = originalCreate.call(this, kind, ...args);
                            if (kind === 'upload file' && element instanceof w.HTMLInputElement && element.type === 'file') {
                                input = element;
                                // The user selected this file in Android before pressing Submit.
                                input.click = () => {};
                            }
                            return element;
                        };
                        portal.GetEventNode = function (...args) { return args.length ? originalEvent.apply(this, args) : control; };
                        try {
                            w.Page00.G3.Data.OnCLICK(reports);
                            w.Page00.G3.SUBMIT.OnCLICK(control, reports);
                        } finally {
                            portal.CreateObject = originalCreate;
                            portal.GetEventNode = originalEvent;
                        }
                        if (job.error) return;
                        if (!input) throw Error('file_input_missing');
                        delete input.click;
                        input.files = transfer.files;
                        if (input.files.length !== 1 || input.files[0].size !== file.size) throw Error('file_input');
                        dispatched = true;
                        job.report_status = 'uploading';
                        input.dispatchEvent(new w.Event('change', { bubbles: true }));
                    } catch (_) {
                        if (dispatched) Object.assign(job, { working: false, report_status: 'unconfirmed' });
                        else failAction('invalid_report_file');
                    }
                }
                submitFile();
            };
            const timer = w.setTimeout(() => {
                reports.MSVDataParser = parser;
                failAction('report_unavailable');
            }, 12000);
            reports.MSVDataParser = function (...args) {
                const result = parser.apply(this, args);
                const rows = this.arrData;
                if (Array.isArray(rows?.SUBJ_CD) && rows.SUBJ_CD.every((code, i) =>
                    String(code) === course.code && section(value(rows, 'DECS_NO', i)) === course.section)) {
                    reports.MSVDataParser = parser;
                    w.clearTimeout(timer);
                    w.setTimeout(() => { try { ready(); } catch (_) { failAction('report_unavailable'); } }, 0);
                }
                return result;
            };
            try { selectCourse(course); }
            catch (_) {
                reports.MSVDataParser = parser;
                w.clearTimeout(timer);
                failAction('wrong_course');
            }
            return JSON.stringify(job);
        }
        const specs = [
            ['Board', 'G5', 'NOTFY', 'NM', 'INPT_DTTM'],
            ['LectureNotes', 'G2', 'NOTI', 'KOR_NM', 'INPT_DTTM'],
            ['Questions', 'G4', 'QST', 'NM', 'INPT_DTTM'],
            ['Reports', 'G3', 'RPDC', 'KOR_NM', 'CLSE_DTTM'],
        ].filter(([category]) => request.category == null || category === request.category)
            .map(([category, id, prefix, author, date]) => ({
            category, grid: portal.GetObjectById(id), prefix, author, date,
        }));
        if (!specs.length || !w.Page00?.G1?.Data?.OnCLICK || !courseGrid._Set_RowNo ||
            specs.some(spec => typeof spec.grid?.MSVDataParser !== 'function')) return '{"waiting_for":"eclass_grids"}';
        const readKey = request.tab_read_key;
        const existing = readKey ? window.__knuPickEclassRead : w.__knuEclassBoards;
        const prior = existing && (!readKey || existing.key === readKey) ? existing : null;
        const working = job => JSON.stringify(readKey ? {
            working: true, progress: job.next,
            retry_tab: job.reloadRequested || undefined,
            data: Object.keys(job.snapshot.courses).length > (request.boards_seen || 0) ? job.snapshot : undefined,
        } : { working: true });
        if (prior?.done || (prior && (!readKey || prior.document === frame.d))) {
            return prior.done ? JSON.stringify({ success: true, data: prior.snapshot,
                skipped: readKey ? prior.skipped : undefined }) : working(prior);
        }
        const matches = request.courses.map(matchCourse).filter(Boolean);
        const unique = matches.filter(course => matches.filter(other => other.row === course.row).length === 1);
        const snapshot = prior?.snapshot || { year, semester, courses: {} };
        if (snapshot.year !== year || snapshot.semester !== semester) return '{"error":"wrong_course"}';
        if (request.category != null || unique.length !== request.courses.length) snapshot.incomplete = true;
        const job = prior || { key: readKey, snapshot, done: false, next: 0,
            retried: false, skipped: 0, courseIds: unique.map(course => course.id) };
        if (prior?.inFlight && !prior.reloadRequested) {
            // The common reader restarted a stalled tab before Webcrea returned a result.
            job.retried = true;
        }
        job.document = frame.d;
        job.detaching = false;
        job.reloadRequested = false;
        job.inFlight = false;
        w.__knuEclassBoards = job;
        if (readKey) window.__knuPickEclassRead = job;
        const currentDocument = () => job.document === frame.d && !job.reloadRequested && !job.detaching;

        async function readCourse(course) {
            const restore = [];
            let timer;
            try {
                // Wait for the requested Webcrea parsers, including successful empty tables.
                const loaded = Promise.all(specs.map(({ grid }) => new Promise(resolve => {
                    const original = grid.MSVDataParser;
                    grid.MSVDataParser = function (...args) {
                        const result = original.apply(this, args);
                        const rows = this.arrData;
                        if (Array.isArray(rows?.SUBJ_CD) && rows.SUBJ_CD.every((code, i) =>
                            String(code) === course.code && section(value(rows, 'DECS_NO', i)) === course.section)) resolve(rows);
                        return result;
                    };
                    restore.push(() => { grid.MSVDataParser = original; });
                })));
                selectCourse(course);
                const datasets = await Promise.race([loaded, new Promise((_, reject) => {
                    timer = w.setTimeout(() => reject(Error('query_timeout')), 8000);
                })]);
                const boards = {};
                // Webcrea changes Array.prototype.entries on the integrated portal page.
                for (let index = 0; index < specs.length; index++) {
                    const { category, prefix, author, date } = specs[index];
                    const rows = datasets[index];
                    const ids = new Set();
                    const posts = rows.SUBJ_CD.map((_, i) => ({
                        id: value(rows, prefix + '_NO', i),
                        title: plainText(frame.d, value(rows, prefix + '_TTL', i)).slice(0, 500),
                        body: plainText(frame.d, value(rows, prefix + '_CTNT', i)).slice(0, 12000),
                        author: value(rows, author, i).slice(0, 150),
                        date: value(rows, date, i).slice(0, 45),
                        attachment: value(rows, 'REAL_FILE_NM', i).slice(0, 500),
                        submission: value(rows, 'SUBMT_YN', i).slice(0, 12),
                        submitted_at: value(rows, 'SUBMT_DTTM', i).slice(0, 45),
                    })).filter(post => {
                        if (!post.id || !post.title) throw Error('invalid_board_row');
                        if (ids.has(post.id)) return false;
                        ids.add(post.id);
                        return true;
                    });
                    if (category === 'Board' || category === 'Questions') {
                        const numberRows = new Map(rows.SUBJ_CD.map((_, i) => [value(rows, prefix + '_NO', i), i]));
                        for (const post of posts) {
                            const row = numberRows.get(post.id);
                            post.can_edit = value(rows, 'IPTR_ID', row).trim() === viewer;
                            if (category === 'Questions' && post.can_edit) {
                                const count = value(rows, 'ANS_CNT', row).trim();
                                if (/^\d{1,9}$/.test(count)) post.answer_count = Number(count);
                            }
                            const fileRevision = value(rows, 'REG_FILE_NM', row);
                            if (post.can_edit && post.attachment && fileRevision && w.crypto?.subtle) {
                                const hash = await w.crypto.subtle.digest('SHA-256', new TextEncoder().encode(fileRevision));
                                post.attachment_revision = Array.from(new Uint8Array(hash), byte => byte.toString(16).padStart(2, '0')).join('');
                            }
                        }
                    }
                    boards[category] = posts;
                }
                return boards;
            } finally {
                if (timer !== undefined) w.clearTimeout(timer);
                restore.forEach(undo => undo());
            }
        }
        (async () => {
            try {
                for (; job.next < job.courseIds.length; job.next++) {
                    const course = unique.find(candidate => candidate.id === job.courseIds[job.next]);
                    if (!course) {
                        snapshot.incomplete = true;
                        job.retried = false;
                        job.skipped++;
                        continue;
                    }
                    job.inFlight = true;
                    try {
                        const boards = await readCourse(course);
                        if (!currentDocument()) return;
                        snapshot.courses[course.id] = boards;
                        job.inFlight = false;
                        job.retried = false;
                    } catch (error) {
                        if (!readKey) throw error;
                        if (!currentDocument()) return;
                        job.inFlight = false;
                        if (!job.retried && error?.message === 'query_timeout') job.retried = true;
                        else {
                            job.next++;
                            job.skipped++;
                            job.retried = false;
                            snapshot.incomplete = true;
                        }
                        if (job.next >= job.courseIds.length) break;
                        // Ask the common reader for a fresh tab document before another selection.
                        // A late response with no rows cannot identify its original course.
                        job.reloadRequested = true;
                        return;
                    }
                    if (JSON.stringify(snapshot).length > 150000) {
                        delete snapshot.courses[course.id];
                        snapshot.incomplete = true;
                        break;
                    }
                }
            } catch (_) { snapshot.incomplete = true; }
            finally { if (currentDocument()) job.done = true; }
        })();
        return working(job);
    }
    const frame = request.kind === 1 ? 'WHHSKV0580' : request.frame;
    const target = windows.find(f => f.path.startsWith('https://knuis-s.kongju.ac.kr/View/') &&
        f.path.endsWith('/' + frame + '.html'));
    if (!target) return '{}';
    if (request.kind === 1) {
        const runtime = target.w.Webcrea;
        const form = runtime?.GetObjectById('F_SRCH');
        const timetable = runtime?.GetObjectById('G1');
        const getTerm = () => ({
            year: Number(form?.GetValue('YYYY')),
            semester: Number(form?.GetValue('SHTM')),
        });
        const queriedTerm = () => ({ year: Number(target.w.L_YYYY), semester: Number(target.w.L_SHTM) });
        const validTerm = term => Number.isInteger(term?.year) && term.year >= 1000 && term.year <= 9999 &&
            Number.isInteger(term.semester) && term.semester >= 1 && term.semester <= 4;
        const matchesTerm = (a, b) => a.year === b.year && a.semester === b.semester;
        const extract = (dataset, term) => {
            const clean = x => x.replace(/<br>/g, ' ').replace(/\s+/g, ' ').trim();
            const days = request.specs.TIMETABLE_DAYS;
            const rows = [['교시', ...days.map(([, label]) => label)]];
            for (let i = 0; i < (dataset?.LTTM_CD?.length ?? 0); i++) {
                rows.push([clean(value(dataset, 'LTTM_CD', i)), ...days.map(([col]) => clean(value(dataset, col, i)))]);
            }
            return [{ frame_url: target.path, frame_name: target.id, rows, term }];
        };
        if (!form?.GetValue || !timetable) return '{}';
        const win = target.w;
        const selectedTerm = request.op === 'timetable_term';
        const reported = queriedTerm();
        const current = request.current_regular_term;
        const outdated = validTerm(current) && (!validTerm(reported) || reported.year < current.year ||
            (reported.year === current.year && current.semester === 2 && [1, 3].includes(reported.semester)));
        const query = win.__knuPickTimetableQuery;
        if (query && query.key === request.reuse_key) {
            if (query.failed) return '{"retry_tab":true}';
            return query.data ? JSON.stringify({ success: true, data: query.data }) : '{"progress":1}';
        }
        if (selectedTerm || outdated) {
            const term = selectedTerm ? request.term : current;
            const invalid = '{"invalid_timetable_term":true}';
            if (!validTerm(term)) return invalid;
            const selectedStudent = String(form.GetValue('STD_NO') ?? '').trim();
            const start = win.FuncPage00_G1_OnQUERY;
            const complete = win.FuncPage00_G1_OnPOSTQUERY;
            if (target.d.readyState !== 'complete' || !selectedStudent || selectedStudent !== request.student_id ||
                typeof start !== 'function' || typeof complete !== 'function') return '{}';
            const search = win.Page00?.F_TOPMENU?.BTN_SRCH;
            const button = target.d.getElementById('F_TOPMENU.BTN_SRCH');
            const options = target.d.getElementById('_my_selectbox_items_F_SRCH.SHTM');
            if (!form.SetValue || typeof search?.OnCLICK !== 'function' || !button || button.disabled || !options) return '{}';
            const option = Array.from(options.querySelectorAll('li[role="selectboxitem"]'))
                .find(item => Number(item.getAttribute('code')) === term.semester);
            if (!option) return invalid;
            form.SetValue('YYYY', String(term.year));
            if (getTerm().semester !== term.semester) option.click();
            if (!matchesTerm(getTerm(), term)) return invalid;
            const pending = win.__knuPickTimetableQuery = {key: request.reuse_key, data: null, failed: false};
            // Webcrea takes the callback by value inside OnQUERY. Attach it only to this selected term's request.
            win.FuncPage00_G1_OnQUERY = function (...args) {
                if (!matchesTerm(queriedTerm(), term)) return start.apply(this, args);
                win.FuncPage00_G1_OnPOSTQUERY = function (response, grid, serviceError) {
                    const result = complete.apply(this, arguments);
                    if (serviceError || (response && (response.status !== 200 &&
                        !(response.status === 0 && response.responseText) ||
                        /^\s*(?:<!doctype\s+html|<html\b)/i.test(response.responseText || '')))) {
                        pending.failed = true;
                        return result;
                    }
                    const dataset = arr(target, 'G1');
                    if (Array.isArray(dataset?.LTTM_CD) || timetable.RecordCount?.() === 0) {
                        pending.data = extract(dataset, term);
                    } else pending.failed = true;
                    return result;
                };
                try { return start.apply(this, args); }
                finally { win.FuncPage00_G1_OnPOSTQUERY = complete; }
            };
            try { search.OnCLICK(); }
            catch (_) { pending.failed = true; }
            finally { win.FuncPage00_G1_OnQUERY = start; }
            return pending.failed ? '{"retry_tab":true}' : '{"progress":1}';
        }
        const dataset = arr(target, 'G1');
        if (!validTerm(reported) || !dataset?.LTTM_CD?.length) return '{}';
        return JSON.stringify({ success: true, data: extract(dataset, reported) });
    }
    if (request.op === 'search_all') {
        const win = target.w;
        const callbacks = ['G1', 'G2', 'G3'].map(id => 'FuncPage00_' + id + '_OnPOSTQUERY');
        const pending = win.__knuPickCumulativeQuery;
        if (!pending || pending.key !== request.reuse_key) {
            // The iframe can exist before Webcrea has registered its search controls.
            if (target.d.readyState !== 'complete') return '{}';
            const b = win.Page00?.F_TOPMENU?.BTN_SRCH;
            if (typeof b?.OnCLICK !== 'function' || target.d.getElementById('F_TOPMENU.BTN_SRCH')?.disabled) return '{}';
            try {
                const student = win._my_Page00_F_SRCH1?.GetValue?.('S_STD_NO');
                if (!student || String(student).trim() !== request.student_id) return '{}';
                if (callbacks.some(name => typeof win[name] !== 'function')) return '{}';
                let selected = false;
                for (const select of target.d.querySelectorAll('select')) {
                    const option = Array.from(select.options).find(o => o.text.trim() === '전체');
                    if (!option || select.disabled || option.disabled) continue;
                    select.value = option.value;
                    select.dispatchEvent(new target.w.Event('change', { bubbles: true }));
                    selected = select.value === option.value;
                    break;
                }
                if (!selected) {
                    const semesterId = 'F_SRCH1.S_SHTM';
                    const options = target.d.getElementById('_my_selectbox_items_' + semesterId);
                    const all = options && Array.from(options.querySelectorAll('li[role="selectboxitem"]'))
                        .find(item => (item.getAttribute('svalue') || item.textContent).trim() === '전체');
                    const code = all?.getAttribute('code');
                    const semester = target.d.getElementById(semesterId);
                    if (code == null || !semester || semester.disabled) return '{}';
                    const isAll = () => semester.value.trim() === '전체' && semester.getAttribute('code') === code;
                    if (!isAll()) all.click();
                    selected = isAll();
                }
                if (!selected) return '{}';
                const query = win.__knuPickCumulativeQuery = { key: request.reuse_key, completed: 0, failed: false };
                for (const name of callbacks) {
                    const complete = win[name];
                    win[name] = function (response, grid, serviceError) {
                        win[name] = complete;
                        try {
                            const result = complete.apply(this, arguments);
                            if (serviceError || (response && response.status !== 200 &&
                                !(response.status === 0 && response.responseText))) query.failed = true;
                            query.completed++;
                            return result;
                        } catch (error) {
                            query.failed = true;
                            throw error;
                        }
                    };
                }
                b.OnCLICK();
                return '{"progress":1}';
            } catch (_) {
                return '{"retry_tab":true}';
            }
        }
        if (pending.failed) return '{"retry_tab":true}';
        if (pending.completed < callbacks.length) return JSON.stringify({progress: 1 + pending.completed});
    }
    const raw = {}, codeMap = {};
    for (const id of ['F_SRCH', 'G1', 'G2', 'G3', 'G4', 'F1']) { const a = arr(target, id); if (a) raw[id] = a; }
    target.d.querySelectorAll('li[role="selectboxitem"]').forEach(li => {
        const code = li.getAttribute('code');
        if (code) codeMap[code] = (li.getAttribute('svalue') || li.innerText || '').trim();
    });
    let data = null;
    const s = request.specs;
    if (request.kind === 0 && count(raw.F_SRCH)) {
        const student_id = value(raw.F_SRCH, 'STD_NO').trim(), name = value(raw.F_SRCH, 'NM').trim();
        const major = value(raw.F_SRCH, 'SUST_NM').trim(), year = value(raw.F_SRCH, 'SYEAR');
        const numericYear = year.match(/\d+/)?.[0];
        if (student_id && name && major && numericYear !== undefined && Number(numericYear) <= 12) {
            data = { student_id, name, major, year };
        }
    }
    if (request.kind === 2 && count(raw.G1) && value(raw.G1, '년도')) {
        data = { frame_url: target.path, grids: { G1: grid(raw.G1, s.GRADE_DIST_G1_SPEC, codeMap, '학기별 성적') },
            summary: raw.F1 ? s.GRADE_DIST_F1_SPEC.map(([label, col]) => [label, value(raw.F1, col)]) : null };
    }
    if (request.kind === 3 && count(raw.G1) && value(raw.G1, 'SUBJ_NM')) {
        const grids = {};
        for (const [id, title, key] of [['G1', '과목별 성적', 'CUMULATIVE_G1_SPEC'], ['G2', '학기별 성적', 'CUMULATIVE_G2_SPEC'], ['G3', '이수구분별 학점', 'CUMULATIVE_G3_SPEC']]) {
            if (count(raw[id])) grids[id] = grid(raw[id], s[key], codeMap, title);
        }
        data = { frame_url: target.path, grids };
    }
    if (request.kind === 4 && count(raw.G4) && value(raw.G4, 'SUST_TOT_SUM')) {
        data = {};
        for (const [path, std, taken] of s.GRAD_G4_MAP) {
            let o = data;
            path.slice(0, -1).forEach(k => { o = (o[k] ||= {}); });
            o[path[path.length - 1]] = { '기준': value(raw.G4, std) || '0', '취득': value(raw.G4, taken) || '0' };
        }
    }
    let valid = data !== null;
    if (data?.grids) {
        valid = valid && Object.values(data.grids).every(g => g.rows.length > 0 && g.rows.every(row => Array.isArray(row) && row.length === g.columns.length && row.every(cell => typeof cell === 'string')));
    }
    return JSON.stringify({ success: valid, data });
})
