/* Hiki: the one first-party script of the served pages (docs/ui-login.md "Script"). Served by the server and allowed
   in the CSP by its SHA-256 only. It enhances; every page is a plain form post that works without it:
   - show/hide password, the strength line, live "The passwords don't match";
   - copy and print, the live countdown of a rate-limit wait;
   - the step motion (left zone slide, right zone search entrance, card height spring), carried across page loads;
   - the server image's preview and movable square crop, and its 256 × 256 pixels prepared here (deploy.md D1);
   - the phone's pinned bottom column above the on-screen keyboard. */
(function () {
  'use strict';
  const root = document.documentElement;
  root.classList.add('js');
  const $ = (selector, scope = document) => scope.querySelector(selector);
  const $$ = (selector, scope = document) => Array.from(scope.querySelectorAll(selector));
  for (const element of $$('[data-js-only]')) element.hidden = false;

  /* ======================= Springs: Compose MotionScheme.expressive() (ExpressiveMotionTokens) ======================= */
  const SPRINGS = {
    fastSpatial: [0.6, 800], defaultSpatial: [0.8, 380], slowSpatial: [0.8, 200],
    fastEffects: [1, 3800], defaultEffects: [1, 1600], slowEffects: [1, 800],
  };
  const SPRING_FALLBACK = {fastSpatial: ['cubic-bezier(.42,1.67,.21,.9)', 350], defaultSpatial: ['cubic-bezier(.38,1.21,.22,1)', 500], fastEffects: ['cubic-bezier(.31,.94,.34,1)', 150], defaultEffects: ['cubic-bezier(.34,.8,.34,1)', 200]};
  const springCache = {};
  /** A spring played as a CSS linear() curve sampled from it (the cubic fallback where linear() is missing). */
  function spring(name) {
    if (springCache[name]) return springCache[name];
    let result;
    if (window.CSS && CSS.supports('transition-timing-function', 'linear(0, 1)')) {
      const [damping, stiffness] = SPRINGS[name];
      const friction = 2 * damping * Math.sqrt(stiffness), step = 1 / 2000, sampleEvery = 1 / 120;
      let position = 0, velocity = 0, time = 0, nextSample = 0;
      const samples = [];
      while (time < 2) {
        if (time >= nextSample) { samples.push(position); nextSample += sampleEvery; }
        const acceleration = -stiffness * (position - 1) - friction * velocity;
        velocity += acceleration * step; position += velocity * step; time += step;
        if (time > 0.05 && Math.abs(1 - position) < 0.001 && Math.abs(velocity) < 0.01) break;
      }
      samples.push(1);
      result = {easing: `linear(${samples.map(value => +value.toFixed(4)).join(', ')})`, duration: Math.round(time * 1000)};
    } else {
      const [easing, duration] = SPRING_FALLBACK[name] || SPRING_FALLBACK.defaultSpatial;
      result = {easing, duration};
    }
    return (springCache[name] = result);
  }
  const reduceMotion = () => matchMedia('(prefers-reduced-motion: reduce)').matches;
  const viewport = () => $('.vp');
  const isCompact = () => (viewport() || root).clientWidth < 600;

  /* ======================= Step motion across page loads ======================= */
  /* Every step is its own page. Before leaving, the outgoing step's header block and form are kept (masked: no field
     values, codes or keys) in sessionStorage; the next page plays the mockup's step change from them. The server
     identity never moves. The same step coming back (an error, a wait) doesn't move. */
  const SNAPSHOT_KEY = 'hiki.step';
  const STEP_PARTS = ['.hblock', '.rcol'];

  /** Copies a part's markup without anything secret: input values, recovery codes, the setup key and the QR code. */
  function maskedMarkup(element) {
    const copy = element.cloneNode(true);
    for (const input of $$('input', copy)) { input.removeAttribute('value'); input.value = ''; }
    for (const secret of $$('.codes div, .copyrow .mono, [data-secret]', copy)) {
      for (const node of secret.childNodes) if (node.nodeType === 3) node.textContent = node.textContent.replace(/[A-Za-z0-9]/g, '•');
    }
    for (const path of $$('.qr path', copy)) path.remove();
    for (const element of $$('[id]', copy)) element.removeAttribute('id');
    // Styles this script set (the strength meter, motion) travel as data: parsing a `style` attribute from markup is
    // inline style to the CSP (`style-src 'self'`); the ghost sets them again through CSSOM ([restoreStyles]).
    for (const styled of $$('[style]', copy)) {
      styled.setAttribute('data-ghost-style', styled.getAttribute('style'));
      styled.removeAttribute('style');
    }
    return copy.innerHTML;
  }

  /** The styles [maskedMarkup] kept as data, set again through CSSOM (which the CSP allows). */
  function restoreStyles(root) {
    for (const styled of $$('[data-ghost-style]', root)) {
      styled.style.cssText = styled.getAttribute('data-ghost-style');
      styled.removeAttribute('data-ghost-style');
    }
  }

  function keepStep(direction) {
    const page = $('.fs');
    const card = $('.zcard');
    if (!page || !card || reduceMotion()) return;
    const pageBox = page.getBoundingClientRect();
    const parts = STEP_PARTS.map(selector => {
      const element = $(selector, page);
      if (!element) return null;
      const box = element.getBoundingClientRect(), style = getComputedStyle(element);
      return {selector, html: maskedMarkup(element), className: element.className, x: box.left - pageBox.left, y: box.top - pageBox.top, width: box.width, height: box.height,
        padding: style.padding, display: style.display, justify: style.justifyContent, direction: style.flexDirection};
    }).filter(Boolean);
    const columnRow = $('.column-actions', page);
    const snapshot = {step: page.dataset.step || '', at: Date.now(), direction, compact: isCompact(), cardHeight: card.getBoundingClientRect().height, parts,
      columnActions: columnRow ? columnRow.textContent : null};
    try { sessionStorage.setItem(SNAPSHOT_KEY, JSON.stringify(snapshot)); } catch (error) { /* storage blocked: no motion */ }
  }

  function takeStep() {
    try {
      const text = sessionStorage.getItem(SNAPSHOT_KEY);
      sessionStorage.removeItem(SNAPSHOT_KEY);
      return text ? JSON.parse(text) : null;
    } catch (error) { return null; }
  }

  /**
   * The step change (ui-login.md "Motion"). Desktop and medium: the old header block slides out to the start by the
   * zone's width while the new one slides in from the end (defaultSpatialSpec), clipped by the zone; the old form fades
   * out in place (fastEffectsSpec) and the new form's items enter like the search results; the card's height goes
   * straight from the old to the new value with the same spring, the outgoing step out of flow. Phone: the header block
   * slides over the screen width; the bottom column stays still, its action row cross-fades if its labels changed.
   */
  function slideSteps(snapshot) {
    const card = $('.zcard'), page = $('.fs');
    if (!card || !page) return;
    const direction = snapshot.direction || 1;
    const compact = isCompact();
    const slide = spring('defaultSpatial');
    const pageBox = page.getBoundingClientRect();
    for (const part of snapshot.parts) {
      const fresh = $(part.selector, page);
      if (!fresh) continue;
      const container = compact ? page : fresh.closest('.zone');
      const containerBox = container.getBoundingClientRect();
      const distance = compact ? page.clientWidth : container.clientWidth;
      const ghost = document.createElement('div');
      ghost.className = `${part.className} anim-ghost`;
      ghost.innerHTML = part.html;
      restoreStyles(ghost);
      ghost.setAttribute('aria-hidden', 'true');
      ghost.inert = true;
      Object.assign(ghost.style, {left: (part.x + pageBox.left - containerBox.left) + 'px', top: (part.y + pageBox.top - containerBox.top) + 'px',
        width: part.width + 'px', height: part.height + 'px', padding: part.padding, display: part.display, justifyContent: part.justify, flexDirection: part.direction});
      container.appendChild(ghost);
      if (part.selector === '.rcol') {
        // Right zone (decided): the old form fades out in place; the new one enters item by item.
        ghost.animate([{opacity: 1}, {opacity: 0}], {...spring('fastEffects'), fill: 'forwards'}).onfinish = () => ghost.remove();
        continue;
      }
      const out = ghost.animate([{transform: 'translateX(0)'}, {transform: `translateX(${-distance * direction}px)`}], {...slide, fill: 'forwards'});
      fresh.animate([{transform: `translateX(${distance * direction}px)`}, {transform: 'translateX(0)'}], slide);
      out.onfinish = () => ghost.remove();
    }
    entrance();
    if (compact) {
      const row = $('.column-actions', page);
      if (row && row.textContent !== snapshot.columnActions) row.animate([{opacity: 0}, {opacity: 1}], spring('fastEffects'));
      return;
    }
    if (snapshot.compact) return;
    const newHeight = card.getBoundingClientRect().height;
    if (Math.abs(newHeight - snapshot.cardHeight) > 0.5) card.animate([{height: snapshot.cardHeight + 'px'}, {height: newHeight + 'px'}], slide);
  }

  /** The right zone's items enter as the search results: 120 ms, then +30 ms each; fade (fast effects) and scale from 0.88, origin top centre (fast spatial). */
  function entrance() {
    $$('.rcol:not(.anim-ghost) :is(.bigicon, .banner, .ghead, .gintro, .clist > *, .copyrow, .codes, .qr-row, .gnote:not([hidden]), .cbrow, .form-actions)').forEach((element, index) => {
      const delay = 120 + 30 * index;
      element.style.transformOrigin = '50% 0';
      element.animate([{opacity: 0}, {opacity: 1}], {...spring('fastEffects'), delay, fill: 'backwards'});
      element.animate([{transform: 'scale(0.88)'}, {transform: 'none'}], {...spring('fastSpatial'), delay, fill: 'backwards'});
    });
  }

  function arrive() {
    const snapshot = takeStep();
    if (reduceMotion()) return;
    const page = $('.fs');
    const fresh = snapshot && page && Date.now() - snapshot.at < 5000;
    if (fresh && snapshot.step === (page.dataset.step || '')) return; // the same step again: only the error appears
    if (fresh) slideSteps(snapshot); else entrance();
  }

  document.addEventListener('submit', event => {
    if (event.defaultPrevented) return;
    const submitter = event.submitter;
    keepStep(submitter && submitter.dataset.dir === 'back' ? -1 : 1);
  });
  document.addEventListener('click', event => {
    const link = event.target.closest('a[href]');
    if (!link || event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
    if (link.hasAttribute('download') || link.target || link.origin !== location.origin || !link.closest('.fs')) return;
    keepStep(link.dataset.dir === 'back' ? -1 : 1);
  });
  addEventListener('pageshow', event => { if (event.persisted) takeStep(); });

  /* OAuth consent (ui-oauth.md decision 1): "Change" opens the person's agents in place. Without script it is a plain
     link that loads the same page with the list. The line's hidden fields go with it; the list's radios take over. */
  document.addEventListener('click', event => {
    const change = event.target.closest('[data-agent-change]');
    const line = $('#agentline'), list = $('#agentlist');
    if (!change || !line || !list || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
    event.preventDefault();
    line.remove();
    $$('input', list).forEach(input => { input.disabled = false; });
    list.hidden = false;
    const checked = $('input:checked', list);
    if (checked) checked.focus();
  }, true);

  /* ======================= Passwords: show/hide, strength, repeat ======================= */
  const COMMON = new Set(['password','password1','password123','password1234','123456789012','qwertyuiop12','iloveyou1234','letmein12345','correcthorsebatterystaple','hikihikihiki','administrator','welcome12345']);
  function updateStrength(input) {
    const value = input.value, hint = $('#pwhint'), status = $('#pwstatus');
    if (!hint || !status) return;
    const field = input.closest('.sf');
    const usernameField = $('#f_username');
    const username = (usernameField && usernameField.value) || input.dataset.user || '';
    // The server's minimum for this account (the field's minlength: people's setting, or 12+ for the admin account).
    const minLength = input.minLength > 0 ? input.minLength : 8;
    let level = 0, text = '', bad = false;
    if (value) {
      const pool = (/[a-z]/.test(value) ? 26 : 0) + (/[A-Z]/.test(value) ? 26 : 0) + (/[0-9]/.test(value) ? 10 : 0) + (/[^A-Za-z0-9]/.test(value) ? 33 : 0);
      const bits = value.length * Math.log2(Math.max(pool, 10));
      if (COMMON.has(value.toLowerCase()) || (username && value.toLowerCase() === username.toLowerCase())) { bad = true; level = 8; text = 'Too common'; }
      else if (value.length < minLength) { level = Math.max(4, value.length / minLength * 33); text = `${minLength - value.length} more characters`; }
      else if (bits < 70) { level = 55; text = 'OK. Longer is stronger'; }
      else if (bits < 95) { level = 80; text = 'Good'; }
      else { level = 100; text = 'Strong'; }
    }
    hint.textContent = text;
    status.hidden = !value;
    status.classList.toggle('err', bad);
    status.querySelector('.lpi').classList.toggle('err', bad);
    field.classList.toggle('err', bad || !!field.querySelector('.sup'));
    const active = status.querySelector('.a');
    active.style.width = level + '%';
    active.style.display = level ? '' : 'none';
    status.querySelector('.t').style.display = level >= 100 ? 'none' : '';
    updateRepeat();
  }
  function updateRepeat() {
    const first = $('#f_newpw'), repeat = $('#f_repeat');
    if (!first || !repeat) return;
    const field = repeat.closest('.sf');
    let line = field.querySelector('.sup');
    const mismatch = repeat.value && repeat.value !== first.value && !(first.value.startsWith(repeat.value) && document.activeElement === repeat);
    field.classList.toggle('err', !!mismatch);
    if (mismatch) {
      if (!line) { line = document.createElement('div'); line.className = 'sup'; field.appendChild(line); }
      line.textContent = 'The passwords don’t match';
    } else if (line && !line.dataset.server) line.remove();
  }
  document.addEventListener('input', event => {
    if (event.target.matches('[data-strength]')) updateStrength(event.target);
    else if (event.target.matches('[data-repeat]')) updateRepeat();
    else if (event.target.matches('#f_username')) { const strength = $('[data-strength]'); if (strength && strength.value) updateStrength(strength); }
  });
  document.addEventListener('focusout', event => { if (event.target.matches('[data-repeat]')) setTimeout(updateRepeat); });

  /* ======================= Small actions: show/hide, copy, print ======================= */
  let toastTimer = null;
  function toast(text) {
    const overlay = $('.overlay');
    if (!overlay) return;
    const existing = $('.snack', overlay);
    if (existing) existing.remove();
    const element = document.createElement('div');
    element.className = 'snack';
    element.setAttribute('role', 'status');
    element.textContent = text;
    overlay.appendChild(element);
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => element.remove(), 2600);
  }
  document.addEventListener('click', event => {
    const eye = event.target.closest('[data-eye]');
    if (eye) {
      const input = document.getElementById(eye.dataset.eye);
      const show = input.type === 'password';
      input.type = show ? 'text' : 'password';
      eye.setAttribute('aria-label', show ? 'Hide password' : 'Show password');
      for (const glyph of $$('[data-glyph]', eye)) glyph.hidden = glyph.dataset.glyph !== (show ? 'hide' : 'show');
      return;
    }
    const copy = event.target.closest('[data-copy]');
    if (copy) {
      const source = $(copy.dataset.copy);
      const text = source ? (source.dataset.copyText || source.textContent).trim() : '';
      if (text && navigator.clipboard) navigator.clipboard.writeText(text).then(() => toast(copy.dataset.copied || 'Copied'), () => toast('Copying isn’t allowed here. Select the text instead.'));
      return;
    }
    if (event.target.closest('[data-print]')) window.print();
  });

  /* ======================= The rate-limit wait: local time and a live countdown ======================= */
  for (const time of $$('time[data-countdown]')) {
    const until = Date.parse(time.getAttribute('datetime'));
    if (!until) continue;
    const local = new Date(until).toLocaleTimeString([], {hour: '2-digit', minute: '2-digit'});
    const tick = () => {
      const left = Math.max(0, Math.round((until - Date.now()) / 1000));
      time.textContent = left > 0 ? `${local} (in ${Math.floor(left / 60)}:${String(left % 60).padStart(2, '0')})` : local;
      if (left > 0) setTimeout(tick, 1000);
    };
    tick();
  }

  /* ======================= Server image: preview and the square crop ======================= */
  const MAX_ICON_BYTES = 1000 * 1000;
  const ICON_TYPES = {'image/png': 'PNG', 'image/jpeg': 'JPEG', 'image/webp': 'WebP'};
  const formatSize = bytes => bytes >= 1000 * 1000 ? `${(bytes / 1000 / 1000).toFixed(1)} MB` : `${Math.max(1, Math.round(bytes / 1000))} KB`;
  function setUpIconPicker(group) {
    const input = $('input[type=file]', group);
    if (!input) return;
    const row = $('.imgrow', group), avatar = $('.av.big', row), headline = $('.headline', row), support = $('.support', row);
    const crop = $('.cropbox', group), cropImage = crop && $('img', crop), square = crop && $('.cropsq', crop);
    const actions = $('.imgactions', group), uploadTrail = $('.trail', row), errorLine = $('.icon-error', group), errorText = errorLine && $('.icon-error-text', errorLine);
    const fields = {x: $('input[name=cropX]', group), y: $('input[name=cropY]', group), size: $('input[name=cropSize]', group)};
    const original = {avatar: avatar.innerHTML, avatarClass: avatar.className, headline: headline.textContent, support: support.textContent};
    let objectUrl = null, natural = null, position = null;
    const showError = text => { if (errorLine) { errorText.textContent = text; errorLine.hidden = !text; } };
    function reset() {
      if (objectUrl) URL.revokeObjectURL(objectUrl);
      objectUrl = null; natural = null; input.value = '';
      avatar.innerHTML = original.avatar; avatar.className = original.avatarClass;
      headline.textContent = original.headline; support.textContent = original.support;
      if (crop) crop.hidden = true;
      if (actions) actions.hidden = true;
      if (uploadTrail) uploadTrail.hidden = false;
      for (const field of Object.values(fields)) if (field) field.value = '';
    }
    function placeSquare() {
      if (!natural || !cropImage || !square) return;
      const shown = cropImage.getBoundingClientRect(), box = crop.getBoundingClientRect();
      const scale = shown.width / natural.width;
      Object.assign(square.style, {left: (shown.left - box.left + position.x * scale) + 'px', top: (shown.top - box.top + position.y * scale) + 'px',
        width: (position.size * scale) + 'px', height: (position.size * scale) + 'px', bottom: 'auto', aspectRatio: 'auto'});
      fields.x.value = Math.round(position.x); fields.y.value = Math.round(position.y); fields.size.value = Math.round(position.size);
    }
    input.addEventListener('change', () => {
      const file = input.files && input.files[0];
      if (!file) { reset(); return; }
      if (file.size > MAX_ICON_BYTES) { reset(); showError(`That file is ${formatSize(file.size)}. Use an image up to 1 MB`); return; }
      if (!ICON_TYPES[file.type]) { reset(); showError(`Use a PNG, JPEG or WebP image${file.type === 'image/svg+xml' ? ' (that was an SVG)' : ''}`); return; }
      showError('');
      if (objectUrl) URL.revokeObjectURL(objectUrl);
      objectUrl = URL.createObjectURL(file);
      const preview = new Image();
      preview.alt = '';
      preview.onload = () => {
        natural = {width: preview.naturalWidth, height: preview.naturalHeight};
        const size = Math.min(natural.width, natural.height);
        position = {x: (natural.width - size) / 2, y: (natural.height - size) / 2, size};
        avatar.className = original.avatarClass + ' img';
        avatar.replaceChildren(preview);
        headline.textContent = file.name;
        support.textContent = `${formatSize(file.size)} · shown as a square`;
        if (uploadTrail) uploadTrail.hidden = true;
        if (actions) actions.hidden = false;
        if (crop) { crop.hidden = false; crop.classList.add('movable'); cropImage.src = objectUrl; cropImage.onload = placeSquare; }
      };
      preview.onerror = () => { reset(); showError('Use a PNG, JPEG or WebP image'); };
      preview.src = objectUrl;
    });
    const removeButton = $('[data-icon-remove]', group);
    if (removeButton) removeButton.addEventListener('click', reset);
    if (square) {
      let drag = null;
      square.addEventListener('pointerdown', event => {
        if (!natural) return;
        square.setPointerCapture(event.pointerId);
        drag = {startX: event.clientX, startY: event.clientY, x: position.x, y: position.y};
      });
      square.addEventListener('pointermove', event => {
        if (!drag) return;
        const scale = cropImage.getBoundingClientRect().width / natural.width;
        position.x = Math.min(Math.max(0, drag.x + (event.clientX - drag.startX) / scale), natural.width - position.size);
        position.y = Math.min(Math.max(0, drag.y + (event.clientY - drag.startY) / scale), natural.height - position.size);
        placeSquare();
      });
      const end = () => { drag = null; };
      square.addEventListener('pointerup', end);
      square.addEventListener('pointercancel', end);
      addEventListener('resize', placeSquare);
    }
  }
  for (const group of $$('[data-icon-group]')) setUpIconPicker(group);

  /* ======================= Server image: the browser prepares the pixels (deploy.md D1) ======================= */
  /* The server never decodes image files. On submit the chosen file is decoded here, the square cropped and scaled to
     256 × 256, and its RGBA pixels replace the file as `HIKIRGBA` (core's IconUploadFormat): 8 magic bytes, width and
     height as 16-bit big-endian numbers, then the pixels. Without this script the server refuses the image. */
  const ICON_SIZE = 256;
  const loadImage = file => new Promise((resolve, reject) => {
    const url = URL.createObjectURL(file), image = new Image();
    image.onload = () => { URL.revokeObjectURL(url); resolve(image); };
    image.onerror = () => { URL.revokeObjectURL(url); reject(new Error('undecodable')); };
    image.src = url;
  });
  /** The posted square in the upright picture's pixels, or the centre square when the fields don't fit. */
  function squareOf(image, fields) {
    const width = image.naturalWidth, height = image.naturalHeight;
    const [x, y, size] = [fields.x, fields.y, fields.size].map(field => parseInt(field && field.value, 10));
    if (size > 0 && x >= 0 && y >= 0 && x + size <= width && y + size <= height) return {x, y, size};
    const side = Math.min(width, height);
    return {x: Math.floor((width - side) / 2), y: Math.floor((height - side) / 2), size: side};
  }
  function iconUpload(image, square) {
    let source = image, left = square.x, top = square.y, side = square.size;
    while (side / 2 >= ICON_SIZE) { // halve first: one big step would skip pixels
      const half = Math.floor(side / 2), step = document.createElement('canvas');
      step.width = step.height = half;
      const stepContext = step.getContext('2d');
      stepContext.imageSmoothingQuality = 'high';
      stepContext.drawImage(source, left, top, side, side, 0, 0, half, half);
      source = step; left = 0; top = 0; side = half;
    }
    const canvas = document.createElement('canvas');
    canvas.width = canvas.height = ICON_SIZE;
    const context = canvas.getContext('2d');
    context.imageSmoothingQuality = 'high';
    context.drawImage(source, left, top, side, side, 0, 0, ICON_SIZE, ICON_SIZE);
    const pixels = context.getImageData(0, 0, ICON_SIZE, ICON_SIZE).data;
    const upload = new Uint8Array(12 + pixels.length);
    upload.set([72, 73, 75, 73, 82, 71, 66, 65]); // HIKIRGBA
    upload.set([ICON_SIZE >> 8, ICON_SIZE & 255, ICON_SIZE >> 8, ICON_SIZE & 255], 8);
    upload.set(pixels, 12);
    return new File([upload], 'icon.hikirgba', {type: 'application/octet-stream'});
  }
  for (const group of $$('[data-icon-group]')) {
    const input = $('input[type=file][name=icon]', group), form = input && input.form;
    if (!form || !window.DataTransfer) continue;
    const fields = {x: $('input[name=cropX]', group), y: $('input[name=cropY]', group), size: $('input[name=cropSize]', group)};
    const errorLine = $('.icon-error', group), errorText = errorLine && $('.icon-error-text', errorLine);
    let prepared = false;
    form.addEventListener('submit', event => {
      const file = input.files && input.files[0], submitter = event.submitter;
      if (prepared || !file || (submitter && submitter.name === 'iconAction')) return;
      event.preventDefault();
      loadImage(file).then(image => {
        const transfer = new DataTransfer();
        transfer.items.add(iconUpload(image, squareOf(image, fields)));
        input.files = transfer.files;
        prepared = true;
        if (form.requestSubmit) form.requestSubmit(submitter && submitter.form === form ? submitter : undefined); else form.submit();
      }).catch(() => {
        if (errorLine) { errorText.textContent = 'That image can’t be read. Try another file'; errorLine.hidden = false; }
      });
    });
  }

  /* ======================= Phone: the pinned bottom column stays above the on-screen keyboard ======================= */
  if (window.visualViewport) {
    visualViewport.addEventListener('resize', () => {
      const keyboard = Math.max(0, window.innerHeight - visualViewport.height);
      root.style.setProperty('--kb', keyboard > 150 ? keyboard + 'px' : '0px');
    });
  }
  document.addEventListener('focusin', event => {
    const target = event.target;
    if (isCompact() && target.matches && target.matches('input:not([type=checkbox]):not([type=file]):not([type=hidden])')) {
      requestAnimationFrame(() => target.scrollIntoView({block: 'nearest'}));
    }
  });

  arrive();
})();
