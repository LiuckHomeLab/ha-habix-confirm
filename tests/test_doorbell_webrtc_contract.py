"""Contratto client WebRTC citofono (app 0.5.9).

Regressioni dal test reale BTicino: video fermo su connessione.
1. L'app attendeva la raccolta ICE completa prima dell'offer e il
   backend attendeva l'answer prima di restituire la sessione:
   candidati locali troppo tardi.
2. I candidati remoti contenuti nei messaggi iniziali venivano
   applicati prima di setRemoteDescription e scartati in silenzio.
"""
from pathlib import Path

ROOT = Path(__file__).parents[1]
ACTIVITY = (ROOT / "app/src/main/java/it/habix/confirm/"
            "DoorbellActivity.java").read_text()
BACKEND = (ROOT / "custom_components/habix_confirm/"
           "doorbell.py").read_text()


def test_local_ice_trickles_without_waiting_gathering():
    assert "waitIce" not in ACTIVITY
    assert "state.pendingIce.push(e.candidate)" in ACTIVITY
    assert "sendCandidate(state,myId,state.pendingIce[i])" in ACTIVITY


def test_remote_ice_queued_until_answer_applied():
    assert "state.remoteIce.push(candidate)" in ACTIVITY
    assert "await peer.setRemoteDescription" in ACTIVITY
    assert "state.remoteReady=true" in ACTIVITY
    assert "var queued=state.remoteIce" in ACTIVITY


def test_visible_diagnostics_and_timeout():
    assert "diagnosticView" in ACTIVITY
    assert "il citofono non ha risposto" in ACTIVITY
    assert "25000" in ACTIVITY
    assert "handler " not in ACTIVITY
    assert "answer ricevuta" in ACTIVITY
    assert "ICE locale inviato" in ACTIVITY
    assert "frame video" in ACTIVITY


def test_backend_offer_returns_session_immediately():
    assert "wait_seconds: float = 0.0" in BACKEND
    assert "asyncio.create_task" in BACKEND
    assert '"diagnostics": self._webrtc_diagnostics(entry)' in BACKEND


def test_offer_matches_ha_frontend_shape():
    # Offerta iniziale identica a HA: audio/video recvonly, data
    # channel da config, nessuna traccia locale, nessuna
    # preferenza codec (cambia i payload type Chrome attesi dal
    # firmware BTicino). Talkback solo da Rispondi, nuova sessione.
    assert "addTransceiver('audio',{direction:'recvonly'})" in ACTIVITY
    assert "addTransceiver('video',{direction:'recvonly'})" in ACTIVITY
    assert "createDataChannel(cfg.json.dataChannel)" in ACTIVITY
    assert ".setCodecPreferences(" not in ACTIVITY
    assert "makeSilentTrack" not in ACTIVITY
    assert "silentTrack" not in ACTIVITY
    assert "peer.createOffer()" in ACTIVITY
    assert "offerToReceiveAudio" not in ACTIVITY
    assert "connect(true)" in ACTIVITY
    assert "offerSummary" in ACTIVITY


def test_pending_offer_closed_on_stop_and_timeout():
    assert "pendingId=myId" in ACTIVITY
    assert "var id=webrtcId||pendingId" in ACTIVITY
    assert "encodeURIComponent(state.myId)+'/close'" in ACTIVITY


def test_backend_supersedes_and_never_cancels_handler():
    assert 'old.get("device_id") == device_id' in BACKEND
    # Mai cancellare handler WebRTC; task.cancel solo ripetizioni squillo.
    assert 'handler_task"].cancel' not in BACKEND
    assert BACKEND.count("task.cancel()") == 1
    assert "_cancel_ring_repeats" in BACKEND
    assert '"offer_summary": _offer_summary(offer_sdp)' in BACKEND
    assert '"handler_kind": "entity"' in BACKEND


def test_stale_negotiation_cannot_kill_current():
    # Rispondi durante la prima negoziazione: generazione client,
    # attesa della POST offer precedente, stato per-connessione.
    assert "connectSeq" in ACTIVITY
    assert "client_generation:gen" in ACTIVITY
    assert "client_started_at:clientStartedAt" in ACTIVITY
    assert "prev.offerSettled" in ACTIVITY
    assert "state.since" in ACTIVITY
    assert "closedReason==='superseded'" in ACTIVITY
    assert "webrtc_session_superseded" in BACKEND
    assert "_purge_webrtc_tombstones" in BACKEND
    assert 'reason="superseded"' in BACKEND


def test_video_live_chip_only_on_real_frame():
    # Screenshot 25/12: chip "Video live" verde con diagnostica
    # "attendo frame" e icona play gigante al posto dello snapshot.
    assert '"frame".equals(type)' in ACTIVITY
    assert "requestVideoFrameCallback" in ACTIVITY
    assert "totalVideoFrames" in ACTIVITY
    assert "ev('frame'" in ACTIVITY
    # Track/connessione non accendono piu' il live da soli.
    assert ACTIVITY.count("onLiveConnected();") == 1
    assert "Video: attendo frame" in ACTIVITY
    assert "overlay-play-button" in ACTIVITY
    assert "media-controls" in ACTIVITY
