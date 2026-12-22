"""Logica Habix Confirm: abbinamento, sfide monouso, verifica firma.

Il telefono firma con chiave privata Android Keystore legata all'impronta;
qui si verifica solo la firma ECDSA P-256/SHA-256 con la chiave pubblica
registrata. Nessun codice segreto (allarme/vault) passa dal telefono.
"""

from __future__ import annotations

import base64
import hashlib
import json
import secrets
import time
import uuid
from typing import Any

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

from homeassistant.core import HomeAssistant
from homeassistant.helpers.storage import Store

from .const import CHALLENGE_TTL_SECONDS, DOMAIN, PAIRING_TTL_SECONDS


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


class HabixConfirmManager:
    """Dispositivi abbinati (persistenti) e sfide (solo memoria)."""

    def __init__(self, hass: HomeAssistant) -> None:
        self.hass = hass
        self._store: Store[dict[str, Any]] = Store(hass, 1, DOMAIN)
        self.devices: dict[str, Any] = {}
        self._pairing: dict[str, Any] = {}
        self.challenges: dict[str, Any] = {}

    async def async_load(self) -> None:
        data = await self._store.async_load() or {}
        self.devices = data.get("devices", {})

    async def _async_save(self) -> None:
        await self._store.async_save({"devices": self.devices})

    # ---------------------------------------------------------- abbinamento
    def create_pairing_code(self, user_id: str) -> str:
        code = f"{secrets.randbelow(900000) + 100000}"
        self._pairing[_hash(code)] = {
            "user_id": user_id,
            "expires_at": int(time.time()) + PAIRING_TTL_SECONDS,
        }
        return code

    async def async_pair(
        self, code: str, device_name: str, public_key_b64: str
    ) -> dict[str, str] | None:
        entry = self._pairing.pop(_hash(code or ""), None)
        if not entry or entry["expires_at"] < time.time():
            return None
        try:
            key = serialization.load_der_public_key(base64.b64decode(public_key_b64))
        except (ValueError, TypeError):
            return None
        if not isinstance(key, ec.EllipticCurvePublicKey):
            return None
        device_id = uuid.uuid4().hex
        token = secrets.token_urlsafe(32)
        self.devices[device_id] = {
            "user_id": entry["user_id"],
            "device_name": device_name or "Telefono",
            "public_key": public_key_b64,
            "token_hash": _hash(token),
            "created_at": int(time.time()),
        }
        await self._async_save()
        return {"device_id": device_id, "device_token": token}

    async def async_revoke(self, device_id: str) -> bool:
        if self.devices.pop(device_id, None) is None:
            return False
        self.challenges = {
            cid: ch for cid, ch in self.challenges.items()
            if ch["device_id"] != device_id
        }
        await self._async_save()
        return True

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
        self.challenges = {
            cid: ch for cid, ch in self.challenges.items()
            if ch["expires_at"] > now
        }

    def create_challenge(
        self,
        *,
        action_id: str,
        title: str,
        description: str,
        data: dict[str, Any] | None,
        device_id: str | None = None,
        user_id: str | None = None,
    ) -> dict[str, Any] | None:
        self._purge_expired()
        if device_id is None:
            matches = [
                did for did, dev in self.devices.items()
                if user_id and dev["user_id"] == user_id
            ]
            if len(matches) != 1:
                return None
            device_id = matches[0]
        if device_id not in self.devices:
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
        }
        self.challenges[challenge["challenge_id"]] = challenge
        return challenge

    def pending_for_device(self, device_id: str) -> list[dict[str, Any]]:
        self._purge_expired()
        keys = ("challenge_id", "action_id", "title", "description",
                "context_hash", "nonce", "expires_at")
        return [
            {key: ch[key] for key in keys}
            for ch in self.challenges.values()
            if ch["device_id"] == device_id
        ]

    def respond(
        self, device_id: str, challenge_id: str, signature_b64: str
    ) -> dict[str, Any] | None:
        """Verifica la firma; restituisce la sfida solo se valida e monouso."""
        self._purge_expired()
        challenge = self.challenges.get(challenge_id)
        if not challenge or challenge["device_id"] != device_id:
            return None
        device = self.devices.get(device_id)
        if not device:
            return None
        if not verify_signature(
            device["public_key"], canonical_payload(challenge), signature_b64
        ):
            return None
        del self.challenges[challenge_id]
        return challenge

    def reject(self, device_id: str, challenge_id: str) -> dict[str, Any] | None:
        self._purge_expired()
        challenge = self.challenges.get(challenge_id)
        if not challenge or challenge["device_id"] != device_id:
            return None
        del self.challenges[challenge_id]
        return challenge
