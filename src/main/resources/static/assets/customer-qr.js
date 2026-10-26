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
  var startedAt = 0;
  var ttlMs = 0;
  var renewMs = 0;
  var refreshMs = 0;
  var inFlight = false;
  var renewing = false;

  function text(name) {
    return root.getAttribute(name) || '';
  }

  function monotonic() {
    return window.performance && typeof performance.now === 'function' ? performance.now() : Date.now();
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
    if (!startedAt || ttlMs <= 0) {
      return 0;
    }
    return Math.max(0, ttlMs - (monotonic() - startedAt));
  }

  function renewOnce() {
    if (renewing || window.location.search.indexOf('qr-renewed=1') >= 0) {
      return;
    }
    renewing = true;
    window.location.assign('/card?qr-renewed=1');
  }

  function finishExpired() {
    clearImage();
    status.textContent = text('data-expired');
  }

  function paintTimer() {
    if (img.hidden) {
      return;
    }
    var left = remainingMs();
    var seconds = Math.floor(left / 1000);
    if (seconds <= 0) {
      finishExpired();
      return;
    }
    timer.textContent = text('data-remaining').replace('{seconds}', String(seconds));
  }

  function schedule() {
    window.clearTimeout(refreshHandle);
    window.clearTimeout(hideHandle);
    var elapsed = monotonic() - startedAt;
    if (refreshMs > 0 && refreshMs < ttlMs) {
      refreshHandle = window.setTimeout(function () { load(true); }, Math.max(0, refreshMs - elapsed));
    }
    hideHandle = window.setTimeout(function () {
      finishExpired();
      if (refreshMs > 0) {
        load(true);
      } else {
        window.setTimeout(renewOnce, Math.max(0, renewMs - (monotonic() - startedAt)));
      }
    }, Math.max(0, ttlMs - elapsed));
  }

  function fail(message) {
    window.clearTimeout(refreshHandle);
    window.clearTimeout(hideHandle);
    clearImage();
    startedAt = 0;
    ttlMs = 0;
    status.textContent = message;
  }

  function applyLifetime(response, sentAt) {
    var serverNow = Date.parse(response.headers.get('X-QR-Server-Time') || '');
    var serverExpires = Date.parse(response.headers.get('X-QR-Expires-At') || '');
    var headerTtl = Number(response.headers.get('X-QR-Ttl-Seconds') || '0') * 1000;
    var serverRemaining = Number.isFinite(serverNow) && Number.isFinite(serverExpires)
      ? serverExpires - serverNow
      : headerTtl;
    var rtt = Math.max(0, monotonic() - sentAt);
    renewMs = Math.max(0, serverRemaining) + 400;
    ttlMs = Math.max(0, serverRemaining - rtt);
    var refreshHeader = Number(response.headers.get('X-QR-Refresh-After-Seconds') || '0') * 1000;
    refreshMs = refreshHeader > 0 && refreshHeader < ttlMs ? refreshHeader : 0;
    startedAt = monotonic();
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
    window.clearTimeout(retryHandle);
    inFlight = true;
    if (!silent) {
      status.textContent = text('data-refreshing');
    }
    var csrf = document.querySelector('input[name="_csrf"]');
    var body = new URLSearchParams();
    body.set('_csrf', csrf ? csrf.value : '');
    var sentAt = monotonic();
    fetch('/card/qr', {
      method: 'POST',
      credentials: 'same-origin',
      cache: 'no-store',
      headers: { 'Accept': 'image/png, application/json', 'Content-Type': 'application/x-www-form-urlencoded' },
      body: body.toString()
    }).then(function (response) {
      if (response.status === 401 || response.status === 403) {
        return response.json().then(function (payload) {
          return { closed: true, code: payload && payload.code };
        }).catch(function () {
          return { closed: true, code: '' };
        });
      }
      if (response.status === 404) {
        fail(text('data-disabled'));
        return null;
      }
      if (!response.ok) {
        fail(text('data-unavailable'));
        return null;
      }
      applyLifetime(response, sentAt);
      if (ttlMs < 1000) {
        fail(text('data-expired'));
        if (refreshMs <= 0) {
          window.setTimeout(renewOnce, Math.max(0, renewMs));
        }
        return null;
      }
      return response.blob();
    }).then(function (blob) {
      if (!blob) {
        return;
      }
      if (blob.closed) {
        fail(text('data-session'));
        if (blob.code === 'SESSION_CLOSED') {
          window.setTimeout(renewOnce, 1100);
        }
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
      clearImage();
      startedAt = 0;
      ttlMs = 0;
      status.textContent = text('data-offline');
      window.clearTimeout(retryHandle);
      retryHandle = window.setTimeout(function () { load(true); }, 3000);
    }).finally(function () {
      inFlight = false;
    });
  }

  window.setInterval(paintTimer, 250);
  document.addEventListener('visibilitychange', function () {
    if (document.visibilityState !== 'visible') {
      return;
    }
    if (startedAt && refreshMs <= 0 && monotonic() - startedAt >= renewMs) {
      finishExpired();
      renewOnce();
      return;
    }
    if (remainingMs() < 1000) {
      if (startedAt) {
        finishExpired();
        if (refreshMs > 0) {
          load(true);
        }
      }
      return;
    }
    paintTimer();
    schedule();
  });
  window.addEventListener('pagehide', clearImage);
  load(false);
})();
