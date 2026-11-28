(function (request) {
    if (location.protocol !== 'https:') return '{}';
    const host = location.hostname;
    if (request.op === 'login_status' && host === 'kncu.kongju.ac.kr' && location.pathname === '/xn-sso/gw-cb.php') {
        const message = document.body?.innerText?.replace(/\s+/g, ' ') || '';
        return JSON.stringify({ authentication_failed: message.includes('사용자 인증에 실패하였습니다') });
    }
    if (request.op === 'login' && host === 'kncu.kongju.ac.kr') {
        const form = document.forms.form1;
        const id = form?.elements.login_user_id;
        const password = form?.elements.login_user_password;
        if (!id || !password) return '{}';
        if (!request.password) return JSON.stringify({ login_ready: true });
        id.value = request.student_id; password.value = request.password;
        for (const input of [id, password]) input.dispatchEvent(new Event('input', { bubbles: true }));
        const submit = document.querySelector('a[href*="OnLogon"]') || form.querySelector('[type="submit"]');
        if (!submit) return '{}';
        submit.click();
        return JSON.stringify({ login_submitted: true });
    }
    if (host !== 'knulms.kongju.ac.kr') return '{}';
    if (request.op === 'reset') { delete window.__knuLmsJob; return '{}'; }
    if (request.op === 'poll') return JSON.stringify(window.__knuLmsJob || { missing: true });
    const lecturesOnly = request.op === 'start_lectures';
    if ((!lecturesOnly && request.op !== 'start') || window.__knuLmsJob) return '{}';
    const job = window.__knuLmsJob = { running: true, step: 'LMS 계정 확인 중…' };
    const observedAt = Date.now();
    const base = 'https://knulms.kongju.ac.kr';
    async function get(path, learningx = false) {
        const url = new URL(path, base);
        if (url.origin !== base || !/^\/(api\/v1|learningx\/api\/v1)\//.test(url.pathname)) throw Error('unsafe_url');
        const headers = { Accept: 'application/json' };
        if (learningx && request.learningx_token) headers.Authorization = 'Bearer ' + request.learningx_token;
        const redirect = request.emit_courses ? 'manual' : 'error';
        const response = await fetch(url.href, { credentials: 'include', headers, redirect });
        if (response.type === 'opaqueredirect' || (response.status >= 300 && response.status < 400)) throw Error('session_redirect');
        if (!response.ok) throw Error('http_' + response.status);
        const text = await response.text();
        const data = JSON.parse(text.replace(/^while\s*\(\s*1\s*\)\s*;\s*/, ''));
        return { data, link: response.headers.get('Link') || '' };
    }
    async function pages(path) {
        const all = []; let next = path;
        for (let i = 0; next && i < 100; i++) {
            const response = await get(next);
            if (!Array.isArray(response.data)) throw Error('invalid_list');
            all.push(...response.data);
            if (all.length > 10000) throw Error('too_many_items');
            const match = response.link.match(/<([^>]+)>\s*;\s*rel="next"/);
            next = match ? match[1] : null;
        }
        if (next) throw Error('too_many_pages');
        return all;
    }
    function day(value) {
        if (!value) return null;
        const parsed = new Date(value);
        return Number.isNaN(parsed.getTime()) ? null : parsed.toISOString().slice(0, 10);
    }
    function safeUrl(value) {
        if (!value) return null;
        const url = new URL(value, base);
        return url.origin === base && !url.username && !url.password ? url.href : null;
    }
    async function readCanvasTasks(courses, add) {
        job.step = 'LMS 과제·일정 수집 중…';
        const todos = await pages('/api/v1/users/self/todo?per_page=100');
        for (const item of todos) {
            const a = item.assignment || {};
            const url = a.html_url || item.html_url;
            add(a.id ? 'assignment:' + a.id : 'todo:' + (url || item.type || item.title), 'assignment', a.name || item.title,
                item.course?.id || a.course_id, a.due_at, url, false, item.course?.name, a.unlock_at || a.created_at,
                item.type === 'submitting' ? false : null);
        }
        const start = new Date(Date.now() - 7 * 86400000).toISOString();
        const end = new Date(Date.now() + 45 * 86400000).toISOString();
        const planner = await pages('/api/v1/planner/items?per_page=100&start_date=' + encodeURIComponent(start) + '&end_date=' + encodeURIComponent(end));
        for (const item of planner) {
            const type = String(item.plannable_type || '').toLowerCase();
            const taskType = type === 'quiz' ? 'quiz' :
                ['assignment', 'sub_assignment'].includes(type) ? 'assignment' :
                type.includes('discussion') ? 'notice' : null;
            if (!taskType) continue;
            const p = item.plannable || {}, url = item.html_url || p.html_url;
            const key = type === 'assignment' && item.plannable_id ? 'assignment:' + item.plannable_id : 'planner:' + (item.plannable_id || item.id || url || item.title);
            const submissions = item.submissions;
            const submitted = typeof submissions?.submitted === 'boolean' ? submissions.submitted :
                submissions?.missing === true ? false : null;
            add(key, taskType, item.title || p.title || p.name,
                item.course_id || p.course_id, p.due_at || item.plannable_date || item.todo_date, url,
                item.planner_override?.marked_complete || submitted || submissions?.excused,
                item.context_name, p.posted_at || p.unlock_at || p.created_at, submitted);
        }
        const announcementStart = new Date(Date.now() - 14 * 86400000).toISOString().slice(0, 10);
        job.step = 'LMS 공지 수집 중…';
        async function readAnnouncements(courseIds) {
            const contexts = courseIds.map(id => '&context_codes[]=course_' + id).join('');
            const notices = await pages('/api/v1/announcements?per_page=100&start_date=' + announcementStart + contexts);
            for (const item of notices) {
                const courseId = Number(/^(?:course_)(\d+)$/.exec(item.context_code || '')?.[1]) ||
                    (courseIds.length === 1 ? courseIds[0] : null);
                if (!courseIds.includes(courseId)) throw Error('invalid_announcement_context');
                if (!/^[1-9][0-9]*$/.test(String(item.id))) continue;
                const url = safeUrl(item.html_url) || base + '/courses/' + courseId + '/discussion_topics/' + item.id;
                add('announcement:' + item.id, 'notice', item.title, courseId, item.posted_at, url, false, null, item.posted_at);
            }
        }
        const announcementCourses = [...new Set(courses.map(course => course.course_id))].sort((a, b) => a - b);
        for (let index = 0; index < announcementCourses.length; index += 50) {
            const ids = announcementCourses.slice(index, index + 50);
            try { await readAnnouncements(ids); }
            catch (error) {
                if (ids.length === 1 || !['http_400', 'http_403', 'http_414'].includes(error.message)) throw error;
                for (const id of ids) await readAnnouncements([id]);
            }
        }
    }
    (async () => {
        let coursesRaw;
        let courses;
        if (lecturesOnly) {
            courses = request.courses;
        } else {
            const profile = (await get('/api/v1/users/self/profile')).data;
            const identifiers = ['login_id', 'sis_user_id', 'integration_id'].filter(k => profile[k]).map(k => String(profile[k]).trim());
            if (!identifiers.length || identifiers[0] !== request.student_id) throw Error('account_mismatch');
            if (request.auth_only) { job.success = true; job.authenticated = true; return; }
            job.step = 'LMS 강의 목록 수집 중…';
            coursesRaw = await pages('/api/v1/courses?enrollment_state=active&per_page=100&include[]=term&include[]=favorites');
            courses = coursesRaw.filter(c => Number.isInteger(c.id) && c.id > 0)
                .map(c => ({ course_id: c.id, course_name: String(c.name || c.course_code || '강의 ' + c.id).slice(0, 200),
                    term: typeof c.term?.name === 'string' ? c.term.name : undefined }));
            if (request.emit_courses) job.courses = courses;
        }
        const names = new Map(courses.map(c => [c.course_id, c.course_name]));
        const tasks = new Map();
        function add(external_id, task_type, title, courseId, due, url, done = false, courseName = null, activity = null, submitted = null) {
            const previous = tasks.get(external_id);
            const activityTime = activity ? Date.parse(activity) : NaN;
            const deadline = task_type !== 'notice' && typeof due === 'string' && due.includes('T') ? Date.parse(due) : NaN;
            tasks.set(external_id, { id: 0, external_id, task_type, title: String(title || 'LMS 항목').slice(0, 2000),
                course_name: String(courseName || names.get(Number(courseId)) || previous?.course_name || '').slice(0, 200) || null,
                due_date: day(due) || previous?.due_date || null,
                progress: null, url: safeUrl(url) || previous?.url || null, is_done: !!done,
                activity_at: Number.isFinite(activityTime) ? activityTime : previous?.activity_at ?? null,
                due_at: Number.isFinite(deadline) ? deadline : previous?.due_at ?? null,
                is_submitted: submitted ?? previous?.is_submitted ?? null });
        }
        if (!lecturesOnly) await readCanvasTasks(courses, add);
        const lectureDetailCourseIds = [];
        for (let index = 0; index < courses.length; index++) {
            const course = courses[index], id = course.course_id;
            job.step = 'LMS 강의 수집 중… ' + (index + 1) + '/' + courses.length;
            let learningx = null;
            if (request.learningx_token) {
                try {
                    const data = (await get('/learningx/api/v1/courses/' + id + '/modules?include_detail=true', true)).data;
                    learningx = Array.isArray(data) ? data : data.modules || data.data || data.items || data.result;
                    if (!Array.isArray(learningx)) throw Error('invalid_modules');
                } catch (_) { learningx = null; }
            }
            if (learningx !== null) {
                lectureDetailCourseIds.push(id);
                for (const module of learningx) for (const item of module.module_items || []) {
                    const content = item.content_data || {};
                    if (item.content_type !== 'attendance_item' || item.completed === true || item.attendance_status === 'attendance' ||
                        !['mp4', 'movie', 'readystream', 'everlec'].includes(String(content.item_content_data?.content_type || '').toLowerCase()) || item.module_item_id == null) continue;
                    add('lecture_item:' + id + ':' + item.module_item_id, 'lecture',
                        module.title ? module.title + ' · ' + item.title : item.title, id, content.due_at,
                        '/courses/' + id + '/modules/items/' + item.module_item_id, false, null, content.unlock_at);
                }
            } else {
                const modules = await pages('/api/v1/courses/' + id + '/modules?include[]=items&include[]=content_details&per_page=100');
                for (const module of modules) {
                  const items = module.items_count > (module.items || []).length
                      ? await pages('/api/v1/courses/' + id + '/modules/' + module.id + '/items?per_page=100&include[]=content_details') : module.items || [];
                  for (const item of items) {
                    if (item.type !== 'ExternalTool' || !item.completion_requirement || item.completion_requirement.completed === true) continue;
                    add('lecture_item:' + id + ':' + item.id, 'lecture', module.name ? module.name + ' · ' + item.title : item.title,
                        id, item.content_details?.due_at, item.html_url || '/courses/' + id + '/modules',
                        false, null, item.content_details?.unlock_at || module.unlock_at);
                  }
                }
            }
        }
        let favorites;
        if (lecturesOnly) {
            favorites = null;
        } else if (coursesRaw.every(c => typeof c.is_favorite === 'boolean')) {
            favorites = coursesRaw.filter(c => c.is_favorite);
        } else {
            try { favorites = await pages('/api/v1/users/self/favorites/courses?per_page=100'); }
            catch (error) { favorites = null; }
        }
        const ids = new Set();
        const list = [...tasks.values()].sort((a, b) => a.external_id.localeCompare(b.external_id));
        for (const item of list) {
            let hash = 0;
            for (const ch of item.external_id) hash = (Math.imul(hash, 31) + ch.charCodeAt(0)) | 0;
            let id = -((hash >>> 0) % 2147483646 + 1);
            while (ids.has(id)) id = id === -2147483647 ? -1 : id - 1;
            ids.add(id); item.id = id;
        }
        job.data = { courses, tasks: list, lecture_detail_course_ids: lectureDetailCourseIds, observedAt,
            announcementSyncedAt: observedAt, announcementReconciledAt: observedAt,
            favorite_courses: favorites ? favorites.map(c => c.name || c.course_code).filter(Boolean) : [],
            favorite_course_ids: favorites ? [...new Set(favorites.map(c => c.id).filter(id => Number.isInteger(id) && id > 0))] : null,
            deleted_ids: [] };
        delete job.courses;
        job.success = true;
    })().catch(error => { job.error = /^(?:http_[0-9]+|account_mismatch|session_redirect)$/.test(error.message) ? error.message : 'collection_failed'; })
        .finally(() => { job.running = false; });
    return JSON.stringify({ started: true });
})
