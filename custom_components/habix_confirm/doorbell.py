"""Backend generico «Habix Citofono» (prototipo FCM, fasi 1-3).

Un citofono qualsiasi già presente in Home Assistant (entità evento
di suonata, camera, snapshot, serratura) diventa una chiamata sul
telefono abbinato Habix Home:

1. l'evento di suonata crea una sessione di chiamata con TTL e manda
   una push FCM data-only ad alta priorità ai telefoni abbinati degli
   utenti autorizzati (token FCM registrati dall'app, persistenti);
2. l'app, autenticata col token del telefono abbinato (stesso
   pairing Habix Confirm), legge lo stato sessione, lo snapshot e
   può aprire (idempotente, con feedback dello stato serratura) o
   rifiutare; esito propagato agli altri telefoni via FCM update;
3. signaling WebRTC inoltrato alla camera HA (config/offer/answer/
   candidate/close) con polling HTTP dei messaggi in arrivo.

Nessun default personale: entità, utenti e credenziali Firebase
arrivano solo dalle opzioni dell'integrazione scelte
dall'amministratore. La credenziale service account (percorso file
consigliato, oppure contenuto JSON nelle opzioni) non viene mai
loggata, restituita all'app o scritta fuori dalle opzioni HA.

Questo modulo non importa Home Assistant a livello di modulo: usa
duck-typing su ``hass`` (states/services/bus/data) e importa le API
camera solo al momento dell'uso, così la logica è testabile fuori
da HA con oggetti finti. Nessuna dipendenza nuova: FCM HTTP v1 con
OAuth2 service account firmato RS256 via ``cryptography`` (già usata
da Habix Confirm) e HTTP via sessione aiohttp di HA.
"""

from __future__ import annotations

import asyncio
import base64
from datetime import datetime, timezone
import hashlib
import inspect
import json
import logging
import re
import time
import types
import uuid
from pathlib import Path
from typing import Any, Callable

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding

from .const import EVENT_DOORBELL_ENDED, EVENT_DOORBELL_RING

_LOGGER = logging.getLogger(__name__)

# ---------------------------------------------------------------- opzioni
OPT_DOORBELL_ENABLED = "doorbell_enabled"
OPT_DOORBELL_EVENT_ENTITY = "doorbell_event_entity"
OPT_DOORBELL_OUTCOME_ENTITY = "doorbell_outcome_entity"
OPT_DOORBELL_ANSWERED_STATES = "doorbell_answered_states"
OPT_DOORBELL_MISSED_STATES = "doorbell_missed_states"
OPT_DOORBELL_CAMERA_ENTITY = "doorbell_camera_entity"
OPT_DOORBELL_SNAPSHOT_ENTITY = "doorbell_snapshot_entity"
OPT_DOORBELL_LOCK_ENTITY = "doorbell_lock_entity"
OPT_DOORBELL_REJECT_SERVICE = "doorbell_reject_service"
OPT_DOORBELL_RING_EVENT_TYPES = "doorbell_ring_event_types"
OPT_DOORBELL_AUTHORIZED_USERS = "doorbell_authorized_users"
OPT_DOORBELL_SESSION_TTL = "doorbell_session_ttl_seconds"
OPT_FIREBASE_PROJECT_ID = "firebase_project_id"
OPT_FIREBASE_SA_PATH = "firebase_service_account_path"
OPT_FIREBASE_SA_JSON = "firebase_service_account_json"
# Solo nel form opzioni: rimuove il JSON salvato (campo vuoto = tieni).
OPT_FIREBASE_SA_JSON_CLEAR = "firebase_service_account_json_clear"

DOORBELL_OPTION_KEYS = (
    OPT_DOORBELL_ENABLED, OPT_DOORBELL_EVENT_ENTITY,
    OPT_DOORBELL_OUTCOME_ENTITY, OPT_DOORBELL_ANSWERED_STATES,
    OPT_DOORBELL_MISSED_STATES,
    OPT_DOORBELL_CAMERA_ENTITY, OPT_DOORBELL_SNAPSHOT_ENTITY,
    OPT_DOORBELL_LOCK_ENTITY, OPT_DOORBELL_REJECT_SERVICE,
    OPT_DOORBELL_RING_EVENT_TYPES, OPT_DOORBELL_AUTHORIZED_USERS,
    OPT_DOORBELL_SESSION_TTL, OPT_FIREBASE_PROJECT_ID,
    OPT_FIREBASE_SA_PATH, OPT_FIREBASE_SA_JSON,
)

DEFAULT_SESSION_TTL_SECONDS = 120
MIN_SESSION_TTL_SECONDS = 30
MAX_SESSION_TTL_SECONDS = 600

# Esito esterno (posto interno, app del produttore, altro
# dispositivo): l'entità esito è configurabile; se manca, il manager
# cerca un sensore fratello sullo stesso dispositivo HA con suffisso
# ``_last_event_type``. Gli stati sono configurabili; questi default
# coprono i nomi comuni (BTicino: accepted_call/missed_call).
DEFAULT_ANSWERED_STATES = (
    "accepted_call", "answered_elsewhere", "accepted", "answered")
DEFAULT_MISSED_STATES = ("missed_call", "missed")

FCM_SCOPE = "https://www.googleapis.com/auth/firebase.messaging"
FCM_SEND_URL = "https://fcm.googleapis.com/v1/projects/{project}/messages:send"
DEFAULT_TOKEN_URI = "https://oauth2.googleapis.com/token"

_ENTITY_RE = re.compile(r"^[a-z_]+\.[a-z0-9_]+$")
_SERVICE_RE = re.compile(r"^[a-z_]+\.[a-z0-9_]+$")
_PROJECT_RE = re.compile(r"^[a-z][a-z0-9-]{4,62}$")

# Stati sessione: ringing è l'unico «attivo»; gli altri sono esiti
# conservati fino a scadenza TTL così gli altri telefoni vedono
# perché la chiamata è finita (polling + push update).
STATE_RINGING = "ringing"
STATE_OPENED = "opened"
STATE_REJECTED = "rejected"
STATE_EXPIRED = "expired"
STATE_ANSWERED_ELSEWHERE = "answered_elsewhere"
TERMINAL_STATES = (
    STATE_REJECTED, STATE_EXPIRED, STATE_ANSWERED_ELSEWHERE)

# Affidabilita' squillo: una sola push puo' perdersi/ritardare in
# Doze; ripeti finche' la sessione squilla. Se qualcuno risponde
# altrove molto presto, non cancellare subito lo squillo sugli
# altri telefoni: resta almeno 25 s dalla suonata, poi traccia
# silenziosa "risposto da casa".
RING_REPEAT_DELAYS_SECONDS = (3, 8)
MIN_RING_SECONDS_BEFORE_ANSWERED_ELSEWHERE = 25


class DoorbellError(Exception):
    """Errore onesto verso il telefono, con status HTTP e codice."""

    def __init__(self, status: int, message: str,
                 code: str = "doorbell_error",
                 extra: dict[str, Any] | None = None) -> None:
        super().__init__(message)
        self.status = status
        self.message = message
        self.code = code
        self.extra = extra or {}


def _clean_entity(raw: Any, domains: tuple[str, ...]) -> str | None:
    if not isinstance(raw, str):
        return None
    value = raw.strip().lower()
    if not value or not _ENTITY_RE.match(value):
        return None
    return value if value.split(".", 1)[0] in domains else None


def parse_service_account(raw: Any) -> dict[str, Any]:
    """Valida un service account Firebase; ritorna i soli campi utili.

    Solleva DoorbellError(400) con messaggio generico: mai eco del
    contenuto (contiene la chiave privata) in errori o log.
    """
    data = raw
    if isinstance(raw, str):
        try:
            data = json.loads(raw)
        except ValueError:
            raise DoorbellError(
                400, "JSON service account Firebase non valido.",
                "invalid_firebase_json") from None
    if not isinstance(data, dict):
        raise DoorbellError(
            400, "JSON service account Firebase non valido.",
            "invalid_firebase_json")
    if data.get("type") not in (None, "service_account"):
        raise DoorbellError(
            400, "Il JSON Firebase non è un service account.",
            "invalid_firebase_json")
    email = data.get("client_email")
    private_key = data.get("private_key")
    if not isinstance(email, str) or "@" not in email \
            or not isinstance(private_key, str) \
            or "BEGIN PRIVATE KEY" not in private_key:
        raise DoorbellError(
            400, "JSON service account Firebase incompleto "
            "(client_email/private_key).", "invalid_firebase_json")
    # La chiave deve essere caricabile ora, non alla prima suonata.
    try:
        serialization.load_pem_private_key(
            private_key.encode(), password=None)
    except (ValueError, TypeError):
        raise DoorbellError(
            400, "Chiave privata Firebase non valida.",
            "invalid_firebase_json") from None
    token_uri = data.get("token_uri") or DEFAULT_TOKEN_URI
    if not isinstance(token_uri, str) \
            or not token_uri.startswith("https://"):
        token_uri = DEFAULT_TOKEN_URI
    project_id = data.get("project_id")
    return {
        "client_email": email.strip(),
        "private_key": private_key,
        "private_key_id": data.get("private_key_id")
        if isinstance(data.get("private_key_id"), str) else None,
        "project_id": project_id.strip()
        if isinstance(project_id, str) and project_id.strip() else None,
        "token_uri": token_uri,
    }


def _clean_state_list(raw: Any) -> list[str]:
    if isinstance(raw, (list, tuple)):
        values = [str(value).strip().lower() for value in raw]
    elif isinstance(raw, str):
        values = [value.strip().lower()
                  for value in raw.split(",")]
    else:
        values = []
    return [value for value in dict.fromkeys(values) if value][:20]


def clean_doorbell_options(
        raw: Any, existing: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Opzioni citofono ripulite, nessun default personale.

    ``raw`` è l'input del form (o le opzioni salvate a runtime);
    ``existing`` sono le opzioni salvate quando si salva dal form:
    il JSON service account è write-only, campo vuoto = conserva
    quello salvato, rimozione solo col flag esplicito di cancellazione.
    Entità/testi vuoti = rimossi. Utenti autorizzati vuoti = tutti
    gli utenti con telefono abbinato (dichiarato nel form).
    """
    raw = raw if isinstance(raw, dict) else {}
    existing = existing if isinstance(existing, dict) else {}
    out: dict[str, Any] = {}

    if raw.get(OPT_DOORBELL_ENABLED) is True:
        out[OPT_DOORBELL_ENABLED] = True
    for key, domains in (
            (OPT_DOORBELL_EVENT_ENTITY, ("event", "binary_sensor")),
            (OPT_DOORBELL_OUTCOME_ENTITY,
             ("sensor", "event", "binary_sensor")),
            (OPT_DOORBELL_CAMERA_ENTITY, ("camera",)),
            (OPT_DOORBELL_SNAPSHOT_ENTITY, ("camera", "image")),
            (OPT_DOORBELL_LOCK_ENTITY, ("lock",))):
        entity = _clean_entity(raw.get(key), domains)
        if entity:
            out[key] = entity
    service = raw.get(OPT_DOORBELL_REJECT_SERVICE)
    if isinstance(service, str) and _SERVICE_RE.match(
            service.strip().lower()):
        out[OPT_DOORBELL_REJECT_SERVICE] = service.strip().lower()
    types = _clean_state_list(raw.get(OPT_DOORBELL_RING_EVENT_TYPES))
    if types:
        out[OPT_DOORBELL_RING_EVENT_TYPES] = types
    for key in (OPT_DOORBELL_ANSWERED_STATES,
                OPT_DOORBELL_MISSED_STATES):
        states = _clean_state_list(raw.get(key))
        if states:
            out[key] = states
    users_raw = raw.get(OPT_DOORBELL_AUTHORIZED_USERS)
    if isinstance(users_raw, (list, tuple)):
        users = [str(u).strip() for u in users_raw if str(u).strip()]
        users = list(dict.fromkeys(users))[:50]
        if users:
            out[OPT_DOORBELL_AUTHORIZED_USERS] = users
    try:
        ttl = int(raw.get(OPT_DOORBELL_SESSION_TTL)
                  or DEFAULT_SESSION_TTL_SECONDS)
    except (TypeError, ValueError):
        ttl = DEFAULT_SESSION_TTL_SECONDS
    out[OPT_DOORBELL_SESSION_TTL] = max(
        MIN_SESSION_TTL_SECONDS, min(MAX_SESSION_TTL_SECONDS, ttl))
    project = raw.get(OPT_FIREBASE_PROJECT_ID)
    if isinstance(project, str) and _PROJECT_RE.match(
            project.strip().lower()):
        out[OPT_FIREBASE_PROJECT_ID] = project.strip().lower()
    path = raw.get(OPT_FIREBASE_SA_PATH)
    if isinstance(path, str) and path.strip():
        out[OPT_FIREBASE_SA_PATH] = path.strip()
    # Credenziale contenuto: nuovo valore validato, vuoto conserva,
    # flag clear rimuove. A runtime raw == opzioni salvate: il JSON
    # presente viene rivalidato e tenuto.
    if raw.get(OPT_FIREBASE_SA_JSON_CLEAR) is True:
        pass
    else:
        candidate = raw.get(OPT_FIREBASE_SA_JSON)
        if isinstance(candidate, str) and candidate.strip():
            parse_service_account(candidate)  # valida, solleva se rotto
            out[OPT_FIREBASE_SA_JSON] = candidate.strip()
        elif isinstance(existing.get(OPT_FIREBASE_SA_JSON), str) \
                and existing[OPT_FIREBASE_SA_JSON].strip():
            out[OPT_FIREBASE_SA_JSON] = \
                existing[OPT_FIREBASE_SA_JSON].strip()
    return out


def public_doorbell_options(options: dict[str, Any]) -> dict[str, Any]:
    """Vista redatta delle opzioni: mai credenziali, solo presenza."""
    try:
        opts = clean_doorbell_options(options)
    except DoorbellError:
        # Credenziale salvata rotta: vista redatta senza sollevarla.
        opts = {k: v for k, v in dict(options).items()
                if k != OPT_FIREBASE_SA_JSON}
        opts[OPT_FIREBASE_SA_JSON] = "presente"
    return {
        "enabled": bool(opts.get(OPT_DOORBELL_ENABLED)),
        "event_entity": opts.get(OPT_DOORBELL_EVENT_ENTITY),
        "outcome_entity": opts.get(OPT_DOORBELL_OUTCOME_ENTITY),
        "answered_states": opts.get(
            OPT_DOORBELL_ANSWERED_STATES, list(DEFAULT_ANSWERED_STATES)),
        "missed_states": opts.get(
            OPT_DOORBELL_MISSED_STATES, list(DEFAULT_MISSED_STATES)),
        "camera_entity": opts.get(OPT_DOORBELL_CAMERA_ENTITY),
        "snapshot_entity": opts.get(OPT_DOORBELL_SNAPSHOT_ENTITY),
        "lock_entity": opts.get(OPT_DOORBELL_LOCK_ENTITY),
        "reject_service": opts.get(OPT_DOORBELL_REJECT_SERVICE),
        "ring_event_types": opts.get(OPT_DOORBELL_RING_EVENT_TYPES, []),
        "authorized_users": opts.get(OPT_DOORBELL_AUTHORIZED_USERS, []),
        "session_ttl_seconds": opts.get(
            OPT_DOORBELL_SESSION_TTL, DEFAULT_SESSION_TTL_SECONDS),
        "firebase_project_id": opts.get(OPT_FIREBASE_PROJECT_ID),
        "firebase_configured": bool(
            opts.get(OPT_FIREBASE_SA_PATH)
            or opts.get(OPT_FIREBASE_SA_JSON)),
        "firebase_credential_source": (
            "path" if opts.get(OPT_FIREBASE_SA_PATH)
            else "options" if opts.get(OPT_FIREBASE_SA_JSON) else None),
    }


# ------------------------------------------------------------------- FCM
def _b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def build_service_account_jwt(
        credential: dict[str, Any], now: float) -> str:
    """JWT RS256 per OAuth2 (scope firebase.messaging)."""
    header: dict[str, Any] = {"alg": "RS256", "typ": "JWT"}
    if credential.get("private_key_id"):
        header["kid"] = credential["private_key_id"]
    claims = {
        "iss": credential["client_email"],
        "sub": credential["client_email"],
        "scope": FCM_SCOPE,
        "aud": credential.get("token_uri") or DEFAULT_TOKEN_URI,
        "iat": int(now),
        "exp": int(now) + 3600,
    }
    signing_input = (
        f"{_b64url(json.dumps(header, separators=(',', ':')).encode())}"
        f".{_b64url(json.dumps(claims, separators=(',', ':')).encode())}"
    ).encode()
    key = serialization.load_pem_private_key(
        credential["private_key"].encode(), password=None)
    signature = key.sign(
        signing_input, padding.PKCS1v15(), hashes.SHA256())
    return f"{signing_input.decode()}.{_b64url(signature)}"


def fcm_message_payload(
        token: str, data: dict[str, str], *, ttl_seconds: int,
        collapse_key: str, priority: str = "HIGH") -> dict[str, Any]:
    """Messaggio FCM HTTP v1 data-only: l'app costruisce la UI chiamata.

    Niente blocco ``notification``: in background Android consegna il
    data message all'app, che mostra la schermata chiamata a tutto
    schermo; un notification message lo disegnerebbe il sistema.
    """
    return {"message": {
        "token": token,
        "data": {str(k): str(v) for k, v in data.items()},
        "android": {
            "priority": priority,
            "ttl": f"{max(0, int(ttl_seconds))}s",
            "collapse_key": collapse_key,
        },
    }}


async def _http_post_json(
        session: Any, url: str, *, json_body: Any = None,
        form: dict[str, str] | None = None,
        headers: dict[str, str] | None = None,
        timeout: float = 10.0) -> tuple[int, Any]:
    """POST con sessione aiohttp (o fake nei test); ritorna (status, json).

    Il corpo di risposta non viene mai loggato: potrebbe contenere
    dettagli non necessari. Solo status e codici errore strutturati.
    """
    kwargs: dict[str, Any] = {"headers": headers or {}}
    if json_body is not None:
        kwargs["json"] = json_body
    if form is not None:
        kwargs["data"] = form

    async def _do() -> tuple[int, Any]:
        result = session.post(url, **kwargs)
        if inspect.isawaitable(result):
            result = await result
        if hasattr(result, "__aenter__"):
            async with result as response:
                return response.status, await _response_json(response)
        return result.status, await _response_json(result)

    return await asyncio.wait_for(_do(), timeout=timeout)


async def _response_json(response: Any) -> Any:
    try:
        payload = response.json()
        if inspect.isawaitable(payload):
            payload = await payload
        return payload
    except Exception:  # noqa: BLE001 - corpo non JSON: conta lo status
        return None


def _fcm_error_code(payload: Any) -> str | None:
    """errorCode FCM v1 (es. UNREGISTERED) dal corpo errore, se presente."""
    if not isinstance(payload, dict):
        return None
    error = payload.get("error")
    if not isinstance(error, dict):
        return None
    for detail in error.get("details") or []:
        if isinstance(detail, dict) and detail.get("errorCode"):
            return str(detail["errorCode"])
    return str(error["status"]) if error.get("status") else None


class FcmClient:
    """Client FCM HTTP v1 con OAuth2 service account, token in cache.

    ``session`` è la sessione aiohttp di HA (o un fake nei test).
    Credenziale e token FCM non finiscono mai nei log.
    """

    def __init__(self, session: Any, credential: dict[str, Any],
                 project_id: str,
                 now: Callable[[], float] = time.time) -> None:
        self._session = session
        self._credential = credential
        self._project_id = project_id
        self._now = now
        self._access_token: str | None = None
        self._access_expires_at = 0.0
        self._token_lock = asyncio.Lock()

    @property
    def fingerprint(self) -> str:
        raw = (self._credential.get("client_email", "")
               + self._credential.get("private_key", "")
               + self._project_id)
        return hashlib.sha256(raw.encode()).hexdigest()

    async def _async_access_token(self, force: bool = False) -> str:
        async with self._token_lock:
            if not force and self._access_token \
                    and self._access_expires_at > self._now() + 60:
                return self._access_token
            assertion = build_service_account_jwt(
                self._credential, self._now())
            status, payload = await _http_post_json(
                self._session,
                self._credential.get("token_uri") or DEFAULT_TOKEN_URI,
                form={
                    "grant_type":
                        "urn:ietf:params:oauth:grant-type:jwt-bearer",
                    "assertion": assertion,
                })
            token = payload.get("access_token") \
                if isinstance(payload, dict) else None
            if status != 200 or not isinstance(token, str) or not token:
                raise DoorbellError(
                    503, "Autenticazione Firebase fallita "
                    f"(HTTP {status}). Controlla il service account.",
                    "firebase_auth_failed")
            try:
                expires_in = int(payload.get("expires_in") or 3600)
            except (TypeError, ValueError):
                expires_in = 3600
            self._access_token = token
            self._access_expires_at = self._now() + expires_in
            return token

    async def async_send(
            self, token: str, data: dict[str, str], *,
            ttl_seconds: int, collapse_key: str,
            priority: str = "HIGH") -> dict[str, Any]:
        """Invia a un token; esito strutturato, mai eccezione per token morto."""
        url = FCM_SEND_URL.format(project=self._project_id)
        body = fcm_message_payload(
            token, data, ttl_seconds=ttl_seconds,
            collapse_key=collapse_key, priority=priority)
        for attempt in (0, 1):
            access = await self._async_access_token(force=attempt == 1)
            status, payload = await _http_post_json(
                self._session, url, json_body=body,
                headers={"Authorization": f"Bearer {access}"})
            if status == 401 and attempt == 0:
                continue  # access token scaduto/revocato: rinnova e riprova
            code = _fcm_error_code(payload)
            return {
                "ok": status == 200,
                "status": status,
                "error_code": code,
                "unregistered": code == "UNREGISTERED",
            }
        return {"ok": False, "status": 401, "error_code": "UNAUTHENTICATED",
                "unregistered": False}  # pragma: no cover


def _safe_clean_options(options: Any) -> dict[str, Any]:
    """Clean a runtime: credenziale rotta non blocca l'integrazione."""
    try:
        return clean_doorbell_options(options or {})
    except DoorbellError:
        _LOGGER.warning(
            "Habix Citofono: JSON service account Firebase nelle "
            "opzioni non valido, push disattivate finché non viene "
            "corretto")
        raw = {k: v for k, v in dict(options or {}).items()
               if k != OPT_FIREBASE_SA_JSON}
        return clean_doorbell_options(raw)


# --------------------------------------------------------------- manager
class DoorbellManager:
    """Sessione chiamata, token FCM persistenti, azioni telefono.

    ``confirm_manager`` è l'HabixConfirmManager: dispositivi abbinati
    e loro utenti. ``store`` è lo Store HA dedicato ai token FCM
    (chiave separata dai dispositivi), iniettabile nei test.
    """

    def __init__(
            self, hass: Any, confirm_manager: Any,
            options: dict[str, Any] | None = None,
            store: Any = None, http_session: Any = None,
            now: Callable[[], float] = time.time,
            lock_wait_seconds: float = 3.0,
            snapshot_cache_seconds: float = 8.0) -> None:
        self.hass = hass
        self._confirm = confirm_manager
        self.options = _safe_clean_options(options)
        self._store = store
        self._http_session = http_session
        self._now = now
        self._lock_wait_seconds = lock_wait_seconds
        self._snapshot_cache_seconds = snapshot_cache_seconds
        # device_id -> {token, user_id, platform, app_version, updated_at}
        self.fcm_tokens: dict[str, dict[str, Any]] = {}
        self._session: dict[str, Any] | None = None
        self._last_session: dict[str, Any] | None = None
        self._webrtc: dict[str, dict[str, Any]] = {}
        # (device, chiamata) -> (avvio client, generazione): una
        # offerta vecchia arrivata tardi non deve chiudere la nuova.
        self._webrtc_latest_client: dict[
            tuple[str, str], tuple[int, int]] = {}
        self._unsub_state: Callable[[], None] | None = None
        self._outcome_entity_cache: str | None = None
        self._outcome_discovery_at = 0.0
        self._expiry_handle: Any = None
        self._action_lock = asyncio.Lock()
        self._snapshot_lock = asyncio.Lock()
        self._snapshot_cache: dict[str, Any] | None = None
        self._fcm_client: FcmClient | None = None
        self._fcm_fingerprint: str | None = None
        self._last_push: dict[str, Any] | None = None
        self._ring_repeat_tasks: dict[str, list[Any]] = {}
        self._answered_elsewhere_handle: Any = None

    # ------------------------------------------------------------ opzioni
    @property
    def enabled(self) -> bool:
        return bool(self.options.get(OPT_DOORBELL_ENABLED))

    def _opt(self, key: str) -> Any:
        return self.options.get(key)

    def capabilities(self) -> dict[str, Any]:
        return {
            "enabled": self.enabled,
            "event_configured": bool(self._opt(OPT_DOORBELL_EVENT_ENTITY)),
            "outcome_configured": bool(self._outcome_entity()),
            "camera_configured": bool(
                self._opt(OPT_DOORBELL_CAMERA_ENTITY)),
            "snapshot_configured": bool(
                self._opt(OPT_DOORBELL_SNAPSHOT_ENTITY)
                or self._opt(OPT_DOORBELL_CAMERA_ENTITY)),
            "lock_configured": bool(self._opt(OPT_DOORBELL_LOCK_ENTITY)),
            "reject_configured": bool(
                self._opt(OPT_DOORBELL_REJECT_SERVICE)),
            "firebase_configured": bool(
                self._opt(OPT_FIREBASE_SA_PATH)
                or self._opt(OPT_FIREBASE_SA_JSON)),
            "session_ttl_seconds": self.options.get(
                OPT_DOORBELL_SESSION_TTL, DEFAULT_SESSION_TTL_SECONDS),
        }

    def push_diagnostics(self) -> dict[str, Any]:
        """Ultimo esito push, senza token/credenziali."""
        return dict(self._last_push) if self._last_push else {
            "kind": None, "session_id": None, "at": None,
            "targets": 0, "sent": 0, "failed": 0, "error": None,
            "configured": self.capabilities()["firebase_configured"]}

    def is_authorized(self, user_id: str | None) -> bool:
        if not user_id:
            return False
        allowed = self.options.get(OPT_DOORBELL_AUTHORIZED_USERS) or []
        # Vuoto = tutti gli utenti con telefono abbinato.
        return not allowed or user_id in allowed

    def _require_authorized(self, user_id: str | None) -> None:
        if not self.enabled:
            raise DoorbellError(
                503, "Citofono non attivo: un amministratore deve "
                "attivarlo nelle opzioni Habix Confirm.",
                "doorbell_disabled")
        if not self.is_authorized(user_id):
            raise DoorbellError(
                403, "Utente non autorizzato al citofono.",
                "doorbell_not_authorized")

    async def async_update_options(
            self, options: dict[str, Any]) -> None:
        old_entity = self._opt(OPT_DOORBELL_EVENT_ENTITY)
        old_outcome = self._opt(OPT_DOORBELL_OUTCOME_ENTITY)
        self.options = _safe_clean_options(options)
        self._outcome_entity_cache = None
        self._outcome_discovery_at = 0.0
        self._fcm_client = None
        self._fcm_fingerprint = None
        self._snapshot_cache = None
        if not self.enabled:
            self._cancel_ring_repeats()
            self._cancel_answered_elsewhere_timer()
            self._cancel_expiry()
            if self._session and \
                    self._session["state"] == STATE_RINGING:
                self._finish_session(STATE_EXPIRED, reason="disabled")
        if self._opt(OPT_DOORBELL_EVENT_ENTITY) != old_entity \
                or self._opt(OPT_DOORBELL_OUTCOME_ENTITY) != old_outcome \
                or not self.enabled:
            self._unsubscribe()
        self._subscribe()

    # --------------------------------------------------------- persistenza
    async def async_load(self) -> None:
        if self._store is not None:
            data = await self._store.async_load() or {}
            tokens = data.get("fcm_tokens")
            if isinstance(tokens, dict):
                self.fcm_tokens = {
                    str(device_id): entry
                    for device_id, entry in tokens.items()
                    if isinstance(entry, dict) and entry.get("token")
                    and entry.get("user_id")}
        self._prune_tokens()
        self._subscribe()

    async def _async_save_tokens(self) -> None:
        if self._store is not None:
            await self._store.async_save(
                {"fcm_tokens": self.fcm_tokens})

    def _prune_tokens(self) -> None:
        """Via token di telefoni revocati o utenti non più autorizzati."""
        devices = getattr(self._confirm, "devices", {}) or {}
        self.fcm_tokens = {
            device_id: entry
            for device_id, entry in self.fcm_tokens.items()
            if device_id in devices
            and devices[device_id].get("user_id") == entry.get("user_id")
            and self.is_authorized(entry.get("user_id"))}

    async def async_register_fcm(
            self, device_id: str, user_id: str, token: Any,
            platform: Any = "android",
            app_version: Any = None) -> dict[str, Any]:
        self._require_authorized(user_id)
        if not isinstance(token, str) or not (20 <= len(token) <= 4096) \
                or any(char.isspace() for char in token):
            raise DoorbellError(
                400, "Token FCM non valido.", "invalid_fcm_token")
        entry = {
            "token": token,
            "user_id": user_id,
            "platform": platform if platform in ("android", "ios")
            else "android",
            "app_version": app_version
            if isinstance(app_version, str)
            and re.fullmatch(r"[0-9]+(\.[0-9]+){0,3}", app_version)
            else None,
            "updated_at": int(self._now()),
        }
        self.fcm_tokens[device_id] = entry
        await self._async_save_tokens()
        # Mai eco del token nella risposta.
        return {"ok": True, "registered": True,
                "platform": entry["platform"],
                "updated_at": entry["updated_at"],
                "capabilities": self.capabilities()}

    async def async_unregister_fcm(
            self, device_id: str, user_id: str) -> dict[str, Any]:
        entry = self.fcm_tokens.get(device_id)
        if entry and entry.get("user_id") == user_id:
            del self.fcm_tokens[device_id]
            await self._async_save_tokens()
        return {"ok": True, "registered": False}

    # -------------------------------------------------------------- ascolto
    def _subscribe(self) -> None:
        if self._unsub_state is not None or not self.enabled:
            return
        entity_id = self._opt(OPT_DOORBELL_EVENT_ENTITY)
        bus = getattr(self.hass, "bus", None)
        if bus is None or not (
                entity_id or self._opt(OPT_DOORBELL_OUTCOME_ENTITY)):
            return
        self._unsub_state = bus.async_listen(
            "state_changed", self._on_state_changed)

    def _unsubscribe(self) -> None:
        if self._unsub_state is not None:
            try:
                self._unsub_state()
            except Exception:  # noqa: BLE001
                pass
            self._unsub_state = None

    async def async_unload(self) -> None:
        self._unsubscribe()
        self._cancel_ring_repeats()
        self._cancel_answered_elsewhere_timer()
        self._cancel_expiry()
        for webrtc_id in list(self._webrtc):
            self._close_webrtc(webrtc_id, reason="unload")

    def _outcome_entity(self, *, force: bool = False) -> str | None:
        """Entità esito configurata o sensore fratello sullo stesso device.

        BTicino Intercom espone ``sensor.…_last_event_type`` sullo
        stesso dispositivo dell'entità suonata: stati
        incoming_call/accepted_call/missed_call. La scoperta evita
        una seconda configurazione manuale; l'opzione esplicita
        vince sempre e serve per altri citofoni o più ingressi.
        """
        configured = self._opt(OPT_DOORBELL_OUTCOME_ENTITY)
        if configured:
            return configured
        if self._outcome_entity_cache:
            return self._outcome_entity_cache
        now = self._now()
        if not force and now - self._outcome_discovery_at < 30:
            return None
        self._outcome_discovery_at = now
        ring_entity = self._opt(OPT_DOORBELL_EVENT_ENTITY)
        if not ring_entity:
            return None
        registry = None
        try:
            from homeassistant.helpers import entity_registry as er
            registry = er.async_get(self.hass)
        except Exception:  # noqa: BLE001 - fuori HA / registry assente
            registry = getattr(self.hass, "entity_registry", None)
        if registry is None:
            return None
        try:
            entries = registry.entities
            values = (entries.values()
                      if hasattr(entries, "values") else entries)
            entries = list(values)
            ring_entry = None
            get_entry = getattr(registry, "async_get", None)
            if callable(get_entry):
                ring_entry = get_entry(ring_entity)
            if ring_entry is None and hasattr(entries, "get"):
                ring_entry = entries.get(ring_entity)
            if ring_entry is None:
                ring_entry = next(
                    (entry for entry in entries
                     if getattr(entry, "entity_id", None)
                     == ring_entity), None)
            device_id = getattr(ring_entry, "device_id", None)
            if not device_id:
                return None
            candidates = []
            for entry in entries:
                entity_id = getattr(entry, "entity_id", None)
                unique_id = str(
                    getattr(entry, "unique_id", "") or "")
                if getattr(entry, "device_id", None) != device_id \
                        or not isinstance(entity_id, str) \
                        or not entity_id.startswith("sensor."):
                    continue
                if entity_id.endswith("_last_event_type") \
                        or unique_id.endswith("_last_event_type"):
                    candidates.append(entity_id)
        except Exception:  # noqa: BLE001 - scoperta best-effort
            return None
        if len(candidates) != 1:
            return None
        self._outcome_entity_cache = candidates[0]
        _LOGGER.info(
            "Habix Citofono: entità esito rilevata sullo stesso "
            "dispositivo: %s", candidates[0])
        return candidates[0]

    @staticmethod
    def _outcome_timestamp(attrs: dict[str, Any]) -> float | None:
        for key in ("timestamp_iso", "event_time_iso", "time",
                    "timestamp"):
            raw = attrs.get(key)
            if raw is None:
                continue
            if isinstance(raw, (int, float)):
                value = float(raw)
                return value / 1000 if value > 10_000_000_000 else value
            if isinstance(raw, str) and raw.strip():
                text = raw.strip()
                try:
                    value = float(text)
                    return (value / 1000
                            if value > 10_000_000_000 else value)
                except ValueError:
                    pass
                try:
                    parsed = datetime.fromisoformat(
                        text.replace("Z", "+00:00"))
                except ValueError:
                    continue
                if parsed.tzinfo is None:
                    parsed = parsed.replace(tzinfo=timezone.utc)
                return parsed.timestamp()
        return None

    def _external_outcome_kind(
            self, old_state: Any, new_state: Any) -> str | None:
        """answered/missed da transizione esito, mai startup/stale."""
        session = self._session
        if not session or session["state"] != STATE_RINGING \
                or old_state is None or new_state is None:
            return None
        value = str(getattr(new_state, "state", "") or "").lower()
        if value in ("", "unavailable", "unknown"):
            return None
        answered = self.options.get(OPT_DOORBELL_ANSWERED_STATES) \
            or DEFAULT_ANSWERED_STATES
        missed = self.options.get(OPT_DOORBELL_MISSED_STATES) \
            or DEFAULT_MISSED_STATES
        kind = ("answered" if value in answered
                else "missed" if value in missed else None)
        if kind is None:
            return None
        old_value = str(
            getattr(old_state, "state", "") or "").lower()
        old_attrs = getattr(old_state, "attributes", None) or {}
        attrs = getattr(new_state, "attributes", None) or {}
        if old_value == value:
            # Stesso stato ma nuovo evento (es. accepted -> accepted
            # con timestamp diverso): conta solo se cambia un campo
            # che identifica l'evento, non per un semplice poll.
            keys = ("timestamp_iso", "event_time_iso", "time",
                    "timestamp", "event_id", "session_id", "message")
            if all(old_attrs.get(key) == attrs.get(key)
                   for key in keys):
                return None
        timestamp = self._outcome_timestamp(attrs)
        if timestamp is not None:
            # Poll/riavvio possono riproporre l'esito della chiamata
            # precedente: se precede questa suonata non la chiude.
            if timestamp < session["created_at"] - 5:
                return None
            if timestamp > self._now() + 300:
                return None
        return kind

    def _handle_outcome_state(
            self, entity_id: str, old_state: Any,
            new_state: Any) -> bool:
        kind = self._external_outcome_kind(old_state, new_state)
        if kind is None:
            return False
        session = self._session
        assert session is not None
        value = str(getattr(new_state, "state", "") or "").lower()
        session["external_outcome_state"] = value
        session["external_outcome_entity"] = entity_id
        if session.get("answered_by"):
            # Risposta già partita da Habix Home: l'esito esterno
            # può essere la conferma di quella stessa risposta e
            # non deve chiudere la conversazione in corso.
            session["external_outcome_observed"] = True
            _LOGGER.info(
                "Habix Citofono: esito esterno %s durante risposta "
                "Habix, sessione %s resta attiva",
                value, session["session_id"][:8])
            return True
        if kind == "answered":
            session["answered_elsewhere"] = True
            # Risposta da posto interno/altro dispositivo: per gli
            # altri utenti resta traccia discreta "Risposto da casa"
            # (nessun nome utente noto da questa strada).
            session.setdefault("answered_from", "home")
            session.setdefault("answered_at", int(self._now()))
            ring_until = session["created_at"] + \
                MIN_RING_SECONDS_BEFORE_ANSWERED_ELSEWHERE
            if self._now() < ring_until:
                # Non cancellare lo squillo prima di 25 s: chi non
                # ha ancora ricevuto la push deve poterla ricevere
                # (ripetizioni +3/+8) e vedere la chiamata. La
                # traccia silenziosa parte alla chiusura differita.
                session["answered_elsewhere_pending_until"] = ring_until
                self._schedule_answered_elsewhere(session)
                _LOGGER.info(
                    "Habix Citofono: risposto altrove dopo %ss, "
                    "squillo mantenuto fino a %ss sessione=%s",
                    int(self._now() - session["created_at"]),
                    MIN_RING_SECONDS_BEFORE_ANSWERED_ELSEWHERE,
                    session["session_id"][:8])
                return True
            self._finish_session(
                STATE_ANSWERED_ELSEWHERE,
                reason="answered_elsewhere")
        else:
            self._finish_session(
                STATE_EXPIRED, reason="external_missed")
        _LOGGER.info(
            "Habix Citofono: esito esterno %s da %s, sessione %s "
            "chiusa senza chiamata persa",
            value, entity_id, session["session_id"][:8])
        self._schedule_push_update(session)
        return True

    def _cancel_answered_elsewhere_timer(self) -> None:
        if self._answered_elsewhere_handle is not None:
            self._answered_elsewhere_handle.cancel()
            self._answered_elsewhere_handle = None

    def _schedule_answered_elsewhere(
            self, session: dict[str, Any]) -> None:
        self._cancel_answered_elsewhere_timer()
        delay = max(0.0, float(
            session.get("answered_elsewhere_pending_until") or 0)
            - self._now())
        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            return
        self._answered_elsewhere_handle = loop.call_later(
            delay, self._finish_pending_answered_elsewhere,
            session["session_id"])

    def _finish_pending_answered_elsewhere(
            self, session_id: str | None = None) -> bool:
        session = self._session
        if not session or session["state"] != STATE_RINGING:
            return False
        if session_id and session["session_id"] != session_id:
            return False
        until = session.get("answered_elsewhere_pending_until")
        if not until or self._now() < until:
            return False
        self._cancel_answered_elsewhere_timer()
        session.pop("answered_elsewhere_pending_until", None)
        self._finish_session(
            STATE_ANSWERED_ELSEWHERE, reason="answered_elsewhere")
        self._schedule_push_update(session)
        return True

    def _on_state_changed(self, event: Any) -> None:
        data = getattr(event, "data", None)
        if not isinstance(data, dict):
            data = event if isinstance(event, dict) else {}
        entity_id = data.get("entity_id")
        if entity_id == self._opt(OPT_DOORBELL_EVENT_ENTITY):
            if not self.is_ring_transition(
                    data.get("old_state"), data.get("new_state")):
                return
            attrs = getattr(
                data.get("new_state"), "attributes", None) or {}
            # Sessione creata subito, in ordine con gli eventi HA:
            # un esito accepted rapidissimo non deve arrivare prima
            # che la sessione esista. Solo la push è asincrona.
            session, _duplicate = self._begin_ring_session(
                source="entity", event_type=attrs.get("event_type"))
            coro = self._async_push_ring_and_record(
                session, source="entity")
            hass = self.hass
            if hass is not None and hasattr(hass, "async_create_task"):
                hass.async_create_task(coro)
            else:  # pragma: no cover - fuori HA nei test si chiama diretto
                asyncio.get_running_loop().create_task(coro)
            return
        outcome_entity = self._outcome_entity()
        if entity_id and entity_id == outcome_entity:
            self._handle_outcome_state(
                entity_id, data.get("old_state"),
                data.get("new_state"))

    def is_ring_transition(self, old_state: Any, new_state: Any) -> bool:
        """Suonata vera: mai allo startup, mai unavailable/unknown."""
        if old_state is None or new_state is None:
            return False
        entity_id = self._opt(OPT_DOORBELL_EVENT_ENTITY) or ""
        new_value = str(getattr(new_state, "state", "") or "")
        old_value = str(getattr(old_state, "state", "") or "")
        if new_value in ("", "unavailable", "unknown"):
            return False
        if entity_id.startswith("binary_sensor."):
            return old_value != "on" and new_value == "on"
        # Entità event: lo stato è il timestamp dell'ultimo evento;
        # cambia solo a evento nuovo. Filtro event_type opzionale.
        if new_value == old_value:
            return False
        allowed = self.options.get(OPT_DOORBELL_RING_EVENT_TYPES) or []
        if allowed:
            attrs = getattr(new_state, "attributes", None) or {}
            event_type = str(attrs.get("event_type") or "").lower()
            return event_type in allowed
        return True

    # -------------------------------------------------------------- sessione
    def _purge_session(self) -> None:
        if self._finish_pending_answered_elsewhere():
            return
        session = self._session
        if session and session["state"] == STATE_RINGING \
                and session["expires_at"] <= self._now():
            self._finish_session(STATE_EXPIRED, reason="ttl")
            self._schedule_push_update(session)

    def _finish_session(self, state: str, *, reason: str,
                        user_id: str | None = None,
                        device_id: str | None = None) -> None:
        session = self._session
        if not session or session["state"] != STATE_RINGING:
            return
        session["state"] = state
        session["ended_at"] = int(self._now())
        session["end_reason"] = reason
        if user_id:
            session["ended_by_user_id"] = user_id
        if device_id:
            session["ended_by_device_id"] = device_id
        self._last_session = {
            "session_id": session["session_id"], "state": state,
            "created_at": session.get("created_at"),
            "ended_at": session["ended_at"], "end_reason": reason,
            "answered": bool(session.get("answered_by"))
            or state == STATE_ANSWERED_ELSEWHERE,
            "answered_elsewhere":
                state == STATE_ANSWERED_ELSEWHERE,
            "answered_by_name": session.get("answered_by_name"),
            "answered_from": session.get("answered_from"),
            "answered_at": session.get("answered_at"),
            "external_outcome_state":
                session.get("external_outcome_state"),
            "opened": session.get("open_state") == "opened",
            "rejected": state == STATE_REJECTED,
            "push": session.get("push_summary")}
        self._cancel_expiry()
        self._cancel_ring_repeats(session["session_id"])
        self._cancel_answered_elsewhere_timer()
        for webrtc_id, entry in list(self._webrtc.items()):
            if entry.get("call_session_id") == session["session_id"] \
                    and not entry.get("closed"):
                self._close_webrtc(webrtc_id, reason="call_ended")
        self._fire_event(EVENT_DOORBELL_ENDED, {
            "session_id": session["session_id"], "state": state,
            "reason": reason, "user_id": user_id})

    def _fire_event(self, event_type: str, data: dict[str, Any]) -> None:
        bus = getattr(self.hass, "bus", None)
        if bus is not None and hasattr(bus, "async_fire"):
            bus.async_fire(event_type, data)

    def _schedule_expiry(self) -> None:
        self._cancel_expiry()
        session = self._session
        if not session or session["state"] != STATE_RINGING:
            return
        delay = max(0.0, session["expires_at"] - self._now())
        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            return
        self._expiry_handle = loop.call_later(delay, self._expire_now)

    def _cancel_expiry(self) -> None:
        if self._expiry_handle is not None:
            self._expiry_handle.cancel()
            self._expiry_handle = None

    def _expire_now(self) -> None:
        self._expiry_handle = None
        self._purge_session()
        session = self._session
        if session and session["state"] == STATE_EXPIRED:
            self._schedule_push_update(session)

    def _doorbell_name(self) -> str:
        entity_id = self._opt(OPT_DOORBELL_EVENT_ENTITY) \
            or self._opt(OPT_DOORBELL_CAMERA_ENTITY)
        states = getattr(self.hass, "states", None)
        if entity_id and states is not None:
            try:
                state = states.get(entity_id)
            except Exception:  # noqa: BLE001
                state = None
            if state is not None:
                name = (getattr(state, "attributes", None) or {}).get(
                    "friendly_name")
                if isinstance(name, str) and name.strip():
                    return name.strip()[:80]
        return "Citofono"

    def _begin_ring_session(
            self, *, source: str = "entity",
            event_type: Any = None) -> tuple[dict[str, Any], bool]:
        """Crea/estende la sessione in modo sincrono (ordine eventi)."""
        self._purge_session()
        # Riprova la scoperta esito a ogni suonata: l'integrazione
        # del citofono può essersi caricata dopo Habix Confirm.
        self._outcome_entity(force=True)
        now = self._now()
        ttl = self.options.get(
            OPT_DOORBELL_SESSION_TTL, DEFAULT_SESSION_TTL_SECONDS)
        session = self._session
        duplicate = bool(session and session["state"] == STATE_RINGING)
        if duplicate:
            # Seconda pressione durante la chiamata: stessa sessione,
            # TTL esteso, push ripetuta (collapse: sostituisce la
            # precedente non ancora consegnata).
            session["ring_count"] += 1
            session["last_ring_at"] = int(now)
            session["expires_at"] = int(now) + ttl
        else:
            session = {
                "session_id": uuid.uuid4().hex,
                "state": STATE_RINGING,
                "source": source,
                "event_type": str(event_type) if event_type else None,
                "created_at": int(now),
                "last_ring_at": int(now),
                "expires_at": int(now) + ttl,
                "ring_count": 1,
                "answered_by": [],
                "open_state": "idle",
                "reject_state": "idle",
            }
            self._session = session
            self._fire_event(EVENT_DOORBELL_RING, {
                "session_id": session["session_id"], "source": source,
                "event_type": session["event_type"],
                "expires_at": session["expires_at"]})
        self._schedule_expiry()
        return session, duplicate

    async def _async_push_ring_and_record(
            self, session: dict[str, Any], *,
            source: str) -> dict[str, Any]:
        push = await self._async_push_ring(session)
        session["push_summary"] = push
        if self._last_session and self._last_session.get(
                "session_id") == session["session_id"]:
            self._last_session["push"] = push
        _LOGGER.info(
            "Habix Citofono: suonata sessione=%s source=%s "
            "push targets=%s sent=%s failed=%s configured=%s",
            session["session_id"][:8], source, push.get("targets"),
            push.get("sent"), push.get("failed"),
            push.get("configured"))
        self._schedule_ring_repeats(session)
        return push

    def _schedule_ring_repeats(self, session: dict[str, Any]) -> None:
        session_id = session["session_id"]
        if session_id in self._ring_repeat_tasks:
            return
        tasks = []
        for index, delay in enumerate(RING_REPEAT_DELAYS_SECONDS, 2):
            coro = self._async_repeat_ring(session_id, delay, index)
            hass = self.hass
            if hass is not None and hasattr(hass, "async_create_task"):
                task = hass.async_create_task(coro)
            else:
                try:
                    task = asyncio.get_running_loop().create_task(coro)
                except RuntimeError:
                    coro.close()
                    continue
            tasks.append(task)
        if tasks:
            self._ring_repeat_tasks[session_id] = tasks

    async def _async_repeat_ring(
            self, session_id: str, delay: float, attempt: int) -> None:
        try:
            await asyncio.sleep(delay)
        except asyncio.CancelledError:
            return
        session = self._session
        if not session or session["session_id"] != session_id \
                or session["state"] != STATE_RINGING:
            return
        push = await self._async_push_ring(session, attempt=attempt)
        session["push_summary"] = push
        _LOGGER.info(
            "Habix Citofono: ripetizione squillo sessione=%s "
            "attempt=%s targets=%s sent=%s failed=%s",
            session_id[:8], attempt, push.get("targets"),
            push.get("sent"), push.get("failed"))

    def _cancel_ring_repeats(self, session_id: str | None = None) -> None:
        ids = [session_id] if session_id else list(self._ring_repeat_tasks)
        for sid in ids:
            for task in self._ring_repeat_tasks.pop(sid, []):
                if not task.done():
                    task.cancel()

    async def async_handle_ring(
            self, *, source: str = "entity",
            event_type: Any = None) -> dict[str, Any] | None:
        """Nuova suonata (o ripetuta): sessione TTL + push FCM."""
        if not self.enabled:
            return None
        session, duplicate = self._begin_ring_session(
            source=source, event_type=event_type)
        push = await self._async_push_ring_and_record(
            session, source=source)
        return {"session": self._session_payload(session),
                "duplicate": duplicate, "push": push}

    async def async_test_ring(self) -> dict[str, Any]:
        """Suonata di prova (servizio admin): stessa strada di quella vera."""
        if not self.enabled:
            raise DoorbellError(
                503, "Citofono non attivo nelle opzioni Habix Confirm.",
                "doorbell_disabled")
        result = await self.async_handle_ring(source="test")
        return result or {"ok": False}

    def _session_payload(
            self, session: dict[str, Any]) -> dict[str, Any]:
        caps = self.capabilities()
        return {
            "session_id": session["session_id"],
            "state": session["state"],
            "source": session.get("source"),
            "event_type": session.get("event_type"),
            "created_at": session["created_at"],
            "last_ring_at": session["last_ring_at"],
            "expires_at": session["expires_at"],
            "ended_at": session.get("ended_at"),
            "end_reason": session.get("end_reason"),
            "ring_count": session["ring_count"],
            "name": self._doorbell_name(),
            "snapshot_available": caps["snapshot_configured"],
            "camera_available": caps["camera_configured"],
            "lock_available": caps["lock_configured"],
            "reject_available": True,
            "reject_service_configured": caps["reject_configured"],
            "open_state": session.get("open_state", "idle"),
            "lock_state": self._lock_state(),
            "lock_feedback": session.get("lock_feedback"),
            "opened_by_user_id": session.get("opened_by_user_id"),
            "rejected_by_user_id": session.get("rejected_by_user_id"),
            "answered_by_user_ids": [
                entry["user_id"] for entry in session.get("answered_by", [])],
            "answered_elsewhere": bool(
                session.get("answered_elsewhere")),
            "answered_by_name": session.get("answered_by_name"),
            "answered_from": session.get("answered_from"),
            "answered_at": session.get("answered_at"),
            "external_outcome_state":
                session.get("external_outcome_state"),
            "answered_elsewhere_pending_until":
                session.get("answered_elsewhere_pending_until"),
            "ring_min_until": session["created_at"]
                + MIN_RING_SECONDS_BEFORE_ANSWERED_ELSEWHERE,
        }

    def session_state(self, user_id: str) -> dict[str, Any]:
        self._require_authorized(user_id)
        self._purge_session()
        session = self._session
        active = bool(session and session["state"] == STATE_RINGING)
        # Sessione terminata ma non ancora scaduta: l'app la vede per
        # chiudere la schermata chiamata con l'esito giusto.
        visible = session if session and (
            active or session["expires_at"] > self._now()) else None
        return {
            "ok": True,
            "active": active,
            "server_time": int(self._now()),
            "capabilities": self.capabilities(),
            "push_diagnostics": self.push_diagnostics(),
            "session": self._session_payload(visible) if visible else None,
            "last_session": self._last_session,
        }

    def _require_session(
            self, session_id: Any) -> dict[str, Any]:
        self._purge_session()
        session = self._session
        if not session or not isinstance(session_id, str) \
                or session["session_id"] != session_id:
            raise DoorbellError(
                404, "Chiamata citofono non trovata o scaduta.",
                "doorbell_session_not_found")
        return session

    # ----------------------------------------------------------------- push
    async def _async_credential(self) -> dict[str, Any] | None:
        """Service account da file (consigliato) o opzioni; mai loggato."""
        path = self._opt(OPT_FIREBASE_SA_PATH)
        if path:
            resolved = Path(path)
            if not resolved.is_absolute():
                config = getattr(self.hass, "config", None)
                base = None
                if config is not None and hasattr(config, "path"):
                    base = config.path()
                elif config is not None:
                    base = getattr(config, "config_dir", None)
                if base:
                    resolved = Path(base) / resolved
            try:
                executor = getattr(
                    self.hass, "async_add_executor_job", None)
                if callable(executor):
                    content = await executor(
                        resolved.read_text, "utf-8")
                else:
                    content = await asyncio.to_thread(
                        resolved.read_text, encoding="utf-8")
            except OSError:
                raise DoorbellError(
                    503, "File service account Firebase non leggibile "
                    "dal percorso configurato.",
                    "firebase_credential_unreadable") from None
            return parse_service_account(content)
        raw = self._opt(OPT_FIREBASE_SA_JSON)
        if raw:
            return parse_service_account(raw)
        return None

    async def _async_fcm_client(self) -> FcmClient | None:
        credential = await self._async_credential()
        if credential is None:
            return None
        project = self._opt(OPT_FIREBASE_PROJECT_ID) \
            or credential.get("project_id")
        if not project:
            raise DoorbellError(
                503, "Project ID Firebase mancante: impostalo nelle "
                "opzioni o usa un service account che lo contiene.",
                "firebase_project_missing")
        session = self._http_session
        if session is None:
            try:
                from homeassistant.helpers.aiohttp_client import (
                    async_get_clientsession)
                session = async_get_clientsession(self.hass)
            except Exception as err:  # noqa: BLE001
                raise DoorbellError(
                    503, "Sessione HTTP Home Assistant non disponibile.",
                    "firebase_unavailable") from err
        client = FcmClient(session, credential, project, now=self._now)
        if self._fcm_client is not None \
                and self._fcm_fingerprint == client.fingerprint:
            return self._fcm_client
        self._fcm_client = client
        self._fcm_fingerprint = client.fingerprint
        return client

    def _push_targets(
            self, exclude_user_ids: Any = None,
    ) -> list[tuple[str, dict[str, Any]]]:
        self._prune_tokens()
        excluded = set(exclude_user_ids or ())
        return [(device_id, entry)
                for device_id, entry in self.fcm_tokens.items()
                if entry.get("user_id") not in excluded]

    async def _async_push(
            self, data: dict[str, str], *, ttl_seconds: int,
            collapse_key: str, priority: str = "HIGH",
            exclude_user_ids: Any = None,
    ) -> dict[str, Any]:
        result = await self._async_push_inner(
            data, ttl_seconds=ttl_seconds, collapse_key=collapse_key,
            priority=priority, exclude_user_ids=exclude_user_ids)
        self._last_push = {
            "kind": data.get("type"),
            "session_id": data.get("session_id"),
            "at": int(self._now()),
            "targets": result.get("targets", 0),
            "sent": result.get("sent", 0),
            "failed": result.get("failed", 0),
            "error": result.get("error") or result.get("error_code"),
            "configured": result.get("configured"),
            "attempt": int(data["attempt"]) if str(
                data.get("attempt") or "").isdigit() else 1,
        }
        return result

    async def _async_push_inner(
            self, data: dict[str, str], *, ttl_seconds: int,
            collapse_key: str, priority: str = "HIGH",
            exclude_user_ids: Any = None,
    ) -> dict[str, Any]:
        targets = self._push_targets(exclude_user_ids)
        summary: dict[str, Any] = {
            "configured": self.capabilities()["firebase_configured"],
            "targets": len(targets), "sent": 0, "failed": 0,
            "unregistered_removed": 0}
        if not targets:
            return summary
        try:
            client = await self._async_fcm_client()
        except DoorbellError as err:
            _LOGGER.warning(
                "Habix Citofono: push non inviata (%s)", err.code)
            summary["error_code"] = err.code
            summary["error"] = err.code
            summary["failed"] = len(targets)
            return summary
        if client is None:
            _LOGGER.warning(
                "Habix Citofono: Firebase non configurato, "
                "suonata senza push")
            summary["failed"] = len(targets)
            summary["error"] = "firebase_not_configured"
            return summary
        results = await asyncio.gather(*(
            client.async_send(
                entry["token"], data, ttl_seconds=ttl_seconds,
                collapse_key=collapse_key, priority=priority)
            for _, entry in targets), return_exceptions=True)
        changed = False
        for (device_id, _), result in zip(targets, results):
            if isinstance(result, Exception):
                summary["failed"] += 1
                summary.setdefault("error", type(result).__name__)
                _LOGGER.warning(
                    "Habix Citofono: invio push fallito (%s)",
                    type(result).__name__)
                continue
            if result["ok"]:
                summary["sent"] += 1
            else:
                summary["failed"] += 1
                summary.setdefault(
                    "error", result["error_code"]
                    or f"HTTP {result['status']}")
                _LOGGER.warning(
                    "Habix Citofono: push rifiutata da FCM "
                    "(HTTP %s, %s)", result["status"],
                    result["error_code"] or "senza codice")
                if result["unregistered"]:
                    self.fcm_tokens.pop(device_id, None)
                    summary["unregistered_removed"] += 1
                    changed = True
        if changed:
            await self._async_save_tokens()
        return summary

    async def _async_push_ring(
            self, session: dict[str, Any],
            attempt: int = 1) -> dict[str, Any]:
        caps = self.capabilities()
        ttl = max(0, int(session["expires_at"] - self._now()))
        return await self._async_push(
            {
                "type": "habix_doorbell_ring",
                "session_id": session["session_id"],
                "state": STATE_RINGING,
                "title": self._doorbell_name(),
                "body": "Qualcuno sta suonando",
                "expires_at": str(session["expires_at"]),
                "ring_count": str(session["ring_count"]),
                "attempt": str(attempt),
                "created_at": str(session["created_at"]),
                "snapshot_available":
                    str(caps["snapshot_configured"]).lower(),
                "camera_available":
                    str(caps["camera_configured"]).lower(),
                "lock_available": str(caps["lock_configured"]).lower(),
            },
            ttl_seconds=ttl,
            collapse_key=f"habix-doorbell-{session['session_id']}")

    def _is_missed(self, session: dict[str, Any]) -> bool:
        return (
            session.get("state") == STATE_EXPIRED
            and not session.get("answered_elsewhere")
            and not session.get("answered_by")
            and session.get("open_state") != "opened"
            and not session.get("rejected_by_user_id"))

    def _schedule_push_update(self, session: dict[str, Any]) -> None:
        if self._is_missed(session):
            coro = self._async_push_missed(session)
        elif session.get("state") == STATE_ANSWERED_ELSEWHERE:
            coro = self._async_push_answered(session)
        else:
            coro = self._async_push_update(session)
        hass = self.hass
        if hass is not None and hasattr(hass, "async_create_task"):
            hass.async_create_task(coro)
        else:
            try:
                asyncio.get_running_loop().create_task(coro)
            except RuntimeError:
                coro.close()

    async def _async_push_missed(
            self, session: dict[str, Any]) -> dict[str, Any]:
        """Chiamata persa persistente, una sola volta per sessione."""
        if session.get("missed_push_sent"):
            return {"configured": True, "targets": 0, "sent": 0,
                    "failed": 0, "duplicate": True}
        session["missed_push_sent"] = True
        caps = self.capabilities()
        summary = await self._async_push(
            {
                "type": "habix_doorbell_missed",
                "session_id": session["session_id"],
                "state": STATE_EXPIRED,
                "title": "Chiamata citofono persa",
                "body": self._doorbell_name(),
                "created_at": str(session.get("created_at")
                                  or int(self._now())),
                "ended_at": str(session.get("ended_at")
                                or int(self._now())),
                "snapshot_available":
                    str(caps["snapshot_configured"]).lower(),
            },
            ttl_seconds=86400,
            collapse_key=f"habix-doorbell-missed-{session['session_id']}")
        _LOGGER.info(
            "Habix Citofono: chiamata persa sessione=%s "
            "push targets=%s sent=%s failed=%s",
            session["session_id"][:8], summary.get("targets"),
            summary.get("sent"), summary.get("failed"))
        return summary

    async def _async_push_answered(
            self, session: dict[str, Any]) -> dict[str, Any]:
        """Traccia discreta per gli altri: chi ha risposto, una volta.

        Niente notifica a chi ha risposto da telefono; risposta da
        posto interno = "da casa". L'app la mostra su canale
        silenzioso (niente suono/vibrazione aggiuntivi), persistente
        finche' scartata, con ora e snapshot se disponibile.
        """
        if session.get("answered_push_sent"):
            return {"configured": True, "targets": 0, "sent": 0,
                    "failed": 0, "duplicate": True}
        session["answered_push_sent"] = True
        caps = self.capabilities()
        name = session.get("answered_by_name") or ""
        title = (f"Citofono: risposto da {name}" if name
                 else "Citofono: risposto da casa")
        exclude = []
        if session.get("answered_from") == "phone" \
                and session.get("answered_by_user_id"):
            exclude = [session["answered_by_user_id"]]
        summary = await self._async_push(
            {
                "type": "habix_doorbell_answered",
                "session_id": session["session_id"],
                "state": session.get("state", STATE_RINGING),
                "title": title,
                "body": self._doorbell_name(),
                "answered_by_name": name,
                "answered_from": session.get(
                    "answered_from", "home"),
                "created_at": str(session.get("created_at")
                                  or int(self._now())),
                "answered_at": str(session.get("answered_at")
                                   or int(self._now())),
                "snapshot_available":
                    str(caps["snapshot_configured"]).lower(),
            },
            ttl_seconds=86400,
            collapse_key=(
                f"habix-doorbell-answered-{session['session_id']}"),
            exclude_user_ids=exclude)
        _LOGGER.info(
            "Habix Citofono: risposto sessione=%s from=%s "
            "push targets=%s sent=%s failed=%s",
            session["session_id"][:8],
            session.get("answered_from"), summary.get("targets"),
            summary.get("sent"), summary.get("failed"))
        return summary

    @staticmethod
    def _first_name(raw: Any) -> str | None:
        if not isinstance(raw, str):
            return None
        text = raw.strip()
        if not text or "@" in text:
            return None
        first = text.split()[0].strip(".,;:")
        return first[:40] if first else None

    async def _async_user_first_name(
            self, user_id: str) -> str | None:
        """Nome persona HA (preferito) o nome utente, solo nome."""
        states = getattr(self.hass, "states", None)
        async_all = getattr(states, "async_all", None)
        if callable(async_all):
            try:
                for state in async_all("person"):
                    attrs = getattr(state, "attributes", None) or {}
                    if attrs.get("user_id") == user_id:
                        name = self._first_name(
                            attrs.get("friendly_name"))
                        if name:
                            return name
            except Exception:  # noqa: BLE001 - nome best-effort
                pass
        auth = getattr(self.hass, "auth", None)
        get_user = getattr(auth, "async_get_user", None)
        if callable(get_user):
            try:
                user = await get_user(user_id)
            except Exception:  # noqa: BLE001 - nome best-effort
                user = None
            if user is not None:
                return self._first_name(getattr(user, "name", None))
        return None

    def _record_phone_answer(
            self, session: dict[str, Any], device_id: str,
            user_id: str, name: str | None) -> bool:
        """Prima risposta da telefono: registra e avvisa gli altri.

        Ritorna True solo per la prima risposta della sessione:
        risposte successive (altro telefono) non duplicano la
        notifica e non cambiano il nome gia' comunicato.
        """
        if not any(e["device_id"] == device_id
                   for e in session.get("answered_by", [])):
            session.setdefault("answered_by", []).append(
                {"device_id": device_id, "user_id": user_id,
                 "at": int(self._now())})
        if session.get("answered_push_sent") \
                or session.get("answered_from"):
            return False
        session.pop("answered_elsewhere_pending_until", None)
        session["answered_elsewhere"] = False
        self._cancel_answered_elsewhere_timer()
        session["answered_from"] = "phone"
        session["answered_by_user_id"] = user_id
        session["answered_by_device_id"] = device_id
        session["answered_by_name"] = name
        session["answered_at"] = int(self._now())
        hass = self.hass
        coro = self._async_push_answered(session)
        if hass is not None and hasattr(hass, "async_create_task"):
            hass.async_create_task(coro)
        else:
            try:
                asyncio.get_running_loop().create_task(coro)
            except RuntimeError:
                coro.close()
        return True

    async def async_answer(
            self, session_id: Any, device_id: str,
            user_id: str) -> dict[str, Any]:
        """Rispondi esplicito dall'app (anche senza microfono)."""
        self._require_authorized(user_id)
        session = self._require_session(session_id)
        if session["state"] != STATE_RINGING:
            raise DoorbellError(
                409, "Chiamata già terminata.",
                "doorbell_session_ended",
                {"session": self._session_payload(session)})
        name = await self._async_user_first_name(user_id)
        first = self._record_phone_answer(
            session, device_id, user_id, name)
        return {"ok": True, "already_answered": not first,
                "session": self._session_payload(session)}

    async def _async_push_update(
            self, session: dict[str, Any]) -> dict[str, Any]:
        """Esito agli altri telefoni: chiudono la schermata chiamata."""
        summary = await self._async_push(
            {
                "type": "habix_doorbell_update",
                "session_id": session["session_id"],
                "state": session["state"],
                "open_state": session.get("open_state", "idle"),
                "ended_at": str(session.get("ended_at") or int(self._now())),
            },
            ttl_seconds=60,
            collapse_key=f"habix-doorbell-{session['session_id']}")
        _LOGGER.info(
            "Habix Citofono: esito sessione=%s state=%s "
            "push targets=%s sent=%s failed=%s",
            session["session_id"][:8], session.get("state"),
            summary.get("targets"), summary.get("sent"),
            summary.get("failed"))
        return summary

    # -------------------------------------------------------- apri / rifiuta
    def _lock_state(self) -> str | None:
        entity_id = self._opt(OPT_DOORBELL_LOCK_ENTITY)
        states = getattr(self.hass, "states", None)
        if not entity_id or states is None:
            return None
        try:
            state = states.get(entity_id)
        except Exception:  # noqa: BLE001
            return None
        return str(state.state) if state is not None else None

    async def async_open(
            self, session_id: Any, device_id: str, user_id: str,
            idempotency_key: Any = None) -> dict[str, Any]:
        """Apre la serratura una sola volta per sessione.

        Ripetizioni (doppio tocco, retry rete, altro telefono) non
        richiamano ``lock.unlock``: ritornano lo stesso esito con
        ``already_opened``. Feedback onesto: ``lock_feedback`` dice
        se lo sblocco è stato osservato nello stato entità o se è
        solo riuscito il servizio (serrature momentanee possono
        tornare ``locked`` prima dell'osservazione).
        """
        self._require_authorized(user_id)
        async with self._action_lock:
            session = self._require_session(session_id)
            if session.get("open_state") == "opened":
                return {"ok": True, "already_opened": True,
                        "session": self._session_payload(session)}
            if session["state"] != STATE_RINGING:
                raise DoorbellError(
                    409, "Chiamata già terminata: apertura non "
                    "possibile.", "doorbell_session_ended",
                    {"session": self._session_payload(session)})
            entity_id = self._opt(OPT_DOORBELL_LOCK_ENTITY)
            if not entity_id:
                raise DoorbellError(
                    503, "Serratura citofono non configurata nelle "
                    "opzioni Habix Confirm.", "doorbell_lock_missing")
            session["open_state"] = "opening"
            session["lock_state_before"] = self._lock_state()
            if isinstance(idempotency_key, str) and idempotency_key:
                session["open_idempotency_key"] = idempotency_key[:128]
            observed: list[str] = []
            try:
                await self.hass.services.async_call(
                    "lock", "unlock", {"entity_id": entity_id},
                    blocking=True)
            except Exception as err:  # noqa: BLE001
                session["open_state"] = "failed"
                _LOGGER.warning(
                    "Habix Citofono: lock.unlock fallito (%s)",
                    type(err).__name__)
                raise DoorbellError(
                    503, "Apertura non riuscita: la serratura non ha "
                    "risposto. Puoi riprovare.",
                    "doorbell_open_failed",
                    {"session": self._session_payload(session)}) from err
            deadline = self._now() + self._lock_wait_seconds
            while True:
                state = self._lock_state()
                if state and state not in observed:
                    observed.append(state)
                if state in ("unlocked", "unlocking", "open", "opening"):
                    break
                if self._now() >= deadline:
                    break
                await asyncio.sleep(0.2)
            unlocked_seen = any(
                state in ("unlocked", "unlocking", "open", "opening")
                for state in observed)
            session["open_state"] = "opened"
            session["opened_by_user_id"] = user_id
            session["opened_by_device_id"] = device_id
            session["lock_states_observed"] = observed
            session["lock_feedback"] = (
                "unlocked_observed" if unlocked_seen
                else "service_ok_state_unchanged")
            # Aprire non chiude la chiamata: live/audio restano
            # negoziabili e si può ancora rifiutare/terminare.
            session["opened_at"] = int(self._now())
            payload = self._session_payload(session)
            payload["lock_state_before"] = session.get("lock_state_before")
            payload["lock_states_observed"] = observed
        self._schedule_push_update(session)
        return {"ok": True, "already_opened": False, "session": payload}

    async def async_reject(
            self, session_id: Any, device_id: str,
            user_id: str) -> dict[str, Any]:
        """Rifiuta la chiamata; servizio di rifiuto opzionale.

        Senza servizio configurato il rifiuto è locale (chiude la
        sessione e avvisa gli altri telefoni). Con servizio (es. uno
        script che parla col citofono) viene chiamato senza dati:
        schemi servizio arbitrari non devono rompersi per campi
        sconosciuti. Se il servizio fallisce la sessione si chiude
        comunque e ``reject_state`` dichiara il fallimento.
        """
        self._require_authorized(user_id)
        async with self._action_lock:
            session = self._require_session(session_id)
            if session["state"] == STATE_REJECTED:
                return {"ok": True, "already_rejected": True,
                        "session": self._session_payload(session)}
            if session["state"] != STATE_RINGING:
                raise DoorbellError(
                    409, "Chiamata già terminata.",
                    "doorbell_session_ended",
                    {"session": self._session_payload(session)})
            session["rejected_by_user_id"] = user_id
            session["rejected_by_device_id"] = device_id
            service = self._opt(OPT_DOORBELL_REJECT_SERVICE)
            if service:
                domain, _, name = service.partition(".")
                try:
                    await self.hass.services.async_call(
                        domain, name, {}, blocking=True)
                    session["reject_state"] = "service_ok"
                except Exception as err:  # noqa: BLE001
                    session["reject_state"] = "service_failed"
                    _LOGGER.warning(
                        "Habix Citofono: servizio rifiuto fallito (%s)",
                        type(err).__name__)
            else:
                session["reject_state"] = "local_only"
            self._finish_session(
                STATE_REJECTED, reason="rejected",
                user_id=user_id, device_id=device_id)
            payload = self._session_payload(session)
            payload["reject_state"] = session["reject_state"]
        self._schedule_push_update(session)
        return {"ok": True, "already_rejected": False, "session": payload}

    # -------------------------------------------------------------- snapshot
    def _entity_object(self, entity_id: str) -> Any | None:
        data = getattr(self.hass, "data", None)
        if not isinstance(data, dict):
            return None
        component = data.get(entity_id.split(".", 1)[0])
        get_entity = getattr(component, "get_entity", None)
        if not callable(get_entity):
            return None
        try:
            return get_entity(entity_id)
        except Exception:  # noqa: BLE001
            return None

    async def _async_fetch_snapshot(
            self, entity_id: str) -> tuple[bytes, str]:
        domain = entity_id.split(".", 1)[0]
        if domain == "camera":
            try:
                from homeassistant.components.camera import async_get_image
            except ImportError:
                async_get_image = None  # type: ignore[assignment]
            if async_get_image is not None:
                image = await async_get_image(
                    self.hass, entity_id, timeout=10)
                content = getattr(image, "content", None)
                if content:
                    return content, getattr(
                        image, "content_type", None) or "image/jpeg"
                raise DoorbellError(
                    503, "Snapshot citofono non disponibile.",
                    "doorbell_snapshot_unavailable")
            entity = self._entity_object(entity_id)
            method = getattr(entity, "async_camera_image", None)
            if callable(method):
                content = method()
                if inspect.isawaitable(content):
                    content = await content
                if content:
                    return content, getattr(
                        entity, "content_type", None) or "image/jpeg"
        elif domain == "image":
            entity = self._entity_object(entity_id)
            method = getattr(entity, "async_image", None)
            if callable(method):
                content = method()
                if inspect.isawaitable(content):
                    content = await content
                if content:
                    return content, getattr(
                        entity, "content_type", None) or "image/jpeg"
        raise DoorbellError(
            503, "Snapshot citofono non disponibile.",
            "doorbell_snapshot_unavailable")

    async def async_snapshot(
            self, user_id: str, session_id: Any = None,
            fresh: bool = False) -> tuple[bytes, str]:
        """Snapshot proxy autenticato; cache breve anti-raffica.

        Più telefoni che aprono la chiamata insieme condividono lo
        stesso scatto per pochi secondi (i citofoni cloud sono
        lenti a generarlo); ``fresh`` forza un nuovo scatto.
        """
        self._require_authorized(user_id)
        if session_id:
            self._require_session(session_id)
        entity_id = self._opt(OPT_DOORBELL_SNAPSHOT_ENTITY) \
            or self._opt(OPT_DOORBELL_CAMERA_ENTITY)
        if not entity_id:
            raise DoorbellError(
                503, "Snapshot citofono non configurato nelle opzioni "
                "Habix Confirm.", "doorbell_snapshot_missing")
        async with self._snapshot_lock:
            cache = self._snapshot_cache
            if not fresh and cache \
                    and cache["entity_id"] == entity_id \
                    and cache["at"] > self._now() \
                    - self._snapshot_cache_seconds:
                return cache["content"], cache["content_type"]
            try:
                content, content_type = await self._async_fetch_snapshot(
                    entity_id)
            except DoorbellError:
                raise
            except Exception as err:  # noqa: BLE001
                _LOGGER.warning(
                    "Habix Citofono: snapshot fallito (%s)",
                    type(err).__name__)
                raise DoorbellError(
                    503, "Snapshot citofono non disponibile.",
                    "doorbell_snapshot_unavailable") from err
            if not content_type.startswith("image/"):
                content_type = "application/octet-stream"
            self._snapshot_cache = {
                "entity_id": entity_id, "content": content,
                "content_type": content_type, "at": self._now()}
            return content, content_type

    # ---------------------------------------------------------------- WebRTC
    # Signaling verso la camera HA con la stessa API interna del
    # frontend (websocket camera/webrtc/get_client_config,
    # camera/webrtc/offer, camera/webrtc/candidate): qui inoltrata
    # via HTTP polling per l'app, che non ha una websocket HA.
    # Limiti dichiarati: funziona solo se la camera supporta WebRTC
    # nativo o un provider (es. go2rtc da stream RTSP); niente
    # transcodifica né fallback HLS nel backend, audio bidirezionale
    # solo se offer/provider lo negoziano. In caso contrario errore
    # onesto webrtc_not_supported e l'app ripiega su snapshot.
    def _camera_entity(self) -> tuple[str, Any]:
        entity_id = self._opt(OPT_DOORBELL_CAMERA_ENTITY)
        if not entity_id:
            raise DoorbellError(
                503, "Camera citofono non configurata nelle opzioni "
                "Habix Confirm.", "doorbell_camera_missing")
        entity = self._entity_object(entity_id)
        if entity is None:
            raise DoorbellError(
                503, "Camera citofono non trovata in Home Assistant.",
                "doorbell_camera_unavailable")
        return entity_id, entity

    @staticmethod
    def _webrtc_supported(entity: Any) -> bool | None:
        if getattr(entity, "webrtc_provider", None) is not None:
            return True
        try:
            from homeassistant.components.camera import Camera
        except ImportError:
            return None
        method = getattr(type(entity), "async_handle_async_webrtc_offer",
                         None)
        base = getattr(Camera, "async_handle_async_webrtc_offer", None)
        return method is not None and method is not base

    async def async_webrtc_config(self, user_id: str) -> dict[str, Any]:
        """Config client WebRTC nel formato del frontend HA.

        ``{configuration: {iceServers, iceTransportPolicy},
        dataChannel}`` da ``async_get_webrtc_client_configuration``
        della camera (include gli ICE server registrati in HA).
        """
        self._require_authorized(user_id)
        entity_id, entity = self._camera_entity()
        config: dict[str, Any] = {"configuration": {"iceServers": []},
                                  "dataChannel": None}
        method = getattr(
            entity, "async_get_webrtc_client_configuration", None)
        if callable(method):
            try:
                raw = method()
                if inspect.isawaitable(raw):
                    raw = await raw
                config = _serialize_webrtc_config(raw)
            except Exception as err:  # noqa: BLE001
                _LOGGER.warning(
                    "Habix Citofono: config WebRTC fallita (%s)",
                    type(err).__name__)
                raise DoorbellError(
                    503, "Configurazione video citofono non disponibile.",
                    "webrtc_config_unavailable") from err
        return {"ok": True, "entity_id": entity_id,
                "webrtc_supported": self._webrtc_supported(entity),
                **config}

    async def async_webrtc_offer(
            self, session_id: Any, device_id: str, user_id: str,
            offer_sdp: Any, wait_seconds: float = 0.0,
            client_started_at: Any = None,
            client_generation: Any = None,
            answered: Any = None,
    ) -> dict[str, Any]:
        """Avvia l'offer SDP e restituisce subito la sessione.

        Come il websocket HA, l'app deve ricevere subito
        ``webrtc_session_id`` per poter inviare i candidati ICE
        locali mentre la camera sta ancora producendo l'answer.
        Bloccare questa risposta fino all'answer (vecchio
        comportamento) ritardava i candidati di oltre 12 s e con
        BTicino/Netatmo la negoziazione restava in connessione.
        Answer/candidati/errori arrivano in polling da
        ``webrtc_messages``; ``wait_seconds`` resta solo per test e
        chiamanti interni che vogliono attendere l'answer.
        """
        self._require_authorized(user_id)
        session = self._require_session(session_id)
        if session["state"] != STATE_RINGING:
            raise DoorbellError(
                409, "Chiamata già terminata.", "doorbell_session_ended")
        if not isinstance(offer_sdp, str) or "v=0" not in offer_sdp \
                or len(offer_sdp) > 65536:
            raise DoorbellError(
                400, "Offer WebRTC non valido.", "webrtc_offer_invalid")
        entity_id, entity = self._camera_entity()
        if self._webrtc_supported(entity) is False:
            raise DoorbellError(
                501, "La camera citofono non supporta WebRTC in Home "
                "Assistant (nessun provider): usa lo snapshot.",
                "webrtc_not_supported")
        # Come il websocket camera/webrtc/offer di HA: chiama
        # sempre il metodo dell'entita'. Camera.async_handle...
        # delega al provider registrato (go2rtc) quando presente e
        # le camere native (BTicino) gestiscono offer/answer mode.
        # Chiamare il provider in diretta salterebbe stato e
        # capability dell'entita'. Provider solo se l'entita' non
        # espone un handler proprio.
        provider = getattr(entity, "webrtc_provider", None)
        provider_handler = getattr(
            provider, "async_handle_async_webrtc_offer", None)
        handler = getattr(entity, "async_handle_async_webrtc_offer", None)
        if self._webrtc_supported(entity) is False:
            handler = None
        if not callable(handler) and not callable(provider_handler):
            raise DoorbellError(
                501, "La camera citofono non supporta WebRTC in Home "
                "Assistant: usa lo snapshot.", "webrtc_not_supported")
        # Generazione client (app 0.5.8+): Rispondi/retry puo'
        # avviare una nuova negoziazione mentre la POST della
        # precedente e' ancora in volo. Se la vecchia offerta
        # arriva dopo la nuova, rifiutala prima dell'handler:
        # altrimenti la pulizia qui sotto chiuderebbe la sessione
        # corrente e il polling vedrebbe "Sessione video non
        # trovata". Tuple confrontabile anche dopo reload WebView
        # (nuovo avvio, generazione che riparte da 1).
        client_key: tuple[int, int] | None = None
        try:
            started = int(client_started_at or 0)
            generation = int(client_generation or 0)
        except (TypeError, ValueError):
            started = generation = 0
        if started > 0 and generation > 0:
            client_key = (started, generation)
            latest_key = (device_id, session["session_id"])
            latest = self._webrtc_latest_client.get(latest_key)
            if latest is not None and client_key <= latest:
                raise DoorbellError(
                    409, "Sessione video sostituita da una "
                    "negoziazione piu' recente.",
                    "webrtc_session_superseded")
            self._webrtc_latest_client[latest_key] = client_key
        self._purge_webrtc_tombstones()
        # Un telefono, una sessione video: retry/Rispondi non deve
        # lasciare la precedente offerta pending a occupare l'unico
        # peer slot di camere come BTicino. Chiudi le vecchie dello
        # stesso dispositivo prima di registrare la nuova.
        for old_id, old in list(self._webrtc.items()):
            if old.get("device_id") == device_id \
                    and not old.get("closed"):
                self._close_webrtc(old_id, reason="superseded")
        webrtc_id = uuid.uuid4().hex
        entry: dict[str, Any] = {
            "webrtc_session_id": webrtc_id,
            "call_session_id": session["session_id"],
            "device_id": device_id, "user_id": user_id,
            "entity_id": entity_id, "messages": [], "seq": 0,
            "closed": False, "closed_at": None,
            "closed_reason": None, "client_key": client_key,
            "created_at": int(self._now()),
            "answer_event": asyncio.Event(),
            "handler_started": asyncio.Event(),
            "handler_state": "starting",
            "handler_task": None,
            "answer_count": 0, "remote_candidate_count": 0,
            "local_candidate_count": 0, "error_count": 0,
            "last_error_code": None, "last_error_message": None,
            "offer_summary": _offer_summary(offer_sdp),
            "handler_kind": "entity" if callable(handler)
            else "provider",
        }
        self._webrtc[webrtc_id] = entry
        # Solo Rispondi conta come risposta: il live iniziale
        # (audio recvonly) e' solo guardare, non deve sopprimere
        # la chiamata persa ne' attribuire la risposta a chi guarda.
        # App nuove dichiarano answered; app vecchie si riconoscono
        # dall'audio sendrecv/sendonly (microfono) nell'offerta.
        explicit = answered is True or (
            isinstance(answered, str)
            and answered.lower() in ("1", "true", "yes"))
        if explicit or _offer_has_talkback(offer_sdp):
            name = await self._async_user_first_name(user_id)
            self._record_phone_answer(session, device_id, user_id, name)
        _LOGGER.info(
            "Habix Citofono: offer WebRTC avviata entity=%s "
            "handler=%s summary=%s", entity_id,
            entry["handler_kind"], entry["offer_summary"])
        entry["handler_task"] = asyncio.create_task(
            self._async_run_webrtc_offer(
                entry, entity, provider_handler, handler, offer_sdp))
        # Lascia partire l'handler (registrazione sessione camera)
        # senza attendere answer: l'app riceve subito l'id e puo'
        # inviare i candidati locali in parallelo.
        await asyncio.sleep(0)
        if wait_seconds > 0 and not entry["answer_event"].is_set():
            try:
                await asyncio.wait_for(
                    entry["answer_event"].wait(), timeout=wait_seconds)
            except asyncio.TimeoutError:
                pass
        messages = list(entry["messages"])
        error = next((m for m in messages if m["type"] == "error"), None)
        answer = next(
            (m for m in messages if m["type"] == "answer"), None)
        if wait_seconds > 0 and error and not answer:
            self._close_webrtc(webrtc_id)
            raise DoorbellError(
                503, "Video citofono non disponibile: "
                + str(error.get("message") or "errore WebRTC"),
                "webrtc_error")
        return {
            "ok": True,
            "webrtc_session_id": webrtc_id,
            "state": "answered" if answer else "pending",
            "answer": answer["answer"] if answer else None,
            "messages": messages,
            "next_since": entry["seq"],
            "diagnostics": self._webrtc_diagnostics(entry),
        }

    def _purge_webrtc_tombstones(self) -> None:
        """Dimentica sessioni chiuse vecchie (tombstone polling).

        Una sessione sostituita/chiusa resta interrogabile per
        qualche minuto: il polling della negoziazione precedente
        riceve ``closed: true`` invece di un 404 che l'app
        mostrerebbe come errore della sessione corrente.
        """
        now = self._now()
        closed = [(eid, e) for eid, e in self._webrtc.items()
                  if e.get("closed")]
        for eid, entry in closed:
            if now - float(entry.get("closed_at") or now) > 180:
                del self._webrtc[eid]
        closed = sorted(
            ((eid, e) for eid, e in self._webrtc.items()
             if e.get("closed")),
            key=lambda item: float(item[1].get("closed_at") or 0))
        for eid, _entry in closed[:-20]:
            del self._webrtc[eid]

    async def _async_run_webrtc_offer(
            self, entry: dict[str, Any], entity: Any,
            provider_handler: Any, handler: Any,
            offer_sdp: str) -> None:
        """Esegue l'handler camera fuori dalla richiesta HTTP."""
        def send_message(message: Any) -> None:
            self._webrtc_incoming(entry, message)

        entry["handler_state"] = "running"
        entry["handler_started"].set()
        try:
            if callable(handler):
                result = handler(
                    offer_sdp, entry["webrtc_session_id"], send_message)
            else:
                result = provider_handler(
                    entity, offer_sdp, entry["webrtc_session_id"],
                    send_message)
            if inspect.isawaitable(result):
                await result
            entry["handler_state"] = "done"
            _LOGGER.info(
                "Habix Citofono: handler WebRTC terminato "
                "answers=%d remote_candidates=%d errors=%d",
                entry["answer_count"],
                entry["remote_candidate_count"], entry["error_count"])
        except asyncio.CancelledError:
            entry["handler_state"] = "cancelled"
            raise
        except Exception as err:  # noqa: BLE001
            entry["handler_state"] = "error"
            _LOGGER.warning(
                "Habix Citofono: offer WebRTC fallita (%s)",
                type(err).__name__)
            self._webrtc_incoming(entry, types.SimpleNamespace(
                code="webrtc_offer_failed",
                message="la camera non ha accettato la connessione "
                        f"WebRTC ({type(err).__name__})"))

    @staticmethod
    def _webrtc_diagnostics(entry: dict[str, Any]) -> dict[str, Any]:
        return {
            "handler_state": entry.get("handler_state"),
            "answer_received": bool(entry.get("answer_count")),
            "remote_candidates": entry.get(
                "remote_candidate_count", 0),
            "local_candidates": entry.get("local_candidate_count", 0),
            "errors": entry.get("error_count", 0),
            "last_error_code": entry.get("last_error_code"),
            "last_error_message": entry.get("last_error_message"),
            "handler_kind": entry.get("handler_kind"),
            "closed": bool(entry.get("closed")),
            "closed_reason": entry.get("closed_reason"),
            "client_generation": (
                entry["client_key"][1]
                if entry.get("client_key") else None),
            "offer": entry.get("offer_summary"),
        }

    def _webrtc_incoming(
            self, entry: dict[str, Any], message: Any) -> None:
        """Messaggio camera -> buffer polling (answer/candidate/error)."""
        if entry["closed"]:
            return
        kind = type(message).__name__
        payload: dict[str, Any] | None = None
        if kind == "WebRTCAnswer" or hasattr(message, "answer"):
            payload = {"type": "answer",
                       "answer": str(getattr(message, "answer", ""))}
        elif kind == "WebRTCCandidate" or hasattr(message, "candidate"):
            payload = {"type": "candidate",
                       "candidate": _serialize_candidate(
                           getattr(message, "candidate", None))}
        elif kind == "WebRTCError" or hasattr(message, "code"):
            payload = {"type": "error",
                       "code": str(getattr(message, "code", "webrtc")),
                       "message": str(getattr(message, "message", ""))}
        if payload is None:
            return
        if payload["type"] == "answer":
            entry["answer_count"] = entry.get("answer_count", 0) + 1
        elif payload["type"] == "candidate":
            entry["remote_candidate_count"] = entry.get(
                "remote_candidate_count", 0) + 1
        elif payload["type"] == "error":
            entry["error_count"] = entry.get("error_count", 0) + 1
            entry["last_error_code"] = payload.get("code")
            entry["last_error_message"] = payload.get("message")
        _LOGGER.info(
            "Habix Citofono: messaggio WebRTC camera type=%s "
            "answers=%d remote_candidates=%d errors=%d",
            payload["type"], entry.get("answer_count", 0),
            entry.get("remote_candidate_count", 0),
            entry.get("error_count", 0))
        entry["seq"] += 1
        payload["seq"] = entry["seq"]
        entry["messages"].append(payload)
        # Buffer limitato: candidati ICE sono pochi; oltre, l'app è
        # troppo indietro e deve rifare l'offer.
        entry["messages"] = entry["messages"][-200:]
        if payload["type"] in ("answer", "error"):
            entry["answer_event"].set()

    def _require_webrtc(
            self, webrtc_session_id: Any, device_id: str,
            user_id: str) -> dict[str, Any]:
        self._require_authorized(user_id)
        entry = self._webrtc.get(str(webrtc_session_id or ""))
        if not entry or entry["device_id"] != device_id \
                or entry["user_id"] != user_id:
            raise DoorbellError(
                404, "Sessione video non trovata.",
                "webrtc_session_not_found")
        return entry

    def webrtc_messages(
            self, webrtc_session_id: Any, device_id: str, user_id: str,
            since: Any = 0) -> dict[str, Any]:
        entry = self._require_webrtc(webrtc_session_id, device_id, user_id)
        try:
            since_seq = max(0, int(since or 0))
        except (TypeError, ValueError):
            since_seq = 0
        return {
            "ok": True,
            "webrtc_session_id": entry["webrtc_session_id"],
            "closed": entry["closed"],
            "closed_reason": entry.get("closed_reason"),
            "messages": [m for m in entry["messages"]
                         if m["seq"] > since_seq],
            "next_since": entry["seq"],
            "diagnostics": self._webrtc_diagnostics(entry),
        }

    async def async_webrtc_candidate(
            self, webrtc_session_id: Any, device_id: str, user_id: str,
            candidate: Any) -> dict[str, Any]:
        """Candidato ICE locale dell'app -> camera HA."""
        entry = self._require_webrtc(webrtc_session_id, device_id, user_id)
        if entry["closed"]:
            raise DoorbellError(
                409, "Sessione video chiusa.", "webrtc_session_closed")
        parsed = _parse_candidate(candidate)
        # L'app invia candidati appena riceve l'id, come il
        # frontend HA: attendi solo che l'handler camera sia
        # partito/abbia registrato la sessione, non l'answer.
        try:
            await asyncio.wait_for(
                entry["handler_started"].wait(), timeout=2)
        except asyncio.TimeoutError:
            _LOGGER.warning(
                "Habix Citofono: candidato locale prima dell'avvio "
                "handler WebRTC; inoltro comunque")
        _, entity = self._camera_entity()
        provider = getattr(entity, "webrtc_provider", None)
        provider_method = getattr(
            provider, "async_on_webrtc_candidate", None)
        method = getattr(entity, "async_on_webrtc_candidate", None)
        if not callable(provider_method) and not callable(method):
            raise DoorbellError(
                501, "La camera non accetta candidati ICE.",
                "webrtc_not_supported")
        try:
            if callable(method):
                result = method(entry["webrtc_session_id"],
                                _make_ice_candidate(parsed))
            else:
                result = provider_method(
                    entity, entry["webrtc_session_id"],
                    _make_ice_candidate(parsed))
            if inspect.isawaitable(result):
                await result
            entry["local_candidate_count"] = entry.get(
                "local_candidate_count", 0) + 1
            _LOGGER.info(
                "Habix Citofono: candidato ICE locale inoltrato "
                "count=%d answers=%d remote_candidates=%d",
                entry["local_candidate_count"],
                entry.get("answer_count", 0),
                entry.get("remote_candidate_count", 0))
        except Exception as err:  # noqa: BLE001
            _LOGGER.warning(
                "Habix Citofono: candidato ICE rifiutato (%s)",
                type(err).__name__)
            raise DoorbellError(
                503, "Candidato video rifiutato dalla camera.",
                "webrtc_candidate_failed") from err
        return {"ok": True,
                "diagnostics": self._webrtc_diagnostics(entry)}

    def webrtc_close(
            self, webrtc_session_id: Any, device_id: str,
            user_id: str) -> dict[str, Any]:
        entry = self._require_webrtc(webrtc_session_id, device_id, user_id)
        self._close_webrtc(entry["webrtc_session_id"],
                           reason="client_close")
        return {"ok": True, "closed": True,
                "closed_reason": entry.get("closed_reason")}

    def _close_webrtc(self, webrtc_session_id: str,
                      reason: str = "closed") -> None:
        # Tombstone, non pop: polling/candidati tardivi della
        # negoziazione sostituita devono vedere closed=true,
        # non 404. La camera viene chiusa una sola volta.
        entry = self._webrtc.get(webrtc_session_id)
        if not entry or entry["closed"]:
            return
        entry["closed"] = True
        entry["closed_at"] = self._now()
        entry["closed_reason"] = reason
        entry["answer_event"].set()
        # Non cancellare l'handler: con BTicino puo' essere in
        # attesa dell'ack Netatmo; cancellarlo impedirebbe la
        # terminate della sessione appena creata e lascerebbe il
        # peer slot occupato. close_webrtc_session dell'entita'
        # fa terminare l'handler in modo pulito.
        entity = self._entity_object(entry["entity_id"])
        provider = getattr(entity, "webrtc_provider", None)
        closers = [getattr(entity, "close_webrtc_session", None),
                   getattr(provider, "close_webrtc_session", None)]
        for close in closers:
            if callable(close):
                try:
                    close(webrtc_session_id)
                except Exception:  # noqa: BLE001 - pulizia best effort
                    _LOGGER.debug("Chiusura sessione WebRTC fallita",
                                  exc_info=True)
                break


def _offer_has_talkback(offer_sdp: str) -> bool:
    """Audio in invio nell'offerta = microfono = Rispondi.

    Il live iniziale e' audio/video recvonly: guardare non e'
    rispondere. Serve per le app che non dichiarano ``answered``.
    """
    kind = None
    for raw in offer_sdp.splitlines():
        line = raw.strip()
        if line.startswith("m="):
            parts = line[2:].split()
            kind = parts[0] if parts else None
        elif kind == "audio" and line in ("a=sendrecv", "a=sendonly"):
            return True
    return False


def _offer_summary(offer_sdp: str) -> dict[str, Any]:
    """Diagnostica offer senza SDP/candidati/credenziali ICE."""
    media: list[dict[str, Any]] = []
    current: dict[str, Any] | None = None
    for raw in offer_sdp.splitlines():
        line = raw.strip()
        if line.startswith("m="):
            parts = line[2:].split()
            current = {"kind": parts[0] if parts else "?",
                       "direction": None, "codecs": [],
                       "payload_types": parts[3:] if len(parts) > 3 else [],
                       "mid": None, "msid": 0, "ssrc": 0,
                       "rtcp_mux": False, "bundle_only": False,
                       "candidate_types": [], "candidates": 0}
            media.append(current)
        elif current is not None and line in (
                "a=sendrecv", "a=recvonly", "a=sendonly",
                "a=inactive"):
            current["direction"] = line[2:]
        elif current is not None and line.startswith("a=rtpmap:"):
            codec = line.split(None, 1)[-1].split("/", 1)[0]
            pt = line[len("a=rtpmap:"):].split(None, 1)[0]
            entry = f"{pt}:{codec}"
            if entry not in current["codecs"]:
                current["codecs"].append(entry)
        elif current is not None and line.startswith("a=mid:"):
            current["mid"] = line[len("a=mid:"):]
        elif current is not None and line.startswith("a=msid:"):
            current["msid"] += 1
        elif current is not None and line.startswith("a=ssrc:"):
            current["ssrc"] += 1
        elif current is not None and line == "a=rtcp-mux":
            current["rtcp_mux"] = True
        elif current is not None and line == "a=bundle-only":
            current["bundle_only"] = True
        elif current is not None and line.startswith("a=candidate:"):
            current["candidates"] += 1
            fields = line.split()
            if "typ" in fields:
                typ = fields[fields.index("typ") + 1]
                if typ not in current["candidate_types"]:
                    current["candidate_types"].append(typ)
    return {"bytes": len(offer_sdp.encode()),
            "bundle": "a=group:BUNDLE" in offer_sdp,
            "ice_lite": "a=ice-lite" in offer_sdp,
            "media": media,
            "data_channel": any(m["kind"] == "application"
                                for m in media)}


# --------------------------------------------------------- serializzazione
_CAMEL_KEYS = {
    "ice_servers": "iceServers",
    "ice_transport_policy": "iceTransportPolicy",
    "data_channel": "dataChannel",
    "sdp_mid": "sdpMid",
    "sdp_mline_index": "sdpMLineIndex",
    "sdp_m_line_index": "sdpMLineIndex",
    "username": "username",
    "credential": "credential",
    "urls": "urls",
}


def _camelize(value: Any) -> Any:
    if isinstance(value, dict):
        return {_CAMEL_KEYS.get(str(k), str(k)): _camelize(v)
                for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [_camelize(v) for v in value]
    return value


def _to_plain(value: Any) -> Any:
    if value is None or isinstance(value, (str, int, float, bool)):
        return value
    as_dict = getattr(value, "as_dict", None)
    if callable(as_dict):
        return _to_plain(as_dict())
    if isinstance(value, dict):
        return {str(k): _to_plain(v) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [_to_plain(v) for v in value]
    fields = getattr(value, "__dataclass_fields__", None)
    if fields:
        return {name: _to_plain(getattr(value, name)) for name in fields}
    attrs = getattr(value, "__dict__", None)
    if isinstance(attrs, dict) and attrs:
        return {str(k): _to_plain(v) for k, v in attrs.items()
                if not str(k).startswith("_")}
    return str(value)


def _serialize_webrtc_config(raw: Any) -> dict[str, Any]:
    plain = _camelize(_to_plain(raw))
    if not isinstance(plain, dict):
        plain = {}
    configuration = plain.get("configuration")
    if not isinstance(configuration, dict):
        configuration = {"iceServers": []}
    configuration.setdefault("iceServers", [])
    return {"configuration": configuration,
            "dataChannel": plain.get("dataChannel")}


def _serialize_candidate(candidate: Any) -> dict[str, Any]:
    plain = _camelize(_to_plain(candidate))
    if not isinstance(plain, dict):
        return {"candidate": str(candidate or ""),
                "sdpMid": None, "sdpMLineIndex": None}
    return {
        "candidate": str(plain.get("candidate") or ""),
        "sdpMid": plain.get("sdpMid"),
        "sdpMLineIndex": plain.get("sdpMLineIndex"),
    }


def _parse_candidate(candidate: Any) -> dict[str, Any]:
    if isinstance(candidate, dict) and isinstance(
            candidate.get("candidate"), dict):
        candidate = candidate["candidate"]
    if not isinstance(candidate, dict) \
            or not isinstance(candidate.get("candidate"), str) \
            or len(candidate["candidate"]) > 4096:
        raise DoorbellError(
            400, "Candidato ICE non valido.", "webrtc_candidate_invalid")
    sdp_mid = candidate.get("sdpMid", candidate.get("sdp_mid"))
    sdp_index = candidate.get(
        "sdpMLineIndex", candidate.get(
            "sdp_m_line_index", candidate.get("sdp_mline_index")))
    if sdp_mid is not None and not isinstance(sdp_mid, str):
        raise DoorbellError(
            400, "Candidato ICE non valido.", "webrtc_candidate_invalid")
    if sdp_index is not None and not isinstance(sdp_index, int):
        raise DoorbellError(
            400, "Candidato ICE non valido.", "webrtc_candidate_invalid")
    return {"candidate": candidate["candidate"], "sdp_mid": sdp_mid,
            "sdp_mline_index": sdp_index}


class _IceCandidate:
    """Fallback compatibile con HA/BTicino se webrtc_models manca.

    Il campo canonico Home Assistant e' ``sdp_m_line_index``:
    BTicino lo legge in ``_flush_pending_candidates`` quando
    inoltra i candidati locali arrivati prima dell'answer.
    ``sdp_mline_index`` resta alias per i vecchi consumatori.
    """

    def __init__(self, candidate: str, sdp_mid: Any,
                 sdp_m_line_index: Any = None,
                 sdp_mline_index: Any = None) -> None:
        self.candidate = candidate
        self.sdp_mid = sdp_mid
        self._sdp_m_line_index = (
            sdp_mline_index if sdp_m_line_index is None
            else sdp_m_line_index)

    @property
    def sdp_m_line_index(self) -> Any:
        return self._sdp_m_line_index

    @sdp_m_line_index.setter
    def sdp_m_line_index(self, value: Any) -> None:
        self._sdp_m_line_index = value

    @property
    def sdp_mline_index(self) -> Any:
        return self._sdp_m_line_index

    @sdp_mline_index.setter
    def sdp_mline_index(self, value: Any) -> None:
        self._sdp_m_line_index = value


def _make_ice_candidate(parsed: dict[str, Any]) -> Any:
    try:
        from webrtc_models import RTCIceCandidateInit
    except Exception:  # noqa: BLE001 - fuori HA
        return _IceCandidate(
            parsed["candidate"], parsed["sdp_mid"],
            sdp_m_line_index=parsed["sdp_mline_index"])
    # Nome canonico HA/BTicino. Passare sdp_mline_index faceva
    # fallire il costruttore e ricadere nel fallback incompatibile.
    try:
        return RTCIceCandidateInit(
            candidate=parsed["candidate"], sdp_mid=parsed["sdp_mid"],
            sdp_m_line_index=parsed["sdp_mline_index"])
    except TypeError:
        pass
    try:
        return RTCIceCandidateInit(
            candidate=parsed["candidate"], sdp_mid=parsed["sdp_mid"],
            sdp_mline_index=parsed["sdp_mline_index"])
    except Exception:  # noqa: BLE001 - API cambiata: fallback completo
        return _IceCandidate(
            parsed["candidate"], parsed["sdp_mid"],
            sdp_m_line_index=parsed["sdp_mline_index"])
