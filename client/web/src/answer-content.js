// Only server-resolved notice assets are images. No HTML or arbitrary image URLs.
export function answerParts(text = "") {
  const pattern = /!\[([^\]\n]*)\]\(\/api\/notice-assets\/([1-9]\d*)\/content\)/g;
  const parts = [];
  let last = 0;
  for (const match of text.matchAll(pattern)) {
    if (match.index > last) parts.push({ type: "text", text: text.slice(last, match.index) });
    parts.push({ type: "image", alt: match[1], url: `/api/notice-assets/${match[2]}/content` });
    last = match.index + match[0].length;
  }
  if (last < text.length) parts.push({ type: "text", text: text.slice(last) });
  return parts;
}
