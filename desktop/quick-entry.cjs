function quickEntry(window) {
  if (window.isMinimized()) window.restore();
  window.show();
  window.focus();
  window.webContents.send('bridge:compose');
}

module.exports = { quickEntry };
