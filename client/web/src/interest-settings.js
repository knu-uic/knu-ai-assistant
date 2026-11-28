export const MAX_INTERESTS = 15;
export const MAX_KEYWORD_LENGTH = 40;
export const INTEREST_PRESETS = ["인턴", "장학금", "캡스톤", "해커톤", "교환학생", "공모전", "근로장학", "특강", "동아리", "취업박람회"];

export const cleanInterest = value => value.trim().replace(/\s+/g, " ");
export function normalizeInterests(values) {
  const unique = new Map();
  for (const raw of Array.isArray(values) ? values : []) {
    if (typeof raw !== "string") continue;
    const word = cleanInterest(raw);
    const id = word.toLowerCase();
    if (word && word.length <= MAX_KEYWORD_LENGTH && !unique.has(id)) unique.set(id, word);
  }
  return [...unique.values()].slice(0, MAX_INTERESTS);
}

export const sameInterests = (left, right) => left.length === right.length && left.every((word, i) => word === right[i]);

export function mergeInterests(base, local, remote) {
  const added = local.filter(word => !base.includes(word));
  return normalizeInterests([
    ...remote.filter(word => base.includes(word) && local.includes(word)),
    ...added,
    ...remote.filter(word => !base.includes(word) && !added.includes(word)),
  ]);
}

export function recommendedNotices(candidates, interests, profile) {
  return (candidates || []).map(notice => {
    const haystack = `${notice.title} ${notice.search_text || ""}`.toLowerCase();
    const matched = interests.filter(word => haystack.includes(word.toLowerCase()));
    const days = notice.days_left;
    let score = matched.length * 10;
    if (profile?.major && profile.major === notice.department) score += 5;
    if (profile?.year && notice.target?.includes(`${profile.year}학년`)) score += 3;
    if (notice.target?.includes("전체")) score += 1;
    if (days != null && days >= 0 && days <= 14) score += 5 - Math.floor(days / 3);
    return { notice, matched, score };
  }).filter(item => item.score > 0).sort((a, b) => b.score - a.score).slice(0, 3).map(({ notice, matched }) => ({
    title: notice.title,
    body: notice.summary || "",
    url: notice.url,
    d: notice.d_label,
    warm: notice.days_left != null && notice.days_left <= 3,
    tags: [...(notice.category ? [`# ${notice.category}`] : []), ...matched.slice(0, 2).map(word => `# ${word}`)],
  }));
}
