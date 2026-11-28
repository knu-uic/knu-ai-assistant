import './settings-popup.css';

const h = (value: string) => value.replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]!));
const arrow = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M8 5h11v11M19 5 5 19M5 5H3v16h16v-2"/></svg>';

export function settingsPopup(id: string, title: string, content: string, hint = '창을 닫아도 입력한 값은 유지됩니다.') {
  return `<div class="settings-popup" data-settings-popup="${h(id)}">
    <button type="button" class="settings-popup-trigger" data-settings-open aria-haspopup="dialog" aria-controls="${h(id)}"><span><strong>${h(title)}</strong><small data-settings-summary></small></span>${arrow}</button>
    <dialog id="${h(id)}" class="settings-dialog" aria-labelledby="${h(id)}-title">
      <header class="settings-dialog-header"><div><span>SETTINGS</span><h3 id="${h(id)}-title">${h(title)}</h3></div><button type="button" data-settings-close class="settings-dialog-close" aria-label="닫기"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="m6 6 12 12M18 6 6 18"/></svg></button></header>
      <div class="settings-dialog-body"><div class="settings-dialog-fields">${content}</div></div>
      <footer class="settings-dialog-footer"><p>${h(hint)}</p><button type="button" data-settings-close>확인</button></footer>
    </dialog>
  </div>`;
}

/** Keep the original field nodes and handlers; closing a popup never saves settings. */
export function bindSettingsPopups(root: HTMLElement, summaries: Record<string, () => string>) {
  const refresh = () => root.querySelectorAll<HTMLElement>('[data-settings-popup]').forEach(popup => {
    const summary = summaries[popup.dataset.settingsPopup!];
    if (summary) popup.querySelector('[data-settings-summary]')!.textContent = summary();
  });
  root.querySelectorAll<HTMLElement>('[data-settings-popup]').forEach(popup => {
    const dialog = popup.querySelector<HTMLDialogElement>(':scope > dialog')!;
    popup.querySelector<HTMLButtonElement>('[data-settings-open]')!.onclick = () => {
      if (!dialog.open) dialog.showModal();
    };
    dialog.querySelectorAll<HTMLButtonElement>('[data-settings-close]').forEach(button => button.onclick = () => dialog.close());
    dialog.addEventListener('close', refresh);
    dialog.addEventListener('click', event => {
      if (event.target !== dialog) return;
      const rect = dialog.getBoundingClientRect();
      if (event.clientX < rect.left || event.clientX > rect.right || event.clientY < rect.top || event.clientY > rect.bottom) dialog.close();
    });
  });
  root.addEventListener('input', refresh);
  root.addEventListener('change', refresh);
  refresh();
}
