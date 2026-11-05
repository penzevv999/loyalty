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
})();
