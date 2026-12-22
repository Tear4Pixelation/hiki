/* The server admin panel's one first-party script (docs/ui-admin.md "Delivery", decided 2026-11-16): allowed by its
   SHA-256 in the CSP, no inline scripts, no eval. It only enhances server-rendered pages: every link and form works
   without it, and the server checks CSRF, re-authentication and permissions on every request. */
(function () {
  'use strict';
  var doc = document;
  var body = doc.body;

  function $(selector, root) { return (root || doc).querySelector(selector); }
  function $all(selector, root) { return Array.prototype.slice.call((root || doc).querySelectorAll(selector)); }

  /* ---------- Snackbar ---------- */
  var snackTimer = null;
  function hideSnack(snack) {
    snack.classList.add('leaving');
    setTimeout(function () { if (snack.parentNode) snack.parentNode.removeChild(snack); }, 200);
  }
  function armSnack(snack) {
    clearTimeout(snackTimer);
    snackTimer = setTimeout(function () {
      if (snack.matches(':hover') || snack.contains(doc.activeElement)) return armSnack(snack);
      hideSnack(snack);
    }, 4000);
  }
  function toast(text) {
    $all('[data-snack]').forEach(function (old) { old.parentNode.removeChild(old); });
    var snack = doc.createElement('div');
    snack.className = 'snack';
    snack.setAttribute('role', 'status');
    snack.setAttribute('data-snack', '');
    var label = doc.createElement('span');
    label.textContent = text;
    snack.appendChild(label);
    body.appendChild(snack);
    armSnack(snack);
  }

  /* The page's own snackbar (?m=…): shown once, then the URL forgets it, so a reload doesn't show it again. */
  function stripParams(names) {
    try {
      var url = new URL(location.href);
      var changed = false;
      names.forEach(function (name) { if (url.searchParams.has(name)) { url.searchParams.delete(name); changed = true; } });
      if (changed) history.replaceState(null, '', url.pathname + (url.searchParams.toString() ? '?' + url.searchParams.toString() : '') + url.hash);
    } catch (ignored) { /* old browsers: keep the URL */ }
  }
  $all('[data-snack]').forEach(armSnack);
  stripParams(['m', 'u', 'v', 'n', 'undoKey', 'undoValue', 'back']);

  /* ---------- Overlay scrollbars (ui-admin.md "Scrollbars"): no reserved space, a 6 px thumb over the content ---------- */
  function overlayScrollbar(scrollArea, inset, margin) {
    if (!scrollArea) return;
    var thumb = doc.createElement('div');
    thumb.className = 'oscroll';
    scrollArea.parentElement.appendChild(thumb);
    var hovering = false, dragging = false, hideTimer = null;
    function place() {
      var visible = scrollArea.clientHeight, total = scrollArea.scrollHeight;
      if (total <= visible + 1) { thumb.style.display = 'none'; return; }
      thumb.style.display = '';
      var track = visible - 2 * margin;
      var height = Math.max(32, track * visible / total);
      var top = scrollArea.offsetTop + margin + (track - height) * scrollArea.scrollTop / (total - visible);
      thumb.style.height = height + 'px';
      thumb.style.top = top + 'px';
      thumb.style.left = (scrollArea.offsetLeft + scrollArea.clientWidth - 6 - inset) + 'px';
    }
    function show() { place(); thumb.classList.add('show'); clearTimeout(hideTimer); }
    function hideSoon() {
      clearTimeout(hideTimer);
      hideTimer = setTimeout(function () { if (!hovering && !dragging) thumb.classList.remove('show'); }, 600);
    }
    scrollArea.addEventListener('scroll', function () { show(); hideSoon(); }, { passive: true });
    [scrollArea, thumb].forEach(function (element) {
      element.addEventListener('pointerenter', function () { hovering = true; show(); });
      element.addEventListener('pointerleave', function () { hovering = false; hideSoon(); });
    });
    thumb.addEventListener('pointerdown', function (event) {
      event.preventDefault();
      dragging = true;
      thumb.classList.add('drag');
      thumb.setPointerCapture(event.pointerId);
      var startY = event.clientY, startScroll = scrollArea.scrollTop;
      var ratio = (scrollArea.scrollHeight - scrollArea.clientHeight) / (scrollArea.clientHeight - 2 * margin - thumb.offsetHeight);
      function move(moveEvent) { scrollArea.scrollTop = startScroll + (moveEvent.clientY - startY) * ratio; }
      function up() { dragging = false; thumb.classList.remove('drag'); thumb.removeEventListener('pointermove', move); hideSoon(); }
      thumb.addEventListener('pointermove', move);
      thumb.addEventListener('pointerup', up, { once: true });
      thumb.addEventListener('pointercancel', up, { once: true });
    });
    if (window.ResizeObserver) new ResizeObserver(place).observe(scrollArea);
    if (window.MutationObserver) new MutationObserver(place).observe(scrollArea, { childList: true, subtree: true });
    window.addEventListener('resize', place);
    place();
  }
  overlayScrollbar($('#nav'), 0, 0);
  overlayScrollbar($('#paneScroll'), 4, 20);

  /* ---------- "Search settings": filters the areas by label and group; Enter opens the first; Ctrl+F focuses ---------- */
  var navSearch = $('#navSearch');
  if (navSearch) {
    navSearch.addEventListener('input', function () {
      var query = navSearch.value.trim().toLowerCase();
      var any = false;
      $all('#nav .group').forEach(function (group) {
        var groupName = (group.getAttribute('data-group') || '').toLowerCase();
        var visibleInGroup = 0;
        $all('a.citem', group).forEach(function (item) {
          var match = !query || item.getAttribute('data-label').toLowerCase().indexOf(query) >= 0 || groupName.indexOf(query) >= 0;
          item.hidden = !match;
          if (match) visibleInGroup++;
        });
        group.hidden = visibleInGroup === 0;
        if (visibleInGroup) any = true;
      });
      var empty = $('#navEmpty');
      if (empty) {
        empty.hidden = any;
        empty.textContent = 'No settings match “' + navSearch.value + '”.';
      }
    });
    navSearch.addEventListener('keydown', function (event) {
      if (event.key !== 'Enter') return;
      var first = $all('#nav a.citem').filter(function (item) { return !item.hidden && !item.closest('.group').hidden; })[0];
      if (first) { event.preventDefault(); first.click(); }
    });
  }

  /* ---------- Menus: <details> positioned like the app's HikiMenu; one open at a time; Escape and outside clicks close ---------- */
  function closeMenus(except) {
    $all('details[data-menu][open]').forEach(function (details) { if (details !== except) details.open = false; });
  }
  function placeMenu(details) {
    var menu = $('.menu', details);
    var anchor = $('summary', details);
    if (!menu || !anchor) return;
    menu.style.position = 'fixed';
    menu.style.right = 'auto';
    menu.style.bottom = 'auto';
    var rect = anchor.getBoundingClientRect();
    var menuRect = menu.getBoundingClientRect();
    var top = rect.bottom + 4;
    if (top + menuRect.height > innerHeight - 8) top = Math.max(8, rect.top - menuRect.height - 4);
    menu.style.top = top + 'px';
    // The account menu opens from the row's start, like the app's account menu; other menus end at their button's end.
    var preferredLeft = details.classList.contains('account-anchor') ? rect.left : rect.right - menuRect.width;
    menu.style.left = Math.max(8, Math.min(preferredLeft, innerWidth - menuRect.width - 8)) + 'px';
  }
  doc.addEventListener('toggle', function (event) {
    var details = event.target;
    if (!(details instanceof HTMLDetailsElement) || !details.hasAttribute('data-menu')) return;
    if (details.open) {
      closeMenus(details);
      placeMenu(details);
      var first = $('.menu a, .menu button', details);
      if (first) first.focus();
    }
  }, true);
  window.addEventListener('resize', function () { $all('details[data-menu][open]').forEach(placeMenu); });
  $all('.pane-scroll, .rail-scroll').forEach(function (area) {
    area.addEventListener('scroll', function () { closeMenus(null); }, { passive: true });
  });

  /* ---------- Dialogs: a link to the page's dialog state is fetched and shown in place ---------- */
  function topScrim() { var all = $all('[data-scrim]'); return all[all.length - 1] || null; }
  function focusDialog(scrim) {
    var target = $('input:not([type=hidden]):not([disabled]), select, textarea, [data-ok]', scrim);
    if (target) target.focus();
  }
  function closeScrim(scrim) {
    if (!scrim) return;
    scrim.parentNode.removeChild(scrim);
    // Only the dialog's own state: the page's parameters (a chosen person or workspace) stay.
    if (location.pathname === '/admin/access') stripParams(['dialog']);
    else stripParams(['dialog', 'backup', 'user', 'workspace']);
  }
  function openDialog(href) {
    fetch(href, { credentials: 'same-origin', headers: { 'Accept': 'text/html' } }).then(function (response) {
      if (!response.ok && response.status !== 403) throw new Error('status ' + response.status);
      return response.text();
    }).then(function (text) {
      var parsed = new DOMParser().parseFromString(text, 'text/html');
      var scrim = parsed.querySelector('[data-scrim]');
      if (!scrim) throw new Error('no dialog');
      closeMenus(null);
      var adopted = doc.importNode(scrim, true);
      body.appendChild(adopted);
      focusDialog(adopted);
    }).catch(function () { location.href = href; });
  }
  doc.addEventListener('click', function (event) {
    var target = event.target;
    if (!(target instanceof Element)) return;
    var opener = target.closest('a[data-dialog]');
    if (opener && opener.getAttribute('href') && !event.ctrlKey && !event.metaKey && !event.shiftKey) {
      event.preventDefault();
      openDialog(opener.getAttribute('href'));
      return;
    }
    var closer = target.closest('[data-close]');
    if (closer && closer.closest('[data-scrim]')) {
      event.preventDefault();
      closeScrim(closer.closest('[data-scrim]'));
      return;
    }
    if (!target.closest('details[data-menu]')) closeMenus(null);
    var copy = target.closest('[data-copy]');
    if (copy) {
      var source = copy.parentElement && $('[data-copy-source]', copy.parentElement);
      if (source && navigator.clipboard) navigator.clipboard.writeText(source.textContent).then(function () { toast('Copied'); });
      return;
    }
    var copyLog = target.closest('[data-copy-log]');
    if (copyLog) {
      var log = $('#serverLog');
      if (log && navigator.clipboard) navigator.clipboard.writeText(log.textContent).then(function () { toast('Copied'); });
      return;
    }
    var toggle = target.closest('button[data-switch]');
    if (toggle && !toggle.disabled) toggle.setAttribute('aria-checked', toggle.getAttribute('aria-checked') === 'true' ? 'false' : 'true');
  });
  $all('[data-copy], [data-copy-log]').forEach(function (button) { if (navigator.clipboard) button.hidden = false; });
  var observer = window.MutationObserver ? new MutationObserver(function () {
    $all('[data-copy]').forEach(function (button) { if (navigator.clipboard) button.hidden = false; });
  }) : null;
  if (observer) observer.observe(body, { childList: true });

  doc.addEventListener('keydown', function (event) {
    if (event.key === 'Escape') {
      var openMenu = $all('details[data-menu][open]').pop();
      if (openMenu) {
        openMenu.open = false;
        var summary = $('summary', openMenu);
        if (summary) summary.focus();
        event.preventDefault();
        return;
      }
      var scrim = topScrim();
      if (scrim) { closeScrim(scrim); event.preventDefault(); }
      return;
    }
    if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'f' && navSearch) {
      event.preventDefault();
      navSearch.focus();
      navSearch.select();
    }
  });

  /* Forms: submitted once (a second click doesn't post again); a download's dialog closes itself. */
  doc.addEventListener('submit', function (event) {
    if (event.defaultPrevented) return; // the server image is being prepared; it submits again when done
    var form = event.target;
    if (!(form instanceof HTMLFormElement) || form.method.toLowerCase() !== 'post') return;
    if (form.dataset.submitting === 'true') { event.preventDefault(); return; }
    form.dataset.submitting = 'true';
    var download = form.hasAttribute('data-close-on-submit');
    setTimeout(function () {
      if (download) {
        delete form.dataset.submitting;
        closeScrim(form.closest('[data-scrim]'));
        toast('Download started (.tar)');
      }
    }, 300);
    setTimeout(function () { delete form.dataset.submitting; }, 5000);
  });

  /* ---------- Live filtering of lists (Users) ---------- */
  doc.addEventListener('input', function (event) {
    var input = event.target;
    if (!(input instanceof HTMLInputElement) || !input.hasAttribute('data-live-filter')) return;
    var name = input.getAttribute('data-live-filter');
    var query = input.value.trim().toLowerCase();
    var shown = 0;
    $all('[data-filter-list="' + name + '"] > [data-filter-text]').forEach(function (row) {
      var match = !query || row.getAttribute('data-filter-text').indexOf(query) >= 0;
      row.hidden = !match;
      if (match) shown++;
    });
    var empty = $('[data-filter-empty="' + name + '"]');
    if (empty) empty.hidden = shown > 0;
  });

  /* Pickers that apply on change (Who has access): the Show button is only the fallback. */
  $all('[data-auto-submit-fallback]').forEach(function (button) {
    var form = button.form;
    if (!form) return;
    button.hidden = true;
    $all('select', form).forEach(function (select) {
      select.addEventListener('change', function () {
        $all('select', form).forEach(function (other) { if (other !== select) other.value = ''; });
        form.submit();
      });
    });
  });

  /* ---------- File choosers: drop onto the zone, show the name; the server image gets a crop square ---------- */
  doc.addEventListener('dragover', function (event) {
    var zone = event.target instanceof Element && event.target.closest('[data-dropzone]');
    if (!zone) return;
    event.preventDefault();
    zone.classList.add('dragover');
  });
  doc.addEventListener('dragleave', function (event) {
    var zone = event.target instanceof Element && event.target.closest('[data-dropzone]');
    if (zone) zone.classList.remove('dragover');
  });
  doc.addEventListener('drop', function (event) {
    var zone = event.target instanceof Element && event.target.closest('[data-dropzone]');
    if (!zone) return;
    event.preventDefault();
    zone.classList.remove('dragover');
    var input = $('input[type=file]', zone);
    if (input && event.dataTransfer && event.dataTransfer.files.length) {
      input.files = event.dataTransfer.files;
      input.dispatchEvent(new Event('change', { bubbles: true }));
    }
  });
  doc.addEventListener('change', function (event) {
    var input = event.target;
    if (!(input instanceof HTMLInputElement) || input.type !== 'file') return;
    var zone = input.closest('[data-dropzone]');
    var chosen = zone && $('[data-chosen]', zone);
    var file = input.files && input.files[0];
    if (chosen) chosen.textContent = file ? file.name : '';
    var form = input.form;
    if (form && $('[data-crop]', form)) startCrop(form, file);
  });

  function startCrop(form, file) {
    var frame = $('[data-crop]', form);
    var image = $('[data-crop-image]', form);
    var zoom = $('[data-crop-zoom]', form);
    var fields = { x: $('[data-cropX]', form), y: $('[data-cropY]', form), size: $('[data-cropSize]', form) };
    if (!file || !frame || !image || !/^image\/(png|jpeg|webp)$/.test(file.type)) {
      if (frame) frame.hidden = true;
      if (zoom) zoom.hidden = true;
      return;
    }
    var url = URL.createObjectURL(file);
    var state = { scale: 1, minScale: 1, left: 0, top: 0, width: 0, height: 0 };
    var box = 240;
    function clamp() {
      var shownWidth = state.width * state.scale, shownHeight = state.height * state.scale;
      state.left = Math.min(0, Math.max(box - shownWidth, state.left));
      state.top = Math.min(0, Math.max(box - shownHeight, state.top));
    }
    function apply() {
      clamp();
      image.style.transform = 'translate(' + state.left + 'px,' + state.top + 'px) scale(' + state.scale + ')';
      var size = Math.round(box / state.scale);
      fields.x.value = String(Math.max(0, Math.round(-state.left / state.scale)));
      fields.y.value = String(Math.max(0, Math.round(-state.top / state.scale)));
      fields.size.value = String(Math.min(size, state.width, state.height));
    }
    image.onload = function () {
      state.width = image.naturalWidth;
      state.height = image.naturalHeight;
      state.minScale = box / Math.min(state.width, state.height);
      state.scale = state.minScale;
      state.left = (box - state.width * state.scale) / 2;
      state.top = (box - state.height * state.scale) / 2;
      frame.hidden = false;
      zoom.hidden = false;
      zoom.value = '1';
      apply();
    };
    image.onerror = function () { frame.hidden = true; zoom.hidden = true; };
    image.src = url;
    zoom.oninput = function () {
      var centerX = (box / 2 - state.left) / state.scale, centerY = (box / 2 - state.top) / state.scale;
      state.scale = state.minScale * parseFloat(zoom.value);
      state.left = box / 2 - centerX * state.scale;
      state.top = box / 2 - centerY * state.scale;
      apply();
    };
    frame.onpointerdown = function (event) {
      event.preventDefault();
      frame.setPointerCapture(event.pointerId);
      var startX = event.clientX, startY = event.clientY, startLeft = state.left, startTop = state.top;
      frame.onpointermove = function (moveEvent) {
        state.left = startLeft + moveEvent.clientX - startX;
        state.top = startTop + moveEvent.clientY - startY;
        apply();
      };
      frame.onpointerup = frame.onpointercancel = function () { frame.onpointermove = null; };
    };
  }

  /* ---------- The server image: the browser prepares the pixels (deploy.md D1) ----------
     The server never decodes image files. On submit the chosen file is decoded here, the square cropped and scaled to
     256 × 256, and its RGBA pixels replace the file as `HIKIRGBA` (core's IconUploadFormat): 8 magic bytes, width and
     height as 16-bit big-endian numbers, then the pixels. Without this script the server refuses the image. */
  var ICON_SIZE = 256;
  function iconUpload(image, square) {
    var source = image, left = square.x, top = square.y, side = square.size;
    while (side / 2 >= ICON_SIZE) { // halve first: one big step would skip pixels
      var half = Math.floor(side / 2), step = doc.createElement('canvas');
      step.width = step.height = half;
      var stepContext = step.getContext('2d');
      stepContext.imageSmoothingQuality = 'high';
      stepContext.drawImage(source, left, top, side, side, 0, 0, half, half);
      source = step; left = 0; top = 0; side = half;
    }
    var canvas = doc.createElement('canvas');
    canvas.width = canvas.height = ICON_SIZE;
    var context = canvas.getContext('2d');
    context.imageSmoothingQuality = 'high';
    context.drawImage(source, left, top, side, side, 0, 0, ICON_SIZE, ICON_SIZE);
    var pixels = context.getImageData(0, 0, ICON_SIZE, ICON_SIZE).data;
    var upload = new Uint8Array(12 + pixels.length);
    upload.set([72, 73, 75, 73, 82, 71, 66, 65]); // HIKIRGBA
    upload.set([ICON_SIZE >> 8, ICON_SIZE & 255, ICON_SIZE >> 8, ICON_SIZE & 255], 8);
    upload.set(pixels, 12);
    return new File([upload], 'icon.hikirgba', { type: 'application/octet-stream' });
  }
  /** The square from the crop fields (upright picture's pixels), or the centre square when they don't fit. */
  function squareOf(image, form) {
    var width = image.naturalWidth, height = image.naturalHeight;
    var values = ['cropX', 'cropY', 'cropSize'].map(function (name) {
      var field = $('[data-' + name + ']', form);
      return parseInt(field && field.value, 10);
    });
    var x = values[0], y = values[1], size = values[2];
    if (size > 0 && x >= 0 && y >= 0 && x + size <= width && y + size <= height) return { x: x, y: y, size: size };
    var shortSide = Math.min(width, height);
    return { x: Math.floor((width - shortSide) / 2), y: Math.floor((height - shortSide) / 2), size: shortSide };
  }
  doc.addEventListener('submit', function (event) {
    var form = event.target;
    if (!(form instanceof HTMLFormElement) || !$('[data-crop]', form) || !window.DataTransfer) return;
    var input = $('input[type=file][name=icon]', form);
    var file = input && input.files && input.files[0];
    if (!file || form.dataset.iconPrepared === 'true') return;
    event.preventDefault();
    var submitter = event.submitter;
    var url = URL.createObjectURL(file);
    var image = new Image();
    image.onload = function () {
      URL.revokeObjectURL(url);
      var transfer = new DataTransfer();
      transfer.items.add(iconUpload(image, squareOf(image, form)));
      input.files = transfer.files;
      form.dataset.iconPrepared = 'true';
      if (form.requestSubmit) form.requestSubmit(submitter && submitter.form === form ? submitter : undefined); else form.submit();
    };
    image.onerror = function () {
      URL.revokeObjectURL(url);
      toast('That image can’t be read. Try another file');
    };
    image.src = url;
  }, true);

  /* ---------- Dialogs rendered by the server (a page loaded with ?dialog=…): focus, and Cancel closes in place ---------- */
  var initial = topScrim();
  if (initial) focusDialog(initial);

  /* ---------- A running backup: the page reloads until it is done (never while a dialog is open) ---------- */
  var refresh = parseInt(body.getAttribute('data-refresh-ms') || '', 10);
  if (refresh > 0) {
    setTimeout(function tick() {
      if (topScrim() || $all('details[data-menu][open]').length) return setTimeout(tick, refresh);
      location.reload();
    }, refresh);
  }
})();
