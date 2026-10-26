(function () {
  var root = document.getElementById('customer-qr');
  if (!root) {
    return;
  }
  var img = document.getElementById('qr-image');
  var timer = document.getElementById('qr-timer');
  var status = document.getElementById('qr-status');
  var caption = document.getElementById('qr-caption');
  var blobUrl = null;
  var refreshHandle = 0;
  var hideHandle = 0;
  var retryHandle = 0;
  var receivedAt = 0;
  var ttlMs = 0;
  var refreshMs = 0;
  var inFlight = false;

  function text(name) {
    return root.getAttribute(name) || '';
  }

  function clearImage() {
    if (blobUrl) {
      URL.revokeObjectURL(blobUrl);
    }
    blobUrl = null;
    img.removeAttribute('src');
    img.hidden = true;
    timer.textContent = '';
  }

  function remainingMs() {
    if (!receivedAt || !ttlMs) {
      return 0;
    }
    return Math.max(0, ttlMs - (Date.now() - receivedAt));
  }

  function paintTimer() {
    if (img.hidden) {
      return;
    }
    var left = remainingMs();
    if (left <= 0) {
      clearImage();
      status.textContent = text('data-expired');
      return;
    }
    timer.textContent = text('data-remaining').replace('{seconds}', String(Math.ceil(left / 1000)));
  }

  function schedule() {
    window.clearTimeout(refreshHandle);
    window.clearTimeout(hideHandle);
    var elapsed = Date.now() - receivedAt;
    refreshHandle = window.setTimeout(function () { load(true); }, Math.max(0, refreshMs - elapsed));
    hideHandle = window.setTimeout(function () {
      clearImage();
      status.textContent = text('data-expired');
      load(true);
    }, Math.max(0, ttlMs - elapsed));
  }

  function fail(message) {
    clearImage();
    status.textContent = message;
  }

  function load(silent) {
    if (root.getAttribute('data-enabled') !== 'true') {
      fail(text('data-disabled'));
      return;
    }
    if (root.getAttribute('data-eligible') !== 'true') {
      fail(text('data-unavailable'));
      return;
    }
    if (inFlight) {
      return;
    }
    inFlight = true;
    if (!silent) {
      status.textContent = text('data-refreshing');
    }
    var csrf = document.querySelector('input[name="_csrf"]');
    var body = new URLSearchParams();
    body.set('_csrf', csrf ? csrf.value : '');
    fetch('/card/qr', {
      method: 'POST',
      credentials: 'same-origin',
      cache: 'no-store',
      headers: { 'Accept': 'image/png, application/json', 'Content-Type': 'application/x-www-form-urlencoded' },
      body: body.toString()
    }).then(function (response) {
      if (response.status === 401 || response.status === 403) {
        fail(text('data-session'));
        return null;
      }
      if (response.status === 404) {
        fail(text('data-disabled'));
        return null;
      }
      if (!response.ok) {
        fail(text('data-unavailable'));
        return null;
      }
      ttlMs = Number(response.headers.get('X-QR-Ttl-Seconds') || '60') * 1000;
      refreshMs = Number(response.headers.get('X-QR-Refresh-After-Seconds') || '45') * 1000;
      if (!refreshMs || refreshMs >= ttlMs) {
        refreshMs = Math.floor(ttlMs * 0.75);
      }
      receivedAt = Date.now();
      return response.blob();
    }).then(function (blob) {
      if (!blob) {
        return;
      }
      if (blobUrl) {
        URL.revokeObjectURL(blobUrl);
      }
      blobUrl = URL.createObjectURL(blob);
      img.src = blobUrl;
      img.hidden = false;
      caption.textContent = text('data-show');
      status.textContent = '';
      paintTimer();
      schedule();
    }).catch(function () {
      if (remainingMs() <= 0) {
        clearImage();
      }
      status.textContent = text('data-offline');
      window.clearTimeout(retryHandle);
      retryHandle = window.setTimeout(function () { load(true); }, 3000);
    }).finally(function () {
      inFlight = false;
    });
  }

  window.setInterval(paintTimer, 1000);
  document.addEventListener('visibilitychange', function () {
    if (document.visibilityState !== 'visible') {
      return;
    }
    if (remainingMs() <= 0) {
      clearImage();
      status.textContent = receivedAt ? text('data-expired') : '';
      load(true);
      return;
    }
    paintTimer();
    schedule();
  });
  window.addEventListener('pagehide', clearImage);
  load(false);
})();
