const clipboard = navigator.clipboard;
if (clipboard && typeof clipboard.writeText === 'function') {
  for (const button of document.querySelectorAll('.copy-command')) {
    const code = button.closest('.code-block')?.querySelector('code');
    if (!code) continue;
    button.hidden = false;
    button.addEventListener('click', async () => {
      try {
        await clipboard.writeText(code.textContent);
        button.textContent = '已复制';
      } catch {
        button.textContent = '请手动复制';
      }
    });
  }
}
