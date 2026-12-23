"""Logica Habix Confirm: abbinamento, sfide monouso, verifica firma.

Il telefono firma con una chiave privata Android Keystore legata al
metodo registrato: impronta forte oppure, solo se l'impronta non è
disponibile, PIN/segno/password del telefono. Chiavi separate per
metodo: HA verifica la firma con la chiave del metodo dichiarato,
quindi il metodo nell'audit è provato dalla chiave, non creduto al
client. Nessun codice segreto (allarme/vault) passa dal telefono.
"""

from __future__ import annotations

import base64
import hashlib
import json
import logging
import re
import secrets
import time
import unicodedata
import uuid
from typing import Any

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

from homeassistant.core import HomeAssistant
from homeassistant.helpers.storage import Store

from .const import (
    AUTH_BIOMETRIC, AUTH_METHODS,
    CHALLENGE_TTL_SECONDS, DOMAIN, PAIRING_TTL_SECONDS,
)

_LOGGER = logging.getLogger(__name__)


def _hash(value: str) -> str:
    return hashlib.sha256(value.encode()).hexdigest()


def context_hash(data: dict[str, Any] | None) -> str:
    canonical = json.dumps(data or {}, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(canonical.encode()).hexdigest()


def canonical_payload(challenge: dict[str, Any]) -> bytes:
    return (
        "habix-confirm-v1\n"
        f"{challenge['challenge_id']}\n"
        f"{challenge['nonce']}\n"
        f"{challenge['action_id']}\n"
        f"{challenge['context_hash']}\n"
        f"{challenge['expires_at']}"
    ).encode()


def verify_signature(public_key_b64: str, payload: bytes, signature_b64: str) -> bool:
    try:
        public_key = serialization.load_der_public_key(
            base64.b64decode(public_key_b64)
        )
        if not isinstance(public_key, ec.EllipticCurvePublicKey):
            return False
        public_key.verify(
            base64.b64decode(signature_b64), payload, ec.ECDSA(hashes.SHA256())
        )
        return True
    except (InvalidSignature, ValueError, TypeError):
        return False


def sanitize_capabilities(data: Any) -> dict[str, Any]:
    """Capacità dichiarate dall'app, ridotte a valori noti e innocui.

    Servono solo a mostrare nel pannello cosa il telefono aveva al
    momento dell'abbinamento/attivazione: la policy vera è la chiave
    registrata in ``auth_keys``, mai questa dichiarazione.
    """
    if not isinstance(data, dict):
        return {}
    out: dict[str, Any] = {}
    status = data.get("biometric_status")
    if status in ("available", "none_enrolled", "no_hardware",
                  "unavailable", "unknown"):
        out["biometric_status"] = status
    for key in ("device_credential_available",):
        if isinstance(data.get(key), bool):
            out[key] = data[key]
    app_version = data.get("app_version")
    if isinstance(app_version, str) and re.fullmatch(
            r"[0-9]+(\.[0-9]+){0,3}", app_version):
        out["app_version"] = app_version
    return out


def auth_methods_of(device: dict[str, Any]) -> list[str]:
    """Metodi consentiti per un telefono, dalle chiavi registrate.

    I telefoni abbinati prima del fallback PIN hanno solo
    ``public_key``: è la chiave impronta storica, quindi il metodo
    resta biometrico finché l'utente non attiva esplicitamente il
    PIN con un codice generato in HA.
    """
    keys = device.get("auth_keys")
    if isinstance(keys, dict) and keys:
        return [m for m in AUTH_METHODS if keys.get(m)]
    return [AUTH_BIOMETRIC] if device.get("public_key") else []


def _slug(value: Any) -> str:
    text = unicodedata.normalize("NFKD", str(value or ""))
    text = "".join(char for char in text if not unicodedata.combining(char))
    return re.sub(r"[^a-z0-9]+", "_", text.lower()).strip("_")


def resolve_notify_service(user_id, people, entity_device, devices,
                           services) -> str | None:
    """Servizio Companion del telefono di un utente HA, senza config.

    Persona (``user_id``) -> suoi device_tracker -> dispositivo nel
    registro -> servizio ``notify.mobile_app_*`` il cui suffisso è lo
    slug del nome dispositivo. Il citofono Companion non è un telefono
    personale e viene escluso. Solo match univoci: mai indovinare il
    destinatario di una richiesta di conferma. Fallback: primo nome
    della persona come token esatto e univoco nel suffisso servizio.
    """
    candidates = [
        str(service) for service in services or []
        if str(service).startswith("mobile_app_")
        and "doorbell_companion" not in str(service)
    ]
    person = next(
        (p for p in people or [] if p.get("user_id") == user_id), None)
    if person is None:
        return None
    person_devices = {
        entity_device[tracker]
        for tracker in person.get("device_trackers") or []
        if tracker in (entity_device or {})
    }
    matches = []
    for service in candidates:
        suffix = service[len("mobile_app_"):]
        for device_id in person_devices:
            device = (devices or {}).get(device_id)
            if device is None:
                continue
            if isinstance(device, dict):
                names = (device.get("name_by_user"), device.get("name"))
            else:
                names = (getattr(device, "name_by_user", None),
                         getattr(device, "name", None))
            if any(_slug(name) == suffix for name in names):
                matches.append(service)
                break
    if len(matches) == 1:
        return matches[0]
    if matches:
        return None
    first = _slug(str(person.get("name") or "").split()[0]) \
        if person.get("name") else ""
    if not first:
        return None
    matches = [
        service for service in candidates
        if first in service[len("mobile_app_"):].split("_")
    ]
    return matches[0] if len(matches) == 1 else None


class HabixConfirmManager:
    """Dispositivi abbinati (persistenti) e sfide (solo memoria)."""

    def __init__(self, hass: HomeAssistant) -> None:
        self.hass = hass
        self._store: Store[dict[str, Any]] = Store(hass, 1, DOMAIN)
        self.devices: dict[str, Any] = {}
        self._pairing: dict[str, Any] = {}
        self.challenges: dict[str, Any] = {}
        # Esiti recenti (solo memoria): il pannello li interroga per la
        # prova impronta, così sa se è stata confermata o annullata.
        self._outcomes: dict[str, Any] = {}

    async def async_load(self) -> None:
        data = await self._store.async_load() or {}
        self.devices = data.get("devices", {})
        for device in self.devices.values():
            self._normalize_device(device)

    @staticmethod
    def _normalize_device(device: dict[str, Any]) -> None:
        keys = device.get("auth_keys")
        if not isinstance(keys, dict) or not keys:
            # Telefono storico: public_key è la chiave impronta.
            device["auth_keys"] = (
                {AUTH_BIOMETRIC: device["public_key"]}
                if device.get("public_key") else {})
        else:
            device["auth_keys"] = {
                method: key for method, key in keys.items()
                if method in AUTH_METHODS and isinstance(key, str) and key}
        # public_key resta solo come alias legacy della chiave impronta:
        # un telefono solo-PIN non deve sembrare biometrico a una
        # versione vecchia dell'integrazione.
        device["public_key"] = device["auth_keys"].get(AUTH_BIOMETRIC, "")
        device["auth_capabilities"] = sanitize_capabilities(
            device.get("auth_capabilities"))
        if device.get("last_auth_method") not in AUTH_METHODS:
            device.pop("last_auth_method", None)

    async def _async_save(self) -> None:
        await self._store.async_save({"devices": self.devices})

    # ---------------------------------------------------------- abbinamento
    def create_pairing_code(self, user_id: str) -> str:
        # Un solo codice attivo per utente: generare un nuovo codice
        # (pannello self-service o servizio admin) invalida il vecchio.
        self._pairing = {
            key: entry for key, entry in self._pairing.items()
            if entry["user_id"] != user_id
        }
        code = f"{secrets.randbelow(900000) + 100000}"
        self._pairing[_hash(code)] = {
            "user_id": user_id,
            "expires_at": int(time.time()) + PAIRING_TTL_SECONDS,
        }
        return code

    @staticmethod
    def _valid_public_key(public_key_b64: Any) -> bool:
        if not isinstance(public_key_b64, str) or not public_key_b64:
            return False
        try:
            key = serialization.load_der_public_key(
                base64.b64decode(public_key_b64, validate=True))
        except (ValueError, TypeError):
            return False
        return isinstance(key, ec.EllipticCurvePublicKey)

    async def async_pair(
        self, code: str, device_name: str, public_key_b64: str,
        auth_method: str = AUTH_BIOMETRIC,
        capabilities: dict[str, Any] | None = None,
    ) -> dict[str, Any] | None:
        # App vecchia senza auth_method: chiave impronta storica.
        if auth_method not in AUTH_METHODS:
            return None
        entry = self._pairing.pop(_hash(code or ""), None)
        if not entry or entry["expires_at"] < time.time():
            return None
        if not self._valid_public_key(public_key_b64):
            return None
        device_id = uuid.uuid4().hex
        token = secrets.token_urlsafe(32)
        device = {
            "user_id": entry["user_id"],
            "device_name": device_name or "Telefono",
            "auth_keys": {auth_method: public_key_b64},
            "auth_capabilities": sanitize_capabilities(capabilities),
            "token_hash": _hash(token),
            "created_at": int(time.time()),
        }
        self._normalize_device(device)
        self.devices[device_id] = device
        await self._async_save()
        return {"device_id": device_id, "device_token": token,
                "auth_methods": [auth_method]}

    async def async_activate_auth_method(
        self, device_id: str, code: str, public_key_b64: str,
        auth_method: str,
        capabilities: dict[str, Any] | None = None,
    ) -> dict[str, Any] | None:
        """Cambia il metodo di un telefono già abbinato.

        Serve un codice monouso generato in HA dallo stesso utente:
        passare da impronta a PIN (o viceversa) è una scelta
        esplicita autorizzata in HA, mai una migrazione silenziosa
        decisa dal telefono. Il nuovo metodo sostituisce il vecchio:
        un telefono con impronta non conserva anche una chiave PIN
        più debole.
        """
        device = self.devices.get(device_id)
        if not device or auth_method not in AUTH_METHODS:
            return None
        entry = self._pairing.pop(_hash(code or ""), None)
        if not entry or entry["expires_at"] < time.time() \
                or entry["user_id"] != device["user_id"]:
            return None
        if not self._valid_public_key(public_key_b64):
            return None
        device["auth_keys"] = {auth_method: public_key_b64}
        device["auth_capabilities"] = sanitize_capabilities(capabilities)
        device.pop("last_auth_method", None)
        self._normalize_device(device)
        # Le sfide pendenti erano per la vecchia chiave: chiudile.
        self.challenges = {
            cid: ch for cid, ch in self.challenges.items()
            if ch["device_id"] != device_id}
        await self._async_save()
        return {"ok": True, "auth_methods": [auth_method]}

    async def async_revoke(self, device_id: str) -> bool:
        if self.devices.pop(device_id, None) is None:
            return False
        self.challenges = {
            cid: ch for cid, ch in self.challenges.items()
            if ch["device_id"] != device_id
        }
        await self._async_save()
        return True

    # ------------------------------------------- pannello utente (propri)
    def devices_for_user(self, user_id: str) -> list[dict[str, Any]]:
        """Solo i telefoni dell'utente, senza chiavi né token."""
        out = []
        for device_id, device in self.devices.items():
            if device["user_id"] != user_id:
                continue
            out.append({
                "device_id": device_id,
                "device_name": device["device_name"],
                "created_at": device.get("created_at"),
                "last_confirmed_at": device.get("last_confirmed_at"),
                "last_action": device.get("last_action"),
                "auth_methods": auth_methods_of(device),
                "auth_capabilities": sanitize_capabilities(
                    device.get("auth_capabilities")),
                "last_auth_method": device.get("last_auth_method"),
            })
        out.sort(key=lambda d: d["created_at"] or 0)
        return out

    async def async_rename_own(
        self, user_id: str, device_id: str, name: str
    ) -> bool:
        device = self.devices.get(device_id)
        name = (name or "").strip()[:60]
        if not device or device["user_id"] != user_id or not name:
            return False
        device["device_name"] = name
        await self._async_save()
        return True

    async def async_revoke_own(self, user_id: str, device_id: str) -> bool:
        device = self.devices.get(device_id)
        if not device or device["user_id"] != user_id:
            return False
        return await self.async_revoke(device_id)

    def challenge_state(
        self, user_id: str, challenge_id: str
    ) -> str | None:
        """pending/approved/denied/expired per una sfida dell'utente."""
        self._purge_expired()
        challenge = self.challenges.get(challenge_id)
        if challenge and challenge["user_id"] == user_id:
            return "pending"
        outcome = self._outcomes.get(challenge_id)
        if outcome and outcome["user_id"] == user_id:
            return outcome["state"]
        return None

    def challenge_result(
        self, user_id: str, challenge_id: str
    ) -> dict[str, Any] | None:
        """Esito + metodo verificato, solo per l'utente proprietario."""
        self._purge_expired()
        challenge = self.challenges.get(challenge_id)
        if challenge and challenge["user_id"] == user_id:
            return {"state": "pending", "auth_method": None}
        outcome = self._outcomes.get(challenge_id)
        if outcome and outcome["user_id"] == user_id:
            return {"state": outcome["state"],
                    "auth_method": outcome.get("auth_method")}
        return None

    def _record_outcome(self, challenge: dict[str, Any], state: str) -> None:
        now = time.time()
        self._outcomes = {
            cid: out for cid, out in self._outcomes.items()
            if out["at"] > now - 600
        }
        self._outcomes[challenge["challenge_id"]] = {
            "state": state,
            "user_id": challenge["user_id"],
            "auth_method": challenge.get("auth_method"),
            "at": now,
        }

    def device_for_token(self, token: str | None) -> tuple[str, dict] | None:
        if not token:
            return None
        token_hash = _hash(token)
        for device_id, device in self.devices.items():
            if secrets.compare_digest(device["token_hash"], token_hash):
                return device_id, device
        return None

    # ---------------------------------------------------------------- sfide
    def _purge_expired(self) -> None:
        now = time.time()
        for cid, ch in list(self.challenges.items()):
            if ch["expires_at"] <= now:
                self._record_outcome(ch, "expired")
                del self.challenges[cid]

    def create_challenge(
        self,
        *,
        action_id: str,
        title: str,
        description: str,
        data: dict[str, Any] | None,
        device_id: str | None = None,
        user_id: str | None = None,
        notify_service: str | None = None,
        notify: bool = True,
    ) -> dict[str, Any] | None:
        """Crea una sfida monouso per il telefono dell'utente.

        ``notify=True`` (default, comportamento storico di Key Vault,
        Fracarro e pannello): la richiesta arriva sul telefono con la
        notifica Companion. ``notify=False``: nessuna notifica
        Companion, per richieste già in primo piano sul telefono
        (es. widget Habix Shortcuts, che mostra subito il prompt
        impronta); la sfida resta valida e visibile in app come
        pendente, con la stessa scadenza e verifica firma.
        """
        self._purge_expired()
        if device_id is None:
            matches = [
                did for did, dev in self.devices.items()
                if user_id and dev["user_id"] == user_id
            ]
            if not matches:
                return None
            # Più telefoni dello stesso utente (pannello self-service):
            # la sfida va a quello usato/abbinato più di recente, che è
            # il telefono in mano; gli altri restano revocabili.
            order = {did: i for i, did in enumerate(self.devices)}
            device_id = max(
                matches,
                key=lambda did: (
                    max(self.devices[did].get("last_confirmed_at") or 0,
                        self.devices[did].get("created_at") or 0),
                    order[did],
                ),
            )
        if device_id not in self.devices:
            return None
        auth_methods = auth_methods_of(self.devices[device_id])
        if not auth_methods:
            return None
        challenge = {
            "challenge_id": uuid.uuid4().hex,
            "device_id": device_id,
            "user_id": self.devices[device_id]["user_id"],
            "action_id": action_id,
            "title": title,
            "description": description,
            "data": data or {},
            "context_hash": context_hash(data),
            "nonce": secrets.token_hex(32),
            "expires_at": int(time.time()) + CHALLENGE_TTL_SECONDS,
            "notify": bool(notify),
            "auth_methods": auth_methods,
        }
        self.challenges[challenge["challenge_id"]] = challenge
        # La notifica parte sempre da qui: anche chi crea la sfida dal
        # manager (es. Key Vault) senza passare dal servizio
        # habix_confirm.request deve far arrivare la richiesta sul
        # telefono, altrimenti l'utente deve aprire l'app a mano.
        # Eccezione esplicita notify=False: richiesta già in primo
        # piano sul telefono (widget), nessuna notifica Companion.
        if notify and self.hass is not None:
            self.hass.async_create_task(
                self._async_notify(challenge, notify_service))
        return challenge

    async def _async_notify(self, challenge: dict[str, Any],
                            notify_service: str | None = None) -> None:
        service = notify_service
        if not service:
            service = self._resolve_notify_service(challenge["user_id"])
            if service:
                service = f"notify.{service}"
        if not service:
            _LOGGER.warning(
                "Habix Confirm: nessun servizio Companion trovato per "
                "l'utente della sfida %s; notifica non inviata",
                challenge["action_id"])
            return
        domain, _, name = service.partition(".")
        # Companion Android non accetta scheme custom grezzi in
        # clickAction (li tratta come percorso frontend): serve
        # l'URI intent, che viene parsata e lanciata come ACTION_VIEW
        # verso Habix Confirm.
        deep_link = (
            f"intent://challenge/{challenge['challenge_id']}"
            "#Intent;scheme=habixconfirm;"
            "package=it.habix.confirm;end")
        try:
            await self.hass.services.async_call(
                domain, name,
                {
                    "title": challenge["title"],
                    "message": challenge["description"]
                    or "Tocca per confermare la tua identità",
                    "data": {
                        "clickAction": deep_link,
                        "url": deep_link,
                        "tag": f"habix-confirm-{challenge['challenge_id']}",
                        # Consegna immediata: la sfida scade in 90 s.
                        "priority": "high",
                        "ttl": 0,
                    },
                },
                blocking=True,
            )
            _LOGGER.info("Habix Confirm: notifica inviata a %s", service)
        except Exception:  # noqa: BLE001 - la sfida resta valida in app
            _LOGGER.exception(
                "Habix Confirm: invio notifica a %s fallito", service)

    def notify_service_for_user(self, user_id: str) -> str | None:
        """Servizio Companion completo dell'utente, o None.

        API pubblica per altre integrazioni Habix (es. Shortcuts, per
        avvisare il telefono giusto senza duplicare la risoluzione):
        restituisce ``"notify.mobile_app_..."`` solo con match
        univoco persona -> telefono, mai un destinatario indovinato.
        """
        if self.hass is None or not user_id:
            return None
        service = self._resolve_notify_service(user_id)
        return f"notify.{service}" if service else None

    def _resolve_notify_service(self, user_id: str) -> str | None:
        people = []
        for state in self.hass.states.async_all("person"):
            attrs = state.attributes or {}
            if attrs.get("user_id"):
                people.append({
                    "user_id": attrs["user_id"],
                    "name": attrs.get("friendly_name") or "",
                    "device_trackers": list(attrs.get("device_trackers")
                                            or []),
                })
        devices: dict[str, Any] = {}
        entity_device: dict[str, str] = {}
        try:
            from homeassistant.helpers import device_registry as dr
            from homeassistant.helpers import entity_registry as er

            for device in dr.async_get(self.hass).devices.values():
                devices[device.id] = device
            for entry in er.async_get(self.hass).entities.values():
                if entry.device_id:
                    entity_device[entry.entity_id] = entry.device_id
        except Exception:  # noqa: BLE001 - fallback per nome persona
            _LOGGER.debug("Registri non disponibili", exc_info=True)
        services = self.hass.services.async_services().get("notify", {})
        return resolve_notify_service(
            user_id, people, entity_device, devices, services.keys())

    def pending_for_device(self, device_id: str) -> list[dict[str, Any]]:
        self._purge_expired()
        keys = ("challenge_id", "action_id", "title", "description",
                "context_hash", "nonce", "expires_at")
        return [
            {**{key: ch[key] for key in keys},
             "auth_methods": list(ch.get("auth_methods")
                                  or auth_methods_of(
                                      self.devices.get(device_id, {})))}
            for ch in self.challenges.values()
            if ch["device_id"] == device_id
        ]

    def respond(
        self, device_id: str, challenge_id: str, signature_b64: str,
        auth_method: str = AUTH_BIOMETRIC,
    ) -> dict[str, Any] | None:
        """Verifica la firma; restituisce la sfida solo se valida e monouso.

        Il metodo dichiarato deve corrispondere a una chiave
        registrata per quel telefono e la firma deve verificare con
        quella chiave: una firma PIN non può spacciarsi per impronta
        e viceversa. App vecchia senza metodo = impronta storica.
        """
        self._purge_expired()
        challenge = self.challenges.get(challenge_id)
        if not challenge or challenge["device_id"] != device_id:
            return None
        device = self.devices.get(device_id)
        if not device or auth_method not in AUTH_METHODS:
            return None
        if auth_method not in (challenge.get("auth_methods")
                               or auth_methods_of(device)):
            return None
        self._normalize_device(device)
        public_key = device["auth_keys"].get(auth_method)
        if not public_key or not verify_signature(
            public_key, canonical_payload(challenge), signature_b64
        ):
            return None
        challenge["auth_method"] = auth_method
        del self.challenges[challenge_id]
        self._record_outcome(challenge, "approved")
        # Ultima conferma e metodo verificato per pannello/audit.
        device["last_confirmed_at"] = int(time.time())
        device["last_action"] = challenge["title"]
        device["last_auth_method"] = auth_method
        if self.hass is not None:
            self.hass.async_create_task(self._async_save())
        self._schedule_clear_notification(challenge)
        return challenge

    def reject(self, device_id: str, challenge_id: str) -> dict[str, Any] | None:
        self._purge_expired()
        challenge = self.challenges.get(challenge_id)
        if not challenge or challenge["device_id"] != device_id:
            return None
        del self.challenges[challenge_id]
        self._record_outcome(challenge, "denied")
        self._schedule_clear_notification(challenge)
        return challenge

    def _schedule_clear_notification(self, challenge: dict[str, Any]) -> None:
        # Sfida chiusa: via la notifica Companion dal telefono.
        # Con notify=False nessuna notifica è partita: niente da
        # pulire, nessuna chiamata Companion.
        if self.hass is not None and challenge.get("notify", True):
            self.hass.async_create_task(
                self._async_clear_notification(challenge))

    async def _async_clear_notification(
            self, challenge: dict[str, Any]) -> None:
        service = self._resolve_notify_service(challenge["user_id"])
        if not service:
            return
        try:
            await self.hass.services.async_call(
                "notify", service,
                {"message": "clear_notification",
                 "data": {
                     "tag": f"habix-confirm-{challenge['challenge_id']}"}},
                blocking=True)
        except Exception:  # noqa: BLE001 - solo pulizia notifica
            _LOGGER.debug("Habix Confirm: clear notifica fallito",
                          exc_info=True)
