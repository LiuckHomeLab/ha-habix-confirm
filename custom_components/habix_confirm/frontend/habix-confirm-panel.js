// Habix Confirm Panel v0.2.11
// Pannello utente per tutti (non solo admin), voce "Habix Confirm"
// sempre visibile in barra laterale: ognuno scarica l'app Android,
// abbina il proprio telefono con codice monouso generato da solo e
// gestisce solo i propri telefoni (prova identità, rinomina, revoca).
// Permessi lato server: nessun dato di altri utenti arriva qui.
const esc = (v) => String(v ?? "").replace(/&/g, "&amp;").replace(/</g, "&lt;")
  .replace(/>/g, "&gt;").replace(/"/g, "&quot;");
const PRINT_PATHS =
  '<path d="M12 11a3 3 0 0 1 3 3c0 2.2-.4 4.4-1.2 6.4"/>' +
  '<path d="M9.2 13.6c.1 2.9-.5 5.6-1.7 8"/>' +
  '<path d="M12 8a6 6 0 0 1 6 6c0 1.5-.1 3-.4 4.4"/>' +
  '<path d="M6.3 10.2A6 6 0 0 1 12 8"/>' +
  '<path d="M5.6 15.5c.3 1.9.2 3.9-.4 5.7"/>' +
  '<path d="M12 5a9 9 0 0 1 9 9c0 .8 0 1.6-.1 2.4"/>' +
  '<path d="M3.2 12.6A9 9 0 0 1 8.6 5.7"/>';
const printSvg = (size, color, width = 1.7) =>
  `<svg width="${size}" height="${size}" viewBox="0 0 24 24" fill="none" ` +
  `stroke="${color}" stroke-width="${width}" stroke-linecap="round" ` +
  `aria-hidden="true">${PRINT_PATHS}</svg>`;
const PHONE_SVG =
  '<svg width="26" height="26" viewBox="0 0 24 24" fill="none" ' +
  'stroke="currentColor" stroke-width="1.8" stroke-linecap="round" ' +
  'aria-hidden="true"><rect x="7" y="2.5" width="10" height="19" ' +
  'rx="2.5"/><path d="M10.5 5h3"/></svg>';
const CHECK_SVG =
  '<svg width="13" height="13" viewBox="0 0 24 24" fill="none" ' +
  'stroke="currentColor" stroke-width="3" stroke-linecap="round" ' +
  'stroke-linejoin="round" aria-hidden="true">' +
  '<path d="m5 13 4 4L19 7"/></svg>';
const DOWNLOAD_SVG =
  '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" ' +
  'stroke="currentColor" stroke-width="2.2" stroke-linecap="round" ' +
  'stroke-linejoin="round" aria-hidden="true">' +
  '<path d="M12 3v12m0 0 4.5-4.5M12 15 7.5 10.5"/><path d="M4 19h16"/></svg>';

// QR locale per il download da computer (stesso generatore di
// Smart Basket: byte-mode ECC M, nessun servizio esterno).
  // --- QR byte mode, ECC M, versioni 1-10 ------------------------------
  const QR_TABLE = [
    // [totale codeword, ec per blocco, [[blocchi, data/blocco], ...], resto bit]
    [26, 10, [[1, 16]], 0],
    [44, 16, [[1, 28]], 7],
    [70, 26, [[1, 44]], 7],
    [100, 18, [[2, 32]], 7],
    [134, 24, [[2, 43]], 7],
    [172, 16, [[4, 27]], 7],
    [196, 18, [[4, 31]], 0],
    [242, 22, [[2, 38], [2, 39]], 0],
    [292, 22, [[3, 36], [2, 37]], 0],
    [346, 26, [[4, 43], [1, 44]], 0],
  ];
  const QR_ALIGN = [[], [6, 18], [6, 22], [6, 26], [6, 30], [6, 34],
    [6, 22, 38], [6, 24, 42], [6, 26, 46], [6, 28, 50]];

  const GF_EXP = new Array(512), GF_LOG = new Array(256);
  (() => {
    let x = 1;
    for (let i = 0; i < 255; i++) {
      GF_EXP[i] = x; GF_LOG[x] = i;
      x <<= 1; if (x & 0x100) x ^= 0x11d;
    }
    for (let i = 255; i < 512; i++) GF_EXP[i] = GF_EXP[i - 255];
  })();
  const gfMul = (a, b) => a && b ? GF_EXP[GF_LOG[a] + GF_LOG[b]] : 0;

  function rsGenerator(degree) {
    let poly = [1];
    for (let i = 0; i < degree; i++) {
      const next = new Array(poly.length + 1).fill(0);
      for (let j = 0; j < poly.length; j++) {
        next[j] ^= gfMul(poly[j], GF_EXP[i]);
        next[j + 1] ^= poly[j];
      }
      poly = next;
    }
    return poly;
  }

  function rsEc(data, degree) {
    const gen = rsGenerator(degree);
    const res = new Array(degree).fill(0);
    for (const byte of data) {
      const factor = byte ^ res.shift();
      res.push(0);
      for (let i = 0; i < degree; i++)
        res[i] ^= gfMul(gen[degree - 1 - i] ?? gen[i], factor);
    }
    return res;
  }

  function qrDataCodewords(bytes, version) {
    const [, , groups] = QR_TABLE[version - 1];
    const capacity = groups.reduce((s, [n, d]) => s + n * d, 0);
    const bits = [];
    const push = (value, length) => {
      for (let i = length - 1; i >= 0; i--) bits.push((value >> i) & 1);
    };
    push(0b0100, 4); // byte mode
    push(bytes.length, version >= 10 ? 16 : 8);
    bytes.forEach(b => push(b, 8));
    if (bits.length > capacity * 8) return null;
    push(0, Math.min(4, capacity * 8 - bits.length));
    while (bits.length % 8) bits.push(0);
    const out = [];
    for (let i = 0; i < bits.length; i += 8)
      out.push(bits.slice(i, i + 8).reduce((v, b) => (v << 1) | b, 0));
    for (let pad = 0xec; out.length < capacity; pad ^= 0xec ^ 0x11)
      out.push(pad);
    return out;
  }

  function qrFinalBits(bytes, version) {
    const [, ecLen, groups, remainder] = QR_TABLE[version - 1];
    const data = qrDataCodewords(bytes, version);
    if (!data) return null;
    const blocks = [];
    let offset = 0;
    for (const [count, size] of groups)
      for (let i = 0; i < count; i++) {
        const block = data.slice(offset, offset + size);
        offset += size;
        blocks.push({ data: block, ec: rsEc(block, ecLen) });
      }
    const out = [];
    const maxData = Math.max(...blocks.map(b => b.data.length));
    for (let i = 0; i < maxData; i++)
      for (const b of blocks) if (i < b.data.length) out.push(b.data[i]);
    for (let i = 0; i < ecLen; i++)
      for (const b of blocks) out.push(b.ec[i]);
    const bits = [];
    out.forEach(byte => {
      for (let i = 7; i >= 0; i--) bits.push((byte >> i) & 1);
    });
    for (let i = 0; i < remainder; i++) bits.push(0);
    return bits;
  }

  function qrMatrix(text) {
    const bytes = [...new TextEncoder().encode(String(text || ""))];
    if (!bytes.length) return null;
    let version = 0;
    for (let v = 1; v <= 10; v++) {
      const capacity = QR_TABLE[v - 1][2].reduce((s, [n, d]) => s + n * d, 0);
      const needed = 4 + (v >= 10 ? 16 : 8) + bytes.length * 8;
      if (needed <= capacity * 8) { version = v; break; }
    }
    if (!version) return null;
    const size = version * 4 + 17;
    const matrix = Array.from({ length: size }, () => new Array(size).fill(null));
    const set = (x, y, value) => {
      if (x >= 0 && x < size && y >= 0 && y < size) matrix[y][x] = value;
    };
    const finder = (x0, y0) => {
      for (let dy = -1; dy <= 7; dy++)
        for (let dx = -1; dx <= 7; dx++) {
          const ring = dx === -1 || dx === 7 || dy === -1 || dy === 7;
          const border = dx === 0 || dx === 6 || dy === 0 || dy === 6;
          const core = dx >= 2 && dx <= 4 && dy >= 2 && dy <= 4;
          set(x0 + dx, y0 + dy, ring ? 0 : border || core ? 1 : 0);
        }
    };
    finder(0, 0); finder(size - 7, 0); finder(0, size - 7);
    for (let i = 8; i < size - 8; i++) {
      set(i, 6, i % 2 === 0 ? 1 : 0);
      set(6, i, i % 2 === 0 ? 1 : 0);
    }
    for (const cy of QR_ALIGN[version - 1])
      for (const cx of QR_ALIGN[version - 1]) {
        if (matrix[cy][cx] !== null) continue;
        for (let dy = -2; dy <= 2; dy++)
          for (let dx = -2; dx <= 2; dx++)
            set(cx + dx, cy + dy,
              Math.max(Math.abs(dx), Math.abs(dy)) === 1 ? 0 : 1);
      }
    set(8, size - 8, 1); // modulo scuro
    // Riserva aree formato/versione.
    for (let i = 0; i < 9; i++) {
      if (matrix[8][i] === null) matrix[8][i] = 0;
      if (matrix[i][8] === null) matrix[i][8] = 0;
    }
    for (let i = 0; i < 8; i++) {
      if (matrix[8][size - 1 - i] === null) matrix[8][size - 1 - i] = 0;
      if (matrix[size - 1 - i][8] === null) matrix[size - 1 - i][8] = 0;
    }
    if (version >= 7)
      for (let i = 0; i < 6; i++)
        for (let j = 0; j < 3; j++) {
          matrix[i][size - 11 + j] = 0;
          matrix[size - 11 + j][i] = 0;
        }
    // Dati a zigzag dal basso a destra, maschera 0: (riga+colonna) pari.
    const bits = qrFinalBits(bytes, version);
    let bitIndex = 0, upward = true;
    for (let x = size - 1; x > 0; x -= 2) {
      if (x === 6) x = 5;
      for (let n = 0; n < size; n++) {
        const y = upward ? size - 1 - n : n;
        for (const xx of [x, x - 1]) {
          if (matrix[y][xx] !== null) continue;
          let bit = bitIndex < bits.length ? bits[bitIndex++] : 0;
          if ((xx + y) % 2 === 0) bit ^= 1;
          matrix[y][xx] = bit;
        }
      }
      upward = !upward;
    }
    // Informazioni formato: ECC M = 00, maschera 0, BCH + maschera nota.
    const formatData = 0b00000;
    let rem = formatData;
    for (let i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >> 9) * 0x537);
    const formatBits = ((formatData << 10) | rem) ^ 0x5412;
    const formatBit = i => (formatBits >> i) & 1;
    for (let i = 0; i <= 5; i++) matrix[8][i] = formatBit(i);
    matrix[8][7] = formatBit(6);
    matrix[8][8] = formatBit(7);
    matrix[7][8] = formatBit(8);
    for (let i = 9; i < 15; i++) matrix[14 - i][8] = formatBit(i);
    for (let i = 0; i < 8; i++) matrix[8][size - 1 - i] = formatBit(i);
    for (let i = 8; i < 15; i++) matrix[size - 15 + i][8] = formatBit(i);
    matrix[size - 8][8] = 1;
    if (version >= 7) {
      let vRem = version;
      for (let i = 0; i < 12; i++)
        vRem = (vRem << 1) ^ ((vRem >> 11) * 0x1f25);
      const versionBits = (version << 12) | vRem;
      for (let i = 0; i < 18; i++) {
        const bit = (versionBits >> i) & 1;
        matrix[Math.floor(i / 3)][size - 11 + (i % 3)] = bit;
        matrix[size - 11 + (i % 3)][Math.floor(i / 3)] = bit;
      }
    }
    return { version, size, matrix };
  }

  function qrSvg(text, px) {
    const qr = qrMatrix(text);
    if (!qr) return null;
    const quiet = 4, total = qr.size + quiet * 2;
    let rects = "";
    qr.matrix.forEach((row, y) => row.forEach((bit, x) => {
      if (bit) rects += `<rect x="${x + quiet}" y="${y + quiet}" width="1" height="1"/>`;
    }));
    const size = px || 220;
    return {
      version: qr.version,
      svg: `<svg viewBox="0 0 ${total} ${total}" role="img" aria-label="QR" ` +
        `style="width:${size}px;height:${size}px;max-width:100%;display:block;` +
        `margin:0 auto;background:#fff"><g fill="#111">${rects}</g></svg>`,
    };
  }

class HabixConfirmPanel extends HTMLElement {
  constructor() {
    super();
    this.attachShadow({ mode: "open" });
    this._status = null;
    this._view = "loading";
    this._error = "";
    this._toast = "";
    this._toastTimer = null;
    this._pair = null; // {code, expiresAt, knownIds}
    this._pairPoll = null;
    this._countTick = null;
    this._revokeDevice = null;
    this._renamingId = null;
    this._busy = false;
  }
  connectedCallback() { this._render(); }
  disconnectedCallback() { this._stopPairTimers(); }
  set hass(hass) {
    this._hass = hass;
    this._syncMenu();
    if (!this._status && !this._loading) this._load();
  }
  set panel(panel) { this._panel = panel; }
  set narrow(narrow) { this._narrow = narrow; this._syncMenu(); }
  _isNarrow() {
    if (this._narrow !== undefined && this._narrow !== null)
      return Boolean(this._narrow);
    return window.matchMedia("(max-width: 870px)").matches;
  }
  _syncMenu() {
    const btn = this.shadowRoot?.querySelector("ha-menu-button");
    if (btn) { btn.hass = this._hass; btn.narrow = this._isNarrow(); }
  }
  async _ws(type, data = {}) {
    return this._hass.callWS({ type: `habix_confirm/${type}`, ...data });
  }
  _devices() { return this._status?.devices || []; }
  _say(text) {
    this._toast = text;
    this._render();
    clearTimeout(this._toastTimer);
    this._toastTimer = setTimeout(() => {
      this._toast = "";
      this._render();
    }, 3400);
  }
  async _load() {
    this._loading = true;
    this._render();
    try {
      this._status = await Promise.race([
        this._ws("status"),
        new Promise((_, reject) => setTimeout(
          () => reject(new Error("Timeout caricamento pannello (15 s)")), 15000)),
      ]);
      this._error = "";
      if (this._view === "loading" || this._view === "error")
        this._view = this._devices().length ? "active" : "activate";
    } catch (e) {
      this._error = e?.message || "Errore di caricamento";
      this._view = "error";
    }
    this._loading = false;
    this._render();
  }
  async _refresh() {
    this._status = await this._ws("status");
  }

  // ---------------------------------------------------------- abbinamento
  async _startPairing(purpose = "pair", deviceId = null) {
    const knownIds = new Set(this._devices().map((d) => d.device_id));
    const knownMethods = new Map(this._devices().map(
      (d) => [d.device_id, (d.auth_methods || []).join(",")]));
    const { code, expires_in } = await this._ws("pairing_code");
    this._pair = {
      code,
      expiresAt: Date.now() + (expires_in || 600) * 1000,
      knownIds,
      knownMethods,
      purpose,
      deviceId,
    };
    this._view = "pair";
    this._render();
    this._startPairTimers();
  }
  _stopPairTimers() {
    clearInterval(this._pairPoll);
    clearInterval(this._countTick);
    this._pairPoll = null;
    this._countTick = null;
  }
  _startPairTimers() {
    this._stopPairTimers();
    // Countdown: aggiorna solo il testo, senza ridisegnare.
    this._countTick = setInterval(() => {
      const el = this.shadowRoot?.querySelector("#pair-countdown");
      if (!el || !this._pair) return;
      const sec = Math.max(
        0, Math.ceil((this._pair.expiresAt - Date.now()) / 1000));
      el.textContent =
        `${String(Math.floor(sec / 60)).padStart(2, "0")}:` +
        `${String(sec % 60).padStart(2, "0")}`;
      if (sec === 0) {
        const pill = this.shadowRoot.querySelector("#pair-pill");
        if (pill) {
          pill.className = "pill pill-grey";
          pill.textContent = "Codice scaduto — generane uno nuovo";
        }
        clearInterval(this._countTick);
      }
    }, 500);
    // In attesa del telefono: appena abbinato, si passa allo stato.
    this._pairPoll = setInterval(async () => {
      if (this._view !== "pair" || !this._pair) {
        this._stopPairTimers();
        return;
      }
      try {
        await this._refresh();
      } catch (_) { return; }
      if (this._pair.purpose === "activate") {
        const changed = this._devices().find((d) =>
          d.device_id === this._pair.deviceId &&
          (d.auth_methods || []).join(",") !==
            this._pair.knownMethods.get(d.device_id));
        if (changed) {
          this._stopPairTimers();
          this._pair = null;
          this._view = "active";
          this._say(`Metodo aggiornato: ${this._methodLabel(changed)}`);
        }
        return;
      }
      const fresh = this._devices().find(
        (d) => !this._pair.knownIds.has(d.device_id));
      if (fresh) {
        this._stopPairTimers();
        this._pair = null;
        this._view = "active";
        this._say(`Telefono abbinato: ${fresh.device_name}`);
      }
    }, 3000);
  }
  _leavePairing() {
    this._stopPairTimers();
    this._pair = null;
    this._view = this._devices().length ? "active" : "activate";
  }

  _methodLabel(device) {
    const methods = device.auth_methods || ["biometric"];
    if (methods.includes("device_credential"))
      return "PIN del telefono";
    return "Impronta";
  }
  _methodNote(device) {
    const methods = device.auth_methods || ["biometric"];
    if (methods.includes("device_credential"))
      return "Conferma con PIN, segno o password del telefono. " +
        "Se registri un'impronta, genera un codice qui e attiva " +
        "l'impronta nell'app: il PIN verrà sostituito.";
    return "Conferma solo con impronta. Se questo telefono non ha " +
      "impronta disponibile ma ha PIN/segno/password, genera un " +
      "codice qui e attiva il PIN nell'app: la chiave impronta " +
      "verrà sostituita, mai in silenzio.";
  }

  // ------------------------------------------------- prova identità
  async _test(deviceId) {
    const { challenge_id } = await this._ws(
      "test", deviceId ? { device_id: deviceId } : {});
    // Come Key Vault: Habix Confirm si apre da sola sopra HA (URI
    // intent, gli scheme grezzi non vanno nella WebView Companion),
    // prompt automatico, a conferma/annullamento si chiude e torna qui.
    const isAndroid = /Android/i.test(navigator.userAgent || "");
    if (isAndroid && challenge_id) {
      this._say("Apro Habix Confirm: conferma la tua identità");
      window.location.href =
        `intent://challenge/${challenge_id}` +
        "#Intent;scheme=habixconfirm;package=it.habix.confirm;end";
    } else {
      this._say("Apri Habix Confirm sul telefono e conferma la " +
        "tua identità");
    }
    const deadline = Date.now() + 95000;
    while (Date.now() < deadline) {
      await new Promise((resolve) => {
        const timer = setTimeout(resolve, 1500);
        const onVis = () => {
          if (!document.hidden) {
            clearTimeout(timer);
            document.removeEventListener("visibilitychange", onVis);
            resolve();
          }
        };
        document.addEventListener("visibilitychange", onVis);
      });
      const { state, auth_method } = await this._ws(
        "test_result", { challenge_id });
      if (state === "approved") {
        await this._refresh();
        this._say(auth_method === "device_credential"
          ? "PIN riconosciuto: tutto funziona"
          : "Impronta riconosciuta: tutto funziona");
        return;
      }
      if (state === "denied")
        throw new Error("Prova annullata sul telefono");
      if (state === "expired") break;
    }
    throw new Error("Tempo scaduto: riprova");
  }

  async _rename(deviceId) {
    const input = this.shadowRoot.querySelector("#rename-input");
    const name = (input?.value || "").trim();
    if (!name) throw new Error("Scrivi il nuovo nome del telefono");
    const { devices } = await this._ws(
      "rename", { device_id: deviceId, name });
    this._status.devices = devices;
    this._renamingId = null;
    this._say(`Telefono rinominato in «${name}»`);
  }
  async _revoke(device) {
    const { devices } = await this._ws(
      "revoke", { device_id: device.device_id });
    this._status.devices = devices;
    this._revokeDevice = null;
    this._renamingId = null;
    this._view = devices.length ? "manage" : "activate";
    this._say("Telefono revocato: non può più confermare");
  }

  async _action(el) {
    const act = el.dataset.act;
    const deviceId = el.dataset.device || null;
    if (this._busy && act !== "revoke-cancel") return;
    this._busy = true;
    try {
      this._error = "";
      if (act === "retry") { this._view = "loading"; this._render();
        await this._load(); }
      else if (act === "pair") await this._startPairing();
      else if (act === "activate-method")
        await this._startPairing("activate", deviceId);
      else if (act === "pair-new")
        await this._startPairing(this._pair?.purpose || "pair",
          this._pair?.deviceId || null);
      else if (act === "pair-back") { this._leavePairing(); this._render(); }
      else if (act === "manage") { this._view = "manage"; this._render(); }
      else if (act === "active") { this._view = "active"; this._render(); }
      else if (act === "home-save") await this._saveHome();
      else if (act === "test") await this._test(deviceId);
      else if (act === "rename-start") {
        this._renamingId = deviceId; this._render();
        const input = this.shadowRoot.querySelector("#rename-input");
        if (input) { input.focus(); input.select(); }
      }
      else if (act === "rename-cancel") {
        this._renamingId = null; this._render();
      }
      else if (act === "rename-save") await this._rename(deviceId);
      else if (act === "revoke-start") {
        this._toast = "";
        clearTimeout(this._toastTimer);
        this._revokeDevice = this._devices().find(
          (d) => d.device_id === deviceId) || null;
        this._render();
      }
      else if (act === "revoke-cancel") {
        this._revokeDevice = null; this._render();
      }
      else if (act === "revoke-confirm" && this._revokeDevice)
        await this._revoke(this._revokeDevice);
    } catch (e) {
      this._error = e?.message || String(e);
      this._render();
    } finally {
      this._busy = false;
    }
  }

  // ---------------------------------------------------------- viste
  _dateText(ts) {
    if (!ts) return "—";
    return new Date(ts * 1000).toLocaleDateString("it-IT",
      { day: "2-digit", month: "2-digit", year: "numeric" });
  }
  _lastText(device) {
    if (!device.last_confirmed_at) return "Mai finora";
    const when = new Date(device.last_confirmed_at * 1000);
    const today = new Date();
    const day = when.toDateString() === today.toDateString()
      ? "Oggi"
      : when.toLocaleDateString("it-IT",
          { day: "numeric", month: "long" });
    const time = when.toLocaleTimeString("it-IT",
      { hour: "2-digit", minute: "2-digit" });
    const method = device.last_auth_method === "device_credential"
      ? " · PIN telefono"
      : device.last_auth_method === "biometric" ? " · impronta" : "";
    return `${day} ${time}` +
      (device.last_action ? ` · ${device.last_action}` : "") + method;
  }
  _downloadBtn(label) {
    const url = this._status?.apk_url || "";
    const version = this._status?.app_version || "";
    return `<a class="btn grad" href="${esc(url)}" rel="noopener">
      ${DOWNLOAD_SVG}${esc(label)}${version ? ` · v${esc(version)}` : ""}
      </a>`;
  }
  _activateHtml() {
    return `
      <div class="hero">
        <div class="hero-print">${printSvg(58, "#CFE6EE", 1.45)}</div>
        <h2>Conferma la tua identità</h2>
        <p>Sblocca <b>Key Vault</b> e conferma le azioni importanti
        con l'impronta oppure, se il telefono non ce l'ha, con il
        suo PIN/segno/password.</p>
      </div>
      <div class="card">
        <h3>Attivala in 3 passi</h3>
        <div class="steps">
          <div class="step"><span class="step-n">1</span><div>
            <h4>Scarica l'app</h4>
            <p>Habix Confirm per Android, direttamente da qui.</p>
          </div></div>
          <div class="step"><span class="step-n">2</span><div>
            <h4>Installala</h4>
            <p>Android chiederà conferma perché non viene dal Play
            Store: tocca <b>Installa comunque</b>.</p>
          </div></div>
          <div class="step"><span class="step-n">3</span><div>
            <h4>Abbina il telefono</h4>
            <p>Con il codice generato qui, da solo: non serve chiedere
            all'amministratore.</p>
          </div></div>
        </div>
      </div>
      <div class="stack">
        ${this._downloadBtn("Scarica app Android")}
        <button class="btn secondary" data-act="pair">
          Ho installato l'app → Abbina telefono</button>
      </div>
      ${this._homeHtml()}
      <p class="note">Sei su computer? Apri questa pagina dal telefono,
      oppure inquadra il codice QR nella schermata di abbinamento.</p>`;
  }
  _pairHtml() {
    const pair = this._pair;
    const code = pair ? pair.code : "------";
    const pretty = `${code.slice(0, 3)} ${code.slice(3)}`;
    const sec = pair
      ? Math.max(0, Math.ceil((pair.expiresAt - Date.now()) / 1000)) : 0;
    const countdown =
      `${String(Math.floor(sec / 60)).padStart(2, "0")}:` +
      `${String(sec % 60).padStart(2, "0")}`;
    const qr = this._status?.apk_url
      ? qrSvg(this._status.apk_url, 104) : null;
    return `
      <div class="card code-card">
        <span class="pill pill-amber" id="pair-pill">
          <span class="pulse-dot"></span>In attesa del telefono…</span>
        <p class="muted">${pair?.purpose === "activate"
          ? "Apri Habix Confirm sul telefono già abbinato, nella " +
            "sezione Conferma identità inserisci questo codice e " +
            "tocca Attiva:"
          : "Apri Habix Confirm sul telefono e inserisci questo " +
            "codice:"}</p>
        <div class="code">${esc(pretty)}</div>
        <div class="countdown">Scade tra
          <span class="t" id="pair-countdown">${countdown}</span></div>
        <button class="btn ghost" data-act="pair-new">
          Genera nuovo codice</button>
      </div>
      <div class="card">
        <div class="qr-row">
          ${qr ? `<div class="qr">${qr.svg}</div>` : ""}
          <div class="grow">
            <h3>Non hai ancora l'app?</h3>
            <p class="muted">Inquadra il QR con il telefono oppure
            scaricala da qui.</p>
            ${this._downloadBtn("Scarica app Android")}
          </div>
        </div>
      </div>
      <p class="note">Il codice vale una sola volta e solo per il tuo
      utente: il telefono abbinato potrà confermare solo per te.</p>
      <button class="btn ghost" data-act="pair-back">Indietro</button>`;
  }
  _deviceCardHtml(device) {
    return `
      <div class="card">
        <div class="phone-head">
          <div class="phone-ico">${PHONE_SVG}</div>
          <div class="grow">
            <h3>${esc(device.device_name)}</h3>
            <span class="pill pill-green">${CHECK_SVG}Attivo</span>
          </div>
        </div>
        <div class="kvs">
          <div class="kv"><span class="k">Abbinato il</span>
            <span class="v">${this._dateText(device.created_at)}</span></div>
          <div class="kv"><span class="k">Ultima conferma</span>
            <span class="v">${esc(this._lastText(device))}</span></div>
          <div class="kv"><span class="k">Metodo consentito</span>
            <span class="v">${esc(this._methodLabel(device))}</span></div>
          <div class="kv"><span class="k">App</span>
            <span class="v">aggiornamenti dentro l'app</span></div>
        </div>
        <p class="muted">${esc(this._methodNote(device))}</p>
        <button class="btn ghost" data-act="activate-method"
          data-device="${esc(device.device_id)}">
          Genera codice per cambiare metodo</button>
        <button class="btn secondary" data-act="test"
          data-device="${esc(device.device_id)}">
          ${printSvg(20, "#fff", 1.8)}Prova conferma ora</button>
      </div>`;
  }
  _homeHtml() {
    const home = this._status?.home;
    if (!home?.is_admin) return "";
    const draft = this._homeDraft || {};
    const options = (candidates, current) => {
      const list = [...(candidates || [])];
      if (current && !list.some((c) => c.entity_id === current))
        list.unshift({ entity_id: current, name: current });
      return `<option value="">Non configurato</option>` +
        list.map((c) => `<option value="${esc(c.entity_id)}"` +
          `${c.entity_id === current ? " selected" : ""}>` +
          `${esc(c.name)}</option>`).join("");
    };
    const multiOptions = (candidates, current) => {
      const selected = new Set(current || []);
      const list = [...(candidates || [])];
      for (const entityId of selected)
        if (!list.some((c) => c.entity_id === entityId))
          list.unshift({ entity_id: entityId, name: entityId });
      return list.map((c) => `<option value="${esc(c.entity_id)}"` +
        `${selected.has(c.entity_id) ? " selected" : ""}>` +
        `${esc(c.name)}</option>`).join("");
    };
    const pick = (key) => key in draft ? draft[key] : home[key] || "";
    const temperatures = "temperature_entities" in draft
      ? draft.temperature_entities
      : home.temperature_entities || [];
    return `
      <div class="card">
        <h3>Widget Casa e Android Auto</h3>
        <p class="muted">Allarme e basculante nel widget «Casa a colpo
        d'occhio»; in Android Auto anche consumo, cancelletto e
        temperature. Senza scelta l'elemento non viene mostrato.
        Le luci accese sono contate da sole.</p>
        <label class="field">Allarme
          <select id="home-alarm">${options(
            home.alarm_candidates, pick("alarm_entity"))}</select></label>
        <label class="field">Basculante / garage
          <select id="home-garage">${options(
            home.garage_candidates,
            pick("garage_cover_entity"))}</select></label>
        <label class="field">Consumo istantaneo (auto)
          <select id="home-power">${options(
            home.power_candidates, pick("power_entity"))}</select></label>
        <label class="field">Cancelletto (auto)
          <select id="home-gate">${options(
            home.gate_candidates,
            pick("gate_lock_entity"))}</select></label>
        <label class="field">Temperature (auto, scelta multipla)
          <select id="home-temperatures" multiple size="5">${multiOptions(
            home.temperature_candidates, temperatures)}</select></label>
        <button class="btn secondary" data-act="home-save">
          Salva entità Casa</button>
      </div>`;
  }
  async _saveHome() {
    const value = (id) =>
      this.shadowRoot.querySelector(id)?.value || "";
    const temperatures = [...(this.shadowRoot.querySelector(
      "#home-temperatures")?.selectedOptions || [])]
      .map((option) => option.value);
    const draft = {
      alarm_entity: value("#home-alarm"),
      garage_cover_entity: value("#home-garage"),
      power_entity: value("#home-power"),
      gate_lock_entity: value("#home-gate"),
      temperature_entities: temperatures,
    };
    // Bozza conservata: un errore non cancella le scelte fatte.
    this._homeDraft = draft;
    const { home } = await this._ws("set_home_entities", {
      alarm_entity: draft.alarm_entity || null,
      garage_cover_entity: draft.garage_cover_entity || null,
      power_entity: draft.power_entity || null,
      gate_lock_entity: draft.gate_lock_entity || null,
      temperature_entities: draft.temperature_entities,
    });
    this._status.home = home;
    this._homeDraft = null;
    this._say("Entità Casa salvate per widget e auto");
  }
  _activeHtml() {
    return `
      ${this._devices().map((d) => this._deviceCardHtml(d)).join("")}
      <div class="btn-row">
        <button class="btn ghost" data-act="pair">+ Altro telefono</button>
        <button class="btn ghost" data-act="manage">Gestisci</button>
      </div>
      <div class="card">
        <h3>Come funziona</h3>
        <ul class="how">
          <li><span class="ic">${printSvg(16, "#6FA8BB", 2)}</span>
            Quando serve una conferma, la richiesta compare sopra la
            pagina di Home Assistant: impronta, oppure PIN del
            telefono se l'impronta non è disponibile.</li>
          <li><span class="ic">${CHECK_SVG}</span>
            Confermi o annulli e torni subito alla pagina, senza
            aprire altre app.</li>
        </ul>
      </div>
      ${this._homeHtml()}
      <p class="note">Gli aggiornamenti dell'app arrivano dentro
      Habix Confirm: quando ce n'è uno nuovo, te lo propone lei.
      ${this._status?.app_version
        ? `Versione disponibile: v${esc(this._status.app_version)}.`
        : ""}</p>`;
  }
  _manageHtml() {
    const rows = this._devices().map((device) => {
      const renaming = this._renamingId === device.device_id;
      return `
      <div class="card dev">
        <div class="phone-head">
          <div class="phone-ico">${PHONE_SVG}</div>
          <div class="grow">
            <h3>${esc(device.device_name)}</h3>
            <span class="pill pill-green">${CHECK_SVG}Attivo ·
              ${esc(this._methodLabel(device))} · abbinato il
              ${this._dateText(device.created_at)}</span>
          </div>
        </div>
        ${renaming ? `
          <label class="field">Nuovo nome
            <input id="rename-input" type="text" maxlength="60"
              value="${esc(device.device_name)}"></label>
          <div class="btn-row">
            <button class="btn secondary" data-act="rename-save"
              data-device="${esc(device.device_id)}">Salva nome</button>
            <button class="btn ghost" data-act="rename-cancel">
              Annulla</button>
          </div>` : `
          <div class="btn-row">
            <button class="btn ghost" data-act="rename-start"
              data-device="${esc(device.device_id)}">Rinomina</button>
            <button class="btn red" data-act="revoke-start"
              data-device="${esc(device.device_id)}">Revoca</button>
          </div>`}
      </div>`;
    }).join("");
    return `
      <h2 class="section-title">I tuoi telefoni</h2>
      ${rows}
      <button class="btn grad" data-act="pair">
        + Abbina un altro telefono</button>
      <div class="warn-note">Telefono perso o rubato?
        <b>Revocalo subito</b> da qui: non potrà più confermare
        nulla per te.</div>
      <button class="btn ghost" data-act="active">Indietro</button>`;
  }
  _revokeSheetHtml() {
    const device = this._revokeDevice;
    if (!device) return "";
    return `
      <div class="overlay" data-act="revoke-cancel">
        <div class="sheet" role="dialog" aria-modal="true">
          <div class="grab"></div>
          <div class="danger-ico">${PHONE_SVG}</div>
          <h2>Revocare ${esc(device.device_name)}?</h2>
          <p>Questo telefono <b>non potrà più confermare</b> la tua
          identità. Key Vault e allarme torneranno a chiederti il
          codice, finché non abbini di nuovo un telefono.</p>
          <div class="stack">
            <button class="btn red-solid" data-act="revoke-confirm">
              Sì, revoca subito</button>
            <button class="btn ghost" data-act="revoke-cancel">
              Annulla</button>
          </div>
        </div>
      </div>`;
  }

  _render() {
    const root = this.shadowRoot;
    // Conserva quanto già digitato (rinomina) a ogni ridisegno.
    const typed = new Map();
    root.querySelectorAll("input[id],select[id]").forEach((field) =>
      typed.set(field.id, field.value));
    let body = "";
    if (this._view === "loading")
      body = `<div class="center">
        <div class="hero-print">${printSvg(58, "#CFE6EE", 1.45)}</div>
        <p class="muted">Caricamento…</p></div>`;
    else if (this._view === "error")
      body = `<div class="card"><h3>Qualcosa non va</h3>
        <p class="muted">${esc(this._error)}</p>
        <button class="btn grad" data-act="retry">Riprova</button></div>`;
    else if (this._view === "activate") body = this._activateHtml();
    else if (this._view === "pair") body = this._pairHtml();
    else if (this._view === "manage") body = this._manageHtml();
    else body = this._activeHtml();
    const name = this._status?.user_name || this._hass?.user?.name || "";
    root.innerHTML = `<style>${HabixConfirmPanel._css()}</style>
      <div class="wrap">
        <header>
          <ha-menu-button></ha-menu-button>
          <div class="logo">${printSvg(26, "#fff")}</div>
          <div class="brand"><b>Habix Confirm</b>
            <small>Impronta o PIN telefono${name
              ? ` · ${esc(name)}` : ""}</small></div>
        </header>
        ${this._error && this._view !== "error"
          ? `<div class="error">${esc(this._error)}</div>` : ""}
        <main>${body}</main>
        ${this._revokeSheetHtml()}
        ${this._toast
          ? `<div class="toast">${CHECK_SVG}${esc(this._toast)}</div>`
          : ""}
      </div>`;
    typed.forEach((value, id) => {
      const field = root.querySelector(`#${CSS.escape(id)}`);
      if (field) field.value = value;
    });
    this._syncMenu();
    root.querySelectorAll("[data-act]").forEach((el) =>
      el.addEventListener("click", (event) => {
        // Tocco sullo sfondo della modale revoca: chiude; tocchi
        // dentro la scheda no (hanno i loro pulsanti).
        if (el.classList.contains("overlay") &&
            event.target !== el) return;
        this._action(el);
      }));
    const rename = root.querySelector("#rename-input");
    if (rename) rename.addEventListener("keydown", (event) => {
      if (event.key === "Enter") {
        event.preventDefault();
        this._action({ dataset: {
          act: "rename-save", device: this._renamingId } });
      }
    });
  }

  static _css() {
    return `
    *{box-sizing:border-box}
    :host{display:block;min-height:100%;color-scheme:dark;
      background:#101112;color:#F5F5F5;
      font-family:Inter,system-ui,-apple-system,"Segoe UI",Roboto,
        var(--paper-font-body1_-_font-family,sans-serif)}
    .wrap{max-width:760px;margin:auto;padding:16px 16px 44px;
      position:relative}
    header{display:flex;align-items:center;gap:10px;margin-bottom:10px}
    ha-menu-button{color:#fff;flex:none}
    .logo{width:44px;height:44px;flex:none;border-radius:13px;
      background:linear-gradient(120deg,#1F4E5F,#2F4F74 55%,#4B3F6E);
      display:grid;place-items:center}
    .brand{min-width:0;flex:1}
    .brand b{font-size:21px;display:block;white-space:nowrap;
      overflow:hidden;text-overflow:ellipsis}
    .brand small{color:#A8ADB3;font-size:12.5px;display:block}
    main{display:flex;flex-direction:column;gap:14px}
    .card{background:#1B1C1E;border:1px solid rgba(255,255,255,.09);
      border-radius:18px;padding:18px}
    .card h3{margin:0 0 6px;font-size:17px}
    .muted{color:#A8ADB3;font-size:14.5px;line-height:1.55;margin:6px 0}
    .note{color:#A8ADB3;font-size:13.5px;line-height:1.55;margin:0 4px}
    .stack{display:flex;flex-direction:column;gap:10px}
    .btn{display:flex;align-items:center;justify-content:center;gap:9px;
      width:100%;border:0;border-radius:14px;padding:14px 16px;
      font:inherit;font-size:15.5px;font-weight:700;color:#fff;
      cursor:pointer;text-decoration:none;text-align:center}
    .btn:active{transform:scale(.985)}
    .btn.grad{background:linear-gradient(120deg,#1F4E5F,#2F4F74 55%,#4B3F6E);color:#fff}
    .btn.secondary{background:#232527;border:1px solid rgba(255,255,255,.09);
      color:#F5F5F5}
    .btn.ghost{background:#232527;
      border:1px solid rgba(255,255,255,.09);color:#F5F5F5;
      font-weight:500;box-shadow:none}
    .btn.red{background:rgba(248,113,113,.14);
      border:1px solid rgba(248,113,113,.35);color:#FCA5A5;box-shadow:none}
    .btn.red-solid{background:rgba(248,113,113,.14);color:#FCA5A5;
      border:1px solid rgba(248,113,113,.55)}
    .card .btn{margin-top:14px}
    .btn-row{display:flex;gap:10px}
    .btn-row .btn{flex:1;margin-top:0}
    .dev .btn-row{margin-top:14px}
    .pill{display:inline-flex;align-items:center;gap:7px;
      border-radius:999px;padding:5px 12px;font-size:13px;font-weight:700}
    .pill-green{background:rgba(52,211,153,.14);color:#6EE7B7;
      border:1px solid rgba(52,211,153,.35)}
    .pill-amber{background:rgba(251,191,36,.14);color:#FCD34D;
      border:1px solid rgba(251,191,36,.35)}
    .pill-grey{background:#232527;color:#A8ADB3;
      border:1px solid rgba(255,255,255,.09)}
    .pulse-dot{width:8px;height:8px;border-radius:50%;background:#FBBF24;
      animation:pulse 1.3s ease-in-out infinite}
    @keyframes pulse{0%,100%{opacity:1;transform:scale(1)}
      50%{opacity:.35;transform:scale(.75)}}
    .hero{text-align:center;padding:10px 6px 2px}
    .hero-print{width:104px;height:104px;margin:2px auto 14px;
      border-radius:30px;
      background:linear-gradient(145deg,rgba(31,78,95,.45),
        rgba(75,63,110,.4));
      border:1px solid rgba(111,168,187,.5);display:flex;
      align-items:center;justify-content:center}
    .hero h2{font-size:25px;font-weight:900;margin:0 0 8px}
    .hero p{margin:0 auto;max-width:380px;color:#A8ADB3;font-size:15px;
      line-height:1.55}
    .hero p b{color:#fff}
    .center{text-align:center;padding-top:30px}
    .center .hero-print{margin-bottom:10px}
    .steps{display:flex;flex-direction:column;gap:14px;margin-top:14px}
    .step{display:flex;gap:13px;align-items:flex-start}
    .step-n{flex:0 0 auto;width:30px;height:30px;border-radius:50%;
      display:flex;align-items:center;justify-content:center;
      font-weight:900;font-size:15px;color:#111;background:#F5F5F5}
    .step h4{margin:3px 0 3px;font-size:15.5px}
    .step p{margin:0;color:#A8ADB3;font-size:14px;line-height:1.5}
    .step p b{color:#fff}
    .code-card{text-align:center;padding:22px 18px}
    .code{font-family:ui-monospace,Menlo,monospace;font-size:52px;
      font-weight:700;letter-spacing:6px;margin:10px 0 6px;color:#F5F5F5}
    .countdown{display:flex;align-items:center;justify-content:center;
      gap:7px;color:#FBBF24;font-weight:700;font-size:15px}
    .countdown .t{font-family:ui-monospace,Menlo,monospace}
    .qr-row{display:flex;gap:16px;align-items:center}
    .qr{flex:0 0 auto;width:120px;height:120px;background:#fff;
      border-radius:14px;padding:8px;display:grid;place-items:center}
    .qr svg{width:104px !important;height:104px !important}
    .grow{flex:1;min-width:0}
    .phone-head{display:flex;align-items:center;gap:14px}
    .phone-ico{flex:0 0 auto;width:54px;height:54px;border-radius:16px;
      display:flex;align-items:center;justify-content:center;
      background:#232527;
      border:1px solid rgba(255,255,255,.09);color:#A8ADB3}
    .phone-head h3{margin:0 0 5px;font-size:19px}
    .kvs{margin-top:8px}
    .kv{display:flex;justify-content:space-between;gap:14px;
      padding:11px 0;border-top:1px solid rgba(255,255,255,.09);
      font-size:14.5px}
    .kv:first-child{border-top:0}
    .kv .k{color:#A8ADB3;flex:0 0 auto}
    .kv .v{text-align:right;font-weight:500}
    .how{display:flex;flex-direction:column;gap:12px;margin:12px 0 0;
      padding:0}
    .how li{display:flex;gap:11px;align-items:flex-start;list-style:none;
      font-size:14.5px;color:#A8ADB3;line-height:1.5}
    .how .ic{flex:0 0 auto;width:30px;height:30px;border-radius:10px;
      background:#232527;
      border:1px solid rgba(255,255,255,.09);color:#6FA8BB;
      display:flex;align-items:center;justify-content:center}
    .section-title{font-size:19px;margin:2px 2px 0}
    .field{display:block;font-size:12px;letter-spacing:.06em;
      text-transform:uppercase;color:#7D838A;font-weight:800;
      margin-top:16px}
    .field input,.field select{width:100%;background:#141516;
      border:1px solid rgba(255,255,255,.09);color:#F5F5F5;border-radius:12px;
      padding:11px 12px;font:inherit;font-size:15px;margin-top:6px;
      text-transform:none;letter-spacing:normal;font-weight:400}
    .field input:focus,.field select:focus{outline:none;border-color:#4A7D8F}
    .warn-note{background:rgba(251,191,36,.07);
      border:1px solid rgba(251,191,36,.35);border-radius:16px;
      padding:14px 16px;font-size:14px;line-height:1.5;color:#FDE68A}
    .error{background:rgba(248,113,113,.14);
      border:1px solid rgba(248,113,113,.35);
      color:#FCA5A5;border-radius:14px;padding:12px 14px;margin-bottom:14px}
    .overlay{position:fixed;inset:0;background:rgba(0,0,0,.55);
      display:flex;align-items:flex-end;z-index:30}
    .sheet{width:100%;max-width:760px;margin:0 auto;
      background:#1B1C1E;
      border-top:1px solid rgba(255,255,255,.09);
      border-radius:18px 18px 0 0;padding:12px 20px 24px;
      box-shadow:0 -24px 60px rgba(0,0,0,.55)}
    .grab{width:44px;height:5px;border-radius:99px;
      background:rgba(255,255,255,.28);margin:2px auto 16px}
    .danger-ico{width:56px;height:56px;border-radius:18px;
      background:rgba(248,113,113,.14);
      border:1px solid rgba(248,113,113,.35);color:#FCA5A5;
      display:flex;align-items:center;justify-content:center;
      margin-bottom:13px}
    .sheet h2{margin:0 0 8px;font-size:20px}
    .sheet p{margin:0 0 18px;color:#A8ADB3;font-size:14.5px;
      line-height:1.55}
    .sheet p b{color:#fff}
    .toast{position:fixed;left:50%;bottom:24px;
      transform:translateX(-50%);display:flex;align-items:center;
      gap:9px;background:#F5F5F5;
      color:#111;
      padding:13px 18px;border-radius:999px;font-weight:700;
      max-width:92vw;text-align:center;z-index:40;
      box-shadow:0 18px 44px rgba(0,0,0,.55)}
    @media(max-width:560px){
      .wrap{padding:12px 12px 40px}
      .brand b{font-size:19px}
      .code{font-size:44px;letter-spacing:4px}
      .qr-row{flex-direction:column;text-align:center}
      .qr-row .grow{width:100%}
    }`;
  }
}
// Mai schermata nera: un errore di rendering diventa messaggio visibile.
const _confirmRender = HabixConfirmPanel.prototype._render;
HabixConfirmPanel.prototype._render = function () {
  try { _confirmRender.call(this); }
  catch (e) {
    this.shadowRoot.innerHTML = `<div style="font-family:system-ui,sans-serif;background:#101112;color:#F5F5F5;min-height:100%;padding:24px"><h2>Habix Confirm</h2><p style="color:#F87171">⚠️ Errore caricamento pannello: ${String(e?.message || e).replace(/[<>&"]/g, "")}</p><p>Chiudi e riapri il pannello; se resta, segnala questo messaggio.</p></div>`;
  }
};
const PANEL_TAG = "habix-confirm-panel-0-2-11";
// Alias versioni recenti (incluso 0-1-8, tag rimasto nel JS 0.1.9/0.1.10
// mentre backend registrava 0-1-9/0-1-10: elemento ignoto = nero).
for (const tag of [PANEL_TAG, "habix-confirm-panel-0-2-10", "habix-confirm-panel-0-2-9", "habix-confirm-panel-0-2-8", "habix-confirm-panel-0-2-7", "habix-confirm-panel-0-2-6", "habix-confirm-panel-0-2-5", "habix-confirm-panel-0-2-4", "habix-confirm-panel-0-2-3", "habix-confirm-panel-0-2-2", "habix-confirm-panel-0-2-1",
    "habix-confirm-panel-0-2-0",
    "habix-confirm-panel-0-1-10",
    "habix-confirm-panel-0-1-9", "habix-confirm-panel-0-1-8",
    "habix-confirm-panel-0-1-7", "habix-confirm-panel-0-1-4"]) {
  if (!customElements.get(tag))
    customElements.define(tag, class extends HabixConfirmPanel {});
}
