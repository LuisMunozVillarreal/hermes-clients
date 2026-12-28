if (location.protocol === 'bridge:' && window.bridgeHost) {
  document.title = 'Hermes';
  const bar = document.createElement('div');
  bar.id = 'desktop-titlebar';
  bar.innerHTML = `
    <button type="button" id="desktop-menu" aria-label="Application menu" aria-haspopup="menu" title="Application menu">
      <svg aria-hidden="true" width="18" height="18" viewBox="0 0 18 18">
        <path d="M2 4h14M2 9h14M2 14h14" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"/>
      </svg>
    </button>
    <svg aria-hidden="true" width="24" height="24"><use href="#bridge"/></svg>
    <span>Hermes</span>`;
  document.documentElement.classList.add('desktop-window');
  document.body.prepend(bar);
}
