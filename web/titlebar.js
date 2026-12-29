if (location.protocol === 'bridge:' && window.bridgeHost) {
  document.title = 'Hermes Clients';
  const bar = document.createElement('div');
  bar.id = 'desktop-titlebar';
  bar.innerHTML = `
    <button type="button" id="desktop-menu" aria-label="Application menu" aria-haspopup="menu" aria-controls="desktop-actions" aria-expanded="false" title="Application menu">
      <svg aria-hidden="true" width="18" height="18" viewBox="0 0 18 18">
        <path d="M2 4h14M2 9h14M2 14h14" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"/>
      </svg>
    </button>
    <div id="desktop-actions" role="menu" aria-labelledby="desktop-menu" popover>
      <button type="button" role="menuitem" tabindex="-1" id="desktop-settings">Settings…</button>
      <button type="button" role="menuitem" tabindex="-1" id="desktop-activity">Chat activity and requests</button>
      <button type="button" role="menuitem" tabindex="-1" id="desktop-pin">Toggle always on top</button>
      <button type="button" role="menuitem" tabindex="-1" id="desktop-quit">Quit</button>
    </div>
    <svg aria-hidden="true" width="24" height="24"><use href="#hermes-clients"/></svg>
    <span id="desktop-title" dir="auto">Hermes Clients</span>
    <div id="title-tools"></div>`;
  if (window.bridgeHost.customWindowControls) {
    const controls = document.createElement('div');
    controls.id = 'window-controls';
    controls.innerHTML = `
      <button type="button" id="desktop-minimize" aria-label="Minimize" title="Minimize">
        <svg aria-hidden="true" width="16" height="16" viewBox="0 0 24 24"><path d="M4 12h16"/></svg>
      </button>
      <button type="button" id="desktop-maximize" aria-label="Maximize" title="Maximize">
        <svg aria-hidden="true" width="15" height="15" viewBox="0 0 24 24">
          <path d="M5 5h14v14H5z"/>
          <path d="M4 8h12v12H4zM8 8V4h12v12h-4"/>
        </svg>
      </button>
      <button type="button" id="desktop-close" aria-label="Close" title="Close">
        <svg aria-hidden="true" width="17" height="17" viewBox="0 0 24 24"><path d="M5 5l14 14M19 5L5 19"/></svg>
      </button>`;
    bar.append(controls);
  }
  document.documentElement.classList.add('desktop-window');
  document.body.prepend(bar);
  const css = document.createElement('link');
  css.rel = 'stylesheet';
  css.href = './coordinator.css';
  document.head.append(css);

  const desk = document.getElementById('desk');
  const title = document.getElementById('title');
  const caption = bar.querySelector('#desktop-title');
  function syncTitle() {
    caption.textContent = desk.hidden ? 'Hermes Clients' : title.textContent.trim() || 'Chats';
  }
  const observer = new MutationObserver(syncTitle);
  observer.observe(title, {childList: true, characterData: true, subtree: true});
  observer.observe(desk, {attributes: true, attributeFilter: ['hidden']});
  syncTitle();

  const trigger = bar.querySelector('#desktop-menu');
  const menu = bar.querySelector('#desktop-actions');
  const items = [...menu.children];
  function open(last = false) {
    menu.showPopover({source: trigger});
    trigger.setAttribute('aria-expanded', 'true');
    items.at(last ? -1 : 0).focus();
  }
  function close() {
    menu.hidePopover();
    trigger.focus();
  }
  menu.onbeforetoggle = event => {
    if (event.newState === 'closed') trigger.setAttribute('aria-expanded', 'false');
  };
  trigger.popoverTargetElement = menu;
  trigger.onclick = event => {
    event.preventDefault();
    if (menu.matches(':popover-open')) close();
    else open();
  };
  trigger.onkeydown = event => {
    if (!['ArrowDown', 'ArrowUp'].includes(event.key)) return;
    event.preventDefault();
    open(event.key === 'ArrowUp');
  };
  menu.onkeydown = event => {
    if (event.key === 'Tab') return close();
    const index = items.indexOf(document.activeElement);
    const next = {ArrowDown: (index + 1) % items.length, ArrowUp: index - 1, Home: 0, End: -1}[event.key];
    if (next === undefined && event.key !== 'Escape') return;
    event.preventDefault();
    event.stopPropagation();
    if (event.key === 'Escape') close();
    else items.at(next).focus();
  };
  menu.onclick = event => {
    if (items.includes(event.target)) close();
  };
  window.addEventListener('blur', () => menu.hidePopover());
}
