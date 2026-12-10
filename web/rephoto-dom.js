// Shared DOM helpers for Rephoto browser modules.

// Whether a key press goes into an editable field rather than a page shortcut.
export function isTyping(target) {
  if (target instanceof HTMLTextAreaElement || target instanceof HTMLSelectElement || target?.isContentEditable) return true;
  return target instanceof HTMLInputElement && !['range', 'checkbox', 'radio', 'button'].includes(target.type);
}
