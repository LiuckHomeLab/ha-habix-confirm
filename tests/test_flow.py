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
resolve_notify_service = \
    sys.modules["habix_confirm.manager"].resolve_notify_service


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

    # Pannello utente: solo i propri telefoni, ultima conferma registrata
    own = manager.devices_for_user("user-luca")
    assert len(own) == 1 and own[0]["device_name"] == "Telefono test"
    assert own[0]["last_confirmed_at"] and \
        own[0]["last_action"] == "Disarma allarme"
    assert manager.devices_for_user("user-anna") == []
    assert "public_key" not in own[0] and "token_hash" not in own[0]
    # Esito sfida per la prova impronta del pannello
    assert manager.challenge_state(
        "user-luca", challenge["challenge_id"]) == "approved"
    assert manager.challenge_state(
        "user-luca", challenge2["challenge_id"]) == "denied"
    assert manager.challenge_state(
        "user-anna", challenge["challenge_id"]) is None
    # Rinomina/revoca: solo i propri, mai quelli di altri
    assert not await manager.async_rename_own(
        "user-anna", paired["device_id"], "Telefono Anna")
    assert await manager.async_rename_own(
        "user-luca", paired["device_id"], "Telefono Mario")
    assert manager.devices_for_user("user-luca")[0]["device_name"] == \
        "Telefono Mario"
    assert not await manager.async_revoke_own(
        "user-anna", paired["device_id"])

    # Codice rigenerato: il vecchio smette di valere (self-service)
    old_code = manager.create_pairing_code("user-anna")
    new_code = manager.create_pairing_code("user-anna")
    assert await manager.async_pair(old_code, "Telefono Anna",
                                    public_b64) is None
    paired_anna = await manager.async_pair(new_code, "Telefono Anna",
                                           public_b64)
    assert paired_anna
    # Più telefoni dello stesso utente: sfida al più recente
    code2 = manager.create_pairing_code("user-luca")
    paired2 = await manager.async_pair(code2, "Telefono nuovo",
                                       public_b64)
    assert paired2
    challenge3 = manager.create_challenge(
        action_id="habix_confirm.test", title="Prova impronta",
        description="", data={}, user_id="user-luca")
    assert challenge3["device_id"] == paired2["device_id"]
    assert manager.challenge_state(
        "user-luca", challenge3["challenge_id"]) == "pending"
    assert await manager.async_revoke_own(
        "user-luca", paired2["device_id"])
    assert await manager.async_revoke_own(
        "user-anna", paired_anna["device_id"])

    # Revoca
    assert await manager.async_revoke(paired["device_id"])
    assert manager.device_for_token(paired["device_token"]) is None
    # Notifica: telefono dell'utente riconosciuto da persona/tracker,
    # citofono Companion escluso anche se tra i tracker della persona.
    people = [
        {"user_id": "user-luca", "name": "Luca Esempio",
         "device_trackers": ["device_tracker.redmi_luca",
                             "device_tracker.doorbell"]},
        {"user_id": "user-anna", "name": "Anna Esempio",
         "device_trackers": ["device_tracker.23090ra98g"]},
    ]
    entity_device = {
        "device_tracker.redmi_luca": "dev-luca",
        "device_tracker.doorbell": "dev-doorbell",
        "device_tracker.23090ra98g": "dev-anna",
    }
    devices = {
        "dev-luca": {"name_by_user": None, "name": "telefono luca"},
        "dev-doorbell": {"name_by_user": None,
                         "name": "Doorbell Companion Android abc"},
        "dev-anna": {"name_by_user": None, "name": "23090RA98G"},
    }
    services = ["send_message", "famiglia", "mobile_app_telefono_luca",
                "mobile_app_23090ra98g",
                "mobile_app_doorbell_companion_android_abc"]
    assert resolve_notify_service(
        "user-luca", people, entity_device, devices, services) == \
        "mobile_app_telefono_luca"
    assert resolve_notify_service(
        "user-anna", people, entity_device, devices, services) == \
        "mobile_app_23090ra98g"
    assert resolve_notify_service(
        "user-ignoto", people, entity_device, devices, services) is None

    # notify=False (widget in primo piano): nessuna notifica Companion
    # schedulata, sfida valida e firmabile come le altre; default
    # notify=True invariato (notifica schedulata, pulizia a chiusura).
    tasks = []

    class FakeStates:
        def async_all(self, domain):
            assert domain == "person"
            return [types.SimpleNamespace(attributes={
                "user_id": "user-luca", "friendly_name": "Luca Esempio",
                "device_trackers": []})]

    class FakeServices:
        def __init__(self):
            self.notify = {"mobile_app_telefono_luca": object(),
                           "mobile_app_doorbell_companion_abc": object()}

        def async_services(self):
            return {"notify": self.notify}

    class FakeHass:
        def __init__(self):
            self.states = FakeStates()
            self.services = FakeServices()

        def async_create_task(self, coro):
            tasks.append(coro)
            coro.close()  # non eseguita: conta solo che sia schedulata

    manager.hass = FakeHass()
    code3 = manager.create_pairing_code("user-luca")
    paired3 = await manager.async_pair(code3, "Telefono widget",
                                       public_b64)
    assert paired3
    quiet = manager.create_challenge(
        action_id="habix_shortcuts.run", title="Esegui shortcut",
        description="", data={}, user_id="user-luca", notify=False)
    assert quiet and quiet["notify"] is False
    assert tasks == [], "notify=False non deve schedulare notifiche"
    assert manager.pending_for_device(paired3["device_id"])
    sig = private_key.sign(canonical_payload(quiet),
                           ec.ECDSA(hashes.SHA256()))
    assert manager.respond(paired3["device_id"], quiet["challenge_id"],
                           base64.b64encode(sig).decode())
    # Solo il salvataggio stato: nessuna pulizia notifica Companion.
    assert len(tasks) == 1
    tasks.clear()
    loud = manager.create_challenge(
        action_id="fracarro.disarm", title="Disarma", description="",
        data={}, user_id="user-luca")
    assert loud and loud["notify"] is True
    assert len(tasks) == 1, "default: notifica Companion schedulata"
    tasks.clear()
    assert manager.reject(paired3["device_id"], loud["challenge_id"])
    assert len(tasks) == 1, "default: pulizia notifica a chiusura"
    tasks.clear()
    # notify_service_for_user: nome completo, match univoco o None.
    assert manager.notify_service_for_user("user-luca") == \
        "notify.mobile_app_telefono_luca"
    assert manager.notify_service_for_user("user-ignoto") is None
    assert manager.notify_service_for_user("") is None
    manager.hass.services.notify["mobile_app_luca_secondo"] = object()
    assert manager.notify_service_for_user("user-luca") is None, \
        "match ambiguo: mai indovinare il destinatario"
    manager.hass = None
    assert manager.notify_service_for_user("user-luca") is None

    # --- Fallback PIN: chiavi separate, metodo provato dalla chiave.
    pin_key = ec.generate_private_key(ec.SECP256R1())
    pin_public = base64.b64encode(pin_key.public_key().public_bytes(
        serialization.Encoding.DER,
        serialization.PublicFormat.SubjectPublicKeyInfo)).decode()
    code_pin = manager.create_pairing_code("user-pin")
    paired_pin = await manager.async_pair(
        code_pin, "Telefono senza impronta", pin_public,
        auth_method="device_credential",
        capabilities={"biometric_status": "none_enrolled",
                      "device_credential_available": True,
                      "app_version": "0.3.1", "evil": "x"})
    assert paired_pin["auth_methods"] == ["device_credential"]
    pin_device = manager.devices[paired_pin["device_id"]]
    # Solo-PIN non deve sembrare biometrico a versioni vecchie.
    assert pin_device["public_key"] == ""
    assert "evil" not in pin_device["auth_capabilities"]
    own_pin = manager.devices_for_user("user-pin")[0]
    assert own_pin["auth_methods"] == ["device_credential"]
    assert "auth_keys" not in own_pin
    ch_pin = manager.create_challenge(
        action_id="habix_shortcuts.run", title="Arrivo a casa",
        description="", data={}, user_id="user-pin", notify=False)
    assert manager.pending_for_device(
        paired_pin["device_id"])[0]["auth_methods"] == \
        ["device_credential"]
    sig_pin = pin_key.sign(canonical_payload(ch_pin),
                           ec.ECDSA(hashes.SHA256()))
    # Firma PIN dichiarata impronta: rifiutata, sfida ancora viva.
    assert manager.respond(
        paired_pin["device_id"], ch_pin["challenge_id"],
        base64.b64encode(sig_pin).decode(),
        auth_method="biometric") is None
    result_pin = manager.respond(
        paired_pin["device_id"], ch_pin["challenge_id"],
        base64.b64encode(sig_pin).decode(),
        auth_method="device_credential")
    assert result_pin["auth_method"] == "device_credential"
    assert manager.challenge_result(
        "user-pin", ch_pin["challenge_id"]) == {
            "state": "approved", "auth_method": "device_credential"}
    assert manager.devices_for_user("user-pin")[0][
        "last_auth_method"] == "device_credential"

    # Telefono legacy (solo public_key): resta impronta, nessuna
    # migrazione silenziosa a PIN.
    legacy_id = "legacy-device"
    manager.devices[legacy_id] = {
        "user_id": "user-legacy", "device_name": "Telefono storico",
        "public_key": public_b64, "token_hash": "x", "created_at": 1}
    manager._normalize_device(manager.devices[legacy_id])
    assert manager.devices_for_user("user-legacy")[0][
        "auth_methods"] == ["biometric"]
    # Cambio metodo senza codice HA valido: rifiutato.
    assert await manager.async_activate_auth_method(
        legacy_id, "000000", pin_public,
        "device_credential") is None
    # Codice di un altro utente: rifiutato.
    other_code = manager.create_pairing_code("user-altro")
    assert await manager.async_activate_auth_method(
        legacy_id, other_code, pin_public,
        "device_credential") is None
    # Codice proprio: PIN sostituisce impronta (una sola chiave).
    own_code = manager.create_pairing_code("user-legacy")
    activated = await manager.async_activate_auth_method(
        legacy_id, own_code, pin_public, "device_credential",
        {"biometric_status": "no_hardware",
         "device_credential_available": True})
    assert activated["auth_methods"] == ["device_credential"]
    assert list(manager.devices[legacy_id]["auth_keys"]) == \
        ["device_credential"]
    assert manager.devices[legacy_id]["public_key"] == ""
    # E ritorno a impronta, sempre con codice proprio.
    back_code = manager.create_pairing_code("user-legacy")
    assert (await manager.async_activate_auth_method(
        legacy_id, back_code, public_b64, "biometric"))[
            "auth_methods"] == ["biometric"]
    assert manager.devices[legacy_id]["public_key"] == public_b64
    del manager.devices[legacy_id]

    print("PASS: abbinamento, firma, replay, chiave sbagliata, rifiuto, "
          "revoca, notifica Companion per utente, pannello self-service "
          "(propri telefoni, rinomina/revoca isolate, codice rigenerato, "
          "esiti prova, più telefoni, notify=False senza notifica "
          "Companion, notify_service_for_user, fallback PIN con chiave "
          "separata/metodo verificato, legacy impronta, cambio metodo "
          "solo con codice proprio)")


asyncio.run(main())
