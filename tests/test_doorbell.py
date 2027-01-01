"""Test backend Citofono fuori da HA: sessione, FCM, apri/rifiuta,
snapshot, WebRTC signaling, opzioni/credenziali redatte."""

import asyncio
import base64
from datetime import datetime, timezone
import importlib.util
import json
import sys
import tempfile
import types
from pathlib import Path

pkg = types.ModuleType("habix_confirm")
pkg.__path__ = ["custom_components/habix_confirm"]
sys.modules.setdefault("habix_confirm", pkg)
for name in ("const", "doorbell"):
    spec = importlib.util.spec_from_file_location(
        f"habix_confirm.{name}",
        f"custom_components/habix_confirm/{name}.py")
    module = importlib.util.module_from_spec(spec)
    sys.modules[f"habix_confirm.{name}"] = module
    spec.loader.exec_module(module)
db = sys.modules["habix_confirm.doorbell"]

from cryptography.hazmat.primitives import hashes, serialization  # noqa: E402
from cryptography.hazmat.primitives.asymmetric import padding, rsa  # noqa: E402

RSA_KEY = rsa.generate_private_key(public_exponent=65537, key_size=2048)
PRIVATE_PEM = RSA_KEY.private_bytes(
    serialization.Encoding.PEM,
    serialization.PrivateFormat.PKCS8,
    serialization.NoEncryption()).decode()
SA_JSON = json.dumps({
    "type": "service_account",
    "project_id": "habix-test-project",
    "private_key_id": "key-id-1",
    "private_key": PRIVATE_PEM,
    "client_email": "fcm@habix-test-project.iam.gserviceaccount.com",
    "token_uri": "https://oauth2.googleapis.com/token",
})
CLOCK = [1_800_000_000.0]


def now():
    return CLOCK[0]


class State:
    def __init__(self, state, attrs=None):
        self.state = state
        self.attributes = attrs or {}


class States:
    def __init__(self, mapping):
        self.mapping = mapping

    def get(self, entity_id):
        return self.mapping.get(entity_id)

    def async_all(self, domain=None):
        return [state for entity_id, state in self.mapping.items()
                if domain is None
                or entity_id.startswith(domain + ".")]


class Services:
    def __init__(self, hass):
        self.hass = hass
        self.calls = []

    async def async_call(self, domain, name, data=None, blocking=False):
        self.calls.append((domain, name, dict(data or {})))
        if (domain, name) == ("lock", "unlock"):
            self.hass.states.mapping["lock.cancello"] = State("unlocked")


class Bus:
    def __init__(self):
        self.listeners = {}
        self.fired = []

    def async_listen(self, event_type, callback):
        self.listeners[event_type] = callback
        return lambda: self.listeners.pop(event_type, None)

    def async_fire(self, event_type, data):
        self.fired.append((event_type, data))


class Component:
    def __init__(self, entities):
        self.entities = entities

    def get_entity(self, entity_id):
        return self.entities.get(entity_id)


class FakeCamera:
    webrtc_provider = object()
    content_type = "image/jpeg"

    def __init__(self):
        self.snapshot_calls = 0
        self.candidates = []
        self.pending_candidates = []
        self.answered = False
        self.closed = []

    async def async_camera_image(self):
        self.snapshot_calls += 1
        return b"\xff\xd8fake-jpeg"

    def async_get_webrtc_client_configuration(self):
        return types.SimpleNamespace(
            configuration=types.SimpleNamespace(
                ice_servers=[types.SimpleNamespace(
                    urls=["stun:stun.example:3478"],
                    username=None, credential=None)],
                ice_transport_policy="all"),
            data_channel="habix")

    async def async_handle_async_webrtc_offer(
            self, offer_sdp, session_id, send_message):
        provider = getattr(self, "webrtc_provider", None)
        provider_handler = getattr(
            provider, "async_handle_async_webrtc_offer", None)
        if callable(provider_handler):
            await provider_handler(
                self, offer_sdp, session_id, send_message)
            return
        assert "v=0" in offer_sdp
        self.answered = True
        self._flush_pending_candidates(session_id)
        send_message(types.SimpleNamespace(answer="v=0 answer-sdp"))
        candidate = types.SimpleNamespace(
            candidate="candidate:1 1 udp 1 192.0.2.1 5000 typ host",
            sdp_mid="0", sdp_mline_index=0)
        # Classe omonima di WebRTCCandidate HA per il ramo candidate.
        msg = type("WebRTCCandidate", (), {"candidate": candidate})()
        send_message(msg)

    async def async_on_webrtc_candidate(self, session_id, candidate):
        provider = getattr(self, "webrtc_provider", None)
        provider_method = getattr(
            provider, "async_on_webrtc_candidate", None)
        if callable(provider_method):
            await provider_method(self, session_id, candidate)
            return
        if not self.answered:
            self.pending_candidates.append((session_id, candidate))
            return
        self.candidates.append((session_id, candidate))

    def _flush_pending_candidates(self, session_id):
        # Come BTicino: al momento dell'answer legge il campo
        # canonico HA sdp_m_line_index dei candidati in attesa.
        pending, self.pending_candidates = self.pending_candidates, []
        for pending_session, candidate in pending:
            assert candidate.sdp_m_line_index is not None
            self.candidates.append((pending_session, candidate))

    def close_webrtc_session(self, session_id):
        provider = getattr(self, "webrtc_provider", None)
        provider_close = getattr(
            provider, "close_webrtc_session", None)
        if callable(provider_close):
            provider_close(session_id)
            return
        self.closed.append(session_id)


class RegistryEntry:
    def __init__(self, entity_id, device_id, unique_id):
        self.entity_id = entity_id
        self.device_id = device_id
        self.unique_id = unique_id
        self.platform = "citofono_test"


class EntityRegistry:
    def __init__(self, entries):
        self.entities = {entry.entity_id: entry for entry in entries}

    def async_get(self, entity_id):
        return self.entities.get(entity_id)


class Hass:
    def __init__(self, camera):
        self.states = States({
            "event.citofono": State(
                "2026-12-24T10:00:00+00:00",
                {"friendly_name": "Citofono ingresso",
                 "event_type": "ring"}),
            "sensor.citofono_last_event_type": State("incoming_call"),
            "lock.cancello": State("locked"),
            "person.anna": State("home", {
                "friendly_name": "Anna Bianchi",
                "user_id": "user-anna"}),
            "person.mario": State("home", {
                "friendly_name": "Mario Rossi",
                "user_id": "user-mario"}),
        })
        self.entity_registry = EntityRegistry([
            RegistryEntry(
                "event.citofono", "device-1", "entry_posto_esterno"),
            RegistryEntry(
                "sensor.citofono_last_event_type", "device-1",
                "entry_last_event_type"),
            RegistryEntry(
                "sensor.altro_last_event_type", "device-2",
                "altro_last_event_type"),
        ])
        self.services = Services(self)
        self.bus = Bus()
        self.data = {"camera": Component({"camera.citofono": camera})}
        self.tasks = []

    def async_create_task(self, coro):
        task = asyncio.get_running_loop().create_task(coro)
        self.tasks.append(task)
        return task


class Store:
    def __init__(self):
        self.data = None

    async def async_load(self):
        return self.data

    async def async_save(self, data):
        self.data = json.loads(json.dumps(data))


class FakeResponse:
    def __init__(self, status, payload):
        self.status = status
        self._payload = payload

    async def json(self):
        return self._payload

    async def __aenter__(self):
        return self

    async def __aexit__(self, *args):
        return False


class FakeHttp:
    """OAuth + FCM finti; token 'bad' => UNREGISTERED."""

    def __init__(self):
        self.posts = []
        self.send_statuses = []

    def post(self, url, json=None, data=None, headers=None):
        self.posts.append(
            {"url": url, "json": json, "data": data, "headers": headers})
        if "oauth2.googleapis.com" in url:
            return FakeResponse(
                200, {"access_token": "access-1", "expires_in": 3600})
        token = json["message"]["token"]
        if self.send_statuses:
            status = self.send_statuses.pop(0)
            return FakeResponse(status, {"error": {"status": "X"}})
        if token.startswith("bad"):
            return FakeResponse(404, {"error": {
                "status": "NOT_FOUND",
                "details": [{"errorCode": "UNREGISTERED"}]}})
        return FakeResponse(200, {"name": "projects/x/messages/1"})


def options(**overrides):
    base = {
        "doorbell_enabled": True,
        "doorbell_event_entity": "event.citofono",
        "doorbell_camera_entity": "camera.citofono",
        "doorbell_lock_entity": "lock.cancello",
        "doorbell_reject_service": "script.rifiuta_citofono",
        "doorbell_ring_event_types": "ring, pressed",
        "doorbell_authorized_users": ["user-anna"],
        "doorbell_session_ttl_seconds": 120,
        "firebase_service_account_json": SA_JSON,
    }
    base.update(overrides)
    return base


async def expect_error(coro, status, code):
    try:
        await coro
    except db.DoorbellError as err:
        assert err.status == status and err.code == code, err
        return err
    raise AssertionError(f"atteso errore {status}/{code}")


async def main():
    # --- Regressione BTicino pending candidates (25/12): answer
    # arrivava ma _flush_pending_candidates leggeva
    # candidate.sdp_m_line_index e il nostro fallback esponeva solo
    # sdp_mline_index -> AttributeError, ICE locali mai inoltrati.
    import dataclasses
    @dataclasses.dataclass
    class CanonicalCandidate:
        candidate: str
        sdp_mid: str
        sdp_m_line_index: int
    fake_models = types.ModuleType("webrtc_models")
    fake_models.RTCIceCandidateInit = CanonicalCandidate
    sys.modules["webrtc_models"] = fake_models
    try:
        canonical = db._make_ice_candidate({
            "candidate": "candidate:9 1 udp 1 192.0.2.9 5009 typ host",
            "sdp_mid": "1", "sdp_mline_index": 1})
    finally:
        del sys.modules["webrtc_models"]
    assert isinstance(canonical, CanonicalCandidate)
    assert canonical.sdp_m_line_index == 1
    fallback = db._IceCandidate("candidate:x", "0", sdp_mline_index=0)
    assert fallback.sdp_m_line_index == 0
    fallback.sdp_m_line_index = 2
    assert fallback.sdp_mline_index == 2
    pending_camera = FakeCamera()
    pending_candidate = db._make_ice_candidate({
        "candidate": "candidate:8 1 udp 1 192.0.2.8 5008 typ host",
        "sdp_mid": "0", "sdp_mline_index": 0})
    await pending_camera.async_on_webrtc_candidate(
        "webrtc-pending", pending_candidate)
    assert pending_camera.candidates == []
    await pending_camera.async_handle_async_webrtc_offer(
        "v=0 offer", "webrtc-pending", lambda message: None)
    assert pending_camera.pending_candidates == []
    assert pending_camera.candidates[0][1].sdp_m_line_index == 0

    # --- Opzioni: pulizia, segreto write-only, vista redatta.
    cleaned = db.clean_doorbell_options(options(
        doorbell_camera_entity="lock.sbagliata",
        doorbell_outcome_entity="sensor.citofono_last_event_type",
        doorbell_answered_states="accepted_call, answered_elsewhere",
        doorbell_missed_states=["missed_call", "missed_call"],
        doorbell_session_ttl_seconds=9999,
        doorbell_authorized_users=["user-anna", "user-anna", ""]))
    assert "doorbell_camera_entity" not in cleaned
    assert cleaned["doorbell_outcome_entity"] == \
        "sensor.citofono_last_event_type"
    assert cleaned["doorbell_answered_states"] == [
        "accepted_call", "answered_elsewhere"]
    assert cleaned["doorbell_missed_states"] == ["missed_call"]
    assert cleaned["doorbell_session_ttl_seconds"] == 600
    assert cleaned["doorbell_authorized_users"] == ["user-anna"]
    assert cleaned["doorbell_ring_event_types"] == ["ring", "pressed"]
    kept = db.clean_doorbell_options(
        {"doorbell_enabled": True}, existing=cleaned)
    assert kept["firebase_service_account_json"] == SA_JSON
    cleared = db.clean_doorbell_options(
        {"firebase_service_account_json_clear": True}, existing=cleaned)
    assert "firebase_service_account_json" not in cleared
    public = db.public_doorbell_options(cleaned)
    assert public["outcome_entity"] == \
        "sensor.citofono_last_event_type"
    assert public["firebase_configured"] is True
    assert public["firebase_credential_source"] == "options"
    assert "PRIVATE KEY" not in json.dumps(public)
    assert "firebase_service_account_json" not in public
    try:
        db.clean_doorbell_options(
            {"firebase_service_account_json": "{rotto con segreto"})
        raise AssertionError("JSON rotto accettato")
    except db.DoorbellError as err:
        assert "segreto" not in err.message

    # --- Manager con due telefoni autorizzati + uno non autorizzato.
    camera = FakeCamera()
    hass = Hass(camera)
    confirm = types.SimpleNamespace(devices={
        "dev-1": {"user_id": "user-anna"},
        "dev-2": {"user_id": "user-anna"},
        "dev-3": {"user_id": "user-mario"},
    })
    store, http = Store(), FakeHttp()
    manager = db.DoorbellManager(
        hass, confirm, options(), store=store, http_session=http,
        now=now, lock_wait_seconds=0.3)
    await manager.async_load()
    assert "state_changed" in hass.bus.listeners
    registered = await manager.async_register_fcm(
        "dev-1", "user-anna", "good-token-1-abcdefghij",
        app_version="0.5.0")
    assert registered["registered"] and "token" not in registered
    await manager.async_register_fcm(
        "dev-2", "user-anna", "bad-token-2-abcdefghij")
    await expect_error(
        manager.async_register_fcm(
            "dev-3", "user-mario", "good-token-3-abcdefghij"),
        403, "doorbell_not_authorized")
    await expect_error(
        manager.async_register_fcm("dev-1", "user-anna", "corto"),
        400, "invalid_fcm_token")
    assert set(store.data["fcm_tokens"]) == {"dev-1", "dev-2"}
    # Persistenza: nuovo manager ricarica i token dallo store.
    manager2 = db.DoorbellManager(
        hass, confirm, options(), store=store, http_session=http,
        now=now)
    await manager2.async_load()
    assert set(manager2.fcm_tokens) == {"dev-1", "dev-2"}
    await manager2.async_unload()

    # --- Transizioni suonata: startup/tipi filtrati/binary_sensor.
    ring_state = State("2026-12-24T10:01:00+00:00",
                       {"event_type": "ring"})
    old_state = State("2026-12-24T10:00:00+00:00",
                      {"event_type": "ring"})
    assert manager.is_ring_transition(old_state, ring_state)
    assert not manager.is_ring_transition(None, ring_state)
    assert not manager.is_ring_transition(ring_state, ring_state)
    assert not manager.is_ring_transition(
        old_state, State("2026-12-24T10:02:00+00:00",
                         {"event_type": "motion"}))
    assert not manager.is_ring_transition(
        old_state, State("unavailable", {"event_type": "ring"}))

    # --- Suonata: sessione + push FCM data-only, JWT verificato,
    # token UNREGISTERED rimosso.
    result = await manager.async_handle_ring(event_type="ring")
    session = result["session"]
    assert session["state"] == "ringing" and not result["duplicate"]
    assert session["name"] == "Citofono ingresso"
    assert result["push"] == {
        "configured": True, "targets": 2, "sent": 1, "failed": 1,
        "unregistered_removed": 1, "error": "UNREGISTERED"}
    diag = manager.session_state("user-anna")["push_diagnostics"]
    assert diag["kind"] == "habix_doorbell_ring"
    assert diag["targets"] == 2 and diag["sent"] == 1
    assert diag["failed"] == 1 and diag["error"] == "UNREGISTERED"
    assert diag["attempt"] == 1 and diag["at"]
    assert len(manager._ring_repeat_tasks[session["session_id"]]) == 2
    assert db.RING_REPEAT_DELAYS_SECONDS == (3, 8)
    assert set(manager.fcm_tokens) == {"dev-1"}
    token_post = next(p for p in http.posts
                      if "oauth2.googleapis.com" in p["url"])
    assertion = token_post["data"]["assertion"]
    header_b64, claims_b64, signature_b64 = assertion.split(".")
    pad = lambda s: s + "=" * (-len(s) % 4)  # noqa: E731
    claims = json.loads(base64.urlsafe_b64decode(pad(claims_b64)))
    assert claims["scope"] == db.FCM_SCOPE
    assert claims["iss"].startswith("fcm@")
    RSA_KEY.public_key().verify(
        base64.urlsafe_b64decode(pad(signature_b64)),
        f"{header_b64}.{claims_b64}".encode(),
        padding.PKCS1v15(), hashes.SHA256())
    send_post = next(p for p in http.posts if "fcm.googleapis" in p["url"])
    assert "/projects/habix-test-project/messages:send" in send_post["url"]
    message = send_post["json"]["message"]
    assert "notification" not in message
    assert message["data"]["type"] == "habix_doorbell_ring"
    assert message["data"]["session_id"] == session["session_id"]
    assert message["android"]["priority"] == "HIGH"
    assert message["android"]["collapse_key"].endswith(
        session["session_id"])
    assert int(message["android"]["ttl"].rstrip("s")) <= 120
    assert send_post["headers"]["Authorization"] == "Bearer access-1"
    assert ("habix_confirm_doorbell_ring",
            ) == (hass.bus.fired[-1][0],)

    # Suonata ripetuta: stessa sessione, conteggio e TTL esteso.
    CLOCK[0] += 60
    again = await manager.async_handle_ring(event_type="ring")
    assert again["duplicate"]
    assert again["session"]["session_id"] == session["session_id"]
    assert again["session"]["ring_count"] == 2
    state = manager.session_state("user-anna")
    assert state["active"] and state["session"]["lock_state"] == "locked"
    try:
        manager.session_state("user-mario")
        raise AssertionError("non autorizzato accettato")
    except db.DoorbellError as err:
        assert err.status == 403

    # --- Snapshot proxy con cache breve e fresh.
    content, content_type = await manager.async_snapshot(
        "user-anna", session["session_id"])
    assert content.startswith(b"\xff\xd8") and content_type == "image/jpeg"
    await manager.async_snapshot("user-anna", session["session_id"])
    assert camera.snapshot_calls == 1
    await manager.async_snapshot(
        "user-anna", session["session_id"], fresh=True)
    assert camera.snapshot_calls == 2
    await expect_error(
        manager.async_snapshot("user-anna", "sessione-altra"),
        404, "doorbell_session_not_found")

    # --- WebRTC: config, offer/answer/candidate, polling, close.
    config = await manager.async_webrtc_config("user-anna")
    assert config["configuration"]["iceServers"][0]["urls"] == [
        "stun:stun.example:3478"]
    assert config["dataChannel"] == "habix"
    offer = await manager.async_webrtc_offer(
        session["session_id"], "dev-1", "user-anna",
        "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\n"
        "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=sendrecv\r\n",
        wait_seconds=1)
    assert offer["state"] == "answered"
    assert offer["answer"] == "v=0 answer-sdp"
    assert [m["type"] for m in offer["messages"]] == [
        "answer", "candidate"]
    assert offer["messages"][1]["candidate"]["sdpMid"] == "0"
    webrtc_id = offer["webrtc_session_id"]
    polled = manager.webrtc_messages(
        webrtc_id, "dev-1", "user-anna", since=1)
    assert [m["seq"] for m in polled["messages"]] == [2]
    try:
        manager.webrtc_messages(webrtc_id, "dev-2", "user-anna")
        raise AssertionError("sessione video di altro telefono")
    except db.DoorbellError as err:
        assert err.status == 404
    await manager.async_webrtc_candidate(
        webrtc_id, "dev-1", "user-anna",
        {"candidate": "candidate:2 1 udp 1 192.0.2.2 5001 typ host",
         "sdpMid": "0", "sdpMLineIndex": 0})
    assert camera.candidates[0][1].candidate.startswith("candidate:2")
    assert camera.candidates[0][1].sdp_mline_index == 0
    assert camera.candidates[0][1].sdp_m_line_index == 0
    assert manager.webrtc_close(webrtc_id, "dev-1", "user-anna")["closed"]
    assert camera.closed == [webrtc_id]
    assert manager.session_state("user-anna")["session"][
        "answered_by_user_ids"] == ["user-anna"]

    # --- Apertura idempotente con feedback serratura.
    opened = await manager.async_open(
        session["session_id"], "dev-1", "user-anna",
        idempotency_key="tap-1")
    assert opened["ok"] and not opened["already_opened"]
    assert opened["session"]["state"] == "ringing"
    assert opened["session"]["open_state"] == "opened"
    assert opened["session"]["lock_feedback"] == "unlocked_observed"
    assert opened["session"]["lock_state"] == "unlocked"
    unlock_calls = [c for c in hass.services.calls
                    if c[:2] == ("lock", "unlock")]
    assert len(unlock_calls) == 1
    assert unlock_calls[0][2] == {"entity_id": "lock.cancello"}
    repeat = await manager.async_open(
        session["session_id"], "dev-2", "user-anna")
    assert repeat["already_opened"]
    assert len([c for c in hass.services.calls
                if c[:2] == ("lock", "unlock")]) == 1
    # Aprire non chiude la chiamata: live/audio restano negoziabili.
    assert manager.session_state("user-anna")["active"]
    await asyncio.sleep(0.05)  # push update agli altri telefoni
    updates = [p for p in http.posts if p["json"] and
               p["json"]["message"]["data"].get("type")
               == "habix_doorbell_update"]
    assert updates and updates[-1]["json"]["message"]["data"][
        "open_state"] == "opened"

    ended = await manager.async_reject(
        session["session_id"], "dev-1", "user-anna")
    assert ended["session"]["state"] == "rejected"
    # --- Rifiuto con servizio opzionale, idempotente.
    hass.states.mapping["lock.cancello"] = State("locked")
    second = await manager.async_handle_ring(event_type="ring")
    second_id = second["session"]["session_id"]
    assert second_id != session["session_id"]
    rejected = await manager.async_reject(second_id, "dev-1", "user-anna")
    assert rejected["session"]["state"] == "rejected"
    assert rejected["session"]["reject_state"] == "service_ok"
    assert ("script", "rifiuta_citofono", {}) in hass.services.calls
    repeat = await manager.async_reject(second_id, "dev-1", "user-anna")
    assert repeat["already_rejected"]
    assert len([c for c in hass.services.calls
                if c[0] == "script"]) == 2

    # --- Scadenza TTL: sessione expired, apertura rifiutata.
    third = await manager.async_handle_ring(event_type="ring")
    third_id = third["session"]["session_id"]
    CLOCK[0] += 121
    expired = manager.session_state("user-anna")
    assert not expired["active"]
    assert expired["last_session"]["state"] == "expired"
    await expect_error(
        manager.async_open(third_id, "dev-1", "user-anna"),
        409, "doorbell_session_ended")
    await asyncio.sleep(0.05)
    missed = [p for p in http.posts if p["json"] and
              p["json"]["message"]["data"].get("type")
              == "habix_doorbell_missed"]
    assert len(missed) == 1  # un token valido rimasto, una sola volta
    assert missed[0]["json"]["message"]["data"]["session_id"] == third_id
    assert expired["last_session"]["answered"] is False
    assert expired["last_session"]["push"]["sent"] == 1
    manager._schedule_push_update(manager._session)
    await asyncio.sleep(0.05)
    missed = [p for p in http.posts if p["json"] and
              p["json"]["message"]["data"].get("type")
              == "habix_doorbell_missed"]
    assert len(missed) == 1
    assert not manager._is_missed(
        {"state": "expired", "answered_by": [{"device_id": "x"}],
         "open_state": "idle"})
    assert not manager._is_missed(
        {"state": "expired", "answered_by": [],
         "open_state": "opened"})

    # --- Esito esterno: sensore fratello scoperto sullo stesso
    # device (caso BTicino accepted_call dal posto interno).
    assert manager._outcome_entity() == \
        "sensor.citofono_last_event_type"
    assert manager.capabilities()["outcome_configured"]
    outcome_ring = await manager.async_handle_ring(event_type="ring")
    outcome_id = outcome_ring["session"]["session_id"]
    stale_iso = datetime.fromtimestamp(
        CLOCK[0] - 3600, timezone.utc).isoformat()
    manager._on_state_changed({"entity_id":
        "sensor.citofono_last_event_type",
        "old_state": State("incoming_call"),
        "new_state": State("accepted_call",
                           {"timestamp_iso": stale_iso})})
    assert manager.session_state("user-anna")["active"]
    now_iso = datetime.fromtimestamp(
        CLOCK[0], timezone.utc).isoformat()
    manager._on_state_changed({"entity_id":
        "sensor.citofono_last_event_type",
        "old_state": State("incoming_call"),
        "new_state": State("accepted_call",
                           {"timestamp_iso": now_iso,
                            "message": "Chiamata accettata"})})
    pending_state = manager.session_state("user-anna")
    assert pending_state["active"]  # squillo minimo 25 s
    assert pending_state["session"]["state"] == "ringing"
    assert pending_state["session"][
        "answered_elsewhere_pending_until"]
    await asyncio.sleep(0.05)
    assert [p for p in http.posts if p["json"] and
            p["json"]["message"]["data"].get("type")
            == "habix_doorbell_answered"
            and p["json"]["message"]["data"].get("session_id")
            == outcome_id] == []
    CLOCK[0] += 25
    answered_state = manager.session_state("user-anna")
    assert not answered_state["active"]
    assert answered_state["session"]["state"] == "answered_elsewhere"
    assert answered_state["session"]["answered_elsewhere"]
    assert answered_state["last_session"]["answered"]
    assert answered_state["last_session"]["answered_elsewhere"]
    await asyncio.sleep(0.05)
    answered_push = [p for p in http.posts if p["json"] and
               p["json"]["message"]["data"].get("type")
               == "habix_doorbell_answered"
               and p["json"]["message"]["data"].get("session_id")
               == outcome_id]
    assert len(answered_push) == 1
    assert answered_push[0]["json"]["message"]["data"]["title"] == \
        "Citofono: risposto da casa"
    assert answered_push[0]["json"]["message"]["data"][
        "answered_from"] == "home"
    CLOCK[0] += 96
    manager.session_state("user-anna")
    await asyncio.sleep(0.05)
    missed = [p for p in http.posts if p["json"] and
              p["json"]["message"]["data"].get("type")
              == "habix_doorbell_missed"
              and p["json"]["message"]["data"].get("session_id")
              == outcome_id]
    assert missed == []

    # Esito missed esplicito: chiude subito e lascia la persa.
    missed_ring = await manager.async_handle_ring(event_type="ring")
    missed_id = missed_ring["session"]["session_id"]
    manager._on_state_changed({"entity_id":
        "sensor.citofono_last_event_type",
        "old_state": State("incoming_call"),
        "new_state": State("missed_call",
                           {"timestamp_iso": datetime.fromtimestamp(
                               CLOCK[0], timezone.utc).isoformat()})})
    assert manager.session_state("user-anna")["last_session"][
        "end_reason"] == "external_missed"
    await asyncio.sleep(0.05)
    missed = [p for p in http.posts if p["json"] and
              p["json"]["message"]["data"].get("type")
              == "habix_doorbell_missed"
              and p["json"]["message"]["data"].get("session_id")
              == missed_id]
    assert len(missed) == 1


    # --- Notifica discreta "risposto da...": nome, esclusione di
    # chi risponde, niente duplicati, live != risposta.
    clock_before = CLOCK[0]
    confirm2 = types.SimpleNamespace(devices={
        "dev-anna": {"user_id": "user-anna"},
        "dev-mario": {"user_id": "user-mario"},
    })
    http2 = FakeHttp()
    manager3 = db.DoorbellManager(
        hass, confirm2,
        options(doorbell_authorized_users=["user-anna", "user-mario"]),
        store=Store(), http_session=http2, now=now,
        lock_wait_seconds=0.3)
    await manager3.async_load()
    await manager3.async_register_fcm(
        "dev-anna", "user-anna", "good-token-anna-abcdefghij")
    await manager3.async_register_fcm(
        "dev-mario", "user-mario", "good-token-mario-abcdefghij")

    def pushes(http_, kind, session_id=None):
        return [p["json"]["message"] for p in http_.posts
                if p["json"] and p["json"]["message"]["data"].get(
                    "type") == kind
                and (session_id is None or p["json"]["message"][
                    "data"].get("session_id") == session_id)]

    ring_a = await manager3.async_handle_ring(event_type="ring")
    ring_a_id = ring_a["session"]["session_id"]
    # Mario guarda solo il live (recvonly): nessuna risposta.
    hass.data["camera"] = Component({"camera.citofono": camera})
    await manager3.async_webrtc_offer(
        ring_a_id, "dev-mario", "user-mario",
        "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=recvonly\r\n"
        "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=recvonly\r\n",
        wait_seconds=1)
    await asyncio.sleep(0.05)
    assert pushes(http2, "habix_doorbell_answered", ring_a_id) == []
    assert manager3.session_state("user-mario")["session"][
        "answered_by_user_ids"] == []
    # Anna risponde: traccia solo a Mario, col nome Anna.
    ans = await manager3.async_answer(ring_a_id, "dev-anna", "user-anna")
    assert not ans["already_answered"]
    assert ans["session"]["answered_by_name"] == "Anna"
    assert ans["session"]["answered_from"] == "phone"
    await asyncio.sleep(0.05)
    answered_a = pushes(http2, "habix_doorbell_answered", ring_a_id)
    assert len(answered_a) == 1
    assert answered_a[0]["token"].startswith("good-token-mario")
    assert answered_a[0]["data"]["title"] == \
        "Citofono: risposto da Anna"
    assert answered_a[0]["data"]["answered_by_name"] == "Anna"
    assert answered_a[0]["data"]["snapshot_available"] == "true"
    assert answered_a[0]["data"]["created_at"]
    # Mario risponde dopo: nessuna seconda notifica, nome invariato.
    ans2 = await manager3.async_answer(
        ring_a_id, "dev-mario", "user-mario")
    assert ans2["already_answered"]
    await asyncio.sleep(0.05)
    assert len(pushes(
        http2, "habix_doorbell_answered", ring_a_id)) == 1
    assert manager3.session_state("user-anna")["session"][
        "answered_by_name"] == "Anna"
    # Chiusura dopo risposta: nessuna persa duplicata.
    await manager3.async_reject(ring_a_id, "dev-anna", "user-anna")
    CLOCK[0] += 121
    manager3.session_state("user-anna")
    await asyncio.sleep(0.05)
    assert pushes(http2, "habix_doorbell_missed", ring_a_id) == []

    # Posto interno: traccia "da casa" a entrambi, nessuna persa.
    ring_b = await manager3.async_handle_ring(event_type="ring")
    ring_b_id = ring_b["session"]["session_id"]
    manager3._on_state_changed({"entity_id":
        "sensor.citofono_last_event_type",
        "old_state": State("incoming_call"),
        "new_state": State("accepted_call", {
            "timestamp_iso": datetime.fromtimestamp(
                CLOCK[0], timezone.utc).isoformat()})})
    await asyncio.sleep(0.05)
    assert manager3.session_state("user-anna")["active"]
    assert pushes(http2, "habix_doorbell_answered", ring_b_id) == []
    CLOCK[0] += 25
    assert not manager3.session_state("user-anna")["active"]
    await asyncio.sleep(0.05)
    answered_b = pushes(http2, "habix_doorbell_answered", ring_b_id)
    assert len(answered_b) == 2
    assert {m["data"]["title"] for m in answered_b} == {
        "Citofono: risposto da casa"}
    CLOCK[0] += 96
    manager3.session_state("user-anna")
    await asyncio.sleep(0.05)
    assert pushes(http2, "habix_doorbell_missed", ring_b_id) == []

    # Nessuno risponde: persa a entrambi, nessuna traccia risposto.
    ring_c = await manager3.async_handle_ring(event_type="ring")
    ring_c_id = ring_c["session"]["session_id"]
    CLOCK[0] += 121
    manager3.session_state("user-anna")
    await asyncio.sleep(0.05)
    assert len(pushes(http2, "habix_doorbell_missed", ring_c_id)) == 2
    assert pushes(http2, "habix_doorbell_answered", ring_c_id) == []
    await manager3.async_unload()
    CLOCK[0] = clock_before  # sessioni precedenti ancora in TTL

    # --- Camera senza WebRTC: errore onesto 501, snapshot resta.
    hass.data["camera"] = Component(
        {"camera.citofono": types.SimpleNamespace()})
    fourth = await manager.async_handle_ring(event_type="ring")
    await expect_error(
        manager.async_webrtc_offer(
            fourth["session"]["session_id"], "dev-1", "user-anna",
            "v=0 offer", wait_seconds=0.1),
        501, "webrtc_not_supported")

    # --- Provider WebRTC (tipo go2rtc): entity HA delega al provider.
    provider_calls = []

    class FakeProvider:
        async def async_handle_async_webrtc_offer(
                self, camera_entity, offer_sdp, session_id, send_message):
            provider_calls.append(("offer", camera_entity, session_id))
            send_message(types.SimpleNamespace(answer="v=0 provider"))

        async def async_on_webrtc_candidate(
                self, camera_entity, session_id, candidate):
            provider_calls.append(("candidate", session_id, candidate))

        def close_webrtc_session(self, session_id):
            provider_calls.append(("close", session_id))

    provider_camera = FakeCamera()
    provider_camera.webrtc_provider = FakeProvider()
    hass.data["camera"] = Component({"camera.citofono": provider_camera})
    prov_offer = await manager.async_webrtc_offer(
        fourth["session"]["session_id"], "dev-1", "user-anna",
        "v=0 offer", wait_seconds=1)
    assert prov_offer["answer"] == "v=0 provider"
    await manager.async_webrtc_candidate(
        prov_offer["webrtc_session_id"], "dev-1", "user-anna",
        {"candidate": "candidate:3 1 udp 1 192.0.2.3 5002 typ host",
         "sdpMid": "0", "sdpMLineIndex": 0})
    manager.webrtc_close(
        prov_offer["webrtc_session_id"], "dev-1", "user-anna")
    assert [call[0] for call in provider_calls] == [
        "offer", "candidate", "close"]
    assert provider_calls[0][1] is provider_camera

    # --- Regressione BTicino: offer non deve bloccare i candidati.
    # La camera produce l'answer solo dopo aver ricevuto un
    # candidato locale: se POST /offer attendesse l'answer, l'app
    # non conoscerebbe webrtc_session_id e resterebbe in connessione.
    class DelayedCamera(FakeCamera):
        def __init__(self):
            super().__init__()
            self.candidate_seen = asyncio.Event()
            self.send_message = None

        async def async_handle_async_webrtc_offer(
                self, offer_sdp, session_id, send_message):
            self.send_message = send_message
            await self.candidate_seen.wait()
            send_message(types.SimpleNamespace(
                answer="v=0 delayed-answer"))

        async def async_on_webrtc_candidate(self, session_id, candidate):
            await super().async_on_webrtc_candidate(session_id, candidate)
            self.candidate_seen.set()

    delayed_camera = DelayedCamera()
    delayed_camera.webrtc_provider = None
    hass.data["camera"] = Component(
        {"camera.citofono": delayed_camera})
    delayed_offer = await asyncio.wait_for(
        manager.async_webrtc_offer(
            fourth["session"]["session_id"], "dev-1", "user-anna",
            "v=0 offer"),
        timeout=1)
    assert delayed_offer["state"] == "pending"
    assert delayed_offer["answer"] is None
    assert delayed_offer["diagnostics"]["answer_received"] is False
    delayed_id = delayed_offer["webrtc_session_id"]
    candidate_result = await manager.async_webrtc_candidate(
        delayed_id, "dev-1", "user-anna",
        {"candidate": "candidate:4 1 udp 1 192.0.2.4 5003 typ host",
         "sdpMid": "0", "sdpMLineIndex": 0})
    assert candidate_result["diagnostics"]["local_candidates"] == 1
    await asyncio.sleep(0.05)
    delayed_messages = manager.webrtc_messages(
        delayed_id, "dev-1", "user-anna")
    assert [m["type"] for m in delayed_messages["messages"]] == [
        "answer"]
    assert delayed_messages["diagnostics"]["answer_received"] is True
    assert manager.webrtc_close(
        delayed_id, "dev-1", "user-anna")["closed"]
    # Tombstone: polling tardivo vede closed, non 404; close
    # idempotente e camera chiusa una sola volta.
    tomb = manager.webrtc_messages(delayed_id, "dev-1", "user-anna")
    assert tomb["closed"] and tomb["closed_reason"] == "client_close"
    assert manager.webrtc_close(
        delayed_id, "dev-1", "user-anna")["closed"]
    assert delayed_camera.closed.count(delayed_id) == 1

    # Regressione Rispondi: nuova negoziazione sostituisce la
    # pending; una vecchia offerta (generazione minore) arrivata
    # dopo viene rifiutata senza chiudere la corrente.
    first = await manager.async_webrtc_offer(
        fourth["session"]["session_id"], "dev-1", "user-anna",
        "v=0 offer", client_started_at=1000, client_generation=1,
        answered=True)
    second = await manager.async_webrtc_offer(
        fourth["session"]["session_id"], "dev-1", "user-anna",
        "v=0 offer", client_started_at=1000, client_generation=2)
    first_poll = manager.webrtc_messages(
        first["webrtc_session_id"], "dev-1", "user-anna")
    assert first_poll["closed"]
    assert first_poll["closed_reason"] == "superseded"
    await expect_error(
        manager.async_webrtc_offer(
            fourth["session"]["session_id"], "dev-1", "user-anna",
            "v=0 offer", client_started_at=1000,
            client_generation=1),
        409, "webrtc_session_superseded")
    current = manager.webrtc_messages(
        second["webrtc_session_id"], "dev-1", "user-anna")
    assert not current["closed"]
    manager.webrtc_close(
        second["webrtc_session_id"], "dev-1", "user-anna")

    # Se la risposta è già partita da Habix, accepted_call esterno
    # può confermare quella stessa risposta: non chiude la chiamata.
    manager._on_state_changed({"entity_id":
        "sensor.citofono_last_event_type",
        "old_state": State("incoming_call"),
        "new_state": State("accepted_call",
                           {"timestamp_iso": datetime.fromtimestamp(
                               CLOCK[0], timezone.utc).isoformat()})})
    assert manager.session_state("user-anna")["active"]
    assert manager._session["external_outcome_observed"]

    # --- Credenziale da percorso file (consigliata).
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / "firebase.json"
        path.write_text(SA_JSON)
        by_path = db.DoorbellManager(
            hass, confirm,
            options(firebase_service_account_json=None,
                    firebase_service_account_path=str(path)),
            store=Store(), http_session=FakeHttp(), now=now)
        credential = await by_path._async_credential()
        assert credential["project_id"] == "habix-test-project"
        assert by_path.capabilities()["firebase_configured"]
        public = db.public_doorbell_options(by_path.options)
        assert public["firebase_credential_source"] == "path"
        await by_path.async_unload()

    # --- FCM 401: rinnova access token e riprova una volta.
    http2 = FakeHttp()
    http2.send_statuses = [401, 200]
    client = db.FcmClient(
        http2, db.parse_service_account(SA_JSON),
        "habix-test-project", now=now)
    sent = await client.async_send(
        "good-token-abcdefghij", {"type": "x"}, ttl_seconds=30,
        collapse_key="k")
    assert sent["ok"]
    assert len([p for p in http2.posts
                if "oauth2.googleapis.com" in p["url"]]) == 2

    # Entità esito e stati configurati esplicitamente.
    configured = db.DoorbellManager(
        hass, confirm,
        options(doorbell_outcome_entity="sensor.esito_custom",
                doorbell_answered_states="interno",
                doorbell_missed_states="persa"),
        store=Store(), http_session=FakeHttp(), now=now)
    await configured.async_load()
    custom_ring = await configured.async_handle_ring(event_type="ring")
    configured._on_state_changed({
        "entity_id": "sensor.esito_custom",
        "old_state": State("suona"),
        "new_state": State("interno")})
    assert configured.session_state("user-anna")["active"]
    CLOCK[0] += 25
    assert configured.session_state("user-anna")["session"][
        "state"] == "answered_elsewhere"
    assert custom_ring["session"]["session_id"]
    await configured.async_unload()

    # --- Citofono disattivato: niente sessioni né registrazioni.
    disabled = db.DoorbellManager(
        hass, confirm, {}, store=Store(), http_session=FakeHttp(),
        now=now)
    assert await disabled.async_handle_ring() is None
    await expect_error(
        disabled.async_register_fcm(
            "dev-1", "user-anna", "good-token-abcdefghij"),
        503, "doorbell_disabled")
    await manager.async_unload()
    assert "state_changed" not in hass.bus.listeners
    print("PASS: opzioni/segreto write-only/redazione, token FCM "
          "persistenti+autorizzati, suonata filtrata, sessione TTL/"
          "duplicata/scaduta, push FCM v1 data-only con JWT RS256 "
          "verificato e UNREGISTERED rimosso, snapshot cache/fresh, "
          "WebRTC config/offer/answer/candidate/polling/close e 501 "
          "onesto, apertura idempotente con feedback lock, rifiuto "
          "servizio idempotente, credenziale da file, retry 401")


asyncio.run(main())
