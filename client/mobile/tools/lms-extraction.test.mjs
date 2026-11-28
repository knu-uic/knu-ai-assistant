import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const source = readFileSync(new URL('../androidApp/src/main/assets/lms-extraction.js', import.meta.url), 'utf8');
async function collect(overrides = {}, request = {}) {
  const calls = [];
  const window = {};
  const fixtures = {
    '/api/v1/users/self/profile': { login_id: '20990001', name: '시험 학생' },
    '/api/v1/courses': [{ id: 7, name: '수업' }],
    '/api/v1/users/self/todo': [{ assignment: { id: 11, name: '과제', course_id: 7, due_at: '2026-11-20T00:00:00Z' } }],
    '/api/v1/planner/items': [{ plannable_type: 'assignment', plannable_id: 11, course_id: 7, plannable: { title: '과제' }, submissions: { submitted: true } }],
    '/api/v1/announcements': [{ id: 12, title: '강의 공지', html_url: '/courses/7/discussion_topics/12', posted_at: '2026-11-16T10:25:00Z' }],
    '/api/v1/courses/7/modules': [],
    '/api/v1/users/self/favorites/courses': [{ id: 7, name: '수업' }],
    ...overrides,
  };
  const context = { window, location: new URL('https://knulms.kongju.ac.kr'), URL, document: {},
    fetch: async (url, options) => {
      calls.push({ url, options });
      const fixture = fixtures[new URL(url).pathname];
      if (fixture instanceof Error) throw fixture;
      const status = fixture?.status ?? (fixture === undefined ? 404 : 200);
      return { ok: status >= 200 && status < 300, status, type: fixture?.type,
        text: async () => JSON.stringify(fixture?.body ?? fixture), headers: { get: () => fixture?.link || '' } };
    }, request: { op: 'start', student_id: '20990001', learningx_token: 'fixture-token', ...request } };
  vm.runInNewContext(`(${source})(request)`, context);
  for (let i = 0; window.__knuLmsJob?.running && i < 100; i++) await new Promise(resolve => setImmediate(resolve));
  return { job: JSON.parse(JSON.stringify(window.__knuLmsJob)), calls };
}

test('normalizes and deduplicates Canvas data without storing session or raw profile', async () => {
  const { job, calls } = await collect();
  assert.equal(job.success, true);
  assert.equal(job.data.tasks.length, 2);
  assert.equal(job.data.tasks.find(t => t.external_id === 'assignment:11').is_done, true);
  assert.equal(job.data.tasks.find(t => t.external_id === 'assignment:11').is_submitted, true);
  assert.equal(job.data.tasks.find(t => t.external_id === 'assignment:11').due_at, Date.parse('2026-11-20T00:00:00Z'));
  assert.equal(job.data.tasks.find(t => t.external_id === 'announcement:12').activity_at, Date.parse('2026-11-16T10:25:00Z'));
  assert.ok(job.data.tasks.every(t => t.id < 0));
  assert.ok(calls.every(c => c.options.credentials === 'include' && c.options.redirect === 'error'));
  assert.ok(!JSON.stringify(job.data).includes('fixture-token'));
  assert.deepEqual(job.data.favorite_courses, ['수업']);
  assert.deepEqual(job.data.favorite_course_ids, [7]);
  assert.deepEqual(job.data.lecture_detail_course_ids, []);
});

test('queries several courses together and records the full announcement reconciliation time', async () => {
  const { job, calls } = await collect({
    '/api/v1/courses': [{ id: 7, name: '첫 과목' }, { id: 8, name: '둘째 과목' }],
    '/api/v1/courses/8/modules': [],
    '/api/v1/announcements': [
      { id: 12, context_code: 'course_7', title: '첫 공지' },
      { id: 13, context_code: 'course_8', title: '둘째 공지' },
    ],
  });
  const requests = calls.map(c => new URL(c.url)).filter(url => url.pathname === '/api/v1/announcements');
  assert.equal(requests.length, 1);
  assert.deepEqual(requests[0].searchParams.getAll('context_codes[]'), ['course_7', 'course_8']);
  assert.deepEqual(job.data.tasks.filter(t => t.task_type === 'notice').map(t => t.course_name), ['첫 과목', '둘째 과목']);
  assert.equal(job.data.announcementSyncedAt, job.data.observedAt);
  assert.equal(job.data.announcementReconciledAt, job.data.observedAt);
});

test('LearningX includes only incomplete videos and retains the exact lecture deadline', async () => {
  const due = '2026-11-25T00:15:00+09:00';
  const item = { content_type: 'attendance_item', module_item_id: 20, title: '동영상',
    content_data: { item_content_data: { content_type: 'mp4' }, due_at: due } };
  const { job } = await collect({ '/learningx/api/v1/courses/7/modules': [{ title: '주차', module_items: [item,
    { ...item, module_item_id: 21, completed: true },
    { ...item, module_item_id: 22, content_data: { item_content_data: { content_type: 'pdf' } } },
    { ...item, module_item_id: 23, content_data: { ...item.content_data, item_content_data: { content_type: 'everlec' } } },
    { ...item, module_item_id: 24, attendance_status: 'attendance',
      content_data: { ...item.content_data, item_content_data: { content_type: 'everlec' } } }] }] });
  assert.deepEqual(job.data.tasks.filter(t => t.task_type === 'lecture').map(t => t.external_id), ['lecture_item:7:20', 'lecture_item:7:23']);
  assert.deepEqual(job.data.lecture_detail_course_ids, [7]);
  assert.equal(job.data.tasks.find(t => t.task_type === 'lecture').due_at, Date.parse(due));
});

test('manual lecture extraction reuses the verified Canvas course list without requesting it again', async () => {
  const courses = [{ course_id: 7, course_name: '수업' }];
  const { job, calls } = await collect({
    '/learningx/api/v1/courses/7/modules': [{ title: '2주차', module_items: [{
      content_type: 'attendance_item', module_item_id: 22, title: '동영상',
      content_data: { item_content_data: { content_type: 'mp4' }, due_at: '2026-11-25T00:15:00+09:00' },
    }] }],
  }, { op: 'start_lectures', courses });
  assert.equal(job.success, true);
  assert.deepEqual(job.data.courses, courses);
  assert.deepEqual(job.data.lecture_detail_course_ids, [7]);
  assert.deepEqual(job.data.tasks.map(task => [task.external_id, task.course_name]), [['lecture_item:7:22', '수업']]);
  assert.deepEqual(calls.map(call => new URL(call.url).pathname), ['/learningx/api/v1/courses/7/modules']);
});

test('planner completion is distinct from submission, and calendar entries are not assignments', async () => {
  const { job } = await collect({ '/api/v1/planner/items': [
    { plannable_type: 'assignment', plannable_id: 11, course_id: 7, plannable: { title: '과제' },
      planner_override: { marked_complete: true }, submissions: { submitted: false } },
    { plannable_type: 'calendar_event', plannable_id: 19, course_id: 7, plannable: { title: '일정' } },
  ] });
  const assignments = job.data.tasks.filter(t => t.task_type === 'assignment');
  assert.deepEqual(assignments.map(t => [t.external_id, t.is_done, t.is_submitted]), [['assignment:11', true, false]]);
  assert.ok(job.data.tasks.every(t => t.title !== '일정'));
});

test('missing or mismatched identity aborts before collecting another account', async () => {
  for (const profile of [{}, { login_id: '20999999' }]) {
    const { job, calls } = await collect({ '/api/v1/users/self/profile': profile });
    assert.equal(job.error, 'account_mismatch'); assert.equal(job.data, undefined); assert.equal(calls.length, 1);
  }
});

test('a pagination link cannot send the session to a foreign host', async () => {
  const { job, calls } = await collect({ '/api/v1/courses': { body: [], link: '<https://evil.example/api/v1/courses>; rel="next"' } });
  assert.equal(job.success, undefined); assert.equal(job.data, undefined);
  assert.ok(calls.every(c => new URL(c.url).hostname === 'knulms.kongju.ac.kr'));
});

test('partial failures never publish an empty or incomplete replacement snapshot', async () => {
  const { job } = await collect({ '/api/v1/announcements': new Error('fixture failure') });
  assert.equal(job.success, undefined); assert.equal(job.data, undefined);
});

test('SSO credential filling is restricted to the actual school login host', () => {
  for (const host of ['evil.example', 'kncu.kongju.ac.kr.evil.example']) {
    const result = vm.runInNewContext(`(${source})({op:'login',student_id:'20990001',password:'fixture'})`,
      { location: new URL('https://' + host), document: { get forms() { throw Error('must not access form'); } } });
    assert.equal(result, '{}');
  }
});

test('school identity verification completes before fetching the large LMS datasets', async () => {
  const { job, calls } = await collect({}, { auth_only: true });
  assert.equal(job.success, true);
  assert.equal(job.authenticated, true);
  assert.equal(job.data, undefined);
  assert.equal(calls.length, 1);
  assert.equal(new URL(calls[0].url).pathname, '/api/v1/users/self/profile');
});

test('the verified course list is available while the remaining LMS requests are pending', async () => {
  const window = {};
  let continueReads;
  const waitForRelease = new Promise(resolve => { continueReads = resolve; });
  const course = { id: 7, name: '수업 01분반', term: { name: '2026년도 2학기' }, is_favorite: true };
  const context = { window, location: new URL('https://knulms.kongju.ac.kr'), URL, document: {},
    request: { op: 'start', student_id: '20990001', emit_courses: true },
    fetch: async url => {
      const path = new URL(url).pathname;
      let data = [];
      if (path === '/api/v1/users/self/profile') data = { login_id: '20990001' };
      if (path === '/api/v1/courses') data = [course];
      if (path === '/api/v1/users/self/todo') await waitForRelease;
      return { ok: true, status: 200, text: async () => JSON.stringify(data), headers: { get: () => null } };
    },
  };
  vm.runInNewContext(`(${source})(request)`, context);
  await new Promise(resolve => setImmediate(resolve));
  const poll = () => JSON.parse(vm.runInNewContext(`(${source})({op:'poll'})`, context));
  const early = poll();
  assert.equal(early.running, true);
  assert.deepEqual(early.courses, [{ course_id: 7, course_name: course.name, term: course.term.name }]);
  assert.equal(early.data, undefined);
  continueReads();
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(poll().data.courses, early.courses);
});

test('initial LMS reads report a login redirect without following it or publishing courses', async () => {
  const { job, calls } = await collect({ '/api/v1/users/self/profile': { type: 'opaqueredirect', status: 0 } }, { emit_courses: true });
  assert.equal(job.error, 'session_redirect');
  assert.equal(job.courses, undefined);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].options.redirect, 'manual');
});

test('recognizes the school SSO rejection page without confusing it with the redirect', () => {
  const check = (url, innerText) => JSON.parse(vm.runInNewContext(`(${source})({op:'login_status'})`, {
    location: new URL(url), document: { body: { innerText } },
  }));
  const callback = 'https://kncu.kongju.ac.kr/xn-sso/gw-cb.php';
  const rejection = '사용자 인증에 실패하였습니다.';
  assert.equal(check(callback, rejection).authentication_failed, true);
  assert.equal(check(callback, '이동 중').authentication_failed, false);
  assert.deepEqual(check(callback.replace('kncu.kongju.ac.kr', 'example.test'), rejection), {});
});

test('a redirect losing the old document job is reported as restartable', () => {
  const result = vm.runInNewContext(`(${source})({op:'poll'})`, {
    location: new URL('https://knulms.kongju.ac.kr/learningx/login'), window: {},
  });
  assert.equal(JSON.parse(result).missing, true);
});
