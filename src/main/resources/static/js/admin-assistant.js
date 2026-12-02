/*
 * Admin AI assistant — floating panel on every admin page, or the full-page view when the page
 * contains #assistant-page. Both read and write the same conversation, stored server-side in the
 * admin's session (/admin/api/assistant/history).
 *
 * Everything coming back from the server is inserted with textContent (never innerHTML), and the
 * record links are built by the server, so model output can't inject markup.
 */
(function () {
  const root = document.getElementById('mg-assistant');
  if (!root) return;

  const csrf = { token: root.dataset.csrf, header: root.dataset.csrfHeader };
  const pageEl = document.getElementById('assistant-page');
  const fullPage = !!pageEl;

  // ---------- Which record is the admin looking at? ----------
  const path = location.pathname;
  let context = null;
  let m;
  if ((m = path.match(/^\/admin\/applications\/(\d+)/))) context = { type: 'application', id: +m[1] };
  else if ((m = path.match(/^\/admin\/consultations\/(\d+)/))) context = { type: 'consultation', id: +m[1] };
  else if ((m = path.match(/^\/admin\/products\/(\d+)/))) context = { type: 'product', id: +m[1] };
  else if ((m = path.match(/^\/admin\/customers\/(\d+)/))) context = { type: 'customer', id: +m[1] };

  // ---------- Quick actions (EN by default to match the site; BM via the toggle, remembered per browser) ----------
  const LANG_KEY = 'mg-assistant-ui-lang';
  let lang = 'en';
  try { lang = localStorage.getItem(LANG_KEY) === 'ms' ? 'ms' : 'en'; } catch (e) { /* storage blocked */ }
  const STARTERS = {
    application: {
      ms: [['Ringkaskan permohonan ini', 'summarize'], ['Draf mesej kepada pelanggan ini', 'draft'], ['Draf mesej minta dokumen yang kurang', 'draft']],
      en: [['Summarise this application', 'summarize'], ['Draft a message to this customer', 'draft'], ['Draft a message asking for missing items', 'draft']]
    },
    consultation: {
      ms: [['Draf mesej susulan WhatsApp', 'draft'], ['Draf emel susulan', 'draft'], ['Konsultasi baru', null]],
      en: [['Draft a WhatsApp follow-up', 'draft'], ['Draft a follow-up email', 'draft'], ['New consultations', null]]
    },
    product: {
      ms: [['Terangkan produk ini untuk ejen', null], ['Siapa yang sesuai dengan produk ini?', null]],
      en: [['Explain this product for an agent', null], ['Who is this product best for?', null]]
    },
    none: {
      ms: [['Permohonan menunggu semakan', null], ['Siapa belum bayar?', null], ['Konsultasi baru', null], ['Statistik bulan ini', null], ['Bandingkan produk kami', null]],
      en: [['Applications waiting for review', null], ["Who hasn't paid yet?", null], ['New consultations', null], ['Stats this month', null], ['Compare our products', null]]
    }
  };
  const T = {
    ms: { title: 'Pembantu AI', sub: 'Baca sahaja · data pelanggan kekal di server', placeholder: 'Tanya apa-apa tentang permohonan, bayaran, produk…',
      hello: 'Assalamualaikum! Saya boleh semak permohonan, bayaran tertunggak, konsultasi dan statistik, ringkaskan permohonan atau draf mesej kepada pelanggan.',
      copy: 'Salin', copied: 'Disalin', wa: 'WhatsApp', mail: 'Emel', clear: 'Kosongkan', full: 'Buka skrin penuh', ai: 'AI', rules: 'Terus dari sistem', error: 'Maaf, tak dapat dihubungi. Cuba lagi.',
      thinking: 'Sedang semak…', confirmClear: 'Kosongkan perbualan ini?', draftLabel: 'Draf (boleh diedit)', send: 'Hantar' },
    en: { title: 'AI Assistant', sub: 'Read-only · customer data stays on the server', placeholder: 'Ask about applications, payments, products…',
      hello: 'Hi! I can check applications, unpaid quotations, consultations and stats, summarise an application or draft a message to a customer.',
      copy: 'Copy', copied: 'Copied', wa: 'WhatsApp', mail: 'Email', clear: 'Clear', full: 'Open full screen', ai: 'AI', rules: 'Straight from the system', error: "Sorry, I couldn't reach the server. Please try again.",
      thinking: 'Checking…', confirmClear: 'Clear this conversation?', draftLabel: 'Draft (editable)', send: 'Send' }
  };
  const t = (k) => T[lang][k];

  // ---------- Build the UI ----------
  let panel, messages, form, input, chips, launcher;
  if (fullPage) {
    panel = pageEl;
  } else {
    launcher = document.createElement('button');
    launcher.type = 'button';
    launcher.className = 'mg-assist-launcher';
    launcher.setAttribute('aria-label', 'Open AI assistant');
    launcher.setAttribute('aria-expanded', 'false');
    launcher.innerHTML = '<i class="fa-solid fa-wand-magic-sparkles"></i>';
    panel = document.createElement('section');
    panel.className = 'mg-assist-panel hidden';
    panel.setAttribute('aria-label', 'AI assistant');
    document.body.append(launcher, panel);
  }
  panel.innerHTML = `
    <header class="mg-assist-head">
      <svg class="mg-assist-orbit" viewBox="0 0 640 640" aria-hidden="true"><circle class="r2" cx="320" cy="320" r="262"/><circle class="r1" cx="320" cy="320" r="218"/><circle class="dot" cx="320" cy="102" r="4"/></svg>
      <span class="mg-assist-mark"><i class="fa-solid fa-wand-magic-sparkles"></i></span>
      <div class="min-w-0 flex-1"><p class="text-sm font-semibold" data-t="title"></p><p class="truncate text-[11px] text-white/55" data-t="sub"></p></div>
      <div class="relative flex items-center gap-1.5">
        <button type="button" class="mg-assist-icon" data-act="lang" aria-label="Switch language"></button>
        <button type="button" class="mg-assist-icon" data-act="clear" aria-label="Clear conversation"><i class="fa-solid fa-rotate-left"></i></button>
        ${fullPage ? '' : '<a href="/admin/assistant" class="mg-assist-icon" data-act="full" aria-label="Open full screen"><i class="fa-solid fa-up-right-and-down-left-from-center"></i></a><button type="button" class="mg-assist-icon" data-act="close" aria-label="Close"><i class="fa-solid fa-xmark"></i></button>'}
      </div>
    </header>
    <div class="mg-assist-messages" aria-live="polite"></div>
    <div class="mg-assist-chips"></div>
    <form class="mg-assist-form">
      <textarea rows="1" maxlength="600" class="field mg-assist-input" aria-label="Your question"></textarea>
      <button class="mg-assist-send" aria-label="Send"><i class="fa-solid fa-paper-plane"></i></button>
    </form>`;
  messages = panel.querySelector('.mg-assist-messages');
  chips = panel.querySelector('.mg-assist-chips');
  form = panel.querySelector('.mg-assist-form');
  input = panel.querySelector('.mg-assist-input');

  function applyLang() {
    panel.querySelectorAll('[data-t]').forEach((el) => { el.textContent = t(el.dataset.t); });
    panel.querySelector('[data-act="lang"]').textContent = lang === 'ms' ? 'EN' : 'BM';
    input.placeholder = t('placeholder');
    renderChips();
  }

  function renderChips() {
    chips.textContent = '';
    const set = (STARTERS[context ? context.type : 'none'] || STARTERS.none)[lang] || [];
    (set.length ? set : STARTERS.none[lang]).forEach(([label, action]) => chips.appendChild(chip(label, action)));
  }

  function chip(label, action) {
    const b = document.createElement('button');
    b.type = 'button';
    b.className = 'mg-assist-chip';
    b.textContent = label;
    b.addEventListener('click', () => send(label, action));
    return b;
  }

  // ---------- Rendering ----------
  function bubbleMine(text) {
    const p = document.createElement('p');
    p.className = 'mg-assist-mine';
    p.textContent = text;
    messages.appendChild(p);
  }

  function bubbleReply(reply) {
    const wrap = document.createElement('div');
    wrap.className = 'mg-assist-reply mg-fade-in';

    const body = document.createElement('div');
    body.className = 'mg-assist-bubble';
    const text = document.createElement('p');
    text.className = 'whitespace-pre-line';
    text.textContent = reply.text || '';
    body.appendChild(text);

    if (reply.items && reply.items.length) {
      const list = document.createElement('div');
      list.className = 'mg-assist-items';
      reply.items.forEach((it) => {
        const a = document.createElement('a');
        a.href = it.href; // server-built /admin/... path
        a.className = 'mg-assist-item';
        const left = document.createElement('span');
        left.className = 'min-w-0 flex-1';
        const title = document.createElement('span');
        title.className = 'block truncate font-medium';
        title.textContent = it.title || '';
        left.appendChild(title);
        if (it.subtitle) {
          const sub = document.createElement('span');
          sub.className = 'block truncate text-[11px] text-muted';
          sub.textContent = it.subtitle;
          left.appendChild(sub);
        }
        a.appendChild(left);
        if (it.badge) {
          const badge = document.createElement('span');
          badge.className = 'status-badge shrink-0 !text-[10px] ' + (it.badgeClass || '');
          badge.textContent = it.badge;
          a.appendChild(badge);
        }
        list.appendChild(a);
      });
      body.appendChild(list);
    }

    if (reply.draft) body.appendChild(draftBox(reply.draft));
    wrap.appendChild(body);

    const meta = document.createElement('p');
    meta.className = 'mg-assist-meta';
    const ai = reply.source === 'ai' || reply.source === 'ai-routed';
    meta.innerHTML = ai ? '<i class="fa-solid fa-wand-magic-sparkles"></i>' : '<i class="fa-solid fa-database"></i>';
    meta.append(' ' + (ai ? t('ai') : t('rules')));
    wrap.appendChild(meta);

    if (reply.suggestions && reply.suggestions.length) {
      const next = document.createElement('div');
      next.className = 'mt-2 flex flex-wrap gap-1.5';
      reply.suggestions.forEach((s) => next.appendChild(chip(s, null)));
      wrap.appendChild(next);
    }
    messages.appendChild(wrap);
  }

  function draftBox(draft) {
    const box = document.createElement('div');
    box.className = 'mg-assist-draft';
    const label = document.createElement('p');
    label.className = 'text-[11px] font-semibold uppercase tracking-wide text-gold-deep';
    label.textContent = t('draftLabel') + (draft.channel === 'email' ? ' · Email' : ' · WhatsApp');
    const area = document.createElement('textarea');
    area.className = 'field mt-2 !rounded-xl !p-3 text-sm leading-6';
    area.rows = Math.min(12, (draft.text || '').split('\n').length + 2);
    area.value = draft.text || '';
    const actions = document.createElement('div');
    actions.className = 'mt-2 flex flex-wrap gap-2';

    const copy = document.createElement('button');
    copy.type = 'button';
    copy.className = 'btn btn-outline btn-sm';
    copy.innerHTML = '<i class="fa-regular fa-copy"></i>';
    copy.append(' ' + t('copy'));
    copy.addEventListener('click', async () => {
      try { await navigator.clipboard.writeText(area.value); } catch (e) { area.select(); document.execCommand('copy'); }
      copy.lastChild.textContent = ' ' + t('copied');
      setTimeout(() => { copy.lastChild.textContent = ' ' + t('copy'); }, 1600);
    });
    actions.appendChild(copy);

    const digits = (draft.phone || '').replace(/\D/g, '');
    if (digits.length >= 7) {
      const wa = document.createElement('a');
      wa.className = 'btn btn-sm bg-ok-soft text-ok';
      wa.target = '_blank';
      wa.rel = 'noopener';
      wa.setAttribute('data-no-transition', '');
      wa.innerHTML = '<i class="fa-brands fa-whatsapp"></i>';
      wa.append(' ' + t('wa'));
      wa.addEventListener('click', () => {
        const number = digits.startsWith('0') ? '6' + digits : digits;
        wa.href = 'https://wa.me/' + number + '?text=' + encodeURIComponent(area.value);
      });
      wa.href = '#';
      actions.appendChild(wa);
    }
    if (draft.email) {
      const mail = document.createElement('a');
      mail.className = 'btn btn-sm bg-info-soft text-info';
      mail.setAttribute('data-no-transition', '');
      mail.innerHTML = '<i class="fa-regular fa-envelope"></i>';
      mail.append(' ' + t('mail'));
      mail.addEventListener('click', () => {
        const lines = area.value.split('\n');
        let subject = 'Muqmeen Group';
        if (/^(subjek|subject)\s*:/i.test(lines[0] || '')) { subject = lines.shift().replace(/^(subjek|subject)\s*:\s*/i, ''); }
        mail.href = 'mailto:' + encodeURIComponent(draft.email) + '?subject=' + encodeURIComponent(subject) + '&body=' + encodeURIComponent(lines.join('\n').trim());
      });
      mail.href = '#';
      actions.appendChild(mail);
    }
    box.append(label, area, actions);
    return box;
  }

  function greeting() {
    const p = document.createElement('div');
    p.className = 'mg-assist-reply';
    const b = document.createElement('div');
    b.className = 'mg-assist-bubble';
    b.textContent = t('hello');
    p.appendChild(b);
    messages.appendChild(p);
  }

  function scrollDown() { messages.scrollTop = messages.scrollHeight; }

  // ---------- Server calls ----------
  async function api(url, body) {
    const res = await fetch(url, {
      method: body === undefined ? 'GET' : 'POST',
      headers: Object.assign({ 'Accept': 'application/json' }, body === undefined ? {} : { 'Content-Type': 'application/json', [csrf.header]: csrf.token }),
      body: body === undefined ? undefined : JSON.stringify(body),
      credentials: 'same-origin'
    });
    const data = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(data.error || ('HTTP ' + res.status));
    return data;
  }

  let loaded = false, busy = false;
  async function loadHistory() {
    if (loaded) return;
    loaded = true;
    messages.textContent = '';
    greeting();
    try {
      const data = await api('/admin/api/assistant/history');
      (data.messages || []).forEach((msg) => { if (msg.role === 'user') bubbleMine(msg.text); else if (msg.reply) bubbleReply(msg.reply); });
    } catch (e) { /* history is a convenience */ }
    scrollDown();
  }

  async function send(text, action) {
    const question = (text || '').trim();
    if (!question || busy) return;
    busy = true;
    bubbleMine(question);
    input.value = '';
    autosize();
    const typing = window.MG ? MG.typing(t('thinking')) : document.createElement('p');
    messages.appendChild(typing);
    scrollDown();
    try {
      const reply = await api('/admin/api/assistant', { message: question, context: context, action: action || null });
      typing.remove();
      bubbleReply(reply);
    } catch (e) {
      typing.remove();
      bubbleReply({ text: e.message && !/^HTTP/.test(e.message) ? e.message : t('error'), source: 'rules' });
    }
    busy = false;
    scrollDown();
    input.focus();
  }

  function autosize() {
    input.style.height = 'auto';
    input.style.height = Math.min(input.scrollHeight, 140) + 'px';
  }

  // ---------- Events ----------
  form.addEventListener('submit', (e) => { e.preventDefault(); send(input.value, null); });
  input.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) { e.preventDefault(); send(input.value, null); }
  });
  input.addEventListener('input', autosize);

  panel.querySelector('[data-act="lang"]').addEventListener('click', () => {
    lang = lang === 'ms' ? 'en' : 'ms';
    try { localStorage.setItem(LANG_KEY, lang); } catch (e) { /* ignore */ }
    applyLang();
    const first = messages.querySelector('.mg-assist-reply .mg-assist-bubble');
    if (first && !first.querySelector('p')) first.textContent = t('hello');
  });
  panel.querySelector('[data-act="clear"]').addEventListener('click', async () => {
    if (!confirm(t('confirmClear'))) return;
    try { await api('/admin/api/assistant/clear', {}); } catch (e) { /* ignore */ }
    messages.textContent = '';
    greeting();
  });

  function setOpen(open) {
    panel.classList.toggle('hidden', !open);
    panel.classList.toggle('flex', open);
    launcher.setAttribute('aria-expanded', String(open));
    launcher.classList.toggle('is-open', open);
    try { sessionStorage.setItem('mg-assistant-open', open ? '1' : '0'); } catch (e) { /* ignore */ }
    if (open) { loadHistory().then(() => input.focus()); }
  }

  applyLang();
  if (fullPage) {
    loadHistory();
    input.focus();
  } else {
    launcher.addEventListener('click', () => setOpen(panel.classList.contains('hidden')));
    panel.querySelector('[data-act="close"]').addEventListener('click', () => setOpen(false));
    document.addEventListener('keydown', (e) => { if (e.key === 'Escape' && !panel.classList.contains('hidden')) setOpen(false); });
    // Keep the panel open while the admin moves between pages in this tab.
    let reopen = false;
    try { reopen = sessionStorage.getItem('mg-assistant-open') === '1'; } catch (e) { /* ignore */ }
    if (reopen) setOpen(true);
  }
})();
