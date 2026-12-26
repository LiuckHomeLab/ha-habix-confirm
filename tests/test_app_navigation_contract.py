"""Contratto riorganizzazione Habix Home (app 0.5.5).

Render approvato da Luca: navigazione inferiore Casa / Citofono /
Widget / Impostazioni, niente unica lunga lista, parita' completa
con le funzioni 0.5.4, diagnostica citofono richiudibile chiusa di
default, aggiornamenti e abbinamento in Impostazioni.
"""
from pathlib import Path

ROOT = Path(__file__).parents[1]
MAIN = (ROOT / "app/src/main/java/it/habix/confirm/MainActivity.java").read_text()
MANIFEST = (ROOT / "app/src/main/AndroidManifest.xml").read_text()


def test_bottom_navigation_four_sections():
    assert '"Casa", "Citofono", "Widget", "Impostazioni"' in MAIN
    for icon in ("ic_home", "ic_bell", "ic_grid", "ic_settings"):
        assert f"R.drawable.{icon}" in MAIN
        assert (ROOT / f"app/src/main/res/drawable/{icon}.xml").exists()
    assert "private void selectTab(int tab)" in MAIN
    # Ultima sezione ricordata, richiesta in arrivo riporta in Casa.
    assert '"ui_tab"' in MAIN
    show = MAIN.split("private void showChallenge")[1].split("handleIntent")[0]
    assert "selectTab(0)" in show


def test_parity_all_054_functions_still_present():
    for text in (
        "Richiesta da confermare",
        "Conferma identità",
        "Rifiuta",
        "Controlla richieste",
        "Prova conferma",
        "Widget e shortcut",
        "Aggiorna widget",
        "Registra / Riprova token citofono",
        "Attiva notifiche citofono",
        "Conferma identità",
        "Aggiornamenti",
        "Controlla aggiornamenti",
        "Attiva notifiche aggiornamenti",
        "Abbinamento",
        "Abbina questo telefono",
        "Scollega dispositivo",
        "ShoppingAddActivity",
    ):
        assert text in MAIN, text


def test_doorbell_diagnostics_collapsed_by_default():
    assert 'sectionLabel("Diagnostica")' in MAIN
    assert "setDoorbellDiagExpanded(false)" in MAIN
    assert "doorbellSummary" in MAIN


def test_updates_and_pairing_in_settings_page():
    build = MAIN.split("protected void buildUi()")[1].split(
        "private void setDoorbellDiagExpanded")[0]
    settings = build.split("Impostazioni =================")[1]
    assert 'sectionLabel("Aggiornamenti")' in settings
    assert 'sectionLabel("Abbinamento")' in settings
    assert 'sectionLabel("Conferma identità")' in settings
    # Tocco notifica aggiornamento apre Impostazioni, non scrolla.
    assert "selectTab(3)" in MAIN.split("EXTRA_OPEN_UPDATE")[1][:600]


def test_version_bumped_same_package():
    assert 'package="it.habix.confirm"' in MANIFEST
    assert 'android:versionCode="31"' in MANIFEST
    assert 'android:versionName="0.5.10"' in MANIFEST
