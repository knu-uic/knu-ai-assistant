import time
from datetime import date, datetime
from typing import Any, List, Tuple, cast
import httpx
from langchain_core.messages import SystemMessage, HumanMessage
from langchain_core.exceptions import OutputParserException
from model import RefineOutputError, get_refine_llm, local_inference_slot
from schema import MetadataSchema, RefinementSchema, NoticeAudienceSchema
from notice_metadata import legacy_audience, audience_rows, stored_audience
from notice_deadlines import notice_period_bounds, representative_period
from pydantic import ValidationError
from api.runtime_settings import load_settings
from dotenv import load_dotenv
from config import (
    REFINE_FULL_CONTENT_LIMIT,
    BODY_MIN_FOR_ATTACHMENT_SKIP,
    ATTACHMENT_REFINE_FALLBACK_CHARS,
    VLM_PROVIDER,
)


# 메타데이터 추출에는 첨부 원문 전체가 필요 없다.
# 긴 XLSX/PDF 공지는 refine 입력만 줄이고 저장/임베딩에는 원문 전체 사용.
_REFINE_ASSET_NAME_LIMIT = 12

# Gemini API가 가끔 응답 전 connection을 drop. 재시도로 흡수.
_RETRYABLE_EXC = (httpx.RemoteProtocolError, httpx.ReadTimeout, httpx.ConnectError, RefineOutputError, ValidationError, OutputParserException)
_MAX_ATTEMPTS = 4
_BACKOFF_BASE = 2.0  # 2s, 4s, 8s
# Gemini Tier 1 RPM 1000 — 동시성 10이면 RPM 600 정도라 안전 마진.
_BATCH_CONCURRENCY = 1


def _structured_output_kwargs() -> dict[str, Any]:
    """Use the notice schema at the provider transport, not prompt-only JSON."""
    kwargs: dict[str, Any] = {"method": "json_schema"}
    if load_settings()["refine"]["provider"] == "openai":
        kwargs["strict"] = True
    return kwargs


SYSTEM_PROMPT = """
너는 공주대학교 공지사항을 구조화된 메타데이터로 변환하는 분석가다.

원칙:
- 추론, 생각 과정 출력 금지.
- 신뢰도·확률·confidence 점수는 계산하거나 출력하지 않는다.
- 본문에 명시된 사실만 사용한다. 추측·창작·일반 상식 추가 금지.
- [그림 설명]은 생성된 해석이다. 날짜·금액·대상·신청 URL의 근거로 사용하지 않는다. 그림 원문/OCR과 실제 본문을 근거로 사용한다.
- 입력에 없는 정보는 null 또는 기본값으로 처리한다.
- 설명·원문 근거는 한국어로 작성한다. 스키마가 지정한 코드·enum 값은 그대로 사용한다.
"""


def _user_prompt(item: dict) -> str:
    return f"""
다음 공주대 공지를 분석해서 스키마에 맞게 추출해라.

# 입력
- 제목: {item['title']}
- URL: {item['url']}
- 등록일: {item.get('date') or '미상'}
- 본문:
{item['content']}

# 필드별 규칙
## audience
- grades는 1,2,3,4만 가능한 정수 배열이다. "3학년", "3", "3~4학년" 같은 문자열 출력 금지.
- 3~4학년 대상 → grade_scope="specified", grades=[3,4]. 3학년 이상 → [3,4].
- 전 학년 → grade_scope="all", grades=[]. 학년 언급 없음 → "all", [].
- 학년을 확정할 수 없거나 학과별 학년 조건이 서로 다른 복합 조건 → "all". 해당 배열은 비워서 분류에서 제외하고, 원문은 evidence에만 보존한다. 독립적인 조건으로 분해하지 않는다.
- department_codes는 computer(컴퓨터공학과·컴공), software(소프트웨어공학과·소프트웨어학과), business(경영학과)만 허용한다. 공식 학과 코드가 아닌 앱 기준 코드다.
- 목록에 없는 학과, 단과대, 모호한 학과 약칭은 추측해서 매핑하지 않는다. department_scope="all", department_codes=[]로 분류에서 제외한다. 원문은 evidence에만 보존한다.
- 학과 제한 명시 → department_scope="specified". 전 학과 명시 → "all". 학과 제한 언급 없음 → "all".
- student_levels는 undergraduate(학부생), graduate(대학원생)만 허용한다. 교육 단계는 학년·재학 상태와 독립된 분류다.
- "학부생 및 대학원생" → student_level_scope="specified", student_levels=["undergraduate","graduate"]. 재학 상태가 명시되지 않았다면 enrollment_scope="all", enrollment_statuses=[]로 둔다. 학부생·대학원생이라는 이유로 재학생으로 추측하지 않는다.
- "학부 휴학생" → student_levels=["undergraduate"], enrollment_statuses=["on_leave"], 두 scope 모두 "specified".
- 교육 단계 제한 언급 없음 → student_level_scope="all", student_levels=[]. "대학생"처럼 학부/대학원을 확정하기 어려운 표현은 임의로 확정하지 않는다.
- enrollment_statuses는 enrolled(재학생), on_leave(휴학생), completed(수료생), graduated(졸업생)만 허용한다. 재학 상태 scope에도 같은 규칙을 적용한다.
- 소득·나이·지역·성적 등 고정 코드로 정의되지 않은 지원 자격은 대상 메타데이터로 추출하지 않는다. eligibility 또는 자유문장 분류 필드를 만들지 않는다. 원문 본문은 별도로 보존된다.
- evidence에는 각 조건의 field(grades/departments/enrollment_statuses/student_levels), 실제 원문 source_text만 저장한다.
- 대상 범위는 all(전체 대상)/specified(지정 대상) 두 가지다. 조건이 없거나 정규화할 수 없으면 제한 없이 all과 빈 배열을 사용한다. 모든 scope와 배열을 반드시 출력한다. all이면 해당 배열은 비워둔다. specified이면 해당 배열에 값이 있어야 한다.

## category
- 다음 5가지 대분류 중 가장 적합한 **단 1개**만 무조건 선택한다.
  1. 장학 (국가장학금, 교내장학금, 등록금 납부, 학자금 대출 등)
  2. 수강 (수강신청, 휴학, 복학, 졸업, 성적, 교과과정, 학점 등)
  3. 취업(진로) (채용, 인턴, 자격증, 취업특강, 진로상담 등)
  4. 행사(공모전) (대회, 해커톤, 동아리, 축제, 세미나 등)
  5. 일반(기타) (분실물, 시설안내, 예비군 등 위 4개에 속하지 않는 모든 것)

## summary
- 공지의 핵심 내용을 2~3문장으로 요약한다.
- 대상, 기간, 장소, 신청/참여 방법, 혜택, 문의처가 명시되어 있으면 포함한다.
- 본문에 없는 사실은 절대 추가하지 않는다.
- 날짜는 본문에 적힌 표현을 기준으로 하되, 연도 없는 날짜는 게시글 등록연도 기준으로 해석한다.

## periods
- 독자가 행동해야 하는 대표 일정 하나만 출력한다. 관련 일정이 없으면 빈 배열로 둔다.
- 신청·응모·참가 등록 또는 서류 제출 기한이 있으면 그 일정이 우선이다. 접수가 여러 차수면 마지막으로 공지된 차수를 선택하고, 그 차수의 시작일과 마감일을 사용한다.
- 신청 방법만 있고 시작일과 마감일이 모두 없으면 신청 일정은 생략한다. 다른 대표 일정의 날짜가 있으면 해당 일정의 kind를 사용하며, 날짜가 있는 대표 일정이 없으면 periods=[]를 출력한다.
- 심사·선별·결과 발표가 뒤에 있어도 신청·제출의 마감일은 그대로 사용한다. 주최 측이 진행하는 심사·선별은 서류 제출로 분류하지 않는다.
- 신청·제출 없이 참여하는 행사는 행사 시작일과 종료일을 사용한다. 하루짜리 행사로 명시되면 시작일과 종료일을 같은 날짜로 출력한다.
- 날짜가 있는 신청·제출·행사 일정이 없으면 공지의 주된 일정(예: 납부, 결과 발표)에 날짜가 명시된 경우에만 선택한다.
- starts_on과 ends_on은 yyyy-mm-dd 형식이며 없는 쪽만 null이다. 두 날짜가 모두 null인 항목은 넣지 않는다.
- 마감일만 명시된 경우 ends_on에 넣고 starts_on은 null로 둔다. 종료일이 없으면 다른 일정의 날짜로 채우지 않는다.
- 선택한 일정의 실제 원문 문장 source_text를 포함한다.
- 원문에 연도가 없어 게시연도로 해석한 경우 inferred_year=true로 둔다.

신청 방법·URL·제출서류·문의처·장소·혜택은 별도 메타데이터로 추출하지 않는다. 원문은 보존하고 신청 기간은 periods로 추출한다.

	"""


def _clip(text: str, limit: int) -> str:
    text = (text or "").strip()
    if len(text) <= limit:
        return text
    return text[:limit].rstrip() + f"\n... [LLM 입력 축소: {len(text)}자 중 {limit}자만 포함]"




def _asset_name_lines(item: dict) -> List[str]:
    """LLM refine 단계에는 첨부 원문 전체 대신 metadata만 전달."""

    lines = []

    attachment_names = item.get("attachment_names") or []

    for name in attachment_names[:_REFINE_ASSET_NAME_LIMIT]:
        lines.append(f"- attachment: {name}")

    # legacy fallback
    if not lines:
        assets = item.get("assets") or []

        for asset in assets[:_REFINE_ASSET_NAME_LIMIT]:
            extracted = asset.get("extracted_text") or ""
            filename = asset.get("filename") or "(본문 이미지)"

            lines.append(
                f"- {asset.get('kind')}: {filename} (추출 {len(extracted)}자)"
            )

    return lines


# 첨부파일 일부 excerpt 생성 함수 추가
def _attachment_excerpt(item: dict, limit: int) -> str:
    """첨부파일 일부 excerpt 생성.

    giant attachment 전체를 넣지 않고,
    refine 품질에 필요한 앞부분만 사용.
    """

    attachment_contents = item.get("attachment_contents") or []

    if not attachment_contents:
        return ""

    parts: List[str] = []
    remaining = limit

    for att in attachment_contents:
        if remaining <= 0:
            break

        name = att.get("name") or "attachment"
        text = _source_text(att.get("text"), item, document=att.get("document"))

        if not text:
            continue

        excerpt_limit = min(remaining, 1200)

        excerpt = _clip(text, excerpt_limit)

        block = (
            f"[첨부파일 일부: {name}]\n"
            f"{excerpt}"
        )

        parts.append(block)

        remaining -= len(block)

    return "\n\n".join(parts)


def _source_text(text, item, *, document=None):
    """Exclude known generated spans from metadata input, preserving saved text."""
    if isinstance(document, dict) and document.get("blocks"):
        text = "".join(b["text"] for b in document["blocks"] if b.get("origin") != "generated")
    text = str(text or "")
    for asset in item.get("assets") or []:
        analysis = (asset.get("extra") or {}).get("analysis") or asset.get("analysis") or {}
        description = str(analysis.get("description") or "").strip()
        if description:
            text = text.replace("[그림 설명] "+description, "")
    return text.strip()


def _parse_posted_year(raw: str | None) -> int | None:
    """게시글 등록일에서 연도만 뽑는다. 실패하면 None."""
    if not raw:
        return None
    s = raw.strip()
    if not s or "찾을 수 없음" in s:
        return None
    s = s.split()[0].replace(".", "-").replace("/", "-").rstrip("-")
    try:
        return datetime.strptime(s, "%Y-%m-%d").year
    except ValueError:
        pass
    try:
        return int(s.split("-")[0])
    except (ValueError, TypeError, IndexError):
        return None


def _adjust_relative_date_year(value: str | None, posted_year: int | None, evidence: str) -> str | None:
    """LLM이 연도 없는 날짜에 임의 연도를 붙인 경우 게시글 등록연도로 보정한다.

    원문에 LLM이 고른 연도가 직접 등장하면 명시 날짜일 가능성이 있으므로 건드리지 않는다.
    """
    if not value or posted_year is None:
        return value
    try:
        parsed = date.fromisoformat(value)
    except ValueError:
        return value
    if parsed.year == posted_year:
        return value
    if str(parsed.year) in evidence:
        return value
    try:
        return parsed.replace(year=posted_year).isoformat()
    except ValueError:
        return value


def _adjust_result_dates(result: MetadataSchema, item: dict) -> None:
    posted_year = _parse_posted_year(item.get("date"))
    evidence = "\n".join([
        item.get("title") or "",
        _source_text(item.get("body_content") or item.get("content"), item),
    ])
    for period in result.periods:
        original_start = period.starts_on
        original_end = period.ends_on
        period.starts_on = _adjust_relative_date_year(
            period.starts_on,
            posted_year,
            evidence,
        )
        period.ends_on = _adjust_relative_date_year(
            period.ends_on,
            posted_year,
            evidence,
        )
        # A December–January period must not become an inverted same-year range.
        if period.starts_on and period.ends_on and period.ends_on < period.starts_on:
            period.starts_on, period.ends_on = original_start, original_end
        if period.starts_on != original_start or period.ends_on != original_end:
            period.inferred_year = True

    # 일부 crawler는 이미 추출한 기존 메타데이터를 넘긴다.
    if result.periods:
        result.start_date, result.end_date = notice_period_bounds(result.periods[0])
    if result.audience is None:
        result.audience = legacy_audience(result.audiences)
    result.audiences = [NoticeAudienceSchema(**row) for row in audience_rows(result.audience)]
    if result.audience.grade_scope == "all":
        result.target = ["전체 학년"]
    if result.audiences:
        result.target = [
            audience.value
            for audience in result.audiences
            if audience.kind in {"grade", "enrollment_status", "student_level"}
        ] or result.target


def _llm_item(item: dict) -> dict:
    """LLM 메타데이터 추출용 입력 축소본.

    저장/임베딩은 항상 원문 전체 사용.

    refine 전략:
    - body_content 우선
    - body가 충분히 길면 attachment는 metadata만 사용
    - body가 빈약하면 attachment excerpt 일부 포함
    """

    body_content = _source_text(
        item.get("body_content")
        or item.get("content")
        or "", item,
    )

    compact = dict(item)

    # body 자체가 충분한 경우
    if len(body_content) >= BODY_MIN_FOR_ATTACHMENT_SKIP:
        if len(body_content) <= REFINE_FULL_CONTENT_LIMIT:
            compact["content"] = body_content
            return compact

        asset_names = "\n".join(_asset_name_lines(item))

        body_budget = (
            REFINE_FULL_CONTENT_LIMIT
            - len(asset_names)
            - 120
        )

        compact_parts = [
            "[본문]",
            _clip(body_content, max(1000, body_budget)),
        ]

        if asset_names:
            compact_parts.extend([
                "",
                "[첨부파일 목록]",
                asset_names,
            ])

        compact_parts.append(
            f"\n[body 길이: {len(body_content)}자 | attachment 원문은 retrieval 단계에서 사용]"
        )

        compact["content"] = "\n".join(compact_parts)
        return compact

    # body가 빈약한 경우
    attachment_excerpt = _attachment_excerpt(
        item,
        ATTACHMENT_REFINE_FALLBACK_CHARS,
    )

    compact_parts = []

    if body_content:
        compact_parts.extend([
            "[본문]",
            body_content,
            "",
        ])

    if attachment_excerpt:
        compact_parts.extend([
            "[첨부파일 일부]",
            attachment_excerpt,
        ])

    asset_names = "\n".join(_asset_name_lines(item))

    if asset_names:
        compact_parts.extend([
            "",
            "[첨부파일 목록]",
            asset_names,
        ])

    compact_parts.append(
        f"\n[body 길이: {len(body_content)}자 | attachment excerpt 기반 refine]"
    )

    compact["content"] = "\n".join(compact_parts)

    return compact


def refine(crawled_data: List[dict]) -> List[Tuple[MetadataSchema, List[dict], dict | None]]:
    """크롤링 결과를 LLM으로 구조화 + 원본 assets + extra(JSONB)를 동행시켜 반환.

    반환: [(MetadataSchema, assets, extra), ...]  (입력 순서 유지)
      - MetadataSchema: LLM이 추출한 정규화 메타데이터 (pre_refined면 크롤러가 직접 채움)
      - assets: crawler가 모은 asset 메타 리스트
      - extra: document.extra(JSONB)로 저장할 비정형 데이터 dict (없으면 None)

    크롤러가 `pre_refined=True`를 세팅하면 LLM 호출 없이 `metadata` dict를 그대로 사용.
    정형 데이터(교과과정표 등)는 LLM 환각 피하려고 이 경로 사용.

    LLM 호출이 필요한 항목은 model.batch()로 병렬 처리 후, 실패한 항목만 단건 재시도.
    """
    load_dotenv()
    system_msg = SystemMessage(content=SYSTEM_PROMPT)

    # 인덱스를 보존해서 batch 결과를 원래 순서에 다시 꽂는다.
    needs_llm: List[Tuple[int, dict]] = []
    results: List[MetadataSchema | None] = [None] * len(crawled_data)

    for idx, item in enumerate(crawled_data):
        if item.get("pre_refined"):
            metadata = dict(item["metadata"])
            if metadata.get('audience') is not None:
                metadata['audience'] = stored_audience(metadata['audience']).model_dump()
            period = representative_period(metadata.get("periods", []))
            metadata["periods"] = [{key: value for key, value in period.items() if key != "confidence"}] if period else []
            results[idx] = MetadataSchema(**metadata)
        else:
            needs_llm.append((idx, _llm_item(item)))

    if needs_llm:
        # LM Studio's OpenAI-compatible endpoint handles native JSON Schema
        # more reliably than emulated function calling. In function-calling
        # mode some local models keep generating until max_tokens and leave an
        # unparseable, truncated tool call.
        structured_kwargs = _structured_output_kwargs()
        model = get_refine_llm().with_structured_output(
            RefinementSchema,
            **structured_kwargs,
        )
        prompts = [
            [system_msg, HumanMessage(content=_user_prompt(item))]
            for _, item in needs_llm
        ]
        # return_exceptions=True: 한 항목 실패해도 batch 전체가 죽지 않고 자리에 예외 객체가 들어옴.
        with local_inference_slot(load_settings()["refine"]["provider"]):
            batch_out = model.batch(
                cast(Any, prompts),
                config={"max_concurrency": _BATCH_CONCURRENCY},
                return_exceptions=True,
            )
        for (idx, llm_item), out in zip(needs_llm, batch_out):
            original_item = crawled_data[idx]
            if not isinstance(out, BaseException):
                try:
                    out = RefinementSchema.model_validate(out.model_dump() if hasattr(out,'model_dump') else out)
                except ValidationError as error:
                    out = error
            if isinstance(out, BaseException):
                if isinstance(out, (KeyboardInterrupt, SystemExit)):
                    raise out
                # batch에서 죽은 항목만 단건 retry로 흡수 (네트워크 흔들림 대부분 여기서 회복)
                print(f"  ↻ batch 실패 항목 단건 재시도 [{original_item.get('url')}] — {type(out).__name__}")
                out = _invoke_with_retry(model, system_msg, llm_item)
                if out is None:
                    continue  # 끝까지 실패 → 이 항목만 드롭
            extracted = cast(RefinementSchema, out)
            payload = extracted.model_dump()
            result = MetadataSchema(
                title=original_item["title"],
                content=original_item["content"],
                url=original_item["url"],
                **payload,
            )
            result.summary = (result.summary or "").strip()
            results[idx] = result

    refined: List[Tuple[MetadataSchema, List[dict], dict | None]] = []
    for idx, item in enumerate(crawled_data):
        result = results[idx]
        if result is None:
            continue  # LLM 끝까지 실패한 항목은 스킵
        if (item.get('extra') or {}).get('retrieval_mode')!='curriculum_sql':
            _adjust_result_dates(result, item)
        refined.append((result, item.get("assets", []), item.get("extra")))
    return refined


def _invoke_with_retry(model, system_msg: SystemMessage, item: dict) -> RefinementSchema | None:
    """Retry transient transport/structured-output failures; never save invalid output."""
    correction = ""
    for attempt in range(1, _MAX_ATTEMPTS + 1):
        try:
            with local_inference_slot(load_settings()["refine"]["provider"]):
                out = model.invoke([system_msg, HumanMessage(content=_user_prompt(item) + correction)])
                return RefinementSchema.model_validate(out.model_dump() if hasattr(out,'model_dump') else out)
        except _RETRYABLE_EXC as e:
            if isinstance(e, ValidationError):
                issues = "\n".join(
                    f"- {'.'.join(map(str, issue['loc'])) or '응답 전체'}: {issue['msg']}"
                    for issue in e.errors(include_url=False, include_context=False, include_input=False)
                )
                correction = "\n아래 검증 오류를 바로잡고 JSON 전체를 다시 출력하세요.\n" + issues[:1200]
            elif isinstance(e, (RefineOutputError, OutputParserException)):
                correction = "\n이전 응답을 스키마에 맞는 JSON으로 읽을 수 없었습니다. 모든 필수 필드를 포함한 JSON 객체 하나를 출력하세요."
            if attempt == _MAX_ATTEMPTS:
                print(f"  ⚠️ refine 실패 [{item.get('url')}] — {type(e).__name__}: {e}")
                return None
            wait = _BACKOFF_BASE ** attempt
            print(f"  ↻ refine 재시도 {attempt}/{_MAX_ATTEMPTS} ({type(e).__name__}) — {wait:.0f}s 대기")
            time.sleep(wait)
    return None
