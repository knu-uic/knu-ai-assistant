"""Read the current student's report list from the KNUIS E-class board."""

from datetime import date, datetime, time, timedelta, timezone
from time import monotonic

from playwright.sync_api import Error as PlaywrightError, sync_playwright

from sync.common import DEFAULT_PORTAL_URL, VISIBLE_KNUIS_BUTTON_SELECTOR
from sync.knuis_sync import open_menu, wait_and_click_in_any_frame
from sync.portal_auth import PortalLoginRejected, _browser_context_options, _has_visible_system_button

_ECLASS_URL = "https://knuis-s.kongju.ac.kr/View/HAKSA/HE/HECV/WHHECV0170.html"
_KST = timezone(timedelta(hours=9))

_READ_COURSES = """() => {
    const grid = window.Webcrea?.GetObjectById('G1');
    const rows = grid?.arrData;
    const reports = window.Webcrea?.GetObjectById('G3');
    const student = String(window.L_USER_ID ?? '').trim();
    const year = Number(window.L_YYYY), term = Number(window.L_SHTM);
    if (!student || !year || ![1, 2].includes(term) ||
        !Array.isArray(rows?.SUBJ_CD) || !window.Page00?.G1?.Data?.OnCLICK ||
        typeof reports?.MSVDataParser !== 'function') return null;
    return {student, year, term, courses: rows.SUBJ_CD.map((code, row) => ({
        row, code: String(code), name: String(rows.SUBJ_NM?.[row] ?? '').trim(),
        section: String(rows.DECS_NO?.[row] ?? '').trim().padStart(2, '0')
    }))};
}"""

_READ_REPORTS = """async ({ student, year, term, course }) => {
    const grid = window.Webcrea.GetObjectById('G1');
    const reports = window.Webcrea.GetObjectById('G3');
    const section = value => String(value ?? '').trim().padStart(2, '0');
    const belongs = () => String(window.L_USER_ID ?? '').trim() === student &&
        Number(window.L_YYYY) === year && Number(window.L_SHTM) === term &&
        String(grid.GetValue('SUBJ_CD')) === course.code &&
        section(grid.GetValue('DECS_NO')) === course.section;
    const original = reports.MSVDataParser;
    let timer;
    try {
        return await new Promise((resolve, reject) => {
            timer = setTimeout(() => reject(Error('Report query timed out')), 8000);
            reports.MSVDataParser = function (...args) {
                const result = original.apply(this, args);
                const data = this.arrData;
                if (!belongs() || !Array.isArray(data?.SUBJ_CD) ||
                    !data.SUBJ_CD.every((code, i) => String(code) === course.code &&
                        section(data.DECS_NO?.[i]) === course.section)) return result;
                const text = (column, i) => String(data[column]?.[i] ?? '').trim();
                const title = document.createElement('template');
                resolve(data.SUBJ_CD.map((_, i) => {
                    title.innerHTML = text('RPDC_TTL', i);
                    return {id: text('RPDC_NO', i), title: title.content.textContent.trim().slice(0, 500),
                            deadline: text('CLSE_DTTM', i), submitted: text('SUBMT_YN', i)};
                }));
                return result;
            };
            grid._Set_RowNo(course.row);
            if (!belongs()) throw Error('Course or account changed');
            window.Page00.G1.Data.OnCLICK(grid);
        });
    } finally {
        clearTimeout(timer);
        reports.MSVDataParser = original;
    }
}"""


def _open_report_board(context, student_id: str):
    page = context.new_page()
    page.set_default_timeout(10_000)
    page.goto(DEFAULT_PORTAL_URL, wait_until="load")
    page.reload(wait_until="load")
    deadline = monotonic() + 10
    while monotonic() < deadline and not page.locator("#LeftFrame").count():
        if _has_visible_system_button(page):
            with context.expect_page(timeout=15_000) as popup:
                if not wait_and_click_in_any_frame(
                    page, VISIBLE_KNUIS_BUTTON_SELECTOR, timeout_sec=4,
                ):
                    raise RuntimeError("Cannot enter KNUIS")
            page = popup.value
            break
        page.wait_for_timeout(250)
    else:
        if not page.locator("#LeftFrame").count():
            if any(frame.locator('input[id="frmIlban.sg_pwd"]').count() for frame in page.frames):
                raise PortalLoginRejected("KNU portal session expired")
            raise RuntimeError("Cannot find KNUIS")

    if not open_menu(page, "1000000086", timeout_sec=15):
        raise RuntimeError("Cannot open the KNUIS E-class menu")
    deadline = monotonic() + 15
    while monotonic() < deadline:
        for frame in page.frames:
            if frame.url.partition("?")[0].partition("#")[0] != _ECLASS_URL:
                continue
            try:
                roster = frame.evaluate(_READ_COURSES)
            except PlaywrightError:
                continue  # The MDI frame may still be navigating.
            if roster is None:
                continue
            if roster["student"] != student_id:
                raise PortalLoginRejected("KNU portal account mismatch")
            return frame, roster
        page.wait_for_timeout(250)
    raise RuntimeError("KNUIS E-class report board did not load")


def _report_deadline(value: str) -> tuple[str | None, int | None]:
    iso = value[:10].replace(".", "-").replace("/", "-") + value[10:]
    try:
        if len(iso) == 10:
            day = date.fromisoformat(iso)
            deadline = datetime.combine(day + timedelta(days=1), time.min, _KST)
        else:
            deadline = datetime.fromisoformat(iso)
            if deadline.tzinfo is None:
                deadline = deadline.replace(tzinfo=_KST)
            day = deadline.astimezone(_KST).date()
    except ValueError:
        return None, None
    return day.isoformat(), int(deadline.timestamp() * 1000)


def read_portal_reports(student_id: str, storage_state: dict) -> list[dict]:
    """Return reports for all current portal courses only after every list responds."""
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(headless=True)
        try:
            context = browser.new_context(storage_state=storage_state, **_browser_context_options())
            frame, roster = _open_report_board(context, student_id)
            term = {"student": roster["student"], "year": roster["year"], "term": roster["term"]}
            items = []
            seen = set()
            deadline = monotonic() + 80
            for course in roster["courses"]:
                if monotonic() > deadline:
                    raise RuntimeError("KNUIS report collection timed out")
                if not course["code"] or not course["name"]:
                    raise RuntimeError("Incomplete KNUIS course roster")
                label = f"{course['name']} {course['section']}분반"
                for report in frame.evaluate(_READ_REPORTS, {**term, "course": course}):
                    key = f"portal:{term['year']}:{term['term']}:{course['code']}:{course['section']}:{report['id']}"
                    if not report["id"] or not report["title"] or key in seen:
                        continue
                    seen.add(key)
                    due_date, cutoff = _report_deadline(report["deadline"])
                    submitted = report["submitted"].upper() in {"Y", "1", "제출"}
                    if cutoff is None and submitted:
                        continue
                    items.append({"key": key, "task_type": "report", "title": report["title"],
                                  "course_name": label, "due_date": due_date, "is_done": submitted,
                                  "is_submitted": submitted, **({"deadline_at": cutoff} if cutoff is not None else {})})
            return items
        finally:
            browser.close()


def sync_portal_reports(student_id: str, storage_state: dict) -> None:
    from time import time_ns

    from db.lms import store_portal_reports

    observed_at = time_ns() // 1_000_000
    reports = read_portal_reports(student_id, storage_state)
    store_portal_reports(student_id, observed_at, reports)
