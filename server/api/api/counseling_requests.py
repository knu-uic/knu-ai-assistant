"""Immutable counseling requests and retry-safe portal submission."""

import hashlib
import json
from uuid import UUID

from psycopg.rows import dict_row

from api.auth_sessions import is_auth_session_active
from api.crypto import decrypt_secret, encrypt_secret
from api.portal_reauth import reconnect_portal
from api.sessions import load_portal_session
from db.pool import sync_pool
from sync import counseling
from sync.portal_auth import PortalLoginRejected


def with_portal_session(student_id, session_id, operation):
    state = load_portal_session(student_id)
    if state:
        try:
            return operation(state)
        except PortalLoginRejected:
            pass
    state = reconnect_portal(student_id, session_id)
    if state:
        try:
            return operation(state)
        except PortalLoginRejected:
            pass
    return {"status": "needs_reconnect", "success": False, "needs_reconnect": True,
            "message": "학교 계정을 다시 연결해주세요."}


def create_request(student_id, advisor, mode, date, time, title, content, topics, advisor_department=None):
    if mode == "visit":
        if not date or not time:
            raise ValueError("방문 상담 날짜와 시간을 선택해주세요.")
        date, time = counseling._slot_date(date), counseling._slot_time(time)
        if not date or not time:
            raise ValueError("방문 상담 날짜와 시간이 올바르지 않습니다.")
    else:
        date = time = None
    details = dict(advisor=advisor.strip(), mode=mode, date=date, time=time,
                   title=title.strip(), content=content.strip(),
                   topics=sorted({topic.strip() for topic in topics if topic.strip()}))
    if advisor_department:
        details["advisor_department"] = advisor_department.strip()
    if not all(details[key] for key in ("advisor", "title", "content", "topics")):
        raise ValueError("상담 교수, 제목, 내용, 주제를 입력해주세요.")
    identity = {**details, "advisor": counseling._advisor_name(details["advisor"])}
    fingerprint = hashlib.sha256(json.dumps(identity, ensure_ascii=False, sort_keys=True).encode()).hexdigest()
    encrypted = encrypt_secret(json.dumps(details, ensure_ascii=False))
    with sync_pool.connection() as conn, conn.cursor(row_factory=dict_row) as cur:
        cur.execute("""
            INSERT INTO counseling_request (student_id, fingerprint, encrypted_request)
            VALUES (%s, %s, %s)
            ON CONFLICT (student_id, fingerprint) DO UPDATE SET fingerprint = excluded.fingerprint
            RETURNING id, encrypted_request, status
        """, (student_id, fingerprint, encrypted))
        row = cur.fetchone()
    return _public(row)


def _public(row):
    details = json.loads(decrypt_secret(row["encrypted_request"]))
    mode = "방문" if details["mode"] == "visit" else "온라인"
    slot = f"\n일시 {details['date']} {details['time']}" if details["date"] else ""
    department = f" · {details['advisor_department']}" if details.get("advisor_department") else ""
    summary = (f"상담 신청 최종 확인\n교수 {details['advisor']}{department}\n방식 {mode}{slot}\n"
               f"제목 {details['title']}\n내용 {details['content']}\n주제 {', '.join(details['topics'])}")
    return {**details, "confirmation_id": str(row["id"]), "summary": summary,
            "status": {"draft": "confirmation_required", "checking": "verification_required",
                       "submitted": "submitted"}[row["status"]]}


def list_requests(student_id: str) -> list[dict]:
    with sync_pool.connection() as conn, conn.cursor(row_factory=dict_row) as cur:
        cur.execute("""
            SELECT id, encrypted_request, status, created_at
            FROM counseling_request
            WHERE student_id = %s AND status IN ('checking', 'submitted')
            ORDER BY created_at DESC, id DESC
            LIMIT 30
        """, (student_id,))
        items = []
        for row in cur.fetchall():
            item = _public(row)
            items.append({key: item.get(key) for key in (
                "confirmation_id", "status", "advisor", "advisor_department", "mode", "title", "date", "time",
            )} | {"created_at": row["created_at"].isoformat()})
        return items


def confirm_request(student_id: str, session_id: str, request_id: UUID) -> dict | None:
    # A session lock spans the portal action. The marker is committed before
    # the first write, so even a process crash leaves only reconciliation to do.
    key = int.from_bytes(request_id.bytes[:8], "big", signed=True)
    with sync_pool.connection() as conn, conn.cursor(row_factory=dict_row) as cur:
        cur.execute("SELECT id, status, encrypted_request FROM counseling_request WHERE id = %s AND student_id = %s",
                    (request_id, student_id))
        row = cur.fetchone()
        if row is None:
            return None
        cur.execute("SELECT pg_try_advisory_lock(%s) AS locked", (key,))
        if not cur.fetchone()["locked"]:
            return {"status": "submitting"}
        try:
            cur.execute("SELECT status FROM counseling_request WHERE id = %s", (request_id,))
            status = cur.fetchone()["status"]
            if status == "submitted":
                return {"status": "submitted", "submitted": True}

            def mark(status):
                cur.execute("UPDATE counseling_request SET status = %s WHERE id = %s", (status, request_id))
                conn.commit()

            details = json.loads(decrypt_secret(row["encrypted_request"]))
            checking = status == "checking"

            def run(state):
                nonlocal checking
                if checking:
                    return counseling.check_counseling_submission(student_id, state, **details)

                def before_save():
                    nonlocal checking
                    if not is_auth_session_active(session_id, f"portal:{student_id}"):
                        raise PortalLoginRejected("학교 계정으로 다시 로그인해주세요.")
                    mark("checking")
                    checking = True

                return counseling.submit_online_counseling(
                    student_id, state, details["advisor"], details["mode"], details["date"], details["time"],
                    details["title"], details["content"], details["topics"], before_save=before_save,
                    **({"advisor_department": details["advisor_department"]} if details.get("advisor_department") else {}),
                )

            try:
                result = with_portal_session(student_id, session_id, run)
            except Exception:
                if checking:
                    return {"status": "verification_required"}
                raise
            if result.get("submitted"):
                mark("submitted")
                return {"status": "submitted", "submitted": True}
            if result.get("needs_reconnect"):
                return result
            if checking:
                return {"status": "verification_required"}
            return result
        finally:
            conn.rollback()
            cur.execute("SELECT pg_advisory_unlock(%s)", (key,))
