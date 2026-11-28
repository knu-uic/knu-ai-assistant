import './disclosure.css';

const transitions = new WeakMap<HTMLElement, Animation>();

/** Animate only the disclosed content, leaving its heading in place. */
export function expandDisclosure(content: HTMLElement, expanded: boolean, settled?: () => void) {
  const start = content.hidden ? 0 : content.getBoundingClientRect().height;
  transitions.get(content)?.cancel();
  transitions.delete(content);
  content.hidden = false;
  content.inert = !expanded;
  const end = expanded ? content.scrollHeight : 0;
  const finish = () => {
    content.hidden = !expanded;
    content.style.overflow = '';
    settled?.();
  };
  if (window.matchMedia('(prefers-reduced-motion: reduce)').matches || Math.abs(start - end) < 1) {
    finish();
    return;
  }
  content.style.overflow = 'hidden';
  const animation = content.animate(
    [{ height: `${start}px` }, { height: `${end}px` }],
    { duration: 200, easing: 'cubic-bezier(.2, 0, .2, 1)' },
  );
  transitions.set(content, animation);
  void animation.finished.then(() => {
    if (transitions.get(content) !== animation) return;
    transitions.delete(content);
    finish();
  }).catch(() => {}); // A second click replaces the in-progress transition.
}

/** Keep native summary keyboard behavior and hide collapsed fields from focus. */
export function bindAnimatedDetails(root: HTMLElement) {
  root.querySelectorAll<HTMLDetailsElement>('details').forEach(details => {
    const summary = details.querySelector<HTMLElement>(':scope > summary');
    if (!summary) return;
    const content = document.createElement('div');
    content.className = 'disclosure-content';
    for (const child of [...details.childNodes]) if (child !== summary) content.append(child);
    details.append(content);
    let expanded = details.open;
    details.dataset.expanded = String(expanded);
    summary.setAttribute('aria-expanded', String(expanded));
    content.hidden = !expanded;
    content.inert = !expanded;
    summary.onclick = event => {
      event.preventDefault();
      expanded = !expanded;
      details.open = true;
      details.dataset.expanded = String(expanded);
      summary.setAttribute('aria-expanded', String(expanded));
      expandDisclosure(content, expanded, () => { details.open = expanded; });
    };
  });
}
