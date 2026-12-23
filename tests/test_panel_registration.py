import json, re
from pathlib import Path
ROOT=Path(__file__).parents[1]
def test_panel_versions_aligned_and_aliases():
    const=(ROOT/'custom_components/habix_confirm/const.py').read_text()
    version=re.search(r'VERSION = "([^"]+)"',const).group(1)
    manifest=json.loads((ROOT/'custom_components/habix_confirm/manifest.json').read_text())
    js=(ROOT/'custom_components/habix_confirm/frontend/habix-confirm-panel.js').read_text()
    assert manifest['version']==version
    assert f'Habix Confirm Panel v{version}' in js
    assert f'PANEL_TAG = "habix-confirm-panel-{version.replace(".","-")}"' in js
    assert 'habix-confirm-panel-0-1-10' in js
    assert 'Timeout caricamento pannello' in js
