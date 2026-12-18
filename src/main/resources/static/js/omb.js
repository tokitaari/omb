// Behaviour of the web UI pages. Kept out of the pages so the Content Security Policy can forbid
// inline scripts and event handlers.
(function () {
  'use strict';
  // Shows only the endpoint fields that belong to the chosen type.
  function ombEndpointFields(root) {
    root.querySelectorAll('fieldset.endpoint').forEach(function (set) {
      var type = set.querySelector('[data-endpoint-type]').value;
      set.querySelectorAll('[data-types]').forEach(function (field) {
        field.hidden = field.dataset.types.split(' ').indexOf(type) < 0;
        // The form does not send hidden fields, for example the SMB connection of a Service Bus endpoint.
        field.querySelectorAll('input, select').forEach(function (input) { input.disabled = field.hidden; });
      });
    });
  }
  // Shows the TLS settings of a connection form only while TLS is on or kept.
  function ombTlsFields(root) {
    root.querySelectorAll('fieldset[data-tls]').forEach(function (set) {
      var off = set.querySelector('[data-tls-mode]').value === 'off';
      set.querySelectorAll('[data-tls-field]').forEach(function (field) { field.hidden = off; });
    });
  }
  document.addEventListener('change', function (e) {
    if (e.target.matches('[data-endpoint-type]')) { ombEndpointFields(document); }
    if (e.target.matches('[data-tls-mode]')) { ombTlsFields(document); }
  });
  // htmx 4 sends the name and value of a clicked button only for submit buttons. The Edit and Remove
  // buttons of the configuration page are plain buttons, because Enter in a field must not start them.
  // Thus this code adds their name and value (the route id or connection name), as htmx 2 did.
  document.addEventListener('htmx:config:request', function (e) {
    var button = e.target;
    if (button.matches('button[type=button][name]') && button.form) {
      e.detail.ctx.request.body.set(button.name, button.value);
    }
  });
  document.addEventListener('htmx:after:settle', function () { ombEndpointFields(document); ombTlsFields(document); });
  document.addEventListener('DOMContentLoaded', function () { ombEndpointFields(document); ombTlsFields(document); });

  // Loads a YAML or JSON file into the draft; nothing is sent until Validate or Apply.
  function ombImport(input) {
    var file = input.files[0];
    if (!file) { return; }
    file.text().then(function (text) {
      var form = document.getElementById('workspace');
      form.querySelector('textarea[name=draft]').value = text;
      var json = /\.json$/i.test(file.name);
      form.querySelector('input[name=format]').value = json ? 'json' : 'yaml';
      form.querySelector('select[name=to]').value = json ? 'json' : 'yaml';
    });
  }

  // Forms and buttons with data-confirm ask before they submit.
  document.addEventListener('submit', function (e) {
    var form = e.target;
    if (form.dataset && form.dataset.confirm && !window.confirm(form.dataset.confirm)) { e.preventDefault(); }
  });
  document.addEventListener('click', function (e) {
    var button = e.target.closest && e.target.closest('button[data-confirm]');
    if (button && !window.confirm(button.dataset.confirm)) { e.preventDefault(); }
  });
  document.addEventListener('change', function (e) {
    if (e.target.matches('input[type=file][data-import]')) { ombImport(e.target); }
  });
})();
