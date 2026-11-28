import React, { useEffect, useState } from "react";
import { counselingApi } from "../api.js";
import { Icon } from "../icons.jsx";
import "./counseling.css";

const accountMessage = "학교 계정을 다시 연결한 뒤 상담 정보를 불러와 주세요.";
const receiptMessages = {
  submitted: "포털에 상담 신청이 접수됐습니다.",
  needs_reconnect: accountMessage,
  submitting: "상담 신청을 처리하고 있습니다. 잠시 뒤 접수 여부를 확인해 주세요.",
  verification_required: "포털 접수 결과를 아직 확인하지 못했습니다. 신청 내역에서 접수 여부를 확인해 주세요.",
};
const advisorKey = ({ name, department }) => JSON.stringify([name, department]);
const slotKey = ({ date, time }) => JSON.stringify([date, time]);

function dateLabel(date) {
  return /^(\d{4})-(\d{2})-(\d{2})$/.test(date)
    ? date.replace(/^(\d{4})-(\d{2})-(\d{2})$/, "$1년 $2월 $3일")
    : date;
}

export function CounselingPage() {
  const [advisor, setAdvisor] = useState(null);
  const [mode, setMode] = useState("online");
  const [slot, setSlot] = useState("");
  const [title, setTitle] = useState("");
  const [content, setContent] = useState("");
  const [topics, setTopics] = useState([]);
  const [advisors, setAdvisors] = useState([]);
  const [options, setOptions] = useState(null);
  const [optionError, setOptionError] = useState("");
  const [optionRefresh, refreshOptions] = useState(0);
  const [history, setHistory] = useState([]);
  const [historyStatus, setHistoryStatus] = useState("loading");
  const [historyRefresh, refreshHistory] = useState(0);
  const [busy, setBusy] = useState("");
  const [feedback, setFeedback] = useState(null);
  const key = JSON.stringify([advisor, mode, optionRefresh]);
  const selectedOptions = options?.key === key ? options : null;
  const selectedSlot = selectedOptions?.slots?.find(item => slotKey(item) === slot);

  useEffect(() => {
    let active = true;
    setOptionError("");
    counselingApi.options(advisor, mode).then(result => {
      if (!active) return;
      if (!result.success) throw new Error(result.needs_reconnect ? accountMessage : "상담 정보를 불러오지 못했습니다.");
      setAdvisors([...new Map(result.advisors.map(item => [advisorKey(item), item])).values()]);
      setOptions({ ...result, key });
      setTopics(previous => previous.filter(topic => result.topics.includes(topic)));
      setSlot(previous => (result.slots || []).some(item => slotKey(item) === previous) ? previous : "");
    }).catch(error => { if (active) setOptionError(error.message); });
    return () => { active = false; };
  }, [advisor, mode, key]);

  useEffect(() => {
    let active = true;
    setHistoryStatus("loading");
    counselingApi.history().then(result => {
      if (active) { setHistory(result.items); setHistoryStatus("ready"); }
    }).catch(() => { if (active) setHistoryStatus("error"); });
    return () => { active = false; };
  }, [historyRefresh]);

  const canSubmit = Boolean(advisor && selectedOptions && title.trim() && content.trim() &&
    topics.length && (mode === "online" || selectedSlot));

  async function send(operation, request) {
    if (busy) return;
    setBusy(operation);
    setFeedback(null);
    try {
      const result = await request();
      setFeedback({ status: result.status, message: receiptMessages[result.status] || "신청 상태를 확인해 주세요." });
      if (result.status === "submitted" && operation === "submit") {
        setTitle("");
        setContent("");
        setTopics([]);
        setSlot("");
        if (mode === "visit") refreshOptions(value => value + 1);
      }
    } catch (error) {
      setFeedback({ status: "error", message: error.message });
      if (error.status === 409) refreshOptions(value => value + 1);
    } finally {
      refreshHistory(value => value + 1);
      setBusy("");
    }
  }

  function submit(event) {
    event.preventDefault();
    if (!canSubmit) return;
    void send("submit", () => counselingApi.submit({
      advisor: advisor.name, advisor_department: advisor.department, mode,
      title: title.trim(), content: content.trim(), topics,
      ...(selectedSlot ? { date: selectedSlot.date, time: selectedSlot.time } : {}),
    }));
  }

  return (
    <div className="counseling-page">
      <header className="counseling-heading">
        <span className="counseling-heading-icon"><Icon name="counseling" size={25} /></span>
        <div><h1 className="page-title">상담 신청</h1><p>상담할 교수와 방식을 선택해 학교 포털에 신청하세요.</p></div>
      </header>
      <div className="counseling-layout">
        <form className="counseling-card counseling-form" onSubmit={submit}>
          <fieldset disabled={Boolean(busy)}>
            <legend>상담 정보</legend>
            <div className="counseling-options">
              <label>상담 교수
                <select value={advisor ? advisorKey(advisor) : ""} onChange={event => {
                  setAdvisor(advisors.find(item => advisorKey(item) === event.target.value) ?? null);
                  setSlot("");
                }}>
                  <option value="">{optionError ? "교수 목록을 다시 불러오세요" : "교수를 선택하세요"}</option>
                  {advisors.map(({ name, department }) => (
                    <option key={advisorKey({ name, department })} value={advisorKey({ name, department })}>{name}{department ? ` · ${department}` : ""}</option>
                  ))}
                </select>
              </label>
              <div role="group" aria-label="상담 방식">
                <span className="counseling-label">상담 방식</span>
                <div className="counseling-mode">
                  <button type="button" aria-pressed={mode === "online"} onClick={() => { if (mode !== "online") { setMode("online"); setSlot(""); } }}>온라인</button>
                  <button type="button" aria-pressed={mode === "visit"} onClick={() => { if (mode !== "visit") { setMode("visit"); setSlot(""); } }}>방문</button>
                </div>
              </div>
            </div>
            {advisor && mode === "visit" && (
              <label>방문 일시
                <select value={slot} disabled={!selectedOptions?.slots?.length} onChange={event => setSlot(event.target.value)}>
                  <option value="">{selectedOptions ? (selectedOptions.slots?.length ? "시간을 선택하세요" : "예약 가능한 시간이 없습니다") : "가능한 시간 불러오는 중"}</option>
                  {selectedOptions?.slots?.map(item => (
                    <option key={slotKey(item)} value={slotKey(item)}>
                      {dateLabel(item.date)} · {item.time}
                    </option>
                  ))}
                </select>
              </label>
            )}
            {optionError && (
              <div className="counseling-feedback error" role="alert">
                {optionError}<button type="button" className="counseling-text-button" onClick={() => refreshOptions(value => value + 1)}>다시 불러오기</button>
              </div>
            )}
          </fieldset>
          <fieldset disabled={Boolean(busy)}>
            <legend>신청 내용</legend>
            <label>제목<input maxLength={100} value={title} onChange={event => setTitle(event.target.value)} placeholder="상담 제목을 입력하세요" /></label>
            <label>내용<textarea rows={5} maxLength={2000} value={content} onChange={event => setContent(event.target.value)} placeholder="어떤 내용으로 상담하고 싶은지 적어 주세요" /></label>
            <div role="group" aria-label="상담 주제">
              <span className="counseling-label">상담 주제 <small>최대 4개</small></span>
              {advisor && selectedOptions ? (
                <div className="counseling-topics">
                  {[...new Set(selectedOptions.topics)].map(topic => (
                    <label key={topic} className="counseling-topic">
                      <input type="checkbox" checked={topics.includes(topic)}
                        disabled={!topics.includes(topic) && topics.length >= 4}
                        onChange={event => setTopics(event.target.checked ? [...topics, topic] : topics.filter(value => value !== topic))} />
                      <span>{topic}</span>
                    </label>
                  ))}
                  {!selectedOptions.topics.length && <p>포털에서 선택 가능한 주제를 찾지 못했습니다.</p>}
                </div>
              ) : <p className="counseling-hint">{advisor ? "상담 주제를 불러오는 중입니다." : "교수를 선택하면 상담 주제를 볼 수 있습니다."}</p>}
            </div>
          </fieldset>
          <div className="counseling-footer">
            {feedback && <p role="status" className={`counseling-feedback ${feedback.status}`}>{feedback.message}</p>}
            <button type="submit" className="counseling-submit" disabled={!canSubmit || Boolean(busy)}>
              {busy === "submit" ? "포털에 접수 중…" : "포털에 신청하기"}
            </button>
          </div>
        </form>
        <section className="counseling-card counseling-history" aria-labelledby="counseling-history-title" aria-busy={historyStatus === "loading"}>
          <div className="counseling-history-heading">
            <h2 id="counseling-history-title">KNU PICK 신청 내역</h2>
            <button type="button" className="counseling-icon-button" aria-label="신청 내역 새로고침" disabled={historyStatus === "loading"}
              onClick={() => refreshHistory(value => value + 1)}><Icon name="refresh" size={17} /></button>
          </div>
          {historyStatus === "error" && <p className="counseling-hint" role="status">신청 내역을 불러오지 못했습니다.</p>}
          {historyStatus === "loading" && !history.length && <p className="counseling-hint" role="status">신청 내역을 불러오는 중입니다.</p>}
          {historyStatus === "ready" && !history.length && <p className="counseling-hint">아직 신청한 상담이 없습니다.</p>}
          <ul>
            {history.map(item => (
              <li key={item.confirmation_id}>
                <span className={`counseling-receipt ${item.status}`}>{item.status === "submitted" ? "접수 완료" : "접수 확인 필요"}</span>
                <strong>{item.title}</strong>
                <small>{[item.advisor, item.advisor_department, item.mode === "visit" ? "방문" : "온라인"].filter(Boolean).join(" · ")}</small>
                {item.mode === "visit" && <small>{dateLabel(item.date)} · {item.time}</small>}
                {item.status !== "submitted" && (
                  <button type="button" className="counseling-text-button" disabled={Boolean(busy)}
                    onClick={() => send(item.confirmation_id, () => counselingApi.verify(item.confirmation_id))}>
                    {busy === item.confirmation_id ? "확인 중…" : "접수 여부 확인"}
                  </button>
                )}
              </li>
            ))}
          </ul>
        </section>
      </div>
    </div>
  );
}
