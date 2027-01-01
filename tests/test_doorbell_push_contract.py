"""Contratto registrazione token FCM citofono (app 0.5.3).

Regressione 0.5.1: il listener di successo veniva aggiunto con
task.getClass().getMethod(...); l'implementazione di Task
(com.google.android.gms.tasks.zzw) e' package-private, quindi
invoke() lanciava IllegalAccessException, ingoiata in silenzio:
token mai richiesto, targets=0 in Home Assistant.

Regressione 0.5.2: il merge manifest scartava le dichiarazioni
duplicate di ComponentDiscoveryService delle AAR Firebase,
perdendo i meta-data dei registrar (messaging, installations,
datatransport): FirebaseMessaging.getInstance() esplodeva con
"Firebase Messaging component is not present".
"""
import importlib.util
import json
import re
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).parents[1]
_PUSH_RAW = (ROOT / "app/src/main/java/it/habix/confirm/DoorbellPush.java").read_text()
# Solo codice: i commenti descrivono il vecchio bug con gli stessi nomi.
PUSH = re.sub(r"/\*.*?\*/", "", _PUSH_RAW, flags=re.S)
PUSH = re.sub(r"//[^\n]*", "", PUSH)
MAIN = (ROOT / "app/src/main/java/it/habix/confirm/MainActivity.java").read_text()
MANIFEST = (ROOT / "app/src/main/AndroidManifest.xml").read_text()
FIREBASE_BUILD = (ROOT / "tools/firebase_build.py").read_text()


def test_reflection_uses_public_task_class_not_impl():
    assert 'Class.forName(\n                    "com.google.android.gms.tasks.Task")' in PUSH
    # Mai piu' metodi presi dalla classe runtime (package-private).
    assert "task.getClass().getMethod" not in PUSH
    assert "getClass().getMethod(\"addOnSuccessListener\"" not in PUSH


def test_success_failure_and_canceled_listeners():
    for listener, adder in (
        ("OnSuccessListener", "addOnSuccessListener"),
        ("OnFailureListener", "addOnFailureListener"),
        ("OnCanceledListener", "addOnCanceledListener"),
    ):
        assert listener in PUSH
        assert adder in PUSH


def test_no_silent_skip_when_already_registered():
    # PREF_REGISTERED e' solo diagnostica: la registrazione parte
    # sempre, anche se token+istanza risultano gia' registrati.
    register_body = PUSH.split("static void registerTokenIfPaired")[1].split(
        "diagnosticText")[0]
    assert "PREF_REGISTERED" not in register_body.split(
        "registerTokenWithHa")[0]
    body = PUSH.split("private static void registerTokenWithHa")[1]
    assert "doorbellRegisterFcmToken" in body


def test_errors_are_recorded_not_swallowed():
    # Il vecchio catch silenzioso della 0.5.1 non deve tornare.
    assert "SDK assente o non inizializzato" not in PUSH
    assert "catch (Exception ignored)" not in PUSH
    assert "setStatus(app, false" in PUSH
    assert "diagnosticText" in PUSH


def test_registration_on_every_foreground():
    on_resume = MAIN.split("protected void onResume()")[1].split(
        "protected void onPause()")[0]
    assert "DoorbellPush" in on_resume
    assert "registerTokenIfPaired" in on_resume
    assert "isTransparentConfirm" in on_resume


def test_doorbell_card_visible_with_retry_button():
    assert 'sectionLabel("Citofono")' in MAIN
    assert "Registra / Riprova token citofono" in MAIN
    assert "refreshDoorbellStatus" in MAIN


def test_base_fcm_service_not_duplicated_in_merge():
    assert "com.google.firebase.messaging." in FIREBASE_BUILD
    assert "FirebaseMessagingService" in FIREBASE_BUILD


def _aar_manifest(registrars):
    meta = "".join(
        f'<meta-data android:name="com.google.firebase.components:{name}"'
        ' android:value="com.google.firebase.components.ComponentRegistrar"/>'
        for name in registrars)
    return (
        '<manifest xmlns:android='
        '"http://schemas.android.com/apk/res/android"'
        ' package="com.google.firebase"><application>'
        '<service android:name="com.google.firebase.components.'
        'ComponentDiscoveryService" android:exported="false">'
        f"{meta}</service></application></manifest>")


def test_merge_keeps_all_firebase_registrars(tmp_path):
    spec = importlib.util.spec_from_file_location(
        "firebase_build", ROOT / "tools/firebase_build.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)

    main = tmp_path / "main.xml"
    main.write_text(
        '<manifest xmlns:android='
        '"http://schemas.android.com/apk/res/android"'
        ' package="it.habix.confirm"><application/></manifest>')
    fragment = tmp_path / "fragment.xml"
    fragment.write_text(
        '<manifest xmlns:android='
        '"http://schemas.android.com/apk/res/android">'
        "<application/></manifest>")
    # Come le AAR reali: stessa service, registrar diversi.
    aars = []
    for index, registrars in enumerate((
            ["com.google.firebase.FirebaseCommonKtxRegistrar"],
            ["com.google.firebase.messaging.FirebaseMessagingKtxRegistrar",
             "com.google.firebase.messaging.FirebaseMessagingRegistrar"],
            ["com.google.firebase.installations."
             "FirebaseInstallationsRegistrar"],
            ["com.google.firebase.datatransport.TransportRegistrar"])):
        path = tmp_path / f"aar{index}.xml"
        path.write_text(_aar_manifest(registrars))
        aars.append(path)

    out = tmp_path / "merged.xml"
    module.merge_manifest(main, fragment, aars, "it.habix.confirm", out)

    ns = "{http://schemas.android.com/apk/res/android}"
    root = ET.parse(out).getroot()
    services = [node for node in root.iter("service")
                if node.get(f"{ns}name", "").endswith(
                    "ComponentDiscoveryService")]
    assert len(services) == 1
    names = {meta.get(f"{ns}name") for meta in services[0]}
    assert names == {
        "com.google.firebase.components:"
        "com.google.firebase.FirebaseCommonKtxRegistrar",
        "com.google.firebase.components:"
        "com.google.firebase.messaging.FirebaseMessagingKtxRegistrar",
        "com.google.firebase.components:"
        "com.google.firebase.messaging.FirebaseMessagingRegistrar",
        "com.google.firebase.components:"
        "com.google.firebase.installations."
        "FirebaseInstallationsRegistrar",
        "com.google.firebase.components:"
        "com.google.firebase.datatransport.TransportRegistrar",
    }


def test_app_version_aligned_manifest_and_update_channel():
    version = re.search(r'android:versionName="([^"]+)"', MANIFEST).group(1)
    code = int(re.search(r'android:versionCode="(\d+)"', MANIFEST).group(1))
    channel = json.loads((ROOT / "app-version.json").read_text())
    # Prototipo locale non pubblicato (0.5.13 Android Auto): il
    # canale aggiornamenti resta sull'ultima versione pubblicata e
    # non deve mai puntare avanti rispetto al manifest. A
    # pubblicazione avvenuta tornano allineati.
    assert channel["version_code"] <= code
    published = channel["version_name"]
    assert channel["apk_url"].endswith(
        f"habix-confirm-{published}.apk")
    assert (ROOT / f"habix-confirm-{published}.apk").is_file()


def test_diagnostics_last_fcm_fullscreen_battery_backend():
    assert "PREF_LAST_FCM_AT" in PUSH
    assert "recordLastFcm" in PUSH
    assert "Ultima push FCM ricevuta" in PUSH
    assert "canUseFullScreenIntent" in PUSH
    assert "isIgnoringBatteryOptimizations" in PUSH
    assert "push_diagnostics" in MAIN
    assert "Ultimo push backend" in MAIN
