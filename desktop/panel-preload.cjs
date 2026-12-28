const { ipcRenderer } = require('electron');

// No renderer API. Only this local, script-free panel handles the preview.
if (process.isMainFrame && location.href === 'bridge://tools/panel.html') {
  ipcRenderer.once('panel:show', (_, data) => {
    const close = () => ipcRenderer.send('panel:close');
    document.querySelector('button').onclick = close;
    window.addEventListener('keydown', event => { if (event.key === 'Escape') close(); });
    const label = document.querySelector('header span');
    if (data.names) {
      label.textContent = 'Drag a download to another app. Newest first.';
      data.names.forEach((name, index) => {
        const row = document.createElement('div');
        row.draggable = true;
        row.textContent = name;
        row.ondragstart = event => {
          event.preventDefault();
          if (event.isTrusted) ipcRenderer.send('panel:select', index);
        };
        document.body.append(row);
      });
      return;
    }
    label.textContent = 'Drag to attach a region. Press Escape to cancel.';
    const img = new Image();
    img.draggable = false;
    img.alt = 'Screenshot preview';
    img.src = data.preview;
    const box = document.createElement('div');
    box.id = 'selection';
    box.hidden = true;
    document.body.append(img, box);
    let start;
    function position(event) {
      const { left, top, right, bottom } = img.getBoundingClientRect();
      return [Math.max(left, Math.min(right, event.clientX)), Math.max(top, Math.min(bottom, event.clientY))];
    }
    img.onpointerdown = event => {
      if (!event.isTrusted || !event.isPrimary || event.button !== 0) return;
      img.setPointerCapture(event.pointerId);
      start = position(event);
    };
    img.onpointermove = event => {
      if (!start || !event.isPrimary) return;
      const [x, y] = position(event);
      box.hidden = false;
      Object.assign(box.style, { left: `${Math.min(start[0], x)}px`, top: `${Math.min(start[1], y)}px`,
        width: `${Math.abs(x - start[0])}px`, height: `${Math.abs(y - start[1])}px` });
    };
    img.onlostpointercapture = () => { start = null; box.hidden = true; };
    img.onpointerup = event => {
      if (!event.isTrusted || !event.isPrimary || !start) return;
      const [x, y] = position(event);
      const { left, top, width, height } = img.getBoundingClientRect();
      if (Math.abs(x - start[0]) < 2 || Math.abs(y - start[1]) < 2) return;
      ipcRenderer.send('panel:select', [(start[0] - left) / width, (start[1] - top) / height,
        (x - left) / width, (y - top) / height]);
    };
  });
}
