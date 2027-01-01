#!/usr/bin/env python3
"""Supporto build Android Auto senza Gradle.

Scarica Car App Library (``androidx.car.app:app`` +
``app-projected``, versione fissata) e dipendenze da Maven Google /
Maven Central in cache locale non committata (``.car-cache/``),
verificando lo SHA-1 pubblicato, e prepara jar/res/manifest unito
per build-apk.sh (aapt2 + javac + d8), come firebase_build.py.

Se google-services.json è presente, Firebase Messaging entra nello
STESSO grafo di risoluzione: le dipendenze condivise (core,
lifecycle, activity, ...) vengono risolte una volta sola alla
versione più alta, così d8 non vede classi duplicate e le risorse
non si sovrappongono. Senza google-services la build include solo
Android Auto (niente FCM, resto invariato).

Versione libreria: 1.4.0 di default (override
--car-version / HABIX_CAR_VERSION in build-apk.sh). È l'ultima
linea senza dipendenza Kotlin e con compileSdk 34, coerente con la
toolchain del repo; categoria IOT richiede Car API level 6
(minCarApiLevel nel manifest), supportato da questa versione.
"""

from __future__ import annotations

import argparse
import shutil
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import firebase_build as fb  # noqa: E402

DEFAULT_CAR_VERSION = "1.4.0"


def log(message: str) -> None:
    print(f"[car-build] {message}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--main-manifest", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--cache", required=True)
    parser.add_argument("--app-id", default="it.habix.confirm")
    parser.add_argument("--car-version",
                        default=DEFAULT_CAR_VERSION)
    parser.add_argument("--google-services", default="")
    parser.add_argument("--fcm-fragment", default="")
    parser.add_argument("--messaging-version",
                        default=fb.DEFAULT_MESSAGING_VERSION)
    args = parser.parse_args()

    out = Path(args.out)
    cache = Path(args.cache)
    fetcher = fb.Fetcher(cache)

    extra_roots = (
        ("androidx.car.app", "app-projected", args.car_version),
    )
    fragment = None
    extra_res_dirs: list[Path] = []
    preserved = None
    if args.google_services:
        resources = fb.google_services_resources(
            Path(args.google_services), args.app_id)
        # build_inputs ricrea out: risorse google fuori da out,
        # copiate dentro da build_inputs stessa.
        preserved = out.parent / (out.name + "-res-google")
        if preserved.exists():
            shutil.rmtree(preserved)
        fb.write_values_xml(
            preserved / "values" / "google_services.xml", resources)
        extra_res_dirs.append(preserved)
        fragment = Path(args.fcm_fragment) if args.fcm_fragment \
            else None
        log(f"google-services.json ok per {args.app_id} "
            f"(progetto {resources['project_id']}): Firebase "
            "nello stesso grafo di Android Auto")
        resolved = fb.resolve_dependencies(
            fetcher, "com.google.firebase", "firebase-messaging",
            args.messaging_version,
            extra_roots=(("androidx.car.app", "app",
                          args.car_version),) + extra_roots)
    else:
        log("google-services.json assente: solo Android Auto, "
            "niente FCM")
        resolved = fb.resolve_dependencies(
            fetcher, "androidx.car.app", "app", args.car_version,
            extra_roots=extra_roots)
    log(f"car app {args.car_version}: {len(resolved)} artefatti "
        "risolti")
    try:
        fb.build_inputs(
            out=out, cache=cache,
            main_manifest=Path(args.main_manifest),
            fragment=fragment, app_id=args.app_id,
            resolved=resolved, extra_res_dirs=extra_res_dirs,
            inputs_prefix="LIB")
    finally:
        if preserved is not None:
            shutil.rmtree(preserved, ignore_errors=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
