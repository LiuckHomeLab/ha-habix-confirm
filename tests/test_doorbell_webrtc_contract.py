"""Contratto client WebRTC citofono (app 0.5.4).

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
    assert "timeout dopo 18 s" in ACTIVITY
    assert "answer ricevuta" in ACTIVITY
    assert "ICE locale inviato" in ACTIVITY
    assert "frame video" in ACTIVITY


def test_backend_offer_returns_session_immediately():
    assert "wait_seconds: float = 0.0" in BACKEND
    assert "asyncio.create_task" in BACKEND
    assert '"diagnostics": self._webrtc_diagnostics(entry)' in BACKEND
