"""Test flusso senza HA: stub minimi + chiave EC come quella Android."""

import asyncio
import base64
import sys
import types

# Stub homeassistant per importare manager.py fuori da HA
ha = types.ModuleType("homeassistant")
core = types.ModuleType("homeassistant.core")
core.HomeAssistant = object
helpers = types.ModuleType("homeassistant.helpers")
storage = types.ModuleType("homeassistant.helpers.storage")


class Store:
    def __init__(self, hass, version, key):
        self.data = None

    async def async_load(self):
        return self.data

    async def async_save(self, data):
        self.data = data


storage.Store = Store
sys.modules.update({
    "homeassistant": ha,
    "homeassistant.core": core,
    "homeassistant.helpers": helpers,
    "homeassistant.helpers.storage": storage,
})
from cryptography.hazmat.primitives import hashes, serialization  # noqa: E402
from cryptography.hazmat.primitives.asymmetric import ec  # noqa: E402

# Carica const+manager senza eseguire __init__ (che richiede HA completo)
import importlib.util  # noqa: E402

pkg = types.ModuleType("habix_confirm")
pkg.__path__ = ["custom_components/habix_confirm"]
sys.modules["habix_confirm"] = pkg
for name in ("const", "manager"):
    spec = importlib.util.spec_from_file_location(
        f"habix_confirm.{name}",
        f"custom_components/habix_confirm/{name}.py")
    module = importlib.util.module_from_spec(spec)
    sys.modules[f"habix_confirm.{name}"] = module
    spec.loader.exec_module(module)

HabixConfirmManager = sys.modules["habix_confirm.manager"].HabixConfirmManager
canonical_payload = sys.modules["habix_confirm.manager"].canonical_payload


async def main() -> None:
    manager = HabixConfirmManager(hass=None)
    await manager.async_load()

    # Telefono: coppia EC P-256 come Android Keystore
    private_key = ec.generate_private_key(ec.SECP256R1())
    public_b64 = base64.b64encode(private_key.public_key().public_bytes(
        serialization.Encoding.DER,
        serialization.PublicFormat.SubjectPublicKeyInfo,
    )).decode()

    code = manager.create_pairing_code("user-luca")
    paired = await manager.async_pair(code, "Telefono test", public_b64)
    assert paired and paired["device_token"], "abbinamento fallito"
    # Codice monouso
    assert await manager.async_pair(code, "Telefono test", public_b64) is None

    found = manager.device_for_token(paired["device_token"])
    assert found and found[0] == paired["device_id"]

    challenge = manager.create_challenge(
        action_id="fracarro.disarm",
        title="Disarma allarme",
        description="Disarmare l'allarme di casa?",
        data={"partition": "casa"},
        user_id="user-luca",
    )
    assert challenge
    pending = manager.pending_for_device(paired["device_id"])
    assert len(pending) == 1 and pending[0]["nonce"] == challenge["nonce"]

    # Firma valida (come dopo impronta)
    signature = private_key.sign(
        canonical_payload(challenge), ec.ECDSA(hashes.SHA256()))
    result = manager.respond(
        paired["device_id"], challenge["challenge_id"],
        base64.b64encode(signature).decode())
    assert result and result["action_id"] == "fracarro.disarm"
    # Replay stessa firma: sfida consumata
    assert manager.respond(
        paired["device_id"], challenge["challenge_id"],
        base64.b64encode(signature).decode()) is None

    # Firma con chiave diversa: rifiutata
    challenge2 = manager.create_challenge(
        action_id="key_vault.unlock", title="Sblocca", description="",
        data={}, user_id="user-luca")
    other = ec.generate_private_key(ec.SECP256R1())
    bad = other.sign(canonical_payload(challenge2), ec.ECDSA(hashes.SHA256()))
    assert manager.respond(
        paired["device_id"], challenge2["challenge_id"],
        base64.b64encode(bad).decode()) is None
    # Rifiuto utente
    assert manager.reject(paired["device_id"], challenge2["challenge_id"])

    # Revoca
    assert await manager.async_revoke(paired["device_id"])
    assert manager.device_for_token(paired["device_token"]) is None
    print("PASS: abbinamento, firma, replay, chiave sbagliata, rifiuto, revoca")


asyncio.run(main())
