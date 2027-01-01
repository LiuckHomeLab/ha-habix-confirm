"""Contratto prototipo Android Auto (app 0.5.13, integrazione 0.2.9).

Categoria IOT con Car App Library, elemento senza sorgente mai
mostrato, scelta shortcut/elementi sul telefono, build Maven senza
Gradle con cache non committata, canale aggiornamenti fermo
all'ultima versione pubblicata finché il prototipo non esce.
"""

import json
import re
from pathlib import Path

ROOT = Path(__file__).parents[1]
MANIFEST = (ROOT / "app/src/main/AndroidManifest.xml").read_text()
MAIN = (ROOT / "app/src/main/java/it/habix/confirm"
        "/MainActivity.java").read_text()
CAR_SCREEN = (ROOT / "app/src/main/java/it/habix/confirm"
              "/HabixCarScreen.java").read_text()
CAR_PREFS = (ROOT / "app/src/main/java/it/habix/confirm"
             "/CarPrefs.java").read_text()
PHONE_HOME = (ROOT / "custom_components/habix_confirm"
              "/phone_home.py").read_text()


def test_manifest_car_service_iot():
    assert 'android:versionCode="35"' in MANIFEST
    assert 'android:versionName="0.5.14"' in MANIFEST
    assert 'android:name=".HabixCarService"' in MANIFEST
    assert "androidx.car.app.CarAppService" in MANIFEST
    assert "androidx.car.app.category.IOT" in MANIFEST
    assert "com.google.android.gms.car.application" in MANIFEST
    assert "@xml/automotive_app_desc" in MANIFEST
    assert "androidx.car.app.minCarApiLevel" in MANIFEST
    desc = (ROOT / "app/src/main/res/xml"
            "/automotive_app_desc.xml").read_text()
    assert '<uses name="template" />' in desc
    service = (ROOT / "app/src/main/java/it/habix/confirm"
               "/HabixCarService.java").read_text()
    assert "extends CarAppService" in service
    assert "ALLOW_ALL_HOSTS_VALIDATOR" in service


def test_car_screen_only_available_sections():
    # Riga solo se toggle attivo E sezione available in HA.
    assert "availableSection" in CAR_SCREEN
    assert 'optBoolean("available", false)' in CAR_SCREEN
    for key in ("ALARM", "LIGHTS", "POWER", "GARAGE", "GATE",
                "TEMPERATURES", "WASTE"):
        assert f"CarPrefs.{key}" in CAR_SCREEN, key
    # Conferma prima di eseguire, esito da runStatus.
    assert "ShortcutConfirmScreen" in CAR_SCREEN
    assert "MessageTemplate" in CAR_SCREEN
    assert "HabixApi.runShortcut" in CAR_SCREEN
    assert "HabixApi.runStatus" in CAR_SCREEN
    # Aggiornamento onResume + poll leggero.
    assert "onResume" in CAR_SCREEN
    assert "POLL_MS = 30000" in CAR_SCREEN


def test_car_prefs_defaults_and_cap():
    assert "MAX_SHORTCUTS = 6" in CAR_PREFS
    # Stato: tutti attivi di default.
    assert 'getBoolean(\n                KEY_STATE_PREFIX + key, true)' \
        in CAR_PREFS
    # Shortcut: default primi 6, poi scelta salvata (anche vuota).
    assert "car_shortcuts_chosen" in CAR_PREFS


def test_phone_car_section_and_settings():
    assert 'sectionLabel("Android Auto")' in MAIN
    assert "refreshCarSection" in MAIN
    assert "CarPrefs.toggleShortcut" in MAIN
    assert "CarPrefs.setShowState" in MAIN


def test_backend_car_payload_options():
    for option in ("power_entity", "gate_lock_entity",
                   "temperature_entities"):
        assert option in PHONE_HOME, option
    assert '"car": {**home, "waste": waste}' in PHONE_HOME
    config_flow = (ROOT / "custom_components/habix_confirm"
                   "/config_flow.py").read_text()
    websocket = (ROOT / "custom_components/habix_confirm"
                 "/websocket.py").read_text()
    for text in (config_flow, websocket):
        assert "OPT_POWER_ENTITY" in text
        assert "OPT_GATE_LOCK_ENTITY" in text
        assert "OPT_TEMPERATURE_ENTITIES" in text
    assert "power_candidates" in websocket
    assert "temperature_candidates" in websocket
    manifest = json.loads((ROOT / "custom_components/habix_confirm"
                           "/manifest.json").read_text())
    assert manifest["version"] == "0.2.10"


def test_build_car_maven_cache_not_committed():
    build = (ROOT / "build-apk.sh").read_text()
    assert "tools/car_build.py" in build
    assert ".car-cache" in build
    gitignore = (ROOT / ".gitignore").read_text()
    assert ".car-cache/" in gitignore
    car_build = (ROOT / "tools/car_build.py").read_text()
    assert '"androidx.car.app", "app"' in car_build
    assert '"androidx.car.app", "app-projected"' in car_build
    assert 'DEFAULT_CAR_VERSION = "1.4.0"' in car_build


def test_update_channel_aligned_with_app():
    channel = json.loads((ROOT / "app-version.json").read_text())
    assert channel["version_name"] == "0.5.14"
    assert channel["version_code"] == 35
    assert channel["apk_url"].endswith("habix-confirm-0.5.14.apk")
    const = (ROOT / "custom_components/habix_confirm"
             "/const.py").read_text()
    assert 'VERSION = "0.2.10"' in const
    assert 'APP_VERSION = "0.5.14"' in const
