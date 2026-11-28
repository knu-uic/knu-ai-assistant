import React, { useState, useEffect, useRef } from "react";
import { Icon } from "../icons.jsx";
import { getNoticeFilterOptions, llmAccounts, NOTICE_CATEGORIES } from "../api.js";
import { cleanInterest, INTEREST_PRESETS, MAX_INTERESTS, MAX_KEYWORD_LENGTH } from "../interest-settings.js";
import { useApp } from "../store.jsx";

const noticeCategories = NOTICE_CATEGORIES.slice(1);

function DepartmentAudience({ ownDepartment, selection, options, onChange }) {
  const [searchOpen, setSearchOpen] = useState(false);
  const [query, setQuery] = useState("");
  const [searchResult, setSearchResult] = useState(0);
  const row = useRef(null);
  const own = ownDepartment ? [ownDepartment] : [];
  const selected = selection ?? own;
  const departments = [...new Set([...own, ...[...selected].sort(), ...[...options].sort()])];
  const searchKey = value => value.replace(/\s+/g, "").toLowerCase();
  const term = searchKey(query);
  const relevance = key => key === term ? 0 : key.startsWith(term) ? 1 : 2;
  const matches = term ? [...departments].sort()
    .filter(name => searchKey(name).includes(term))
    .sort((left, right) => relevance(searchKey(left)) - relevance(searchKey(right))) : [];
  const resultIndex = Math.min(searchResult, matches.length - 1);
  const match = matches[resultIndex];
  const matchIndex = match ? departments.indexOf(match) : -1;
  function moveToMatch(index) {
    const strip = row.current;
    const card = index >= 0 ? strip?.children[index + 1] : null;
    if (!card) return;
    const left = strip.scrollLeft + card.getBoundingClientRect().left - strip.getBoundingClientRect().left;
    strip.scrollTo({ left, behavior: "smooth" });
  }
  useEffect(() => {
    if (matchIndex < 0) return;
    const timer = window.setTimeout(() => moveToMatch(matchIndex), 150);
    return () => window.clearTimeout(timer);
  }, [term, match, matchIndex]);

  function resetSearchPosition() {
    setQuery("");
    setSearchResult(0);
    row.current?.scrollTo({ left: 0, behavior: "instant" });
  }

  return <div className="kw-departments" role="group" aria-labelledby="notice-alert-department-label">
    <div className="kw-department-heading">
      <span id="notice-alert-department-label">학과</span>
      <button type="button" className={"kw-pill kw-department-search" + (searchOpen ? " on" : "")}
        aria-label="학과 검색" aria-expanded={searchOpen}
        onClick={() => {
          if (searchOpen) resetSearchPosition();
          setSearchOpen(!searchOpen);
        }}><Icon name="search" size={13} />검색</button>
    </div>
    {searchOpen && <>
      <div className="kw-department-find">
        <input className="field-input kw-department-query" type="search" aria-label="학과 이름" placeholder="학과 이름" autoFocus
          value={query} onChange={event => { setQuery(event.target.value); setSearchResult(0); }}
          onKeyDown={event => { if (event.key === "Enter") moveToMatch(matchIndex); }} />
        {matches.length > 1 && <div className="kw-department-navigation">
          <button type="button" aria-label="이전 검색 결과" disabled={resultIndex === 0}
            onClick={() => setSearchResult(resultIndex - 1)}>
            <Icon name="chevron" size={16} style={{ transform: "rotate(90deg)" }} />
          </button>
          <output aria-live="polite">{resultIndex + 1}/{matches.length}</output>
          <button type="button" aria-label="다음 검색 결과" disabled={resultIndex === matches.length - 1}
            onClick={() => setSearchResult(resultIndex + 1)}>
            <Icon name="chevron" size={16} style={{ transform: "rotate(-90deg)" }} />
          </button>
        </div>}
      </div>
      {term && !match && <p className="caption" role="status">일치하는 학과가 없습니다.</p>}
    </>}
    <div className="kw-department-row" ref={row}>
      <button type="button" className={"kw-pill" + (selection?.length === 0 ? " on" : "")}
        aria-pressed={selection?.length === 0} onClick={() => {
          resetSearchPosition();
          onChange([]);
        }}>전체</button>
      {departments.map(name => {
        const checked = selected.includes(name);
        return <button key={name} type="button"
          className={"kw-pill" + (checked ? " on" : "") + (match === name ? " kw-department-match" : "")}
          aria-pressed={checked} onClick={() => {
            const next = checked ? selected.filter(item => item !== name) : [...selected, name];
            if (!match) resetSearchPosition();
            onChange(next.length === 1 && next[0] === ownDepartment ? null : next);
          }}>{name}</button>;
      })}
    </div>
  </div>;
}

function AlertAudience({ label, ownValue, selection, options, onChange }) {
  const selectedValues = selection ?? (ownValue == null ? [] : [ownValue]);
  return <fieldset>
    <legend>{label}</legend>
    <div className="kw-grid">
      <button type="button" className={"kw-pill" + (selection?.length === 0 ? " on" : "")}
        aria-pressed={selection?.length === 0} onClick={() => onChange([])}>전체</button>
      {options.map(([value, text]) => {
        const selected = selectedValues.includes(value);
        return <button key={value} type="button" className={"kw-pill" + (selected ? " on" : "")} aria-pressed={selected}
          onClick={() => {
            const next = selected ? selectedValues.filter(item => item !== value) : [...selectedValues, value];
            onChange(next.length === 1 && next[0] === ownValue ? null : next);
          }}>{text}</button>;
      })}
    </div>
  </fieldset>;
}

export function SettingsPage() {
  const {
    profile, logout, interests, changeInterests, interestMessage, syncPortal, syncLms,
    noticeAlertCategories, noticeAlertFilter, setNoticeAlertFilters, setNoticeAlertsWithoutKeywords,
  } = useApp();
  const linked = !!profile?.portal_linked;

  const [sid, setSid] = useState(profile?.student_id || "");
  const [pw, setPw] = useState("");
  const [showPw, setShowPw] = useState(false);
  const [linking, setLinking] = useState(false);
  const [step, setStep] = useState("");
  const [err, setErr] = useState("");

  const [keywordDraft, setKeywordDraft] = useState("");
  const [alertDraft, setAlertDraft] = useState(null);
  const [noticeDepartments, setNoticeDepartments] = useState([]);
  const [departmentLoadFailed, setDepartmentLoadFailed] = useState(false);
  const [toast, setToast] = useState("");
  const [accounts, setAccounts] = useState([]);
  const [llmError, setLlmError] = useState("");
  const [llmBusy, setLlmBusy] = useState(false);
  const [apiKey, setApiKey] = useState("");
  const [geminiKey, setGeminiKey] = useState("");
  const [login, setLogin] = useState(null);
  const [models, setModels] = useState({});
  const [selectedModels, setSelectedModels] = useState({});
  async function reloadAccounts() {
    const result = await llmAccounts.list();
    setAccounts(result.items || []);
  }
  useEffect(() => { reloadAccounts().catch((e) => setLlmError(e.message)); }, []);
  useEffect(() => {
    if (!login?.id) return;
    let cancelled = false;
    const timer = setInterval(async () => {
      try {
        const status = await llmAccounts.pollCodexLogin(login.id);
        if (cancelled) return;
        if (status.status === "approved") {
          setLogin(null);
          await reloadAccounts();
          setToast("Codex 계정이 연결됐어요. 사용할 모델을 선택해주세요.");
        } else if (status.status === "expired") {
          setLogin(null);
          setLlmError("로그인 시간이 만료됐습니다. 다시 시도해주세요.");
        }
      } catch (e) {
        if (!cancelled) { setLogin(null); setLlmError(e.message); }
      }
    }, Math.max(3000, (login.interval || 5) * 1000));
    return () => { cancelled = true; clearInterval(timer); };
  }, [login?.id]);

  async function connectApiKey() {
    setLlmBusy(true); setLlmError("");
    try { await llmAccounts.addOpenAIKey(apiKey); setApiKey(""); await reloadAccounts(); }
    catch (e) { setLlmError(e.message); }
    finally { setLlmBusy(false); }
  }
  async function connectGeminiKey() {
    setLlmBusy(true); setLlmError("");
    try { await llmAccounts.addGeminiKey(geminiKey); setGeminiKey(""); await reloadAccounts(); }
    catch (e) { setLlmError(e.message); }
    finally { setLlmBusy(false); }
  }
  async function connectCodex() {
    setLlmBusy(true); setLlmError("");
    try { setLogin(await llmAccounts.startCodexLogin()); }
    catch (e) { setLlmError(e.message); }
    finally { setLlmBusy(false); }
  }
  async function loadModels(id) {
    setLlmError("");
    try {
      const result = await llmAccounts.models(id);
      setModels((current) => ({ ...current, [id]: result.models || [] }));
    } catch (e) { setLlmError(e.message); }
  }
  async function chooseModel(id) {
    setLlmError("");
    try {
      const account = accounts.find((item) => item.id === id);
      await llmAccounts.select(id, selectedModels[id] || account?.model);
      await reloadAccounts();
    }
    catch (e) { setLlmError(e.message); }
  }
  async function removeLlmAccount(id) {
    if (!window.confirm("이 개인 LLM 계정 연결을 해제할까요?")) return;
    try { await llmAccounts.remove(id); await reloadAccounts(); }
    catch (e) { setLlmError(e.message); }
  }
  async function doLink() {
    setErr("");
    if (!sid || !pw) { setErr("학번과 비밀번호를 입력해주세요."); return; }
    setLinking(true);
    try {
      await syncPortal(sid, pw, setStep);
      try { await syncLms(sid, pw, setStep); } catch (_) { /* LMS 실패는 비치명 */ }
      setPw("");
    } catch (e) {
      setErr(e.message);
    } finally {
      setLinking(false);
      setStep("");
    }
  }

  function toggleKw(kw) {
    changeInterests(interests.includes(kw) ? interests.filter(k => k !== kw) : [...interests, kw]);
  }
  function toggleAlertFilters() {
    if (alertDraft) {
      setAlertDraft(null);
      return;
    }
    setAlertDraft({ ...noticeAlertFilter, categories: noticeAlertCategories });
    void loadNoticeDepartments();
  }
  async function loadNoticeDepartments() {
    setDepartmentLoadFailed(false);
    try { setNoticeDepartments((await getNoticeFilterOptions()).departments || []); }
    catch { setDepartmentLoadFailed(true); }
  }
  const keyword = cleanInterest(keywordDraft);
  const duplicateKeyword = keyword && interests.some(word => word.toLowerCase() === keyword.toLowerCase());
  const major = profile?.major?.trim();
  const categoryCards = alertDraft?.categories.length === noticeCategories.length ? [] : (alertDraft?.categories || []);
  const hasAlertFilters = noticeAlertFilter.departments !== null || noticeAlertFilter.grades !== null || noticeAlertCategories.length > 0;

  const initial = (profile?.name || "U").charAt(0);

  return (
    <div className="main-inner">
      <h1 className="page-title">프로필</h1>
      <p className="page-sub">계정 연동·학적·공지 알림을 한곳에서 관리해요.</p>

      <div className="card profile-head">
        <div className="ph-avatar">{initial}</div>
        <div className="ph-info">
          <div className="ph-name">{profile?.name || "학생"}</div>
          <div className="ph-meta">
            <span>{profile?.major || "학과 미연동"}</span>
            {profile?.year != null && <><span className="ph-dot">·</span><span>{profile.year}학년</span></>}
            {profile?.student_id && <><span className="ph-dot">·</span><span className="ph-sid">{profile.student_id}</span></>}
          </div>
        </div>
        {linked
          ? <span className="badge-link"><Icon name="check" size={12} /> 연동됨</span>
          : <span className="badge-off"><span className="dot-off"></span> 미연동</span>}
      </div>

      <div className="card set-card">
        <div className="set-h"><Icon name="link" size={17} /> 계정 연동</div>
        {linked ? (
          <>
            <div className="link-badges">
              <div className="lb"><span className="lb-name">LMS</span><span className={profile?.lms_linked ? "badge-link" : "badge-off"}>{profile?.lms_linked ? <><Icon name="check" size={12} /> 연동됨</> : <><span className="dot-off"></span> 미연동</>}</span></div>
              <div className="lb"><span className="lb-name">포털</span><span className="badge-link"><Icon name="check" size={12} /> 연동됨</span></div>
            </div>
            <p className="caption" style={{ marginTop: 12 }}>공주대 통합 계정으로 연동되어 있어요. 채팅 자동 연결에 사용하는 인증 정보는 서버에 암호화해 일정 기간 보관합니다.</p>
          </>
        ) : (
          <>
            <p className="caption" style={{ marginTop: 4 }}>공주대 통합 계정(LMS·포털 동일)으로 연결하면 학적·성적·과제가 채워집니다.</p>
            <div className="link-form">
              <label className="field-label">학번</label>
              <input className="field-input" value={sid} onChange={(e) => setSid(e.target.value)} />
              <label className="field-label" style={{ marginTop: 14 }}>비밀번호</label>
              <div className="pw-wrap">
                <input className="field-input" type={showPw ? "text" : "password"} value={pw} onChange={(e) => setPw(e.target.value)} />
                <button className="pw-eye" onClick={() => setShowPw(!showPw)}><Icon name="eye" size={16} /></button>
              </div>
              {err && <div className="auth-err">{err}</div>}
              <button className="btn-save" style={{ marginTop: 16 }} onClick={doLink} disabled={linking}>{linking ? (step || "연동 중...") : "연동"}</button>
            </div>
            {linking && <div className="linking-row"><span className="spinner"></span> {step || "연동 중이에요... (수십 초 소요)"}</div>}
          </>
        )}
      </div>

      <div className="card set-card">
        <div className="set-h plain">대화용 개인 AI 계정</div>
        <p className="caption">여기서 연결한 계정은 본인의 KNU 대화(웹·모바일)에 사용됩니다. 학교의 공지 수집·정제 계정과 별개입니다.</p>
        {accounts.map((account) => (
          <div key={account.id} className="link-badges" style={{ marginTop: 14, display: "block" }}>
            <strong>{account.label}</strong> <span className="caption">({account.provider === "openai" ? "OpenAI API" : account.provider === "google" ? "Gemini API" : "Codex"})</span>
            {account.active && account.model && <span className="badge-link" style={{ marginLeft: 8 }}>사용 중 · {account.model}</span>}
            <div className="link-form" style={{ marginTop: 10 }}>
              <button className="btn-save" onClick={() => loadModels(account.id)}>모델 목록</button>
              {(models[account.id] || []).length > 0 && <>
                <select className="field-input" value={selectedModels[account.id] || account.model || ""}
                  onChange={(e) => setSelectedModels((current) => ({ ...current, [account.id]: e.target.value }))}>
                  <option value="">모델 선택</option>
                  {models[account.id].map((model) => <option key={model} value={model}>{model}</option>)}
                </select>
                <button className="btn-save" disabled={!selectedModels[account.id] && !account.model}
                  onClick={() => chooseModel(account.id)}>대화 모델로 사용</button>
              </>}
              <button className="btn" onClick={() => removeLlmAccount(account.id)}>연결 해제</button>
            </div>
          </div>
        ))}
        <div className="link-form" style={{ marginTop: 18 }}>
          <label className="field-label">OpenAI API 키 연결</label>
          <input className="field-input" type="password" autoComplete="new-password" value={apiKey}
            onChange={(e) => setApiKey(e.target.value)} placeholder="sk-..." />
          <button className="btn-save" disabled={!apiKey || llmBusy} onClick={connectApiKey}>API 키 저장</button>
          <button className="btn-save" disabled={llmBusy || !!login} onClick={connectCodex}>Codex 계정으로 로그인</button>
        </div>
        <div className="link-form" style={{ marginTop: 12 }}>
          <label className="field-label">Gemini API 키 연결</label>
          <input className="field-input" type="password" autoComplete="new-password" value={geminiKey}
            onChange={(e) => setGeminiKey(e.target.value)} placeholder="Gemini API 키" />
          <button className="btn-save" disabled={!geminiKey || llmBusy} onClick={connectGeminiKey}>API 키 저장</button>
        </div>
        {login && <p className="caption" style={{ marginTop: 12 }}>
          <a href={login.verification_url} target="_blank" rel="noreferrer">Codex 인증 페이지 열기</a>에서 코드 <strong>{login.user_code}</strong>를 입력하세요. 연결 상태를 확인하고 있습니다.
        </p>}
        {llmError && <div className="auth-err">{llmError}</div>}
      </div>

      {linked && (
        <div className="card set-card">
          <div className="set-h plain">학적 정보</div>
          <div className="record-grid">
            <div><div className="rec-k">이름</div><div className="rec-v">{profile?.name}</div></div>
            <div><div className="rec-k">학번</div><div className="rec-v">{profile?.student_id}</div></div>
            <div><div className="rec-k">학과</div><div className="rec-v">{profile?.major}</div></div>
            <div><div className="rec-k">학년</div><div className="rec-v">{profile?.year}학년</div></div>
          </div>
        </div>
      )}

      <div className="card set-card">
        <div className="set-h plain">공지 알림 설정</div>
        <div className="kw-head">
          <strong>내 키워드</strong>
          <span className="kw-counter">{interests.length} / {MAX_INTERESTS}</span>
        </div>
        <form className="kw-input-row" onSubmit={event => {
          event.preventDefault();
          if (!keyword) {
            setNoticeAlertsWithoutKeywords(true);
            setKeywordDraft("");
          }
          else if (!duplicateKeyword && interests.length < MAX_INTERESTS) {
            changeInterests([...interests, keyword]);
            setKeywordDraft("");
          }
        }}>
          <input className="field-input" aria-label="관심 키워드 직접 입력" placeholder="직접 입력" maxLength={MAX_KEYWORD_LENGTH}
            value={keywordDraft} onChange={event => setKeywordDraft(event.target.value)} />
          <button type="button" className={"btn kw-filter-button" + (hasAlertFilters ? " on" : "")} aria-label="공지 알림 필터"
            aria-controls="notice-alert-filters" aria-expanded={alertDraft !== null} onClick={toggleAlertFilters}>
            <Icon name="filter" />
          </button>
          <button className="btn" type="submit">추가</button>
        </form>
        {alertDraft && <div className="kw-filter-panel" id="notice-alert-filters">
          <strong>알림 대상</strong>
          <DepartmentAudience ownDepartment={major} selection={alertDraft.departments} options={noticeDepartments}
            onChange={departments => setAlertDraft(current => ({ ...current, departments }))} />
          {departmentLoadFailed && noticeDepartments.length === 0 && (
            <button type="button" className="btn" onClick={loadNoticeDepartments}>학과 목록 다시 불러오기</button>
          )}
          <AlertAudience label="학년" ownValue={profile?.year > 0 ? profile.year : null} selection={alertDraft.grades}
            options={[1, 2, 3, 4].map(grade => [grade, `${grade}학년`])}
            onChange={grades => setAlertDraft(current => ({ ...current, grades }))} />
          <fieldset>
            <legend>카테고리</legend>
            <div className="kw-grid">
              <button type="button" className={"kw-pill" + (!categoryCards.length ? " on" : "")}
                aria-pressed={!categoryCards.length}
                onClick={() => setAlertDraft(current => ({ ...current, categories: noticeCategories }))}>전체</button>
              {noticeCategories.map(category => {
                const selected = categoryCards.includes(category);
                return <button key={category} type="button" className={"kw-pill" + (selected ? " on" : "")} aria-pressed={selected}
                  onClick={() => setAlertDraft(current => ({
                    ...current, categories: selected ? categoryCards.filter(value => value !== category) : [...categoryCards, category],
                  }))}>{category}</button>;
              })}
            </div>
          </fieldset>
          <button type="button" className="btn" onClick={() => {
            setNoticeAlertFilters(alertDraft.categories, alertDraft.departments, alertDraft.grades);
            setAlertDraft(null);
          }}>필터 적용</button>
        </div>}
        {interests.length >= MAX_INTERESTS && <p className="caption">최대 {MAX_INTERESTS}개까지 등록할 수 있어요. 추가하려면 기존 키워드를 삭제해주세요.</p>}
        {duplicateKeyword && <p className="caption">이미 등록한 키워드예요.</p>}
        {noticeAlertFilter.without_keywords && <div className="kw-grid">
          <button className="kw-pill on" type="button" aria-label="키워드 없이 받기 해제"
            onClick={() => setNoticeAlertsWithoutKeywords(false)}>키워드 없이 받기 ×</button>
        </div>}
        {interests.length > 0 && <div className="kw-grid">
          {interests.map(word => <button key={word} type="button" className="kw-pill on" aria-label={`${word} 삭제`}
            onClick={() => toggleKw(word)}>{word} ×</button>)}
        </div>}
        <div className="kw-presets-title">추천 키워드</div>
        <div className="kw-grid">
          {INTEREST_PRESETS.map((kw) => {
            const on = interests.includes(kw);
            const full = !on && interests.length >= MAX_INTERESTS;
            return (
              <button key={kw} className={"kw-pill" + (on ? " on" : "") + (full ? " disabled" : "")}
                aria-pressed={on} disabled={full} onClick={() => toggleKw(kw)}>
                {on && <Icon name="check" size={13} style={{ marginRight: 5 }} />}{kw}
              </button>
            );
          })}
        </div>
        {interestMessage && <p className="caption" role="status">{interestMessage}</p>}
      </div>

      <button className="btn" style={{ marginTop: 4 }} onClick={logout}>로그아웃</button>

      {toast && <div className="toast"><Icon name="check" size={15} /> {toast}</div>}
    </div>
  );
}
