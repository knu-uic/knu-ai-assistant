from api.chat_links import ASSIGNMENT_FRAGMENT as APP_FRAGMENT, LMS_ORIGIN, add_chat_references, render_chat_links


def test_assignment_links_only_resolve_against_tool_rows():
    first = f"{LMS_ORIGIN}/courses/8/assignments/54"
    second = f"{LMS_ORIGIN}/courses/8/assignments/55"
    value, links = add_chat_references("knu_tasks_list", {"tasks": [
        {"task_type": "assignment", "course_id": 8, "title": "3주차 [과제]", "url": first + "?module_item_id=20"},
        {"task_type": "assignment", "course_id": 8, "title": "4주차 과제", "key": "assignment:55"},
        {"task_type": "quiz", "title": "퀴즈", "url": first},
        {"task_type": "assignment", "course_id": 9, "title": "강의 불일치", "url": first},
        {"task_type": "assignment", "title": "학교 외 주소", "url": "https://example.org/courses/8/assignments/54"},
    ]})
    assert [task.get("task_ref") for task in value["tasks"]] == ["8-54", "8-55", None, None, None]

    model_answer = (
        "[별칭](knu-task:8-54)\n[4주차 과제](knu-task:8-55)\n"
        f"[미확인 과제](knu-task:8-99)\n[직접 입력한 주소]({first}{APP_FRAGMENT})"
    )
    assert render_chat_links(model_answer, links) == (
        f"[3주차 \\[과제\\]]({first}{APP_FRAGMENT})\n[4주차 과제]({second}{APP_FRAGMENT})\n"
        f"미확인 과제\n[직접 입력한 주소]({first})"
    )


def test_missing_refs_link_only_unique_titles_in_visible_text():
    base = f"{LMS_ORIGIN}/courses/8/assignments"
    links = {
        "knu-task:8-54": {"title": "4주차 과제", "url": f"{base}/54{APP_FRAGMENT}"},
        "knu-task:8-55": {"title": "중간 과제", "url": f"{base}/55{APP_FRAGMENT}"},
        "knu-task:8-56": {"title": "중간 과제", "url": f"{base}/56{APP_FRAGMENT}"},
    }
    answer = "1. **4주차 과제** · 금요일\n2. 중간 과제\n`4주차 과제`\n[4주차 과제](https://example.org)"
    assert render_chat_links(answer, links) == (
        f"1. **[4주차 과제]({base}/54{APP_FRAGMENT})** · 금요일\n"
        "2. 중간 과제\n`4주차 과제`\n[4주차 과제](https://example.org)"
    )


def test_model_refs_with_unescaped_brackets_are_replaced_once():
    base = f"{LMS_ORIGIN}/courses/8/assignments"
    links = {
        "knu-task:8-54": {"title": "[실습 [A]] 자료구조 과제", "url": f"{base}/54{APP_FRAGMENT}"},
        "knu-task:8-55": {"title": "[필수] 정규화 과제", "url": f"{base}/55{APP_FRAGMENT}"},
    }
    answer = "\n".join([
        "- [[실습 [A]] 자료구조 과제](knu-task:8-54) · 금요일",
        "- [[필수] 정규화 과제](knu-task:8-55)",
        "- [`[필수]` 정규화 과제](knu-task:8-55)",
        "- [[필수] 정규화 과제](https://example.org/notice)",
        "`[[필수] 정규화 과제](knu-task:8-55)`",
    ])
    assert render_chat_links(answer, links) == "\n".join([
        f"- [\\[실습 \\[A\\]\\] 자료구조 과제]({base}/54{APP_FRAGMENT}) · 금요일",
        f"- [\\[필수\\] 정규화 과제]({base}/55{APP_FRAGMENT})",
        f"- [\\[필수\\] 정규화 과제]({base}/55{APP_FRAGMENT})",
        "- [[필수] 정규화 과제](https://example.org/notice)",
        "`[[필수] 정규화 과제](knu-task:8-55)`",
    ])


def test_model_assignment_refs_with_missing_opening_brackets_do_not_leave_fragments():
    base = f"{LMS_ORIGIN}/courses/8/assignments"
    links = {
        "knu-task:8-54": {"title": "[실습] 보고서 (첫 주)", "url": f"{base}/54{APP_FRAGMENT}"},
        "knu-task:8-55": {"title": "연습 과제 6", "url": f"{base}/55{APP_FRAGMENT}"},
        "knu-task:8-56": {"title": "연습 과제 6", "url": f"{base}/56{APP_FRAGMENT}"},
    }
    answer = "\n".join([
        "- [실습] 보고서 (첫 주)](knu-task:8-54) · 금요일",
        "- 연습 과제 6](knu-task:8-56)",
        "- 확인되지 않은 과제](knu-task:8-99)",
        "`연습 과제 6](knu-task:8-56)`",
    ])
    assert render_chat_links(answer, links) == "\n".join([
        f"- [\\[실습\\] 보고서 \\(첫 주\\)]({base}/54{APP_FRAGMENT}) · 금요일",
        f"- [연습 과제 6]({base}/56{APP_FRAGMENT})",
        "- 확인되지 않은 과제",
        "`연습 과제 6](knu-task:8-56)`",
    ])


def test_school_notice_links_use_only_returned_notices_and_keep_original_source():
    url = "https://www.kongju.ac.kr/bbs/notice/123/artclView.do"
    notice = {"source_kind": "notice", "id": 123, "title": "장학금 공지", "url": url}
    value, links = add_chat_references("knu_documents_lookup", {"items": [notice]})
    assert value["items"][0]["notice_ref"] == "knu-notice:123"
    result, search_links = add_chat_references("knu_documents_search", {"candidates": [
        {**notice, "content_id": 123}, {**notice, "content_id": 124, "source_kind": "academic"},
    ]})
    assert "notice_ref" not in result["candidates"][1]
    assert links == search_links
    assert render_chat_links(f"[장학금 공지]({url}) · [없는 공지](knu-notice:124)", links) == (
        f"[장학금 공지]({url}#knu-pick-notice-123) · 없는 공지"
    )
    assert render_chat_links(f"[다른 공지]({url}#knu-pick-notice-999)", links) == f"[다른 공지]({url})"


def test_lecture_links_identify_module_items_and_resolve_unique_short_titles():
    url = f"{LMS_ORIGIN}/courses/8/modules/items/54"
    rows = [
        {"task_type": "lecture", "course_id": 8, "title": "7주차 · 정규화 실습", "url": url},
        {"task_type": "lecture", "course_id": 8, "title": "복습 강의", "url": f"{LMS_ORIGIN}/courses/8/modules",
         "external_id": "lecture_item:8:55"},
        {"task_type": "lecture", "course_id": 9, "title": "과목 불일치", "url": url},
    ]
    value, links = add_chat_references("knu_tasks_list", {"tasks": rows})
    assert [task.get("lecture_ref") for task in value["tasks"]] == ["knu-lecture:8-54", "knu-lecture:8-55", None]
    assert render_chat_links("정규화 실습 · 복습 강의", links) == (
        f"[7주차 · 정규화 실습]({url}#knu-pick-lecture) · "
        f"[복습 강의]({LMS_ORIGIN}/courses/8/modules/items/55#knu-pick-lecture)"
    )
