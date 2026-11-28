# KNUIS(Webcrea) 크롤링 기술 명세 가이드

공주대 통합정보시스템(KNUIS)은 **Webcrea** 프레임워크 기반 MDI(Multiple Document
Interface) 웹앱이다. 일반 HTML 크롤링이 통하지 않으며, 프레임워크 내부 JavaScript
런타임을 직접 호출/파싱해야 한다. 이 문서는 `sync/knuis_sync.py` 구현에서 확립한 기법을
정리한다. 향후 동일 프레임워크(Webcrea 기반 타 대학 포털 포함) 크롤러 개발·유지보수 시 참고.

> 구현 기준 파일: `sync/knuis_sync.py`, 소비처: FastAPI 포털 동기화 엔드포인트(`interfaces/http/client/portal.py`) 및 ARQ 워커, 저장: [db/](../db/)

---

## 1. 왜 일반 크롤링이 안 되나 — 프레임워크 구조적 한계

| 항목 | 일반 웹 | KNUIS(Webcrea) |
|------|---------|----------------|
| 데이터 위치 | HTML `<table>` | JS 런타임 객체(`Webcrea.GetObjectById(gid).arrData`) |
| 화면 | 데이터 그 자체 | 런타임 데이터의 **렌더 결과**(부산물) |
| 메뉴 | `<a href>` 링크 | JS 함수 `fn_runFileMDI(menuId, 0)` 호출 |
| 그리드 렌더 | 전체 행 DOM | **가상화** — 보이는 행만 DOM에 존재 |
| 프레임 | 단일 문서 | 다중 중첩 iframe(shell + 데이터 프레임 + 팝업) |
| 셀 값 | 텍스트 | 코드값(`C2A090`) + 별도 디코드 테이블 |

핵심 결론 3가지:
1. **메뉴는 클릭하지 말고 함수로 직접 실행한다.** (가상화 메뉴 트리 스크롤·매칭은 느리고 불안정)
2. **데이터는 DOM이 아니라 arrData(런타임 객체)에서 읽는다.** (가상화 행 누락 면역)
3. **프레임은 URL만으로 고르지 말고 "데이터가 실제 적재됐는지"로 고른다.**

---

## 2. 진입 아키텍처 — 로그인 → MDI 화면 진입

```
Playwright 로그인(portal.kongju.ac.kr)
  ↓ reload (포털 구조상 필수)
"통합정보시스템" 버튼 클릭 → 새 탭(KNUIS MDI shell)
  ↓
LeftFrame.Page00.funcLeft.fn_runFileMDI(menuId, 0)  ← 화면 직접 진입
  ↓ crossurl.jsp 자동 호출로 데이터 적재
WHHxxxx 프레임의 Webcrea 런타임에 arrData 채워짐
```

### 2.1 MDI API 직접 실행 원리

KNUIS 좌측 메뉴 클릭은 내부적으로 `fn_runFileMDI(menuId, 0)`를 호출해 해당 업무
화면(MDI 탭)을 연다. 메뉴를 화면에서 찾아 클릭하는 대신 이 함수를 직접 호출하면:
- 메뉴 항목 로드(최대 2분) 대기 불필요
- 가상화 트리 스크롤·라이브값 매칭(flaky) 불필요
- menuId만 알면 즉시 진입

**menuId 수집법** — 로그인 직후 top 콘솔에서 `fn_runFileMDI`를 후킹하고 메뉴를 한 번씩
수동 클릭하면 콘솔에 찍힌다:

```javascript
// top 프레임 콘솔. 좌측 메뉴 클릭하기 전에 1회 실행.
(function () {
  const L = document.querySelector('#LeftFrame').contentWindow;
  const orig = L.Page00.funcLeft.fn_runFileMDI;
  L.Page00.funcLeft.fn_runFileMDI = function (...a) {
    console.log('MENU menuId =', JSON.stringify(a));
    return orig.apply(this, a);
  };
})();
```

확정된 menuId(공주대 학부생 기준):

| 화면 | menuId | 데이터 프레임 식별키 |
|------|--------|---------------------|
| 시간표조회 | `1000000062` | iframe id `WHHSKV0580` / URL substr `WHHSKV` |
| 나의성적분포 | `1000000103` | iframe id·URL substr `WHHSJV0275` |
| 누적성적조회 | `1000000102` | iframe id·URL substr `WHHSJV0270` |
| 졸업사전예고 | `1000000111` | arrData 지문 `F_SRCH`+`G4` (URL/id 무관, §4.2) |

> 프레임 식별키가 화면마다 다른 전략인 이유는 §4 참고. 그리드 화면은 **화면 id(iframe id
> 우선 + URL substr 폴백)**로, 졸업은 **고유 arrData 조합**으로 고른다.

### 2.2 프레임 핸들 함정 — 매 시도 top에서 재진입

`open_menu()` (sync/knuis_sync.py)는 Playwright `page.frame(name="LeftFrame")` 핸들을
**잡아두지 않는다.** 통합정보시스템 진입 직후 LeftFrame은 여러 번 리로드되는데, 잡아둔
프레임 핸들은 `execution context destroyed`로 죽어 `evaluate`가 계속 실패한다(첫 진입만
120초 헛돔). 대신 **top 페이지에서 매 시도마다 `querySelector('#LeftFrame').contentWindow`로
살아있는 프레임을 새로 잡는다.**

```python
def open_menu(page, menu_id, timeout_sec=120) -> bool:
    deadline = time.time() + timeout_sec
    while time.time() < deadline:
        try:
            ok = page.evaluate("""(id) => {
                const w = document.querySelector('#LeftFrame')?.contentWindow;
                if (w && w.Page00 && w.Page00.funcLeft && w.Page00.funcLeft.fn_runFileMDI) {
                    w.Page00.funcLeft.fn_runFileMDI(id, 0);
                    return true;
                }
                return false;
            }""", menu_id)
            if ok:
                return True
        except Exception:
            pass
        time.sleep(0.5)
    return False
```

> 핵심: 함수가 **정의되는 즉시** 호출하므로 메뉴 항목이 다 채워질 때까지 기다리지 않는다.
> 첫 호출만 부팅 대기, 이후 화면은 즉시 반환.

---

## 3. 데이터 추출 — arrData 직접 파싱

### 3.1 arrData 구조

각 그리드/폼은 Webcrea 런타임 객체이고, 데이터는 **컬럼지향**으로 들어있다:

```javascript
Webcrea.GetObjectById("G1").arrData
// = { 컬럼A: [v0, v1, ...], 컬럼B: [v0, v1, ...], ... }   ← 행지향 아님!
```

주의: arrData는 일반 배열이 아니라 Webcrea 커스텀 객체일 수 있어 `.slice`/`.map`이
안 먹을 수 있다. `Object.keys`로 컬럼을 얻고 인덱스로 접근한다. `_my_data_seq_` 컬럼은 제외.

### 3.2 추출 헬퍼

```python
def get_arrdata(frame, grid_id) -> dict | None:
    """Webcrea.GetObjectById(gid).arrData를 컬럼지향 dict로 반환. 없으면 None."""
    return frame.evaluate("""(gid) => {
        if (!window.Webcrea) return null;
        let o; try { o = Webcrea.GetObjectById(gid); } catch (e) { return null; }
        if (!o || !o.arrData) return null;
        const out = {};
        for (const k of Object.keys(o.arrData)) {
            if (k === '_my_data_seq_') continue;
            out[k] = o.arrData[k];
        }
        return out;
    }""", grid_id)
```

이후 Python에서 컬럼지향 → 행지향 전치(`_build_grid`), 셀 접근(`_av`).

### 3.3 DOM 파싱 대비 이점

- **가상화 면역** — DOM은 보이는 행만 렌더되어 휠 스크롤로 누적 수집해야 했으나(폐기한
  `collect_webcrea_grid`), arrData는 전체 행을 한 번에 보장.
- **정확도** — 졸업 G4는 DOM에선 탭/개행 텍스트라 split이 취약했고 **위치 정렬까지
  어긋났다**(`SUST_FUSION_RESER="1~7"`이 DOM 렌더에선 교직 칸으로 밀림). arrData는 컬럼명이
  명시적이라 이 정렬 오류를 원천 차단.
- **숨은 데이터** — 포털 화면엔 없는 컬럼(예: 누적성적 결석 `ABSN_FRQ`)도 arrData엔 있어
  앱에서 추가 노출 가능.

---

## 4. 다중 프레임 식별 + 비동기 대기(폴링)

### 4.1 문제: URL substr만으로 프레임을 고르면 안 된다

두 가지 함정이 겹친다.

1. **URL이 화면 id를 안 담을 수 있다.** 일부 환경(외부망 등)에서 iframe URL이 공통 실행주소
   (`run.jsp`/`crossurl.jsp`)로만 떠 `"WHHSJV0275" in url` 매칭이 실패 → 프레임 못 잡고
   수집 스킵.
2. **MDI는 연 화면이 닫히지 않고 프레임으로 누적된다.** 졸업 단계쯤엔 시간표·성적분포·누적성적·
   졸업 프레임이 전부 공존. 게다가 졸업은 한 화면 안에서도 여러 겹이다 — shell 프레임(`#G4`
   HTML 칸만, Webcrea 런타임 없음) + 데이터 프레임(arrData 실제 보유) + 안내문 팝업(`WHHJUV0942`).

### 4.2 해결: 화면별로 식별 전략을 나눈다

**전략 A — 화면 id 매칭 (그리드 화면: 시간표·성적분포·누적성적).**
iframe DOM의 `id`/`name`으로 프레임을 고른다(URL이 generic으로 떠도 안전). URL substr은 폴백.

```python
def find_frame_by_iframe_id(context, iframe_id):
    """iframe DOM 엘리먼트의 id/name으로 Frame을 찾아 반환. 못 찾으면 None."""
    for p_item in context.pages:
        for frame in p_item.frames:
            try:
                element = frame.frame_element()
                if element.get_attribute("id") == iframe_id or element.get_attribute("name") == iframe_id:
                    return frame
            except Exception:
                continue
    return None

# 호출부: iframe-id 우선, 실패 시 기존 URL substr 폴백
frame = find_frame_by_iframe_id(context, "WHHSJV0275") or find_frame_by_url_substr(context, "WHHSJV0275")
```

> **왜 그리드 화면은 arrData 지문(전략 B)을 못 쓰나?** 그리드 id `G1`은 시간표·성적분포·
> 누적성적이 **전부 공유**한다. MDI에 그 화면들이 다 떠 있으므로 `get_arrdata(frame,"G1")`
> truthy로 고르면 먼저 걸리는 엉뚱한 화면을 집는다. `G1`이 식별자가 못 되니 화면 id로 골라야 한다.

**전략 B — 고유 arrData 지문 (졸업사전예고).**
졸업 데이터는 `F_SRCH`(학적)+`G4`(취득학점)를 함께 가진다. 이 조합은 다른 열린 화면 어디에도
없는 **고유 지문**이라 URL/id 없이 정확하다. `get_arrdata` 자체가 Webcrea 런타임+적재 검증을
겸하므로 shell 프레임 배제·비동기 대기까지 한 조건으로 해결.

```python
data_frame = None
deadline = time.time() + 20
while time.time() < deadline and data_frame is None:
    for p_item in context.pages:
        for frame in p_item.frames:
            try:
                # F_SRCH+G4 동시 보유만 데이터 프레임으로 확정.
                # G4만 가진 shell 프레임 오매칭 배제(아래 주의 참고).
                if get_arrdata(frame, "F_SRCH") and get_arrdata(frame, "G4"):
                    data_frame = frame
                    break
            except Exception:
                continue
        if data_frame:
            break
    if data_frame is None:
        time.sleep(0.5)
```

> **주의: `G4` 단독 truthy로는 부족하다.** `#G4`만 가진 프레임이 따로 있어 `G4`만 검사하면
> 학적(`F_SRCH`)이 없는 프레임을 집고 이후 `parse_graduation_data`가 `F_SRCH arrData를
> 찾지 못함`으로 실패한다. 화면이 요구하는 **모든** 데이터셋을 지문에 포함시켜라(§7 Case 2).

### 4.3 그리드 로드 대기 패턴

진입 직후 crossurl.jsp 응답 전에 파싱하면 빈 데이터를 긁는다. `wait_for_grid_rows`로
`tr[id="<gid>.Data0"]` DOM 행이 렌더될 때까지 폴링한 뒤 arrData를 읽는다(DOM 렌더 ≈ arrData
적재 신호).

> 폴링 일반 원칙: **"무엇이 준비되면 진행할지"를 명확한 조건으로 표현**하고, deadline까지
> 짧은 간격(0.5s)으로 재확인. 고정 sleep은 느리고 불안정.

### 4.4 조회 버튼 직접 실행(필터 변경 후 갱신)

누적성적처럼 **필터(학기='전체')를 바꾼 뒤 조회해야 갱신**되는 화면은, 진입만으로는 그리드가
비거나 디폴트 학기만 보일 수 있다. 화면의 조회 버튼을 DOM 클릭하는 대신 Webcrea 런타임의
버튼 객체 `OnCLICK`을 직접 실행하면 확실하다.

```python
cg_frame = find_frame_by_iframe_id(context, "WHHSJV0270") or find_frame_by_url_substr(context, "WHHSJV0270")
if cg_frame is not None:
    cg_frame.evaluate("""() => {
        const b = window.Page00?.F_TOPMENU?.BTN_SRCH;
        if (b && b.OnCLICK) b.OnCLICK();
    }""")
```

> 조회 버튼 객체 경로(`F_TOPMENU.BTN_SRCH`)는 §9.3 [C1]로 발견한다.

### 4.5 진입 직후 LeftFrame 런타임 준비 대기

`open_menu`는 `fn_runFileMDI`가 정의되는 즉시 호출하므로 보통 별도 대기가 필요 없다(§2.2).
다만 느린 환경에서 **첫** 메뉴 진입이 런타임 미초기화로 빈손이 되는 것을 막기 위해, 통합정보시스템
진입 후 첫 `open_menu` 전에 `#LeftFrame.contentWindow.Page00.funcLeft.fn_runFileMDI` 준비를
한 번 폴링한다(준비되면 즉시 통과, 최대 120초).

---

## 5. 하이브리드 한글 디코딩 (_NM 우선 + code_map 보충)

Webcrea 그리드 셀은 코드값을 담고 화면 표시값은 별도다. 두 경로가 있다:

1. **_NM 한글짝** — arrData에 코드 컬럼 옆 한글 컬럼이 동봉된 경우. 예: 누적성적 G1의
   `POBT_FG_CD`(C27010) ↔ `POBT_FG_NM`(교양필수), `SUBJ_CD` ↔ `SUBJ_NM`. → **_NM을 그대로 사용**.
2. **code_map 디코딩** — _NM 짝이 없는 코드. 예: 등급 `GRD_CD`(C2A090→F), 이수구분
   `POBT_FG_CD`(G3, _NM 없음). → 화면의 셀렉트박스 항목에서 코드→라벨 맵을 만들어 디코딩.

```python
def _build_code_map(frame) -> dict:
    return frame.evaluate("""() => {
        const m = {};
        document.querySelectorAll('li[role="selectboxitem"]').forEach(li => {
            const c = li.getAttribute('code');
            if (c) m[c] = (li.getAttribute('svalue') || li.innerText || '').trim();
        });
        return m;
    }""")
```

**전략: _NM 우선, 없으면 code_map.** _NM은 항상 채워져 있어 셀렉트박스 로드 타이밍에
의존하지 않으므로 더 안전하다. code_map은 최소한으로만 사용.

그리드 스펙은 `(표시라벨, arrData컬럼, is_code)` 리스트로 선언하고 `_build_grid`가
일괄 처리(`is_code`면 code_map 디코딩):

```python
CUMULATIVE_G1_SPEC = [
    ("이수구분", "POBT_FG_NM", False),  # _NM 직접
    ("등급", "GRD_CD", True),           # code_map 디코딩
    ...
]
```

---

## 6. 출력 계약 보존 원칙

추출 방식(DOM→arrData)을 바꿔도 **파서 반환 shape은 100% 유지**해 소비처를 무수정으로
두는 것이 핵심 전략이었다.

| 파서 | 반환 | 소비처 계약 |
|------|------|------------|
| `parse_timetable_data` | `[{frame_url, frame_name, rows}]` | home.py: `rows[0]`에 "요일/교시", 셀 정규식 `(.+)\((\d+)\s+([^)]+)\)\s*(.*)` |
| `parse_grade_distribution` | `{frame_url, grids:{G1:{title,columns,rows}}, summary:[[라벨,값]]}` | portal.py 표 렌더 |
| `parse_cumulative_grades` | `{frame_url, grids:{G1,G2,G3}}` | portal.py 표 렌더 |
| `parse_graduation_data` | `(name, major, year, grad_json)` | portal.py `cols_def` ↔ grad_json 중첩 경로 1:1 |

표 구조를 바꿔야 할 땐(졸업 표 레이아웃 정정처럼) **소비처(portal.py cols_def·헤더)와
파서(grad_json 키)를 함께** 바꿔 1:1 대응을 유지한다.

### 시간표 셀 주의
시간표 G1 arrData의 `MON~SAT` 값에 "과목명(분반 교수) 강의실"이 모두 들어있고
`*_SUST` 컬럼은 강의코드(C4T010)라 표시에 불필요 → 무시. `LTTM_CD`의 `<br>`는 공백 정규화
(home.py가 `split(" ")[0]`로 교시명 추출하므로 개행이 아닌 공백이어야 함).

---

## 7. 문제 해결 케이스 모음

### Case 1 — `fn_runFileMDI` 첫 호출 120초 헛돎 → 시간표 누락
- **증상**: step3(첫 진입)만 `fn_runFileMDI 준비 못함`, step4+는 즉시 성공.
- **원인**: 잡아둔 LeftFrame 핸들이 진입 직후 리로드로 `context destroyed`.
- **해결**: top에서 매 시도 `#LeftFrame.contentWindow` 재진입(§2.2).

### Case 2 — 졸업 `학적 정보(F_SRCH arrData)를 찾지 못함`
- **증상**: 졸업만 실패, name/major=None.
- **원인**: `G4`만 가진 프레임이 따로 존재. 프레임을 `"WHHJUV" in url and get_arrdata(frame,"G4")`
  또는 `get_arrdata(frame,"G4")` 단독으로 고르면 학적(`F_SRCH`)이 없는 프레임을 집어
  `parse_graduation_data`가 F_SRCH 단계에서 실패. (URL substr까지 쓰면 generic URL 환경에선
  아예 못 잡기도 함.)
- **해결**: 판정 지문을 `get_arrdata(frame,"F_SRCH") and get_arrdata(frame,"G4")`로 강화 —
  화면이 요구하는 모든 데이터셋 보유를 확정 신호로(§4.2 전략 B). URL 의존 제거.

### Case 3 — 누적성적에 '결석' 컬럼이 포털엔 없음
- **판단**: arrData `ABSN_FRQ`는 포털 화면엔 숨겨졌지만 유용 → **의도적으로 추가 노출**(이점).

### Case 4 — 졸업 취득학점 표가 포털과 다른 구조
- **증상**: 교직이 자과/타과 2칸, 콜라주가 기초/필수(실제 포털은 교직 단일, 콜라주 자과/타과,
  복수전공 기초/필수/선택).
- **원인**: portal.py 하드코딩 헤더가 실제 포털 레이아웃과 불일치(arrData 전환 이전부터 존재).
- **해결**: 실제 포털 화면과 arrData 컬럼 대조로 매핑 확정 후 portal.py 헤더·cols_def +
  knuis grad_json을 함께 수정.
  - 교직 = `PRO`(SUST_PRO/PRO), 컬럼 순서상 전공계와 융합탐색 사이 = 교직 위치로 확인
  - 콜라주 자과/타과 = 기준 `A_COL_SELF`/`A_COL_OTHER`, 취득 `COL_SELF`/`COL_OTHER`
  - 복수전공 기초 = `DOU_BGN_LCTPT`/`DOU_SUB_BGN`
- **교훈**: 코드명만으로 모호한 컬럼은 **실제 포털 화면의 값과 1:1 대조**해 확정한다.

### Case 5 — `_m`/`["_","m"]`처럼 글자가 쪼개져 덤프됨
- **원인**: arrData가 아닌 엉뚱한 메타 속성을 문자열로 순회.
- **해결**: 데이터는 `o.arrData`에만 있음. 객체 속성 추측 금지, arrData 직접 접근(§3).

---

## 8. 신규 Webcrea 화면 분석 절차(체크리스트)

1. top 콘솔에서 `fn_runFileMDI` 후킹 → 메뉴 클릭으로 **menuId** 확보(§2.1)
2. 진입 후 콘솔 컨텍스트를 **해당 WHH 프레임**으로 변경
3. `Webcrea.GetObjectById(gid).arrData`로 그리드/폼 ID(`G1`,`G2`,`F1`,`F_SRCH`,`G4`...)와
   **컬럼 키·첫 행 값** 덤프
4. 컬럼별로 **_NM 한글짝 유무** 확인 → 디코딩 전략 결정(§5)
5. 코드명이 모호한 컬럼은 **실제 포털 화면 값과 대조**해 의미 확정(§7 Case4)
6. 파서를 `(표시라벨, arrData컬럼, is_code)` 스펙으로 선언, 출력 shape은 소비처 계약에 맞춤(§6)
7. 프레임 선택: 그리드 id가 화면 간 겹치면 화면 id 매칭(iframe-id 우선 + URL substr 폴백),
   화면 고유 데이터셋이 있으면 그 arrData 지문으로. 둘 다 폴링 대기 겸용(§4)

### arrData 컬럼 덤프 스크립트(콘솔, 해당 WHH 프레임)
```javascript
(function () {
  if (!window.Webcrea) { console.warn('Webcrea 없음 — 프레임 확인'); return; }
  const cand = window.Page00 ? Object.keys(Page00) : ['G1','G2','G3','G4','F1','F_SRCH'];
  cand.forEach(id => {
    let o; try { o = Webcrea.GetObjectById(id); } catch (e) { return; }
    if (!o || !o.arrData) return;
    const cols = Object.keys(o.arrData).filter(c => c !== '_my_data_seq_');
    const row0 = {}; cols.forEach(c => row0[c] = o.arrData[c]?.[0]);
    console.log(`[${id}] 행수=${o.arrData[cols[0]]?.length ?? 0}, 컬럼=${cols.length}`);
    console.log('  컬럼:', cols);
    console.log('  row0:', JSON.stringify(row0));
    const code = cols.filter(c => /_CD$|_FG$/.test(c));
    const nm = cols.filter(c => /_NM$/.test(c));
    if (code.length) console.log('  코드컬럼:', code, '| _NM짝:', nm);
  });
})();
```

---

## 9. 정보 수집용 콘솔 스크립트 모음

신규 화면 역분석 시 실제로 사용한 콘솔 스크립트들. 브라우저 개발자도구(F12) 콘솔에 붙여넣어
실행한다. **콘솔 컨텍스트(상단 프레임 드롭다운)를 어디로 둘지가 중요**하므로 각 스크립트에 명시.

### 9.1 menuId 후킹 (콘솔 = top 프레임)

로그인 직후, 좌측 메뉴를 **클릭하기 전에** 1회 실행. 이후 메뉴를 클릭하면 menuId가 찍힌다.

```javascript
// [A] 콘솔 컨텍스트 = top. 좌측 메뉴 클릭 전에 실행.
(function () {
  const L = document.querySelector('#LeftFrame')?.contentWindow;
  const fn = L?.Page00?.funcLeft?.fn_runFileMDI;
  if (!fn) { console.error('fn_runFileMDI 없음. 포털 메인 화면 확인.'); return; }
  L.Page00.funcLeft.fn_runFileMDI = function (...a) {
    console.log('%c▶ menuId =', 'background:#007acc;color:#fff;padding:2px 6px', JSON.stringify(a));
    return fn.apply(this, a);
  };
  console.log('✅ 후킹 완료. 분석할 화면들을 차례로 클릭 → menuId 수집.');
})();
```

### 9.2 네트워크 스니퍼 (콘솔 = 해당 WHH 프레임, 조회 전)

데이터가 어느 엔드포인트(crossurl.jsp)로 어떤 payload로 오고 응답이 어떤지 확인. 조회 버튼
**누르기 전에** 실행 → 그 다음 조회. (조회 함수 없는 화면은 진입 즉시 자동 호출됨)

```javascript
// [B] 콘솔 컨텍스트 = 해당 WHH 프레임. 조회 전에 실행.
(function () {
  if (window.__sniff) { console.log('이미 설치됨.'); return; }
  window.__sniff = true;
  const log = (tag, url, body, resp) => {
    console.log('%c[NET] ' + tag, 'color:#e91e63;font-weight:bold', url);
    if (body) console.log('  req:', typeof body === 'string' ? body.slice(0, 1500) : body);
    if (resp) console.log('  resp(앞2500):', String(resp).slice(0, 2500));
  };
  const OX = window.XMLHttpRequest;
  window.XMLHttpRequest = function () {
    const x = new OX(); let u = '';
    const o = x.open; x.open = function (m, url) { u = url; return o.apply(x, arguments); };
    const s = x.send; x.send = function (b) {
      x.addEventListener('load', () => log('XHR', u, b, x.responseText));
      return s.apply(x, arguments);
    };
    return x;
  };
  if (window.fetch) {
    const of = window.fetch;
    window.fetch = function (u, opt) {
      return of.apply(this, arguments).then(r => { r.clone().text().then(t => log('fetch', u, opt?.body, t)); return r; });
    };
  }
  console.log('✅ 네트워크 후킹 완료. 이제 조회 실행.');
})();
```

### 9.3 그리드/함수 진단 (콘솔 = 해당 WHH 프레임, 조회 후)

조회 트리거 함수 후보 + 그리드 ID 자동 발견 + Webcrea 객체 데이터 메서드 + DOM 샘플.
arrData를 알기 전 단계의 1차 정찰용.

```javascript
// [C] 콘솔 컨텍스트 = 해당 WHH 프레임. 조회 완료 후 실행.
(function () {
  // C1: 조회/초기화 트리거 함수 후보
  if (window.Page00) {
    const fns = Object.keys(Page00).filter(k => /query|search|init|load|retrieve|inq|fn_/i.test(k));
    console.log('%c[C1] 조회 트리거 함수 후보:', 'color:#ff9800;font-weight:bold', fns);
    if (Page00.F_TOPMENU) console.log('   F_TOPMENU 버튼:', Object.keys(Page00.F_TOPMENU));
  } else console.warn('[C1] Page00 없음 — 프레임 잘못 선택?');

  // C2: 그리드 ID 자동 발견 (DOM의 .Data/.Header tr에서)
  const gids = [...new Set([...document.querySelectorAll('tr[id*=".Data"],tr[id*=".Header"]')]
    .map(tr => tr.id.split('.')[0]))];
  console.log('%c[C2] 발견된 그리드 ID:', 'color:#9c27b0;font-weight:bold', gids);

  // C3: 그리드별 DOM 헤더/샘플 (코드 셀은 {code,text}로 노출)
  gids.forEach(gid => {
    const hTr = document.querySelector(`tr[id="${gid}.Header"]`);
    const cols = hTr ? [...hTr.querySelectorAll('td')].map(td => {
      const sp = td.querySelector('span'); return sp ? (sp.getAttribute('title') || sp.innerText).trim() : td.innerText.trim();
    }) : [];
    const trs = [...document.querySelectorAll(`tr[id^="${gid}.Data"]`)];
    const sample = trs.slice(0, 2).map(tr => [...tr.querySelectorAll('td')].map(td => {
      const c = td.querySelector('input[codeobj="code"]');
      if (c) return { code: c.getAttribute('code'), text: (td.getAttribute('value') || td.innerText).trim() };
      const v = td.getAttribute('value'); return (v != null ? v : td.innerText).trim();
    }));
    console.log(`   [${gid}] cols(${cols.length}):`, cols);
    console.log(`   [${gid}] DOM행수=${trs.length}, 샘플:`, JSON.stringify(sample));
  });
})();
```

> `DOM행수`는 가상화로 보이는 행만 셈(총 행보다 적을 수 있음). 그래서 최종적으로는 §9.4 arrData를 쓴다.

### 9.4 arrData 컬럼 덤프 (콘솔 = 해당 WHH 프레임) — 핵심

파서 매핑 작성의 최종 재료. 각 그리드/폼의 arrData 컬럼 키·첫 행 값·코드/한글짝을 덤프.
(§8 체크리스트의 스크립트와 동일)

```javascript
// [D] 콘솔 컨텍스트 = 해당 WHH 프레임. 진입+조회 완료 후 실행.
(function () {
  if (!window.Webcrea) { console.warn('Webcrea 없음 — 프레임 확인'); return; }
  const cand = window.Page00 ? Object.keys(Page00) : ['G1','G2','G3','G4','F1','F_SRCH'];
  cand.forEach(id => {
    let o; try { o = Webcrea.GetObjectById(id); } catch (e) { return; }
    if (!o || !o.arrData) return;
    const cols = Object.keys(o.arrData).filter(c => c !== '_my_data_seq_');
    const row0 = {}; cols.forEach(c => row0[c] = o.arrData[c]?.[0]);
    console.log(`%c[${id}] 행수=${o.arrData[cols[0]]?.length ?? 0}, 컬럼=${cols.length}`, 'color:#4CAF50;font-weight:bold');
    console.log('  컬럼:', cols);
    console.log('  row0:', JSON.stringify(row0));
    const code = cols.filter(c => /_CD$|_FG$/.test(c));
    const nm = cols.filter(c => /_NM$/.test(c));
    if (code.length) console.log('  ⚠️ 코드컬럼:', code, '| _NM짝:', nm);
  });
})();
```

### 수집 순서 요약

```
1. [A] top에서 menuId 후킹 → 4개 화면 클릭하며 menuId 수집
2. 화면별: 콘솔 컨텍스트를 WHH 프레임으로 변경
   2-1. [B] 네트워크 스니퍼 → 조회 → 엔드포인트/payload/응답 확인 (선택)
   2-2. [C] 그리드/함수 1차 정찰 (선택)
   2-3. [D] arrData 컬럼 덤프 → 파서 매핑 작성 (필수)
3. 코드명 모호 컬럼은 실제 포털 화면 값과 대조 (§7 Case4)
```

---

## 부록 — 주의/금지

- `page.frame(name=...)` 핸들을 장기 보관 금지(리로드 시 context destroyed). 매 시도 재획득.
- 프레임을 URL substr **단독**으로 고르지 말 것(generic URL·화면 누적 시 오매칭). 화면 id
  매칭(iframe-id 우선 + URL 폴백) 또는 화면 고유 arrData 지문을 쓴다(§4.2).
- DOM `<table>` 브루트포스 금지(가상화 누락·오매칭). arrData 직접.
- 고정 `sleep`로 로드 대기 금지. "데이터 적재됨" 조건 폴링.
- 코드 컬럼을 _NM 무시하고 무조건 code_map 디코딩 금지(셀렉트박스 로드 타이밍 의존). _NM 우선.
- 비밀번호는 argv 노출 금지. `--password-stdin`로 stdin 전달.

### 표의 행 단위 검색 입력

표 원문은 `content_chunk`에 완전한 구조로 보존한다. 검색용
`content_chunk_search`는 데이터 행 하나마다 벡터 하나를 생성한다.
첨부명·원문 캡션·열 헤더·병합 셀의 상위 값은 각 행에 포함하고,
인접 데이터 행은 중첩하지 않는다. 불확실한 헤더는 새로 만들지 않는다.
빈 행은 검색 입력에서 제외하며 원문 행 번호는 다시 매기지 않는다.
행 없는 제목·헤더 표는 `search_unit=table_context`로 구분한다.

여러 행을 한 API 요청에 배열로 전달하지만 각 행은 별도 입력·벡터다.
네트워크 요청은 최대 64개 입력씩 보내 응답 크기와 요청 시간을 제한한다.
이는 Ollama `num_batch`(토큰 계산 배치)와 다른 설정이다.
한 행 자체가 모델 한도를 넘으면 셀이나 행 중간을 자르지 않고 오류를 남긴다.

표 조회 도구의 `max_chars`는 위 검색 단위와 별개인 **반환 원문 문자 수 예산**이다.
기본 6,000자, 최대 24,000자이며 여러 완전한 행을 반환할 수 있다.
이어 읽기는 `next_row_start`를 사용하고, 한 행도 예산에 들어가지 않으면
`row_exceeds_budget`와 `required_chars`로 알린다. 리랭커의 입력 토큰 한도도
별도이며, 행 단위로 바꿨다고 모든 긴 행의 평가 잘림이 해결되는 것은 아니다.

### 엑셀 검색 결과의 파일 구조 안내

자료 후보 검색과 문서 내 검색에서 XLS·XLSX 행이 적중하면 응답 최상위의
`excel_workbooks`에 해당 첨부의 ID·파일명·content_id·전체 시트 이름·시트 수를
파일당 한 번 제공한다. 검색된 행과 소속 시트는 기존 후보/근거에 그대로 남는다.
시트 목록은 공개된 원본 첨부를 POI `--workbook-sheets`로 읽는다. 셀 데이터는
출력하지 않으며, 원본 순서대로 빈 시트와 숨김 시트도 포함한다.
시트 조회 실패는 `status=unavailable`과 null 목록으로 명시한다.

검색 결과의 시트 목록은 컬럼 해석이나 정답 검증이 아니다. 필요한 시트를
`spreadsheets_query(action=inspect, attachment_id, sheet)`로 확인하고, 실제
헤더 행을 선택한 뒤 원본 셀 조회·계산을 수행한다. 검색되지 않은 다른 첨부의
목록이나 엑셀 전문을 자동으로 전송하지 않는다. MCP와 웹·앱이 같은 응답을 쓴다.

### 여러 청크와 문서 다양성

일반 자료 검색은 문서마다 하나를 남기는 SQL 축약 없이 청크 점수 상위
`RERANK_CANDIDATES`개 청크(기본50)를 가져와 기존 리랭커를 한 번 호출한다.
키워드 전용 보충 후보까지 합해도 일반 검색의 리랭커 입력은 이 상한을 넘지 않는다.
문서 내 검색·표 행 조회의 기존 반환 방식은 유지한다.

이미 계산된 점수에서 최고 잔여 점수와 `SEARCH_DIVERSITY_MARGIN` 이내인
후보끼리만 청크 키워드 일치를 우선하고 다음으로 다양성을 비교한다.
문서 수가 `limit`(기본5) 목표에 못 미치면 새
문서를 우선하고, 다음으로 서버 설정 `SEARCH_CHUNKS_PER_DOCUMENT`(기본3)에 못 미친 문서를
우선한다. 동등한 조건은 관련도 순이다. 이 두 숫자는 상한이 아니므로 높은
점수의 4번째 청크와 6번째 문서를 차단하지 않는다. 마진 기본0은 동점에서만 추가 기준을 적용하는 기준선이다.
0.03·0.05·0.1 등 실험값은 정답 확률이나 모델 간 공통 척도가 아니다. 리랭커 변경 시 검증·조절해야 한다.
리랭커 실패 시 벡터 점수에 이 마진을 적용하지 않고 기존 관련도순으로 반환한다.

`candidates`는 문서별 그룹이고 각 `matched_chunks`에 여러 청크 미리보기와
각자의 첨부 ID·출처·점수를 제공한다. 문서 제목·요약은 한 번만 싣는다.
전역 반환은 서버 설정 `SEARCH_CHUNK_LIMIT`(기본15/최대50)과 `max_chars`로 제한하며
`next_offset`은 선택 순서의 청크 위치다. 이어 조회할 때 검색어·조건과
`limit`과 서버 선택 설정을 유지한다. `total_candidates`는 후보 풀의
문서 수, `ranked_chunk_count`는 청크 수, `returned_chunk_count`는 실제 반환 수다.
표 미리보기를 중간 절단하지 않으며, 큰 표는 위치 메타데이터로 원문을 조회한다.
유한한 임베딩 후보 풀 밖의 자료까지 검색됐다는 의미는 아니다.

### 키워드 OR 검색과 분리된 지표

자료 검색의 match_mode 인자는 제거했다. 항상 하나 이상의 키워드가 일치하면
문서를 통과시키는 OR 조건을 사용한다. 문서 개수 제한 없이 해당 문서들의
청크를 DB에서 비교하며, 질문 임베딩은 한 번만 생성한다. 목록·개수 조회는
ListArguments의 기존 match_mode와 학과·기간 등 엄격한 조건을 유지한다.

청크별 지표는 chunk_direct_match_count, location_tier, title_match_count로
분리한다. chunk_kw_matches와 title_kw_matches에는 실제 일치한 고유 키워드를
기록한다. 문서 전체의 doc_keyword_match_count는 별도 정보이며 청크 직접
일치로 취급하지 않는다. 직접 일치는 content_offset 뒤 원문으로 판정한다.
직접 일치가 있으면 본문 위치2/첨부 위치1이며, 없으면 위치0이다. 제목 일치는
직접 개수에 더하지 않고 보조 문맥으로만 기록한다.

후보 점수는 vector_score + SEARCH_KEYWORD_BOOST * 직접일치수/키워드수다.
기본 가점0으로 임베딩 상위50개를 선정한다. 위치나 제목을 섞는 75:25 등
검증되지 않은 비율은 적용하지 않는다. 키워드가 없거나 OR 일치 문서가 0개면
같은 필터 안에서 의미 검색으로 돌아간다. 리랭커는 선정된 최대50개만 평가한다.

리랭커 결과에는 점수를 더하지 않는다. SEARCH_DIVERSITY_MARGIN 범위 내에서
직접 개수 → 직접 위치 → 제목 개수 → 문서 다양성 → 리랭커 점수 순으로 선택한다.
기본 마진0은 동점 이외의 순위를 바꾸지 않는다. 1위 강제 보호 규칙은 없다.
리랭커를 사용할 수 없으면 후보 점수순으로 반환하고 경고를 남긴다.
문서 단위 keyword_score는 기존 SQL 점수의 진단 정보로 남지만 이 분리 지표나
가점 대신 사용하지 않는다. 재임베딩이나 DB 마이그레이션은 필요하지 않다.

평가 명령(서버 DB·모델 환경변수 설정 후 server/api에서 실행):
python -m tools.evaluate_keyword_policy --dataset tests/fixtures/keyword-policy-cases.json --output /tmp/keyword-policy-result.json

이 도구는 가점0/0.01/0.03/0.05와 대역폭0/0.03/0.05/0.1을 비교한다.
같은 질문 임베딩과 중복 리랭커 입력 점수를 재사용하고, 추론 배치당 최대50개를
유지한다. 정답 후보 포함 여부·검색1위·기준선 대비 순위 하락·후단 재정렬만의
역전을 구분한다. 평가용 키워드는 고정 입력이며 LLM이 고른 키워드가 아니다.
동봉된 예제3개는 같은 엑셀의 정답2개와 부분일치 변형으로, 원본 셀로 재확인해야
하며 다양한 문서를 대표하는 골든셋은 아니다. 평가 순위는 응답 문자 예산이나
최종 답변 정확도까지 검증한 결과가 아니다.

실제 공지 평가를 확장할 때는 정답 문구 외에 `expected.content_id` 또는
`expected.url`도 지정한다. 같은 날짜·금액이 다른 공지에 등장했다고 정답으로
세지 않기 위해서다. 필요하면 사례마다 `content_type`, `time_scope`, `year`를
명시하고, 원문에서 확인한 인용과 출처를 평가 데이터에 함께 보관한다.
키워드 일치 문서가 없으면 운영 검색과 같이 의미 검색으로 돌아간다.
결과에는 후보 50개·상위 5개·상위 15개 포함 여부와 설정별 반환 순서,
각 근거의 원문·출처·리랭커 점수를 남긴다. 데이터가 늘어난 뒤에도 질문별
출처 대조 없이 성공률만으로 가점이나 대역폭을 확정하지 않는다.

`tests/fixtures/notice-keyword-policy-cases.json`에는 실제 공지 본문 질문 35개와
기존 엑셀 질문 3개를 담았다. 해당 출처를 수집한 DB에서 실행하며, 정답 공지는
환경마다 바뀌는 DB ID 대신 URL로 식별한다. 원문 HTML·원본 셀을 대조한 사례지만
20개 공지의 초기 평가 자료이므로 전체 서비스 품질이나 최적 설정을 대표하지 않는다.

### 검색 문자·본문 표 보존

검색어뿐 아니라 SQL 비교 대상에도 NFKC를 적용한다. `Ⅱ`/`II`, 전각 숫자 등은
같은 검색 키로 비교하지만 DB 원문을 바꾸지 않는다. 031 마이그레이션은 비교용
GIN 인덱스와 원문 위치를 보존하는 발췌 함수를 추가한다. 청크 직접 일치 지표와
공지 목록의 키워드 필터도 같은 비교 기준을 사용한다. 문자 비교 수정에는
재임베딩이 필요하지 않다.

공지 본문 HTML 표는 HTML table로 직렬화해 행·셀·rowspan/colspan·중첩 표를
유지한다. 기존에 파이프로 평탄화해 저장된 본문은 다시 추출·임베딩해야 한다.
`tools.repair_stored_notice`의 명시적 유지보수 함수는 지정한 본문 또는 첨부만
갱신하고, 첨부 원본 ID·바이너리와 다른 첨부를 유지한다. 관리자 편집본은 수정하지
않으며 임베딩 실패 시 DB 변경을 롤백한다.

배포용 HWP는 rhwp가 읽는 ViewText와 BodyText 안내문을 서로 비교하지 않는다.
보조 감사는 `secondaryAudit=unavailable`로 명시하고 F1은 null로 남긴다.
일반 문서의 실제 텍스트 불일치 경고는 유지한다. 이미지 분석 시도 횟수와
검증에 성공한 분석 횟수도 구분한다.

VLM의 형식 검증 실패는 원시 응답·SHA256을 진단 파일로 남기며 검색에 넣지
않는다. 경고를 해소하기 위해 종료 표식을 임의 추가하거나 그림 영역을 순서만으로
연결하지 않는다. 기능이 꺼진 상태와, 기능을 켠 뒤 모델 출력이 실패한 상태를
구분해 확인해야 한다.
