'use strict';
/* Sign in from a link of the form http://host:port/#token=... The token sits in the URL fragment, which browsers never
   send to the server or to proxies, so it does not end up in access logs or Referer headers. It is removed from the
   address bar before the form is posted, so it is not kept in the history either. */
(function () {
  const m = /^#token=([^&]+)$/.exec(location.hash);
  const input = document.querySelector('input[name=token]');
  if (!m || !input) return;
  let token;
  try { token = decodeURIComponent(m[1]); } catch (_) { return; }
  history.replaceState(null, '', location.pathname + location.search);
  input.value = token;
  input.form.submit();
})();
