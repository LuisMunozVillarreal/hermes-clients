window.__HERMES_PLUGINS__.register('hermes-clients', function Conversations() {
  const { React } = window.__HERMES_PLUGIN_SDK__;
  React.useEffect(() => {
    // Back returns to the previous page, not another launcher.
    window.location.replace('/api/plugins/hermes-clients/ui/workspace.html');
  }, []);
  return null;
});
