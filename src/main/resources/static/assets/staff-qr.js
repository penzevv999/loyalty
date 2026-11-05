(function () {
  var root = document.getElementById('staff-qr');
  if (!root) {
    return;
  }
  var video = document.getElementById('qr-camera');
  var canvas = document.getElementById('qr-frame');
  var start = document.getElementById('qr-start');
  var stop = document.getElementById('qr-stop');
  var manual = document.getElementById('qr-manual');
  var submit = document.getElementById('qr-submit');
  var result = document.getElementById('qr-result');
  var next = document.getElementById('qr-next');
  if (!start || !submit || !manual) {
    return;
  }
  var stream = null;
  var timer = 0;
  var busy = false;
  var stopped = false;
  var detector = null;

  function text(name) {
    return root.getAttribute(name) || '';
  }

  function show(message) {
    result.textContent = message;
  }

  if ('BarcodeDetector' in window) {
    try {
      detector = new BarcodeDetector({ formats: ['qr_code'] });
    } catch (ignore) {
      detector = null;
    }
  }

  function stopCamera() {
    window.clearInterval(timer);
    timer = 0;
    if (stream) {
      stream.getTracks().forEach(function (track) { track.stop(); });
    }
    stream = null;
    video.hidden = true;
    stop.hidden = true;
    start.hidden = false;
  }

  function readFrame() {
    if (!stream || busy || video.readyState < 2) {
      return;
    }
    var width = video.videoWidth;
    var height = video.videoHeight;
    if (!width || !height) {
      return;
    }
    canvas.width = width;
    canvas.height = height;
    var context = canvas.getContext('2d', { willReadFrequently: true });
    context.drawImage(video, 0, 0, width, height);
    if (detector) {
      detector.detect(canvas).then(function (codes) {
        if (codes && codes[0] && codes[0].rawValue) {
          submitPayload(codes[0].rawValue);
        }
      }).catch(function () { /* keep scanning */ });
      return;
    }
    if (window.jsQR) {
      var image = context.getImageData(0, 0, width, height);
      var code = window.jsQR(image.data, width, height);
      if (code && code.data) {
        submitPayload(code.data);
      }
    }
  }

  function csrfToken() {
    var meta = document.querySelector('meta[name="csrf-token"]');
    return meta ? (meta.getAttribute('content') || '') : '';
  }

  function submitPayload(payload) {
    if (busy || stopped) {
      return;
    }
    var value = (payload || '').trim();
    if (!value) {
      show(text('data-rejected'));
      return;
    }
    busy = true;
    stopCamera();
    var locationSelect = document.getElementById('qr-location');
    var body = { payload: value };
    if (locationSelect && locationSelect.value) {
      body.locationId = locationSelect.value;
    }
    fetch('/staff/qr/scan', {
      method: 'POST',
      credentials: 'same-origin',
      cache: 'no-store',
      headers: {
        'Content-Type': 'application/json',
        'Accept': 'application/json',
        'X-CSRF-TOKEN': csrfToken()
      },
      body: JSON.stringify(body)
    }).then(function (response) {
      return response.json().then(function (body) {
        return { ok: response.ok, status: response.status, body: body || {} };
      }).catch(function () {
        return { ok: false, status: response.status, body: {} };
      });
    }).then(function (outcome) {
      var code = outcome.body.code || '';
      if (outcome.status === 401) {
        stopped = true;
        show(text('data-session-ended'));
        window.location.assign('/staff/login');
        return;
      }
      if (outcome.ok && outcome.body.identified) {
        show(text('data-success') + ' ' + text('data-organization-label') + ': ' + (outcome.body.organizationName || '')
          + '. ' + text('data-membership-label') + ': ' + (outcome.body.membershipId || ''));
        return;
      }
      if (code === 'LOCATION_REQUIRED') {
        show(text('data-location-required'));
      } else if (code === 'QR_EXPIRED') {
        show(text('data-expired'));
      } else if (code === 'QR_CONSUMED') {
        show(text('data-consumed'));
      } else if (code === 'QR_REVOKED') {
        show(text('data-revoked'));
      } else if (code === 'QR_INACTIVE') {
        show(text('data-inactive'));
      } else if (outcome.status === 404) {
        show(text('data-disabled'));
      } else {
        show(text('data-rejected'));
      }
    }).catch(function () {
      show(text('data-rejected'));
    }).finally(function () {
      busy = false;
      if (!stopped) {
        next.hidden = false;
      }
    });
  }

  start.addEventListener('click', function () {
    if (!window.isSecureContext || !navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
      show(text('data-camera'));
      return;
    }
    navigator.mediaDevices.getUserMedia({ video: { facingMode: 'environment' }, audio: false })
      .then(function (media) {
        stream = media;
        video.srcObject = media;
        video.hidden = false;
        video.play();
        start.hidden = true;
        stop.hidden = false;
        timer = window.setInterval(readFrame, 350);
      })
      .catch(function () {
        show(text('data-camera'));
      });
  });
  stop.addEventListener('click', stopCamera);
  submit.addEventListener('click', function () {
    submitPayload(manual.value);
  });
  manual.addEventListener('keydown', function (event) {
    if (event.key === 'Enter') {
      event.preventDefault();
      submitPayload(manual.value);
    }
  });
  next.addEventListener('click', function () {
    manual.value = '';
    next.hidden = true;
    show('');
    start.hidden = false;
  });

  var purchase = document.getElementById('purchase');
  if (text('data-purchase-enabled') !== 'true' || !purchase) {
    return;
  }
  var amount = document.getElementById('purchase-amount');
  var confirm = document.getElementById('purchase-confirm');
  var cancel = document.getElementById('purchase-cancel');
  var purchaseResult = document.getElementById('purchase-result');
  var remaining = document.getElementById('purchase-remaining');
  document.getElementById('purchase-amount-label').textContent = text('data-amount-label');
  confirm.textContent = text('data-confirm');
  cancel.textContent = text('data-purchase-cancel');
  var authorizationId = '';
  var idempotencyKey = '';
  var clock = 0;

  function storageKey(id) {
    return 'purchase-key:' + id;
  }

  function rememberKey(id) {
    idempotencyKey = sessionStorage.getItem(storageKey(id)) || '';
    if (!idempotencyKey && window.crypto && crypto.randomUUID) {
      idempotencyKey = crypto.randomUUID();
      sessionStorage.setItem(storageKey(id), idempotencyKey);
    }
  }

  function showPurchase(body) {
    authorizationId = body.purchaseAuthorizationId || body.authorizationId || '';
    if (!authorizationId) {
      return;
    }
    rememberKey(authorizationId);
    purchase.hidden = false;
    next.hidden = true;
    var seconds = body.remainingSeconds;
    if (seconds === undefined && body.purchaseExpiresAt) {
      seconds = Math.max(0, Math.floor((Date.parse(body.purchaseExpiresAt) - Date.now()) / 1000));
    }
    remaining.textContent = text('data-remaining').replace('{seconds}', String(seconds || 0));
    window.clearInterval(clock);
    clock = window.setInterval(function () {
      seconds = Math.max(0, (seconds || 0) - 1);
      remaining.textContent = text('data-remaining').replace('{seconds}', String(seconds));
    }, 1000);
  }

  function finishPurchase(message) {
    window.clearInterval(clock);
    purchaseResult.textContent = message;
    confirm.disabled = true;
    sessionStorage.removeItem(storageKey(authorizationId));
  }

  function purchaseMessage(outcome) {
    var code = outcome.body.code || '';
    if (code === 'PURCHASE_EXPIRED') {
      return text('data-purchase-expired');
    }
    if (code === 'LIMIT_EXCEEDED') {
      return text('data-purchase-limit');
    }
    if (code === 'POLICY_REQUIRED') {
      return text('data-purchase-policy');
    }
    return text('data-purchase-rejected');
  }

  function postPurchase(path, payload) {
    return fetch(path, {
      method: 'POST',
      credentials: 'same-origin',
      cache: 'no-store',
      headers: {
        'Content-Type': 'application/json',
        'Accept': 'application/json',
        'X-CSRF-TOKEN': csrfToken(),
        'Idempotency-Key': idempotencyKey
      },
      body: JSON.stringify(payload)
    }).then(function (response) {
      return response.json().then(function (body) {
        return { ok: response.ok, status: response.status, body: body || {} };
      }).catch(function () {
        return { ok: response.ok, status: response.status, body: {} };
      });
    });
  }

  confirm.addEventListener('click', function () {
    if (!authorizationId || confirm.disabled) {
      return;
    }
    confirm.disabled = true;
    postPurchase('/staff/purchases', {
      authorizationId: authorizationId,
      amount: amount.value.trim(),
      confirmed: true
    }).then(function (outcome) {
      if (outcome.status === 401) {
        window.location.assign('/staff/login');
        return;
      }
      if (!outcome.ok) {
        confirm.disabled = false;
        purchaseResult.textContent = purchaseMessage(outcome);
        return;
      }
      var accrual = outcome.body.pointsEarned != null
        ? text('data-points-result') + ': ' + outcome.body.pointsEarned
        : text('data-stamps-result') + ': ' + outcome.body.stampsEarned;
      var rubles = (Number(outcome.body.grossKopeks) / 100).toFixed(2);
      finishPurchase(text('data-purchase-success') + '. '
        + text('data-amount-result') + ': ' + rubles + '. '
        + accrual + '. '
        + text('data-balance-result') + ': ' + outcome.body.balance);
    }).catch(function () {
      confirm.disabled = false;
      purchaseResult.textContent = text('data-purchase-rejected');
    });
  });
  cancel.addEventListener('click', function () {
    if (!authorizationId) {
      return;
    }
    cancel.disabled = true;
    postPurchase('/staff/purchases/cancel', { authorizationId: authorizationId }).then(function () {
      purchase.hidden = true;
      next.hidden = false;
      sessionStorage.removeItem(storageKey(authorizationId));
    }).catch(function () {
      cancel.disabled = false;
    });
  });

  var originalShow = show;
  show = function (message) {
    originalShow(message);
  };
  var previousSubmit = submitPayload;
  submitPayload = function (payload) {
    previousSubmit(payload);
  };
  fetch('/staff/purchases/current', { credentials: 'same-origin', cache: 'no-store', headers: { 'Accept': 'application/json' } })
    .then(function (response) {
      if (!response.ok) {
        return null;
      }
      return response.json();
    })
    .then(function (body) {
      if (body && body.authorizationId) {
        showPurchase(body);
      }
    })
    .catch(function () { /* a new scan can open the form */ });

  var scanForm = submitPayload;
  submitPayload = function (payload) {
    if (busy || stopped) {
      return;
    }
    var value = (payload || '').trim();
    if (!value) {
      show(text('data-rejected'));
      return;
    }
    busy = true;
    stopCamera();
    var locationSelect = document.getElementById('qr-location');
    var body = { payload: value };
    if (locationSelect && locationSelect.value) {
      body.locationId = locationSelect.value;
    }
    fetch('/staff/qr/scan', {
      method: 'POST',
      credentials: 'same-origin',
      cache: 'no-store',
      headers: {
        'Content-Type': 'application/json',
        'Accept': 'application/json',
        'X-CSRF-TOKEN': csrfToken()
      },
      body: JSON.stringify(body)
    }).then(function (response) {
      return response.json().then(function (parsed) {
        return { ok: response.ok, status: response.status, body: parsed || {} };
      }).catch(function () {
        return { ok: false, status: response.status, body: {} };
      });
    }).then(function (outcome) {
      var code = outcome.body.code || '';
      if (outcome.status === 401) {
        stopped = true;
        show(text('data-session-ended'));
        window.location.assign('/staff/login');
        return;
      }
      if (outcome.ok && outcome.body.identified) {
        show(text('data-success') + ' ' + text('data-organization-label') + ': ' + (outcome.body.organizationName || '')
          + '. ' + text('data-membership-label') + ': ' + (outcome.body.membershipId || ''));
        if (outcome.body.purchaseAuthorizationId) {
          showPurchase(outcome.body);
        }
        return;
      }
      if (code === 'LOCATION_REQUIRED') {
        show(text('data-location-required'));
      } else if (code === 'QR_EXPIRED') {
        show(text('data-expired'));
      } else if (code === 'QR_CONSUMED') {
        show(text('data-consumed'));
      } else if (code === 'QR_REVOKED') {
        show(text('data-revoked'));
      } else if (code === 'QR_INACTIVE') {
        show(text('data-inactive'));
      } else if (outcome.status === 404) {
        show(text('data-disabled'));
      } else {
        show(text('data-rejected'));
      }
    }).catch(function () {
      show(text('data-rejected'));
    }).finally(function () {
      busy = false;
      if (!stopped && purchase.hidden) {
        next.hidden = false;
      }
    });
  };
  scanForm = submitPayload;
})();
