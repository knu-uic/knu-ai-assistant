import { useCallback, useEffect, useRef, useState } from "react";
import * as api from "./api.js";
import { mergeInterests, normalizeInterests, sameInterests } from "./interest-settings.js";

const emptyFilter = { departments: null, grades: null, without_keywords: false };
const empty = {
  keywords: [], base: [], categories: [], baseCategories: [], revision: null,
  alertFilter: emptyFilter, baseAlertFilter: emptyFilter,
};
const normalizeCategories = values => api.NOTICE_CATEGORIES.slice(1)
  .filter(category => Array.isArray(values) && values.includes(category));
const normalizeAlertFilter = filter => ({
  departments: Array.isArray(filter?.departments) ? [...new Set(filter.departments)].sort() : null,
  grades: Array.isArray(filter?.grades) ? [...new Set(filter.grades)].sort() : null,
  without_keywords: filter?.without_keywords === true,
});
const sameSelection = (left, right) => left === right || (Array.isArray(left) && Array.isArray(right) && sameInterests(left, right));
const sameFilter = (left, right) => sameSelection(left.departments, right.departments) &&
  sameSelection(left.grades, right.grades) && left.without_keywords === right.without_keywords;
const pending = record => !sameInterests(record.keywords, record.base) ||
  !sameInterests(record.categories, record.baseCategories) || !sameFilter(record.alertFilter, record.baseAlertFilter);

function read(scope) {
  try {
    const { keywords, base, categories, baseCategories, revision, alertFilter, baseAlertFilter } =
      JSON.parse(api.getStoredItem(scope) || "{}");
    return {
      keywords: normalizeInterests(keywords), base: normalizeInterests(base), revision: revision ?? null,
      categories: normalizeCategories(categories), baseCategories: normalizeCategories(baseCategories),
      alertFilter: normalizeAlertFilter(alertFilter), baseAlertFilter: normalizeAlertFilter(baseAlertFilter),
    };
  } catch {
    return empty;
  }
}

function receive(local, remote) {
  const base = normalizeInterests(remote.keywords);
  const keywords = sameInterests(local.keywords, local.base) ? base
    : mergeInterests(local.base, local.keywords, base);
  const baseCategories = normalizeCategories(remote.categories);
  const categories = sameInterests(local.categories, local.baseCategories) ? baseCategories
    : normalizeCategories(mergeInterests(local.baseCategories, local.categories, baseCategories));
  const baseAlertFilter = normalizeAlertFilter(remote.alert_filter);
  const alertFilter = Object.fromEntries(Object.keys(emptyFilter).map(key => [
    key, sameSelection(local.alertFilter[key], local.baseAlertFilter[key]) ? baseAlertFilter[key] : local.alertFilter[key],
  ]));
  return { keywords, base, categories, baseCategories, alertFilter, baseAlertFilter, revision: remote.revision };
}

export function useInterestSettings(authed, remote) {
  const subject = authed ? api.currentUsername() : null;
  const scope = subject ? `knu-interest-settings-v1:${subject}` : null;
  const token = authed ? api.getToken() : null;
  const running = useRef(new Set());
  const [view, setView] = useState(() => ({ scope, record: scope ? read(scope) : empty }));
  const [failedScope, setFailedScope] = useState(null);
  const current = useCallback(() => !!scope && !!token && api.getToken() === token, [scope, token]);
  const publish = useCallback(record => setView({ scope, record }), [scope]);
  const persist = useCallback(record => {
    api.setStoredItem(scope, JSON.stringify(record));
    publish(record);
  }, [scope, publish]);

  const sync = useCallback(async () => {
    if (!current() || running.current.has(scope)) return;
    running.current.add(scope);
    try {
      for (let attempt = 0; attempt < 3; attempt++) {
        const before = read(scope);
        if (!pending(before) || before.revision == null) break;
        try {
          const saved = await api.putInterestSettings(before.revision, before.keywords, before.categories, before.alertFilter);
          if (!current()) return;
          const latest = read(scope);
          if (latest.revision == null || saved.revision > latest.revision) {
            persist(receive({
              ...latest, base: before.keywords, baseCategories: before.categories, baseAlertFilter: before.alertFilter,
            }, saved));
          }
        } catch (error) {
          if (error.status !== 409) throw error;
          const fresh = await api.getInterestSettings();
          if (!current()) return;
          const latest = read(scope);
          if (fresh.revision !== latest.revision) persist(receive(latest, fresh));
        }
      }
      const latest = read(scope);
      if (current()) setFailedScope(pending(latest) ? scope : null);
    } catch {
      if (current()) setFailedScope(scope);
    } finally {
      running.current.delete(scope);
    }
  }, [scope, current, persist]);

  useEffect(() => {
    publish(scope ? read(scope) : empty);
    if (!scope) return;
    const storageChanged = event => { if (event.key === scope) publish(read(scope)); };
    window.addEventListener("storage", storageChanged);
    return () => window.removeEventListener("storage", storageChanged);
  }, [scope, publish]);

  const activeView = view.scope === scope ? view.record : empty;
  useEffect(() => {
    if (!current()) return;
    const local = read(scope);
    if (remote && (local.revision == null || remote.revision > local.revision)) {
      persist(receive(local, remote));
      return;
    }
    if (!pending(local) || local.revision == null) return;
    const timer = window.setTimeout(() => void sync(), 350);
    return () => window.clearTimeout(timer);
  }, [activeView, remote, current, persist, scope, sync]);

  return {
    interests: activeView.keywords,
    noticeAlertCategories: activeView.categories,
    noticeAlertFilter: activeView.alertFilter,
    interestMessage: failedScope && failedScope === scope && pending(activeView)
      ? "서버에 공지 알림 설정을 저장하지 못했어요." : null,
    changeInterests: values => {
      if (!current()) return;
      const record = read(scope);
      const keywords = normalizeInterests(values);
      const added = keywords.some(word => !record.keywords.includes(word));
      persist({
        ...record, keywords, alertFilter: added ? { ...record.alertFilter, without_keywords: false } : record.alertFilter,
      });
    },
    setNoticeAlertFilters: (categories, departments, grades) => {
      if (!current()) return;
      const record = read(scope);
      const alertFilter = normalizeAlertFilter({ ...record.alertFilter, departments, grades });
      persist({ ...record, categories: normalizeCategories(categories), alertFilter });
    },
    setNoticeAlertsWithoutKeywords: without_keywords => {
      if (!current()) return;
      const record = read(scope);
      persist({ ...record, alertFilter: { ...record.alertFilter, without_keywords } });
    },
  };
}
